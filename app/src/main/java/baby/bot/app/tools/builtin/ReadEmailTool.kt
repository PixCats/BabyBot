package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.email.EmailAccountManager
import baby.bot.app.email.ImapEmailClient
import baby.bot.app.email.ImapResult
import baby.bot.app.tools.Tool
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Reads one email in full by the id returned from list_inbox.
 *
 * Peek semantics: the message is NOT marked as read on the server -
 * the user keeps their own sense of what they've personally seen.
 */
class ReadEmailTool : Tool {

    override val name: String = "read_email"

    override val description: String =
        "Read the full content of one email by its id (from list_inbox). " +
        "Does NOT mark the message as read in the user's mailbox. " +
        "Returns sender, subject, date and the message body as plain " +
        "text. Long bodies are truncated at 8000 characters.\n" +
        "\n" +
        "If the user wants to answer the message, call reply_to_email " +
        "with the same id afterwards - it handles threading " +
        "automatically."

    override val parameters: JsonObject = JsonParser.parseString(
        """
        {
          "type": "object",
          "properties": {
            "message_id": {
              "type": "integer",
              "description": "The numeric id from list_inbox results."
            },
            "account_name": {
              "type": "string",
              "description": "Optional. Account the id belongs to. Omit to use the active account."
            }
          },
          "required": ["message_id"]
        }
        """.trimIndent()
    ).asJsonObject

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        EmailAccountManager.init(ctx)

        val uid = args.get("message_id")?.takeIf { !it.isJsonNull }?.asLong
            ?: return "Missing message_id. Call list_inbox first and pass one of the returned ids."

        val accountName = args.get("account_name")?.takeIf { !it.isJsonNull }?.asString
        val account = if (accountName.isNullOrBlank()) {
            EmailAccountManager.getActive()
        } else {
            EmailAccountManager.getByName(accountName)
                ?: return "No email account named '$accountName'."
        } ?: return "No email account is configured."

        if (account.imapHost.isBlank()) {
            return "Account '${account.name}' has no IMAP server configured - can't read mail."
        }

        val client = ImapEmailClient(account)
        return when (val result = client.readEmail(uid)) {
            is ImapResult.Failure -> "Couldn't read the email: ${result.reason}"
            is ImapResult.Success -> {
                val m = result.value
                val fmt = SimpleDateFormat("EEE d MMM yyyy HH:mm", Locale.getDefault())
                buildString {
                    append("Email [id ${m.uid}] in '${account.name}':\n")
                    append("From: ${m.from}\n")
                    if (m.replyTo.isNotBlank() && m.replyTo != m.from) {
                        append("Reply-To: ${m.replyTo}\n")
                    }
                    if (m.to.isNotEmpty()) append("To: ${m.to.joinToString(", ")}\n")
                    append("Subject: ${m.subject.ifBlank { "(no subject)" }}\n")
                    if (m.receivedAtMillis > 0) {
                        append("Date: ${fmt.format(Date(m.receivedAtMillis))}\n")
                    }
                    // Surface list/auto markers so the model knows this
                    // is machine mail it generally shouldn't reply to.
                    val auto = m.safetyHeaders["auto-submitted"]
                    val listHdr = m.safetyHeaders["list-unsubscribe"]
                    val bbAuto = m.safetyHeaders["x-babybot-auto"]
                    if (auto != null || listHdr != null || bbAuto != null) {
                        append("NOTE: this looks like automated mail")
                        if (bbAuto != null) append(" (it was sent by BabyBot itself)")
                        else if (listHdr != null) append(" (mailing list / newsletter)")
                        append(" - replying is usually pointless.\n")
                    }
                    append("\n")
                    append(m.bodyText.ifBlank { "(empty body)" })
                    if (m.bodyText.length >= ImapEmailClient.MAX_BODY_CHARS) {
                        append("\n\n[body truncated at ${ImapEmailClient.MAX_BODY_CHARS} characters]")
                    }
                }
            }
        }
    }
}
