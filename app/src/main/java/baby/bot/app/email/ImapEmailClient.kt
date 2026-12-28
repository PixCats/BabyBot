package baby.bot.app.email

import android.util.Log
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Properties
import javax.mail.Authenticator
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Store
import javax.mail.UIDFolder
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.search.FlagTerm
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lightweight summary of an inbox message - enough for the model to
 * decide what's worth reading in full, without pulling whole bodies
 * over the network.
 */
data class EmailSummary(
    /** IMAP UID within the INBOX folder. Pass to readEmail / reply tools. */
    val uid: Long,
    /** RFC 822 Message-ID header (used for reply threading). May be blank. */
    val messageId: String,
    val from: String,
    val subject: String,
    /** Received date as epoch millis; 0 when the server didn't provide one. */
    val receivedAtMillis: Long,
    val isUnread: Boolean,
)

/**
 * Full message content for one email.
 */
data class EmailFull(
    val uid: Long,
    val messageId: String,
    val from: String,
    /** Reply-To header when present, else same as from. Replies go here. */
    val replyTo: String,
    val to: List<String>,
    val subject: String,
    val receivedAtMillis: Long,
    /**
     * Best-effort plain-text body. HTML-only messages are tag-stripped.
     * Truncated to [ImapEmailClient.MAX_BODY_CHARS] - the model doesn't
     * need 200KB of marketing footer to compose a reply.
     */
    val bodyText: String,
    /**
     * Headers relevant to the autonomy safety filters: Auto-Submitted,
     * Precedence, List-Unsubscribe, X-BabyBot-Auto. Key is lowercase.
     */
    val safetyHeaders: Map<String, String>,
    /**
     * Files carried by the message. Populated by the MIME walker in
     * [ImapEmailClient.collectParts]. Attachments over
     * [ImapEmailClient.MAX_ATTACHMENT_BYTES] have their [InboundAttachment.data]
     * set to null and are surfaced to the model as "large file present,
     * not read". Empty list when the message has no attachments.
     */
    val attachments: List<InboundAttachment> = emptyList(),
)

/** Result wrapper - same philosophy as [EmailResult], never throw. */
sealed class ImapResult<out T> {
    data class Success<T>(val value: T) : ImapResult<T>()
    data class Failure(
        val reason: String,
        val isAuthError: Boolean = false,
        val isNetworkError: Boolean = false,
    ) : ImapResult<Nothing>()
}

/**
 * Read-only IMAP client over javax.mail (com.sun.mail:android-mail -
 * the dependency we already ship for SMTP; IMAP support is included).
 *
 * Connection strategy: connect per call, do the work, close. IMAP
 * IDLE / persistent connections belong to the Stage B watch service,
 * not here - tools triggered from chat are sporadic, and holding
 * sockets open between tool calls on mobile is asking for stale-
 * connection bugs when the radio drops.
 *
 * Threading: all entry points hop to Dispatchers.IO internally.
 */
class ImapEmailClient(private val account: EmailAccount) {

    /**
     * List recent INBOX messages, newest first.
     *
     * @param limit       Max number of summaries to return (1..50).
     * @param unreadOnly  When true, only messages without the SEEN flag.
     */
    suspend fun listInbox(limit: Int, unreadOnly: Boolean): ImapResult<List<EmailSummary>> =
        withContext(Dispatchers.IO) {
            withInbox { inbox ->
                val capped = limit.coerceIn(1, MAX_LIST_LIMIT)
                val candidates: Array<Message> = if (unreadOnly) {
                    // Search returns lightweight refs in mailbox order
                    // (oldest first). Take only the TAIL - the newest
                    // ones - before any data is fetched, so a mailbox
                    // with 500 unread newsletters doesn't cost 500
                    // envelope fetches.
                    val found = inbox.search(FlagTerm(Flags(Flags.Flag.SEEN), false))
                    if (found.size > capped * OVERSAMPLE) {
                        found.copyOfRange(found.size - capped * OVERSAMPLE, found.size)
                    } else found
                } else {
                    val total = inbox.messageCount
                    if (total <= 0) emptyArray()
                    else inbox.getMessages(maxOf(1, total - capped + 1), total)
                }

                // THE perf fix: bulk-prefetch envelope + flags + UID for
                // all candidates in ONE network round trip. Without this,
                // every receivedDate / subject / from access below lazily
                // fetches per message - the classic javax.mail N+1 that
                // turns a 2s listing into a 2min one on mobile RTTs.
                if (candidates.isNotEmpty()) {
                    val fp = FetchProfile()
                    fp.add(FetchProfile.Item.ENVELOPE)
                    fp.add(FetchProfile.Item.FLAGS)
                    fp.add(UIDFolder.FetchProfileItem.UID)
                    inbox.fetch(candidates, fp)
                }

                val uidFolder = inbox as UIDFolder
                candidates
                    .sortedByDescending { it.receivedDate?.time ?: 0L }
                    .take(capped)
                    .map { msg ->
                        EmailSummary(
                            uid = uidFolder.getUID(msg),
                            messageId = (msg as? MimeMessage)?.messageID.orEmpty(),
                            from = firstAddress(msg.from),
                            subject = msg.subject.orEmpty(),
                            receivedAtMillis = msg.receivedDate?.time ?: 0L,
                            isUnread = !msg.isSet(Flags.Flag.SEEN),
                        )
                    }
            }
        }

    /**
     * Read one message in full by its INBOX UID. Does NOT mark the
     * message as read - peek semantics, so BabyBot reading mail doesn't
     * make the user lose track of what they have personally seen.
     */
    suspend fun readEmail(uid: Long): ImapResult<EmailFull> =
        withContext(Dispatchers.IO) {
            withInbox { inbox ->
                val uidFolder = inbox as UIDFolder
                val msg = uidFolder.getMessageByUID(uid)
                    ?: throw MessagingException("No message with id $uid in INBOX (it may have been moved or deleted)")
                val mime = msg as? MimeMessage
                // Extract everything FIRST - accessing content sets the
                // SEEN flag server-side. extractAll walks the MIME tree
                // once for both body text and attachments so we don't
                // decode the message twice.
                val (rawBody, atts) = extractAll(msg)
                val body = rawBody.take(MAX_BODY_CHARS)
                val full = EmailFull(
                    uid = uid,
                    messageId = mime?.messageID.orEmpty(),
                    from = firstAddress(msg.from),
                    replyTo = firstAddress(msg.replyTo).ifBlank { firstAddress(msg.from) },
                    to = msg.getRecipients(Message.RecipientType.TO)
                        ?.map { it.toString() }.orEmpty(),
                    subject = msg.subject.orEmpty(),
                    receivedAtMillis = msg.receivedDate?.time ?: 0L,
                    bodyText = body,
                    safetyHeaders = extractSafetyHeaders(mime),
                    attachments = atts,
                )
                // ...then clear it back: peek semantics. BabyBot reading
                // mail shouldn't make the user lose track of what THEY
                // have personally seen in their mail app.
                inbox.setFlags(arrayOf(msg), Flags(Flags.Flag.SEEN), false)
                full
            }
        }

    // ── Internals ───────────────────────────────────────────────────

    /**
     * Open store + INBOX (read-write so flag operations work), run the
     * block, close everything. Converts the exception zoo into
     * [ImapResult.Failure] with actionable messages - same error
     * taxonomy as SmtpEmailClient so the tool layer and UI reuse the
     * same suggestions.
     */
    private inline fun <T> withInbox(block: (Folder) -> T): ImapResult<T> {
        if (account.imapHost.isBlank()) {
            return ImapResult.Failure(
                "This account has no IMAP server configured. " +
                    "Open Settings → Email Accounts → edit the account and fill in the IMAP host."
            )
        }
        var store: Store? = null
        var inbox: Folder? = null
        return try {
            val session = buildSession()
            store = session.getStore(
                if (account.imapTlsMode.resolveImap(account.imapPort) == TlsMode.SSL) "imaps" else "imap"
            )
            store.connect(account.imapHost, account.imapPort, account.username, account.password)
            inbox = store.getFolder("INBOX")
            inbox.open(Folder.READ_WRITE)
            ImapResult.Success(block(inbox))
        } catch (e: javax.mail.AuthenticationFailedException) {
            Log.w(TAG, "imap auth failed: ${e.message}")
            ImapResult.Failure(
                "IMAP authentication failed - check username and password. " +
                    gmailHint(),
                isAuthError = true
            )
        } catch (e: MessagingException) {
            val cause = e.cause
            val isNetwork = cause is UnknownHostException ||
                cause is ConnectException ||
                cause is SocketTimeoutException ||
                cause is SSLHandshakeException
            Log.w(TAG, "imap failure: ${e.javaClass.simpleName} ${e.message}")
            ImapResult.Failure(
                if (isNetwork) {
                    "Couldn't reach ${account.imapHost}:${account.imapPort} - " +
                        "check the internet connection and the IMAP host/port."
                } else {
                    "IMAP error: ${e.message ?: e.javaClass.simpleName}"
                },
                isNetworkError = isNetwork
            )
        } catch (e: Throwable) {
            Log.e(TAG, "imap unexpected: ${e.javaClass.simpleName} ${e.message}")
            ImapResult.Failure("Unexpected IMAP error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { inbox?.close(false) } catch (_: Exception) {}
            try { store?.close() } catch (_: Exception) {}
        }
    }

    private fun buildSession(): Session {
        val resolved = account.imapTlsMode.resolveImap(account.imapPort)
        val props = Properties().apply {
            if (resolved == TlsMode.SSL) {
                put("mail.imaps.host", account.imapHost)
                put("mail.imaps.port", account.imapPort.toString())
                put("mail.imaps.connectiontimeout", CONNECT_TIMEOUT_MS.toString())
                put("mail.imaps.timeout", READ_TIMEOUT_MS.toString())
            } else {
                put("mail.imap.host", account.imapHost)
                put("mail.imap.port", account.imapPort.toString())
                put("mail.imap.connectiontimeout", CONNECT_TIMEOUT_MS.toString())
                put("mail.imap.timeout", READ_TIMEOUT_MS.toString())
                if (resolved == TlsMode.STARTTLS) {
                    put("mail.imap.starttls.enable", "true")
                    put("mail.imap.starttls.required", "true")
                }
            }
        }
        return Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() =
                PasswordAuthentication(account.username, account.password)
        })
    }

    private fun gmailHint(): String =
        if (account.isGmail()) {
            "Gmail requires an App Password (myaccount.google.com/apppasswords) " +
                "and IMAP enabled in Gmail settings."
        } else ""

    private fun firstAddress(addresses: Array<out javax.mail.Address>?): String =
        (addresses?.firstOrNull() as? InternetAddress)?.address
            ?: addresses?.firstOrNull()?.toString().orEmpty()

    /**
     * Walk the MIME structure once and return both the body text and
     * the attachment list. Body-preference logic matches the previous
     * text-only walker: prefer text/plain, fall back to tag-stripped
     * text/html when no plain-text part exists.
     */
    private fun extractAll(msg: Message): Pair<String, List<InboundAttachment>> {
        val plain = StringBuilder()
        val html = StringBuilder()
        val attachments = mutableListOf<InboundAttachment>()
        collectParts(msg, plain, html, attachments)
        val text = if (plain.isNotBlank()) plain.toString() else stripHtml(html.toString())
        return text.trim() to attachments.toList()
    }

    /**
     * Walk one MIME part, appending body text to [plain]/[html] and
     * attachments (image/..., application/..., and any part with a
     * filename) to [attachments]. Recurses into multipart parts.
     *
     * Body vs attachment: RFC 2183 says a part is an attachment when its
     * Content-Disposition is "attachment", but many senders (older Outlook,
     * some webmail clients) omit disposition and rely on filename + MIME
     * to signal intent. We treat as attachment: any part with a filename,
     * any image, application, audio or video MIME family. Inline images
     * referenced by a text/html body (Content-Disposition: inline) are
     * still collected - callers can filter them out later if they need to
     * distinguish inline from real attachments, but for auto-reply
     * purposes an inline image the sender attached is still "the sender
     * attached an image", which is what the model needs to know.
     *
     * Errors on a single part don't abort the walk - a malformed part
     * gets logged and skipped, the rest of the message still processes.
     */
    private fun collectParts(
        part: javax.mail.Part,
        plain: StringBuilder,
        html: StringBuilder,
        attachments: MutableList<InboundAttachment>,
    ) {
        try {
            when {
                part.isMimeType("multipart/*") -> {
                    val mp = part.content as? MimeMultipart ?: return
                    for (i in 0 until mp.count) collectParts(mp.getBodyPart(i), plain, html, attachments)
                }
                isAttachmentPart(part) -> {
                    collectOneAttachment(part)?.let { attachments.add(it) }
                }
                part.isMimeType("text/plain") -> {
                    (part.content as? String)?.let { plain.append(it).append('\n') }
                }
                part.isMimeType("text/html") -> {
                    (part.content as? String)?.let { html.append(it).append('\n') }
                }
                // Anything else (text/* subtype we didn't name, unknown
                // MIME with no filename) - ignore. Text subtypes we don't
                // recognize usually add nothing the model needs; if a
                // sender puts real content in text/enriched or text/xml
                // we can add branches when a real case turns up.
            }
        } catch (e: Exception) {
            Log.w(TAG, "collectParts skipped a part: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Decide whether a MIME part is an attachment.
     *
     * Priority order:
     *  1. Explicit Content-Disposition: attachment -> yes
     *  2. Part has a filename -> yes (many senders skip disposition)
     *  3. MIME type is in the application, image, audio, or video
     *     family -> yes even without a filename (some inline PDFs
     *     come this way)
     *  4. Everything else -> no
     */
    private fun isAttachmentPart(part: javax.mail.Part): Boolean {
        return try {
            val disposition = part.disposition?.lowercase()
            if (disposition == javax.mail.Part.ATTACHMENT.lowercase()) return true
            if (!part.fileName.isNullOrBlank()) return true
            val ct = part.contentType?.lowercase() ?: return false
            ct.startsWith("application/") ||
                ct.startsWith("image/") ||
                ct.startsWith("audio/") ||
                ct.startsWith("video/")
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Decode one attachment part. Returns null when the part cannot be
     * read at all (rare - usually a broken MIME structure that would have
     * been caught by [collectParts]'s outer try/catch).
     *
     * Attachments over [MAX_ATTACHMENT_BYTES] have their [InboundAttachment.data]
     * set to null - the size and metadata are still returned so the model
     * can reference "user attached a 25MB video" even though we don't
     * decode it. This keeps the auto-reply engine's memory footprint
     * bounded regardless of what sender puts in an attachment.
     */
    private fun collectOneAttachment(part: javax.mail.Part): InboundAttachment? {
        return try {
            val filename = part.fileName.orEmpty()
            val mimeType = part.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                ?.ifBlank { "application/octet-stream" }
                ?: "application/octet-stream"

            // javax.mail's getSize() is a hint, not guaranteed. We still
            // rely on it for the pre-decode size check because reading
            // just to measure defeats the point.
            val declaredSize = try { part.size } catch (_: Exception) { -1 }
            if (declaredSize > MAX_ATTACHMENT_BYTES) {
                Log.d(TAG, "attachment '$filename' declared $declaredSize bytes, over cap - metadata only")
                return InboundAttachment(
                    filename = filename,
                    mimeType = mimeType,
                    sizeBytes = declaredSize,
                    data = null,
                )
            }

            val bytes = part.inputStream.use { input ->
                input.readBytes(cap = MAX_ATTACHMENT_BYTES)
            }
            if (bytes == null) {
                // readBytes returns null when it exceeded the cap
                // mid-read (declared size was a lie, or unknown).
                Log.d(TAG, "attachment '$filename' exceeded cap during read - metadata only")
                return InboundAttachment(
                    filename = filename,
                    mimeType = mimeType,
                    sizeBytes = declaredSize.coerceAtLeast(MAX_ATTACHMENT_BYTES),
                    data = null,
                )
            }
            InboundAttachment(
                filename = filename,
                mimeType = mimeType,
                sizeBytes = bytes.size,
                data = bytes,
            )
        } catch (e: Exception) {
            Log.w(TAG, "collectOneAttachment failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * Read a stream to bytes with a hard cap. Returns null when the
     * stream had more than [cap] bytes - the read is aborted at that
     * point so we don't hold ~200MB in memory to discover we didn't
     * want it. The +1 sentinel byte is what we check: if we read
     * cap+1 bytes without EOF, the source was too big.
     */
    private fun java.io.InputStream.readBytes(cap: Int): ByteArray? {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8_192)
        while (true) {
            val n = read(chunk)
            if (n < 0) return buf.toByteArray()
            if (buf.size() + n > cap) return null
            buf.write(chunk, 0, n)
        }
    }

    /**
     * Minimal HTML -> text. Good enough for the model to understand an
     * email body; not a general-purpose HTML renderer. Avoids pulling
     * in Jsoup just for this.
     */
    private fun stripHtml(htmlIn: String): String =
        htmlIn
            .replace(Regex("(?is)<(style|script)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|tr|li|h[1-6])>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
            .replace(Regex("\\n\\s*\\n+"), "\n\n")

    private fun extractSafetyHeaders(mime: MimeMessage?): Map<String, String> {
        if (mime == null) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (name in SAFETY_HEADER_NAMES) {
            try {
                mime.getHeader(name, ", ")?.let { out[name.lowercase()] = it }
            } catch (_: Exception) {}
        }
        return out
    }

    companion object {
        private const val TAG = "ImapEmailClient"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        const val MAX_LIST_LIMIT = 50
        /** Unread-search tail multiplier: prefetch capped*N candidates so
         *  the date sort still has room to reorder near-simultaneous mail. */
        private const val OVERSAMPLE = 3
        /** Body truncation - keeps tool results sane for small contexts. */
        const val MAX_BODY_CHARS = 8_000

        /**
         * Per-attachment byte cap for inbound MIME parts. Attachments
         * over this limit are surfaced with metadata only (data == null)
         * so the autonomy engine can tell the model "there's a large
         * file" without loading 25MB of video into memory.
         *
         * 5MB is chosen because it covers the docs / images / pdfs
         * people actually attach to correspondence, while leaving the
         * one-shot photos from phones (10-20MB burst uploads) and
         * screen recordings on the metadata-only side. If a user
         * routinely gets legitimate 10MB pdfs, this can be raised.
         */
        const val MAX_ATTACHMENT_BYTES = 5 * 1024 * 1024

        /** Headers the autonomy filter chain inspects. */
        val SAFETY_HEADER_NAMES = listOf(
            "Auto-Submitted",
            "Precedence",
            "List-Unsubscribe",
            "X-BabyBot-Auto",
        )
    }
}
