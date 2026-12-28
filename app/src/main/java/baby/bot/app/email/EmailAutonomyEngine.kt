package baby.bot.app.email

import android.app.Notification
import android.app.NotificationChannel
import android.os.Build
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import baby.bot.app.managers.ChatChunk
import baby.bot.app.managers.ClientFactory
import baby.bot.app.managers.StateManager
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.builtin.ReplyEmailTool
import baby.bot.app.utils.fileformats.ExtractResult
import baby.bot.app.utils.fileformats.FileFormatRegistry
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The autonomous-reply pipeline. One entry point: [processIncoming].
 *
 * Pipeline stages, in order, each able to stop the run:
 *
 *  1. HARD FILTERS - deterministic, no LLM, non-negotiable. No-reply
 *     senders, auto-submitted mail, mailing lists, our own
 *     X-BabyBot-Auto marker (loop prevention), mail from the account's
 *     own address, per-sender daily rate limit, one-reply-per-message.
 *  2. POLICY GATE - the account's [ReplyPolicy]: OFF stops everything,
 *     ALLOWLIST requires a sender match, OPEN passes.
 *  3. LLM COMPOSE - asks the active model whether the mail warrants a
 *     reply and what to say, guided by the account's emailPrompt. The
 *     model can decline (should_reply=false) - "FYI" mail, spam that
 *     slipped through, anything it's unsure about.
 *  4. APPROVAL GATE - trust escalation. Senders on the account's
 *     autoSendSenders list get the reply sent immediately. Everyone
 *     else gets a notification with [Send] / [Always allow] actions;
 *     nothing is sent until the user taps.
 *
 * Every reply sent through here carries X-BabyBot-Auto: 1 and proper
 * threading headers.
 */
object EmailAutonomyEngine {

    private const val TAG = "EmailAutonomyEngine"
    private const val PREFS = "email_autonomy"
    private const val CHANNEL_ID = "email_autonomy"
    // Circuit breaker, not a feature limit. Counts ATTEMPTS (composed
    // replies + pending approvals + sent), not just sends - a runaway
    // pending-approval queue would otherwise sit under the cap and burst
    // through the moment the user hit accept. Real correspondence never
    // hits 10 auto-reply attempts to one sender in a day; a reply loop
    // with a third-party autoresponder that ignores Auto-Submitted would -
    // and this stops it at round 10 instead of round 10,000 (and a
    // suspended Gmail account). One constant to tune if it ever pinches.
    private const val MAX_ATTEMPTS_PER_SENDER_PER_DAY = 10
    private const val LLM_TIMEOUT_MS = 90_000L

    // Retry schedule for ComposeResult.Failed - transient failures (LLM
    // timeout, unparseable JSON, missing backend) get a second chance
    // rather than being silently dropped. Watch service now advances
    // knownCount unconditionally after each idle batch, so without this
    // list a single timeout is a permanent lost reply. Backoff climbs so
    // a wedged backend can't grind the retry loop.
    private val RETRY_DELAYS_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L)

    // Cap on how many queued retries we drain per watch-loop wake. A
    // wedged backend where every retry burns the full LLM timeout would
    // otherwise hold the loop out of idle() for retries * 90s, breaking
    // the ~60s new-mail detection guarantee. One per cycle is enough:
    // if the backend has recovered each retry succeeds fast, and if it
    // hasn't there's no benefit to hammering more of them.
    private const val MAX_RETRIES_PER_CYCLE = 1

    // A retry entry whose `next` timestamp is more than this old gets
    // dropped instead of executed. Covers the "service was off for
    // hours" case: a retry that missed its window by half a day no
    // longer represents the user's current wishes. Also drops the
    // `replied:` claim left behind, so if the mail is still current
    // it'll be reprocessed on the next scan.
    //
    // Verified end-to-end on 2026-09-13: uid=2074 queued at 10:37:52,
    // service off 10:41:29, back on 10:45:09, aged-out drop fired at
    // 10:46:11 (7 min past due). Both survival and drop work.
    private const val RETRY_STALENESS_MS = 6L * 60 * 60 * 1000     // 6 h
    // private const val RETRY_STALENESS_MS = 5L * 60 * 1000  // 5 min for testing

    // Pref-store retention. The INBOX scan only re-presents recent
    // arrivals, so a reply/skip flag older than DEDUPE_RETENTION_MS can
    // no longer be consulted - keeping it is pure leak. The sweep itself
    // runs at most once per PRUNE_INTERVAL_MS; the throttle test is one
    // getLong so calling it on every idle wake costs nothing.
    private const val DEDUPE_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    private const val PRUNE_INTERVAL_MS = 24L * 60 * 60 * 1000

    // Orphaned approval stashes. Normally cleared by the receiver on tap
    // or dismiss, but a reboot drops the notification without firing its
    // delete intent - the stash survives with nothing able to act on it,
    // and the pre-send `replied:` marker behind it traps the mail too.
    private const val PENDING_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * Per-attachment text cap when we extract a pdf/docx/xlsx/pptx into
     * the composer prompt. One long-tail attachment (a 200-page pdf, an
     * entire spreadsheet) shouldn't crowd out the email body or the
     * owner's standing instructions. 3000 chars is enough for the model
     * to see the shape of what's attached and pull the specific bit the
     * sender is asking about; if the sender wants deep reasoning over
     * the whole file they'll notice from the reply that we only skimmed
     * and can escalate to a human read.
     */
    private const val MAX_ATTACHMENT_TEXT_CHARS = 3_000

    // ── Stage 1+2+3+4 orchestration ─────────────────────────────────

    /**
     * Process one incoming message for [account]. Called by the watch
     * service for each new INBOX arrival. Never throws.
     */
    suspend fun processIncoming(ctx: Context, account: EmailAccount, mail: EmailFull) {
        try {
            val skip = hardFilterReason(ctx, account, mail)
            if (skip != null) {
                Log.d(TAG, "skip uid=${mail.uid} from=${mail.from}: $skip")
                return
            }
            if (!policyAllows(account, mail.from)) {
                Log.d(TAG, "skip uid=${mail.uid} from=${mail.from}: not allowed by ${account.replyPolicy}")
                return
            }

            val composed = when (val result = composeReply(ctx, account, mail)) {
                is ComposeResult.Ok -> {
                    clearRetry(ctx, account, mail)   // success supersedes any prior queued retry
                    result.composed
                }
                is ComposeResult.Declined -> {
                    Log.d(TAG, "skip uid=${mail.uid}: model declined: ${result.reason.ifBlank { "(no reason given)" }}")
                    notifySkipped(ctx, account, mail, result.reason)
                    markSkipped(ctx, account, mail)
                    clearRetry(ctx, account, mail)   // a deliberate decision terminates retry
                    return
                }
                ComposeResult.Failed -> {
                    val queued = stashPendingRetry(ctx, account, mail)
                    if (queued) {
                        Log.d(TAG, "compose failed uid=${mail.uid} - queued for retry")
                    } else {
                        Log.w(TAG, "compose failed uid=${mail.uid} - retries exhausted, notifying user")
                        notifyRetryExhausted(ctx, mail)
                        clearRetry(ctx, account, mail)
                    }
                    return
                }
            }

            markReplied(ctx, account, mail)            // claim BEFORE send - prevents double-fire on service restart
            // Resolve the reply address the same way hardFilterReason reads
            // it and sendReply sends to it. Bumping the wrong key silently
            // disables the daily throttle whenever Reply-To differs from
            // From (contact-form relays, ticketing systems, autoresponders).
            bumpSenderCount(ctx, account, mail.replyTo.ifBlank { mail.from })

            if (senderMatches(account.autoSendSenders, mail.from)) {
                val sent = sendReply(account, mail, composed)
                if (sent) {
                    notifySent(ctx, account, mail, composed)
                } else {
                    // Trusted-sender auto-send failed - release the
                    // pre-send `replied:` claim so the mail can be
                    // reprocessed, and hand it to the retry queue that
                    // already handles compose failures. Without this,
                    // one transient SMTP hiccup on a trusted sender
                    // permanently swallows the message: `replied:` stays
                    // set from line above and hardFilterReason returns
                    // "already replied to this message" forever.
                    clearReplied(ctx, account, mail)
                    val queued = stashPendingRetry(ctx, account, mail)
                    if (!queued) {
                        Log.w(TAG, "auto-send failed uid=${mail.uid} - retries exhausted, notifying user")
                        notifyRetryExhausted(ctx, mail)
                        clearRetry(ctx, account, mail)
                    }
                }
                Log.d(TAG, "auto-sent reply uid=${mail.uid} to=${mail.from} ok=$sent")
            } else {
                stashPendingAndNotify(ctx, account, mail, composed)
                Log.d(TAG, "approval requested uid=${mail.uid} from=${mail.from}")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "processIncoming failed: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    // ── Stage 1: hard filters ───────────────────────────────────────

    /** Returns a skip reason, or null when the mail passes all filters. */
    fun hardFilterReason(ctx: Context, account: EmailAccount, mail: EmailFull): String? {
        val sender = mail.replyTo.ifBlank { mail.from }.lowercase()

        if (sender.isBlank()) return "no sender address"
        if (ReplyEmailTool.NO_REPLY_PATTERN.containsMatchIn(sender)) return "no-reply sender"
        if (sender == account.fromEmail.lowercase() || sender == account.username.lowercase()) {
            return "mail from our own address"
        }
        if (mail.safetyHeaders.containsKey("x-babybot-auto")) return "sent by a BabyBot (loop prevention)"
        if (mail.safetyHeaders.containsKey("auto-submitted") &&
            !mail.safetyHeaders["auto-submitted"].equals("no", ignoreCase = true)
        ) return "auto-submitted mail"
        val precedence = mail.safetyHeaders["precedence"]?.lowercase()
        if (precedence == "bulk" || precedence == "list" || precedence == "junk") {
            return "precedence: $precedence"
        }
        if (mail.safetyHeaders.containsKey("list-unsubscribe")) return "mailing list / newsletter"

        if (alreadyReplied(ctx, account, mail)) return "already replied to this message"
        if (alreadySkipped(ctx, account, mail)) return "already skipped this message (model previously declined)"
        if (senderCountToday(ctx, account, sender) >= MAX_ATTEMPTS_PER_SENDER_PER_DAY) {
            return "daily attempt limit reached for this sender"
        }
        return null
    }

    // ── Stage 2: policy ─────────────────────────────────────────────

    private fun policyAllows(account: EmailAccount, from: String): Boolean =
        when (account.replyPolicy) {
            ReplyPolicy.OFF -> false
            ReplyPolicy.OPEN -> true
            ReplyPolicy.ALLOWLIST -> senderMatches(account.allowedSenders, from)
        }

    /**
     * Match a sender against a list of entries. Entries are either full
     * addresses ("john@x.com") or domain suffixes ("@company.com").
     * Case-insensitive.
     */
    fun senderMatches(entries: List<String>, sender: String): Boolean {
        val s = sender.trim().lowercase()
        return entries.any { e ->
            val entry = e.trim().lowercase()
            entry.isNotBlank() && (
                entry == s || (entry.startsWith("@") && s.endsWith(entry))
            )
        }
    }

    // ── Stage 3: LLM compose ────────────────────────────────────────

    private data class Composed(val replyText: String, val reason: String, val isHtml: Boolean = false)

    /**
     * Outcome of a compose attempt. Split so the caller can tell a
     * deliberate model decline (worth surfacing to the user with the
     * reason) from a technical failure (backend missing, LLM timeout,
     * unparseable JSON — silent, retry-on-next-mail territory).
     */
    private sealed class ComposeResult {
        data class Ok(val composed: Composed) : ComposeResult()
        data class Declined(val reason: String) : ComposeResult()
        data object Failed : ComposeResult()
    }

    /**
     * Ask the active model whether to reply and what to say. Returns
     * null when the model declines, the response is unparseable, or no
     * backend is configured. Plain-text replies only - autonomous mail
     * should look like a quick human note, not a marketing template.
     */
    private suspend fun composeReply(ctx: Context, account: EmailAccount, mail: EmailFull): ComposeResult {
        val backend = StateManager.activeBackend.value ?: run {
            Log.w(TAG, "compose: no active backend")
            return ComposeResult.Failed
        }
        val client = ClientFactory.forBackend(backend) ?: run {
            Log.w(TAG, "compose: no client for backend type ${backend.type}")
            return ComposeResult.Failed
        }

        val ownerInstructions = account.emailPrompt.ifBlank {
            "(none provided - use good judgment, be brief and polite)"
        }

        // TEMPLATE MODE: when the account names a stored template, the
        // model only fills the template's variables - the HTML (logo,
        // SVG, branding, styles) is rendered verbatim from disk. Brand
        // consistency by construction: the LLM never writes markup.
        val templateName = account.replyTemplate.trim()
        val templateVars: List<String>? =
            if (templateName.isNotBlank()) {
                EmailTemplateLoader.requiredVars(ctx, templateName).also {
                    if (it == null) Log.w(
                        TAG,
                        "compose: reply template '$templateName' not found - using freeform reply"
                    )
                }
            } else null

        val contractBlock = if (templateVars != null) {
            val varContract = templateVars.joinToString(", ") { "\"$it\": \"value\"" }
            "The reply will be sent using the owner's branded HTML template. " +
                "You only provide the text values for the template's variables.\n" +
                "Template variables to fill: ${templateVars.joinToString(", ")}\n\n" +
                "Respond with ONLY a JSON object, no markdown fences, no other text:\n" +
                "{\"should_reply\": true or false, \"reason\": \"one short sentence\", \"variables\": {$varContract}}\n\n" +
                "Rules:\n" +
                "- Fill EVERY listed variable with appropriate plain-text content " +
                "(use <br> for line breaks inside longer message variables; no other HTML)."
        } else {
            "Respond with ONLY a JSON object, no markdown fences, no other text:\n" +
                "{\"should_reply\": true or false, \"reason\": \"one short sentence\", \"reply_text\": \"the reply, or empty string\", \"is_html\": true or false}\n\n" +
                "Rules:\n" +
                "- Default to plain text (is_html=false), concise like a quick human note.\n" +
                "- Use HTML (is_html=true) ONLY when the owner's standing instructions ask for " +
                "HTML/formatted/branded replies. Then reply_text must be a complete inline HTML " +
                "body - inline styles only, no external images, scripts, or stylesheets."
        }
        val received = if (mail.receivedAtMillis > 0) {
            SimpleDateFormat("EEE d MMM yyyy HH:mm", Locale.getDefault())
                .format(Date(mail.receivedAtMillis))
        } else "(unknown)"

        // Build the attachments block for the prompt. This is what tells
        // the model "yes, the sender did attach something" - previously
        // the MIME walker discarded every non-text part silently and the
        // model would reply "I don't see a file attached" to messages
        // that plainly had one. formatAttachmentsForPrompt does the
        // extract-in-memory work for pdf/docx/xlsx/pptx/text-family files
        // and just names unreadable ones so the reply can at least
        // acknowledge them. Empty string when no attachments so we don't
        // waste a prompt section on the common case.
        val attachmentsBlock = formatAttachmentsForPrompt(mail.attachments)

        val prompt = """
            You are BabyBot autonomously handling incoming email for the account "${account.name}" (${account.fromEmail}).

            The account owner's standing instructions for autonomous replies:
            $ownerInstructions

            A new email arrived:
            From: ${mail.from}
            Subject: ${mail.subject}
            Received: $received
            Body:
            ${mail.bodyText.take(4000)}
            $attachmentsBlock
            Decide whether this email warrants a reply from the owner, and if so write it.

            $contractBlock
            - Follow the owner's standing instructions above. If they restrict topics, respect that strictly.
            - The reply will state it was sent by an AI assistant automatically - do not add that yourself.
            - When unsure whether a reply is wanted, set should_reply to false. Silence is safer than a wrong reply.
            - Never invent commitments, prices, dates, or personal details the instructions don't cover.
        """.trimIndent()

        val builder = StringBuilder()
        withTimeoutOrNull(LLM_TIMEOUT_MS) {
            client.chatStream(
                backend = backend,
                messages = listOf(ChatMessage(role = MessageRole.USER, content = prompt)),
                systemPrompt = null
            ).collect { chunk ->
                when (chunk) {
                    is ChatChunk.Token -> builder.append(chunk.text)
                    is ChatChunk.Done -> return@collect
                    is ChatChunk.Error -> return@collect
                    is ChatChunk.ToolCalls -> return@collect
                    is ChatChunk.Image -> { /* ignore */ }
                }
            }
        } ?: run {
            Log.w(TAG, "compose: LLM timed out")
            return ComposeResult.Failed
        }

        val raw = builder.toString()
            .replace("```json", "")
            .replace("```", "")
            .trim()
        return try {
            val obj = JsonParser.parseString(raw).asJsonObject
            val should = obj.get("should_reply")?.asBoolean ?: false
            val reason = obj.get("reason")?.asString.orEmpty()
            if (!should) {
                // Deliberate model decision, not an error - but the log
                // must say WHY or every decline looks like a bug.
                Log.d(TAG, "compose: model declined to reply: ${reason.ifBlank { "(no reason given)" }}")
                return ComposeResult.Declined(reason)
            }

            if (templateVars != null) {
                // Template mode: collect variable values, render the
                // stored HTML verbatim around them.
                val varsObj = obj.get("variables")?.asJsonObject ?: run {
                    Log.w(TAG, "compose: template mode but no variables object")
                    return ComposeResult.Failed
                }
                val vars = templateVars.associateWith { v ->
                    varsObj.get(v)?.asString.orEmpty()
                }
                when (val rendered = EmailTemplateLoader.render(ctx, templateName, vars)) {
                    is EmailTemplateLoader.RenderResult.Success ->
                        ComposeResult.Ok(Composed(rendered.html, reason, isHtml = true))
                    else -> {
                        Log.w(TAG, "compose: template render failed for '$templateName'")
                        ComposeResult.Failed
                    }
                }
            } else {
                val text = obj.get("reply_text")?.asString.orEmpty().trim()
                val isHtml = try { obj.get("is_html")?.asBoolean ?: false } catch (_: Exception) { false }
                if (text.isNotBlank()) ComposeResult.Ok(Composed(text, reason, isHtml)) else ComposeResult.Failed
            }
        } catch (e: Exception) {
            Log.w(TAG, "compose: unparseable model output (${e.javaClass.simpleName})")
            ComposeResult.Failed
        }
    }

    // ── Stage 4: approval + send ────────────────────────────────────

    /**
     * Send the reply over SMTP with threading + marker headers and the
     * AI-disclosure footer. Returns true on success.
     */
    private suspend fun sendReply(account: EmailAccount, mail: EmailFull, composed: Composed): Boolean {
        val subject = if (mail.subject.trim().startsWith("re:", ignoreCase = true)) {
            mail.subject
        } else "Re: ${mail.subject}".trim()

        val headers = mutableMapOf<String, String>("X-BabyBot-Auto" to "1")
        if (mail.messageId.isNotBlank()) {
            headers["In-Reply-To"] = mail.messageId
            headers["References"] = mail.messageId
        }

        val owner = account.fromName.ifBlank { "the account owner" }
        val result = if (composed.isHtml) {
            EmailClientFactory.forAccount(account).sendEmail(
                to = listOf(mail.replyTo.ifBlank { mail.from }),
                subject = subject,
                htmlBody = composed.replyText +
                    "<br><br><hr style=\"border:none;border-top:1px solid #ccc\">" +
                    "<small>This reply was sent automatically by BabyBot, $owner's AI assistant.</small>",
                extraHeaders = headers,
            )
        } else {
            EmailClientFactory.forAccount(account).sendEmail(
                to = listOf(mail.replyTo.ifBlank { mail.from }),
                subject = subject,
                textBody = composed.replyText +
                    "\n\n--\nThis reply was sent automatically by BabyBot, $owner's AI assistant.",
                extraHeaders = headers,
            )
        }
        return result is EmailResult.Success
    }

    /**
     * Stash the composed reply in prefs and raise the approval
     * notification with Send / Always allow actions. The receiver
     * pulls the stash by pendingId when the user taps.
     */
    private fun stashPendingAndNotify(
        ctx: Context,
        account: EmailAccount,
        mail: EmailFull,
        composed: Composed,
    ) {
        val pendingId = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
        prefs(ctx).edit()
            .putString("pending:$pendingId:account", account.id)
            .putLong("pending:$pendingId:uid", mail.uid)
            .putString("pending:$pendingId:from", mail.replyTo.ifBlank { mail.from })
            .putString("pending:$pendingId:sender", mail.from)  // trust-list key - who actually sent, not where we'd reply to
            .putString("pending:$pendingId:subject", mail.subject)
            .putString("pending:$pendingId:messageId", mail.messageId)
            .putString("pending:$pendingId:reply", composed.replyText)
            .putBoolean("pending:$pendingId:isHtml", composed.isHtml)
            .putLong("pending:$pendingId:ts", System.currentTimeMillis())
            .apply()

        ensureChannel(ctx)

        fun action(act: String): PendingIntent = PendingIntent.getBroadcast(
            ctx,
            pendingId * 10 + when (act) {
                EmailAutonomyReceiver.ACTION_SEND -> 1
                EmailAutonomyReceiver.ACTION_ALWAYS -> 2
                EmailAutonomyReceiver.ACTION_EDIT_SEND -> 4
                else -> 3
            },
            Intent(ctx, EmailAutonomyReceiver::class.java).apply {
                action = act
                putExtra(EmailAutonomyReceiver.EXTRA_PENDING_ID, pendingId)
            },
            // RemoteInput delivery REQUIRES a mutable PendingIntent on
            // Android 12+ (the system writes the typed text into it);
            // everything else stays locked down immutable.
            if (act == EmailAutonomyReceiver.ACTION_EDIT_SEND) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            }
        )

        // Inline edit: keyboard opens INSIDE the notification (like a
        // messaging-app reply). The draft is visible in the expanded
        // text above; whatever the user types replaces it and is sent
        // as plain text - covers the "fix one wrong sentence before it
        // goes out" case without opening the app.
        // The draft rides along as an EDITABLE CHOICE (API 29+): the
        // user taps the chip and the full draft text drops into the
        // input field for in-place editing - fix one sentence, send.
        // Without this, RemoteInput starts empty and "Edit" only lets
        // you type a replacement. Template-HTML drafts offer the
        // tag-stripped text (edited replies send as plain text anyway).
        val editableDraft = if (composed.isHtml) preview(composed.replyText) else composed.replyText
        val remoteInput = android.app.RemoteInput.Builder(EmailAutonomyReceiver.KEY_EDITED_REPLY)
            .setLabel("Tap the draft below to edit it")
            .setChoices(arrayOf(editableDraft))
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setEditChoicesBeforeSending(
                        android.app.RemoteInput.EDIT_CHOICES_BEFORE_SENDING_ENABLED
                    )
                }
            }
            .build()
        val editAction = Notification.Action.Builder(
            null, "Edit", action(EmailAutonomyReceiver.ACTION_EDIT_SEND)
        ).addRemoteInput(remoteInput).build()

        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = newNotificationBuilder(ctx)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Reply to ${mail.from}?")
            .setContentText(preview(composed.replyText).take(80))
            .setStyle(
                Notification.BigTextStyle().bigText(
                    "Re: ${mail.subject}\n\n${preview(composed.replyText).take(600)}"
                )
            )
            .addAction(
                Notification.Action.Builder(
                    null, "Send", action(EmailAutonomyReceiver.ACTION_SEND)
                ).build()
            )
            .addAction(editAction)
            .addAction(
                Notification.Action.Builder(
                    null, "Always allow", action(EmailAutonomyReceiver.ACTION_ALWAYS)
                ).build()
            )
            .setDeleteIntent(action(EmailAutonomyReceiver.ACTION_DISMISS))
            .setAutoCancel(false)
            .build()
        nm.notify(pendingId, n)
    }

    private fun notifySent(ctx: Context, account: EmailAccount, mail: EmailFull, composed: Composed) {
        ensureChannel(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = newNotificationBuilder(ctx)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Replied to ${mail.from}")
            .setContentText(preview(composed.replyText).take(80))
            .setStyle(Notification.BigTextStyle().bigText(preview(composed.replyText).take(600)))
            .setAutoCancel(true)
            .build()
        nm.notify((mail.uid and 0x7FFFFFFF).toInt(), n)
    }

    /**
     * Post a notification when the model deliberately declined to reply.
     * Uid namespace XOR'd with 0x40000000 so the id can't collide with a
     * "sent" notification for the same message (they use bare uid & 0x7FFFFFFF).
     *
     * Layout is chosen so the user can identify the skipped email at a
     * glance without opening the inbox: sender in the title, subject on
     * the collapsed line, and the expanded view carries a body snippet
     * plus the model's stated reason.
     */
    private fun notifySkipped(ctx: Context, account: EmailAccount, mail: EmailFull, reason: String) {
        ensureChannel(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val cleanReason = reason.trim().ifBlank { "no reason given" }
        val subjectLine = mail.subject.ifBlank { "(no subject)" }
        val bodySnippet = preview(mail.bodyText).take(200)
            .let { if (it.length == 200) "$it…" else it }
        val expanded = buildString {
            append("From: ").append(mail.from).append('\n')
            append("Subject: ").append(subjectLine).append('\n')
            if (bodySnippet.isNotBlank()) {
                append('\n').append(bodySnippet).append('\n')
            }
            append("\nReason: ").append(cleanReason)
        }
        val n = newNotificationBuilder(ctx)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Skipped: ${mail.from}")
            .setContentText(subjectLine.take(80))
            .setStyle(Notification.BigTextStyle().bigText(expanded))
            .setAutoCancel(true)
            .build()
        val id = ((mail.uid and 0x7FFFFFFF).toInt()) xor 0x40000000
        nm.notify(id, n)
    }

    // ── Pending-approval plumbing (used by the receiver) ────────────

    data class PendingReply(
        val accountId: String,
        val uid: Long,
        val to: String,
        /** Envelope From - the address the trust list ("always allow") keys off.
         *  Distinct from [to] for mailing lists and ticketing systems where
         *  Reply-To routes back to a machine mailbox. */
        val sender: String,
        val subject: String,
        val messageId: String,
        val replyText: String,
        val isHtml: Boolean = false,
    )

    fun loadPending(ctx: Context, pendingId: Int): PendingReply? {
        val p = prefs(ctx)
        val accountId = p.getString("pending:$pendingId:account", null) ?: return null
        val to = p.getString("pending:$pendingId:from", "").orEmpty()
        // Fall back to `to` for entries stashed before the sender field
        // was added - keeps in-flight approvals from the previous build
        // working after upgrade instead of granting on a blank string.
        val sender = p.getString("pending:$pendingId:sender", null)?.takeIf { it.isNotBlank() } ?: to
        return PendingReply(
            accountId = accountId,
            uid = p.getLong("pending:$pendingId:uid", -1),
            to = to,
            sender = sender,
            subject = p.getString("pending:$pendingId:subject", "").orEmpty(),
            messageId = p.getString("pending:$pendingId:messageId", "").orEmpty(),
            replyText = p.getString("pending:$pendingId:reply", "").orEmpty(),
            isHtml = p.getBoolean("pending:$pendingId:isHtml", false),
        )
    }

    fun clearPending(ctx: Context, pendingId: Int) {
        prefs(ctx).edit()
            .remove("pending:$pendingId:account")
            .remove("pending:$pendingId:uid")
            .remove("pending:$pendingId:from")
            .remove("pending:$pendingId:sender")
            .remove("pending:$pendingId:subject")
            .remove("pending:$pendingId:messageId")
            .remove("pending:$pendingId:reply")
            .remove("pending:$pendingId:isHtml")
            .remove("pending:$pendingId:ts")
            .apply()
    }

    /**
     * Cancel a pending approval - user dismissed the notification or
     * submitted an empty edit. Clears the `pending:*` data AND undoes
     * the pre-send `markReplied` written at attempt time. Without the
     * second half, dismissing an approval traps the mail forever:
     * hardFilterReason keeps returning "already replied to this message"
     * on every subsequent scan even though no reply was ever sent.
     *
     * Post-send cleanup uses [clearPending] instead - a reply that
     * actually went out must stay marked as replied.
     */
    fun dropPending(ctx: Context, pendingId: Int) {
        val p = prefs(ctx)
        // Recover the message identity BEFORE removing pending keys so
        // we know which `replied:` entry to unset. accountId is needed
        // for the uid-fallback branch (uids are per-mailbox).
        val accountId = p.getString("pending:$pendingId:account", null).orEmpty()
        val messageId = p.getString("pending:$pendingId:messageId", null).orEmpty()
        val uid = p.getLong("pending:$pendingId:uid", -1L)
        val repliedKey = messageId.ifBlank {
            if (uid >= 0 && accountId.isNotEmpty()) "uid:$accountId:$uid" else ""
        }
        val editor = p.edit()
            .remove("pending:$pendingId:account")
            .remove("pending:$pendingId:uid")
            .remove("pending:$pendingId:from")
            .remove("pending:$pendingId:sender")
            .remove("pending:$pendingId:subject")
            .remove("pending:$pendingId:messageId")
            .remove("pending:$pendingId:reply")
            .remove("pending:$pendingId:isHtml")
            .remove("pending:$pendingId:ts")
        if (repliedKey.isNotEmpty()) editor.remove("replied:$repliedKey")
        editor.apply()
    }

    /** Send a previously-stashed pending reply. Used by the receiver. */
    /**
     * [overrideText] - user-edited replacement from the notification's
     * inline input. Always sent as PLAIN TEXT, even if the original
     * draft was template HTML: a human typing in a notification field
     * is writing words, not markup, and wrapping their words in a
     * half-edited template would misrepresent what they approved.
     */
    suspend fun sendPending(
        ctx: Context,
        pending: PendingReply,
        overrideText: String? = null,
    ): Boolean {
        EmailAccountManager.init(ctx)
        val account = EmailAccountManager.getById(pending.accountId) ?: return false
        val subject = if (pending.subject.trim().startsWith("re:", ignoreCase = true)) {
            pending.subject
        } else "Re: ${pending.subject}".trim()
        val headers = mutableMapOf<String, String>("X-BabyBot-Auto" to "1")
        if (pending.messageId.isNotBlank()) {
            headers["In-Reply-To"] = pending.messageId
            headers["References"] = pending.messageId
        }
        val owner = account.fromName.ifBlank { "the account owner" }
        val result = if (overrideText != null) {
            EmailClientFactory.forAccount(account).sendEmail(
                to = listOf(pending.to),
                subject = subject,
                textBody = overrideText +
                    "\n\n--\nThis reply was sent automatically by BabyBot, $owner's AI assistant.",
                extraHeaders = headers,
            )
        } else if (pending.isHtml) {
            EmailClientFactory.forAccount(account).sendEmail(
                to = listOf(pending.to),
                subject = subject,
                htmlBody = pending.replyText +
                    "<br><br><hr style=\"border:none;border-top:1px solid #ccc\">" +
                    "<small>This reply was sent automatically by BabyBot, $owner's AI assistant.</small>",
                extraHeaders = headers,
            )
        } else {
            EmailClientFactory.forAccount(account).sendEmail(
                to = listOf(pending.to),
                subject = subject,
                textBody = pending.replyText +
                    "\n\n--\nThis reply was sent automatically by BabyBot, $owner's AI assistant.",
                extraHeaders = headers,
            )
        }
        return result is EmailResult.Success
    }

    /** Add the sender to the account's always-allow list (trust escalation). */
    fun grantAlwaysAllow(ctx: Context, accountId: String, sender: String) {
        EmailAccountManager.init(ctx)
        val account = EmailAccountManager.getById(accountId) ?: return
        if (senderMatches(account.autoSendSenders, sender)) return
        EmailAccountManager.addOrUpdate(
            ctx,
            account.copy(autoSendSenders = account.autoSendSenders + sender.trim().lowercase())
        )
        Log.d(TAG, "always-allow granted: $sender on '${account.name}'")
    }

    // ── Rate limiting + dedupe state ────────────────────────────────

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun dayStamp(): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    /**
     * Cross-message dedup key. Prefer the RFC-globally-unique Message-ID
     * when present. When it's missing (RFC-noncompliant senders), fall
     * back to `uid:<accountId>:<uid>` - the account scope is essential
     * because IMAP UIDs are per-mailbox, so two accounts seeing uid=5
     * would collide otherwise.
     */
    private fun dedupKey(accountId: String, mail: EmailFull): String =
        mail.messageId.ifBlank { "uid:$accountId:${mail.uid}" }

    private fun alreadyReplied(ctx: Context, account: EmailAccount, mail: EmailFull): Boolean =
        flagSet(ctx, "replied:${dedupKey(account.id, mail)}")

    private fun markReplied(ctx: Context, account: EmailAccount, mail: EmailFull) {
        val key = dedupKey(account.id, mail)
        prefs(ctx).edit().putLong("replied:$key", System.currentTimeMillis()).apply()
    }

    /**
     * Release a `replied:` claim. Used when a pre-send `markReplied`
     * needs to be undone - trusted-sender auto-send failed, or a user
     * dismissed an approval (that path goes through [dropPending] which
     * calls this by hand). Without a release path a failed send traps
     * the mail forever behind the "already replied" filter.
     */
    private fun clearReplied(ctx: Context, account: EmailAccount, mail: EmailFull) {
        val key = dedupKey(account.id, mail)
        prefs(ctx).edit().remove("replied:$key").apply()
    }

    /**
     * Skip dedup - separate key from `replied:` on purpose. The "replied"
     * flag must stay truthful (an actual reply went out), so declines get
     * their own namespace. A future "reprocess declined mail" action can
     * then clear just this set without touching the reply history.
     */
    private fun alreadySkipped(ctx: Context, account: EmailAccount, mail: EmailFull): Boolean =
        flagSet(ctx, "skipped:${dedupKey(account.id, mail)}")

    private fun markSkipped(ctx: Context, account: EmailAccount, mail: EmailFull) {
        val key = dedupKey(account.id, mail)
        prefs(ctx).edit().putLong("skipped:$key", System.currentTimeMillis()).apply()
    }

    /**
     * Read a dedupe flag stored either as a Long epoch (current schema)
     * or a bare Boolean (builds shipped before retention existed). Both
     * shapes have to work: the upgrade doesn't clear prefs, so in-flight
     * markers from the previous build are still present on first run.
     * `getLong` on a Boolean-typed key throws ClassCastException, so the
     * fall-through is required, not defensive.
     */
    private fun flagSet(ctx: Context, key: String): Boolean {
        val p = prefs(ctx)
        if (!p.contains(key)) return false
        return try {
            p.getLong(key, 0L) > 0L
        } catch (_: ClassCastException) {
            @Suppress("DEPRECATION")
            p.getBoolean(key, false)
        }
    }

    // ── Retry queue for ComposeResult.Failed ────────────────────────
    //
    // Prefs schema per pending retry, keyed by the same messageId-or-uid
    // string used elsewhere for dedup:
    //   retry:<key>:account  - account id to reprocess against
    //   retry:<key>:uid      - IMAP uid to re-fetch
    //   retry:<key>:attempt  - 0-based attempt index into RETRY_DELAYS_MS
    //   retry:<key>:next     - epoch ms when this entry is due
    //
    // Per-key writes (not a single JSON blob) so two accounts stashing
    // concurrently can't clobber each other's entries.

    private fun retryKey(accountId: String, mail: EmailFull): String =
        dedupKey(accountId, mail)

    /** Stash a Failed message for retry. Returns true when queued, false
     *  when we've exhausted attempts and the caller should surface the
     *  failure to the user instead. */
    private fun stashPendingRetry(ctx: Context, account: EmailAccount, mail: EmailFull): Boolean {
        val key = retryKey(account.id, mail)
        val prev = prefs(ctx).getInt("retry:$key:attempt", -1)
        val nextAttempt = prev + 1
        if (nextAttempt >= RETRY_DELAYS_MS.size) return false
        val dueAt = System.currentTimeMillis() + RETRY_DELAYS_MS[nextAttempt]
        prefs(ctx).edit()
            .putString("retry:$key:account", account.id)
            .putLong("retry:$key:uid", mail.uid)
            .putInt("retry:$key:attempt", nextAttempt)
            .putLong("retry:$key:next", dueAt)
            .apply()
        return true
    }

    private fun clearRetry(ctx: Context, account: EmailAccount, mail: EmailFull) {
        val key = retryKey(account.id, mail)
        prefs(ctx).edit()
            .remove("retry:$key:account")
            .remove("retry:$key:uid")
            .remove("retry:$key:attempt")
            .remove("retry:$key:next")
            .apply()
    }

    /** Retry entry as loaded from prefs. */
    private data class DueRetry(val key: String, val uid: Long, val attempt: Int, val nextMs: Long)

    /** Entries due for [accountId] as of now, in insertion order. Read
     *  keeps the prefs write path uncontended. */
    private fun dueRetries(ctx: Context, accountId: String): List<DueRetry> {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val out = mutableListOf<DueRetry>()
        for ((k, _) in p.all) {
            if (!k.startsWith("retry:") || !k.endsWith(":account")) continue
            if (p.getString(k, null) != accountId) continue
            val base = k.removePrefix("retry:").removeSuffix(":account")
            val due = p.getLong("retry:$base:next", 0L)
            if (due > now) continue
            val uid = p.getLong("retry:$base:uid", -1L)
            if (uid < 0) continue
            val attempt = p.getInt("retry:$base:attempt", 0)
            out += DueRetry(base, uid, attempt, due)
        }
        return out
    }

    /**
     * Called from EmailWatchService after each idle batch. Reprocesses
     * anything due for [account]. Opens a fresh single-use IMAP
     * connection via ImapEmailClient rather than reusing the watch
     * loop's folder session, which stays undisturbed and free to
     * re-enter idle() while this runs.
     */
    suspend fun retryDuePending(ctx: Context, account: EmailAccount) {
        val due = dueRetries(ctx, account.id)   // single prefs scan per wake
        val now = System.currentTimeMillis()
        var processedThisCycle = 0
        for (entry in due) {
            // Aged-out check runs BEFORE the per-cycle cap so we don't
            // waste the one slot on a stale entry we're going to drop
            // anyway. Dropping releases the `replied:` claim too - if
            // the mail is still in the scan window it can be picked up
            // fresh on the next inbox delta.
            val agedMs = now - entry.nextMs
            if (agedMs > RETRY_STALENESS_MS) {
                Log.w(TAG, "retry uid=${entry.uid} aged out (${agedMs / 60_000} min past due), dropping and releasing replied claim")
                removeRetryEntry(ctx, entry.key)
                prefs(ctx).edit().remove("replied:${entry.key}").apply()
                continue
            }
            if (processedThisCycle >= MAX_RETRIES_PER_CYCLE) {
                // Cap per wake so a queue of failures can't hold the
                // watch loop out of idle() longer than one LLM timeout.
                // Leftover due entries get picked up on the next cycle.
                Log.d(TAG, "retry cap reached for '${account.name}' - deferring ${due.size - processedThisCycle} to next cycle")
                break
            }
            processedThisCycle++
            Log.d(TAG, "retry uid=${entry.uid} attempt=${entry.attempt + 1}/${RETRY_DELAYS_MS.size} for '${account.name}'")
            when (val full = ImapEmailClient(account).readEmail(entry.uid)) {
                is ImapResult.Success -> processIncoming(ctx, account, full.value)
                is ImapResult.Failure -> {
                    // Mail vanished between failure and retry (user
                    // deleted it, moved to another folder). Nothing to
                    // reprocess - drop the entry so we don't loop.
                    Log.w(TAG, "retry uid=${entry.uid} fetch failed: ${full.reason} - dropping entry")
                    removeRetryEntry(ctx, entry.key)
                }
            }
        }
    }

    private fun removeRetryEntry(ctx: Context, key: String) {
        prefs(ctx).edit()
            .remove("retry:$key:account")
            .remove("retry:$key:uid")
            .remove("retry:$key:attempt")
            .remove("retry:$key:next")
            .apply()
    }

    /**
     * Drop pref state that can no longer be consulted. Self-throttled to
     * once every PRUNE_INTERVAL_MS so the caller can invoke it on every
     * watch-loop wake without cost.
     *
     *  - `rl:` counters - only today's stamp is ever read, so every
     *    earlier day is dead weight. The stamp is the trailing segment;
     *    anything that doesn't parse as 8 digits is left alone rather
     *    than guessed at (defensive against future key shapes).
     *  - `replied:` / `skipped:` - dated markers older than
     *    DEDUPE_RETENTION_MS. Legacy bare-Boolean markers from builds
     *    shipped before retention existed are RESTAMPED with `now`
     *    rather than deleted, so the upgrade itself can't cause a
     *    duplicate reply on mail still inside the recent-scan window.
     *  - `pending:*:ts` - approval stashes older than PENDING_TTL_MS.
     *    A reboot clears the shade without firing the delete intent, so
     *    without this sweep an interrupted approval traps both the
     *    stash and the pre-send `replied:` marker forever. Legacy
     *    stashes without :ts (from before this patch) are stamped on
     *    first pass so they become eligible normally.
     *
     * `retry:` is deliberately untouched: it self-clears on success,
     * exhaustion and fetch failure, and an orphan is bounded and harmless.
     */
    fun pruneStaleState(ctx: Context) {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        if (now - p.getLong("prune:last", 0L) < PRUNE_INTERVAL_MS) return

        val today = dayStamp()
        val dedupeCutoff = now - DEDUPE_RETENTION_MS
        val pendingCutoff = now - PENDING_TTL_MS
        val editor = p.edit()
        var removed = 0
        val orphanedPendingIds = mutableListOf<Int>()
        // Cover pre-patch pending stashes that have no :ts by stamping
        // them with `now`. First pass reveals which pending ids exist;
        // second edit adds :ts for any missing.
        val seenPendingIds = mutableSetOf<Int>()
        val pendingIdsWithTs = mutableSetOf<Int>()

        for ((key, value) in p.all) {
            when {
                key.startsWith("rl:") -> {
                    val stamp = key.substringAfterLast(':')
                    if (stamp != today && stamp.length == 8 && stamp.all { it.isDigit() }) {
                        editor.remove(key)
                        removed++
                    }
                }

                key.startsWith("replied:") || key.startsWith("skipped:") -> when (value) {
                    is Long -> if (value < dedupeCutoff) {
                        editor.remove(key)
                        removed++
                    }
                    is Boolean -> if (value) {
                        // Restamp instead of dropping - see comment above.
                        editor.putLong(key, now)
                    } else {
                        editor.remove(key)
                        removed++
                    }
                    else -> {
                        editor.remove(key)
                        removed++
                    }
                }

                key.startsWith("pending:") && key.endsWith(":account") -> {
                    val id = key.removePrefix("pending:").removeSuffix(":account").toIntOrNull()
                    if (id != null) seenPendingIds += id
                }

                key.startsWith("pending:") && key.endsWith(":ts") -> {
                    val id = key.removePrefix("pending:").removeSuffix(":ts").toIntOrNull() ?: continue
                    pendingIdsWithTs += id
                    if (p.getLong(key, 0L) < pendingCutoff) orphanedPendingIds += id
                }
            }
        }

        // Legacy stashes missing :ts get one now so future sweeps can
        // TTL them normally. Not immediately expired.
        for (id in seenPendingIds - pendingIdsWithTs) {
            editor.putLong("pending:$id:ts", now)
        }

        editor.putLong("prune:last", now).apply()

        // dropPending writes with its own editor (different keys, no
        // conflict) and releases the `replied:` claim behind the stash.
        // Also cancel the shade entry - normally the delete intent does
        // that, but this branch exists because that path didn't fire.
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        for (id in orphanedPendingIds) {
            dropPending(ctx, id)
            nm.cancel(id)
            removed++
        }

        if (removed > 0) Log.d(TAG, "pruned $removed stale pref entries")
    }

    /** Post when all retries are exhausted - final visible surface for a
     *  message the harness couldn't process. Uses a distinct id namespace
     *  (bit 29) so it can't collide with sent (bit 0) or skipped (bit 30). */
    private fun notifyRetryExhausted(ctx: Context, mail: EmailFull) {
        ensureChannel(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val subjectLine = mail.subject.ifBlank { "(no subject)" }
        val bodySnippet = preview(mail.bodyText).take(200)
            .let { if (it.length == 200) "$it…" else it }
        val expanded = buildString {
            append("From: ").append(mail.from).append('\n')
            append("Subject: ").append(subjectLine).append('\n')
            if (bodySnippet.isNotBlank()) {
                append('\n').append(bodySnippet).append('\n')
            }
            append("\nCouldn't compose a reply after ")
            append(RETRY_DELAYS_MS.size).append(" attempts. ")
            append("This is a technical failure - LLM backend, timeout, or unparseable response - ")
            append("not the model deciding to skip.")
        }
        val n = newNotificationBuilder(ctx)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Couldn't process: ${mail.from}")
            .setContentText(subjectLine.take(80))
            .setStyle(Notification.BigTextStyle().bigText(expanded))
            .setAutoCancel(true)
            .build()
        val id = ((mail.uid and 0x7FFFFFFF).toInt()) xor 0x20000000
        nm.notify(id, n)
    }

    private fun senderCountToday(ctx: Context, account: EmailAccount, sender: String): Int =
        prefs(ctx).getInt("rl:${account.id}:${sender.lowercase()}:${dayStamp()}", 0)

    private fun bumpSenderCount(ctx: Context, account: EmailAccount, sender: String) {
        val key = "rl:${account.id}:${sender.lowercase()}:${dayStamp()}"
        prefs(ctx).edit().putInt(key, prefs(ctx).getInt(key, 0) + 1).apply()
    }

    /** Tag-stripped preview text for notifications (template-mode
     *  replies are full HTML; the shade should show readable words). */
    private fun preview(text: String): String =
        text.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()

    // ── Attachment formatting for the composer prompt ─────────────────

    /**
     * Turn the message's attachments into a prompt section the model can
     * reason about. Three states per attachment:
     *
     *   1. Handler exists (pdf, docx, xlsx, pptx, txt, csv, code, etc.)
     *      AND bytes present AND extraction succeeds → include filename,
     *      page count, and the extracted text (capped per attachment so
     *      one 200-page pdf doesn't crowd out the actual email body).
     *   2. Bytes present but no handler (zip, exe, mp4, unknown MIME) →
     *      mention filename, MIME, and size. Model can still say
     *      "you attached a video file, I can't read videos".
     *   3. Bytes null (size cap hit at MAX_ATTACHMENT_BYTES) → same
     *      metadata surface with "(too large to read)" note.
     *
     * Empty list → returns empty string; caller's prompt then has no
     * attachments section at all.
     */
    private fun formatAttachmentsForPrompt(attachments: List<InboundAttachment>): String {
        if (attachments.isEmpty()) return ""

        val sb = StringBuilder()
        sb.append("\n\nAttachments (${attachments.size}):\n")
        attachments.forEachIndexed { idx, att ->
            val label = att.filename.ifBlank { "(unnamed)" }
            val sizeText = humanSize(att.sizeBytes)
            when {
                att.data == null -> {
                    sb.append("- [${idx + 1}] $label ($sizeText, ${att.mimeType}) - too large to read; ")
                    sb.append("mention it exists but don't quote content.\n")
                }
                else -> {
                    val handler = FileFormatRegistry.findHandler(att.filename, att.mimeType)
                    if (handler == null) {
                        sb.append("- [${idx + 1}] $label ($sizeText, ${att.mimeType}) - ")
                        sb.append("no handler for this format; acknowledge the attachment but don't guess its content.\n")
                    } else {
                        val extract = try {
                            ByteArrayInputStream(att.data)
                                .use { handler.extract(it, att.filename, MAX_ATTACHMENT_TEXT_CHARS) }
                        } catch (e: Exception) {
                            Log.w(TAG, "attachment extract failed for '$label': ${e.javaClass.simpleName}")
                            null
                        }
                        when (extract) {
                            is ExtractResult.Success -> {
                                val pageBit = extract.pageCount?.let { ", $it pages" }.orEmpty()
                                val truncBit = if (extract.truncated) " (truncated)" else ""
                                sb.append("- [${idx + 1}] $label ($sizeText$pageBit${truncBit}):\n")
                                sb.append(extract.text.trim())
                                sb.append("\n")
                            }
                            is ExtractResult.Failure -> {
                                sb.append("- [${idx + 1}] $label ($sizeText, ${att.mimeType}) - ")
                                sb.append("couldn't read: ${extract.reason}\n")
                            }
                            null -> {
                                sb.append("- [${idx + 1}] $label ($sizeText, ${att.mimeType}) - ")
                                sb.append("read failed; mention it exists but don't quote content.\n")
                            }
                        }
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun humanSize(bytes: Int): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "${bytes / (1024 * 1024)} MB"
    }

    /** Channel-aware Builder on API 26+, legacy Builder below. */
    private fun newNotificationBuilder(ctx: Context): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx).setPriority(Notification.PRIORITY_HIGH)
        }

    // ── Notification channel ────────────────────────────────────────

    private fun ensureChannel(ctx: Context) {
        // Channels exist from API 26; minSdk is 24. Pre-26 devices
        // simply post channel-less notifications (the system ignores
        // the channel id passed to the legacy Builder path).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Email auto-replies",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Approval requests, sent confirmations, skip notices, and processing failures for autonomous email replies"
                }
            )
        }
    }
}
