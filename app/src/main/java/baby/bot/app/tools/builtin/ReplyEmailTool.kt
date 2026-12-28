package baby.bot.app.tools.builtin

import android.content.Context
import android.util.Log
import baby.bot.app.email.EmailAccountManager
import baby.bot.app.email.EmailClientFactory
import baby.bot.app.email.EmailResult
import baby.bot.app.email.ImapEmailClient
import baby.bot.app.email.ImapResult
import baby.bot.app.tools.Tool
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Replies to an email identified by its list_inbox id.
 *
 * Handles the RFC 822 mechanics the model shouldn't have to think
 * about: fetches the original over IMAP for its Message-ID, sets
 * In-Reply-To + References so mail clients thread the conversation,
 * prefixes "Re:" exactly once, routes to the Reply-To address when
 * the sender set one, and stamps X-BabyBot-Auto so a future BabyBot
 * (ours or anyone else's) never gets caught in an auto-reply loop
 * with us.
 */
class ReplyEmailTool : Tool {

    override val name: String = "reply_to_email"

    override val description: String =
        "Reply to an email from the user's inbox. Pass the message id " +
        "from list_inbox plus the reply body. Threading (In-Reply-To, " +
        "References, Re: subject) is handled automatically - do NOT " +
        "manually prefix the subject or include quoted original text " +
        "unless the user asks for it.\n" +
        "\n" +
        "Provide body_text (plain text) for normal replies. body_html " +
        "is optional for rich formatting; when both are given the " +
        "recipient's client picks.\n" +
        "\n" +
        "The reply goes to the original sender's Reply-To address " +
        "from the same account that received the message (or the " +
        "account named in account_name)."

    override val parameters: JsonObject = JsonParser.parseString(
        """
        {
          "type": "object",
          "properties": {
            "message_id": {
              "type": "integer",
              "description": "The id of the message being replied to (from list_inbox)."
            },
            "body_text": {
              "type": "string",
              "description": "Plain-text reply body."
            },
            "body_html": {
              "type": "string",
              "description": "Optional HTML reply body."
            },
            "account_name": {
              "type": "string",
              "description": "Optional. Account the message belongs to. Omit to use the active account."
            }
          },
          "required": ["message_id", "body_text"]
        }
        """.trimIndent()
    ).asJsonObject

    override fun confirmationPreview(args: JsonObject): String {
        val id = args.get("message_id")?.takeIf { !it.isJsonNull }?.asString ?: "?"
        val body = args.get("body_text")?.takeIf { !it.isJsonNull }?.asString ?: ""
        return "Reply to email $id: ${body.take(120)}${if (body.length > 120) "…" else ""}"
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        EmailAccountManager.init(ctx)

        val uid = args.get("message_id")?.takeIf { !it.isJsonNull }?.asLong
            ?: return "Missing message_id - call list_inbox first and use one of the returned ids."
        val bodyText = args.get("body_text")?.takeIf { !it.isJsonNull }?.asString
            ?.takeIf { it.isNotBlank() }
            ?: return "Missing body_text - the reply needs content."
        val bodyHtml = args.get("body_html")?.takeIf { !it.isJsonNull }?.asString
            ?.takeIf { it.isNotBlank() }

        val accountName = args.get("account_name")?.takeIf { !it.isJsonNull }?.asString
        val account = if (accountName.isNullOrBlank()) {
            EmailAccountManager.getActive()
        } else {
            EmailAccountManager.getByName(accountName)
                ?: return "No email account named '$accountName'."
        } ?: return "No email account is configured."

        if (account.imapHost.isBlank()) {
            return "Account '${account.name}' has no IMAP server configured - " +
                "can't fetch the original message to reply to."
        }

        // Fetch the original for threading info + the reply address.
        val original = when (val r = ImapEmailClient(account).readEmail(uid)) {
            is ImapResult.Failure ->
                return "Couldn't fetch the original email to reply to: ${r.reason}"
            is ImapResult.Success -> r.value
        }

        val replyAddress = original.replyTo.ifBlank { original.from }
        if (replyAddress.isBlank()) {
            return "The original email has no usable sender address to reply to."
        }

        // Refuse the obvious machine-mail cases even in manual flow -
        // replying to a no-reply address only generates a bounce.
        if (NO_REPLY_PATTERN.containsMatchIn(replyAddress.lowercase())) {
            return "The sender address '$replyAddress' is a no-reply " +
                "address - replies to it bounce. Tell the user this " +
                "message can't be answered by email."
        }

        // Subject: prefix Re: exactly once, preserving the original.
        val subject = if (original.subject.trim().startsWith("re:", ignoreCase = true)) {
            original.subject
        } else {
            "Re: ${original.subject}".trim()
        }

        // Threading headers per RFC 5322 §3.6.4. References should be
        // the original's References + its Message-ID, but the original
        // References chain isn't critical for client threading - the
        // In-Reply-To + last-hop References we set here are what Gmail,
        // Outlook and Apple Mail actually use to group conversations.
        val headers = mutableMapOf<String, String>()
        if (original.messageId.isNotBlank()) {
            headers["In-Reply-To"] = original.messageId
            headers["References"] = original.messageId
        }
        // Loop prevention marker. Every BabyBot-composed reply carries
        // this; the Stage B autonomy filter (and our read_email NOTE)
        // treats incoming mail with it as never-auto-answer.
        headers["X-BabyBot-Auto"] = "1"

        val client = EmailClientFactory.forAccount(account)
        return when (
            val result = client.sendEmail(
                to = listOf(replyAddress),
                subject = subject,
                htmlBody = bodyHtml,
                textBody = bodyText,
                extraHeaders = headers,
            )
        ) {
            is EmailResult.Success -> {
                Log.d(TAG, "reply sent to $replyAddress for uid=$uid via '${account.name}'")
                "Reply sent to $replyAddress (subject: \"$subject\") " +
                    "from account '${account.name}'."
            }
            is EmailResult.Failure -> "Couldn't send the reply: ${result.reason}"
        }
    }

    companion object {
        private const val TAG = "ReplyEmailTool"

        /** Addresses that are explicitly not meant to receive replies. */
        val NO_REPLY_PATTERN = Regex(
            "\\b(no-?reply|do-?not-?reply|donotreply|noreply)\\b"
        )
    }
}
