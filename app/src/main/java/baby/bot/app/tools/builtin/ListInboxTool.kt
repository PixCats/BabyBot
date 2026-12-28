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
 * Lists recent messages from the user's email inbox over IMAP.
 *
 * Read-only: never marks messages as read, never deletes, never moves.
 * Safe to call without confirmation. Returns message UIDs that the
 * model passes to read_email / reply_to_email for follow-up actions.
 */
class ListInboxTool : Tool {

    override val name: String = "list_inbox"

    override val description: String =
        "List recent emails in the user's inbox (newest first). " +
        "Read-only - does NOT mark anything as read. Each result has " +
        "an id number; pass that id to read_email to get the full " +
        "message body, or to reply_to_email to answer it.\n" +
        "\n" +
        "CRITICAL: ids are server-assigned numbers like 1934 - NOT " +
        "row positions. When you show the user a numbered table, do " +
        "NOT renumber messages 1,2,3 and then pass those row numbers " +
        "to read_email/reply_to_email - always pass the EXACT [id N] " +
        "value from this tool's output.\n" +
        "\n" +
        "Requires an email account with IMAP configured (Settings → " +
        "Email Accounts). Uses the active account unless account_name " +
        "selects another.\n" +
        "\n" +
        "TIP: start with unread_only=true and the default limit when " +
        "the user asks 'check my email' - they almost always mean new " +
        "messages."

    override val parameters: JsonObject = JsonParser.parseString(
        """
        {
          "type": "object",
          "properties": {
            "account_name": {
              "type": "string",
              "description": "Optional. Which configured email account to check. Omit to use the active account."
            },
            "limit": {
              "type": "integer",
              "description": "Optional. Max messages to return, 1-50. Default 10."
            },
            "unread_only": {
              "type": "boolean",
              "description": "Optional. Only list messages not yet read. Default true."
            }
          }
        }
        """.trimIndent()
    ).asJsonObject

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        EmailAccountManager.init(ctx)

        val accountName = args.get("account_name")?.takeIf { !it.isJsonNull }?.asString
        val account = if (accountName.isNullOrBlank()) {
            EmailAccountManager.getActive()
        } else {
            EmailAccountManager.getByName(accountName)
                ?: return "No email account named '$accountName'. " +
                    "Check Settings → Email Accounts for the exact name."
        } ?: return "No email account is configured. " +
            "Open Settings → Email Accounts and add one first."

        if (account.imapHost.isBlank()) {
            return "Account '${account.name}' can send email but has no " +
                "IMAP (receiving) server configured. Ask the user to edit " +
                "the account in Settings → Email Accounts and fill in the " +
                "IMAP host (for Gmail: imap.gmail.com, port 993)."
        }

        val limit = args.get("limit")?.takeIf { !it.isJsonNull }?.asInt ?: 10
        val unreadOnly = args.get("unread_only")?.takeIf { !it.isJsonNull }?.asBoolean ?: true

        val client = ImapEmailClient(account)
        return when (val result = client.listInbox(limit, unreadOnly)) {
            is ImapResult.Failure -> "Couldn't check the inbox: ${result.reason}"
            is ImapResult.Success -> {
                val list = result.value
                if (list.isEmpty()) {
                    if (unreadOnly) {
                        "No unread emails in '${account.name}'. " +
                            "(To include already-read mail, call again with unread_only=false.)"
                    } else {
                        "The inbox of '${account.name}' appears to be empty."
                    }
                } else {
                    val fmt = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault())
                    val sb = StringBuilder()
                    sb.append("${list.size} message(s) in '${account.name}'")
                    if (unreadOnly) sb.append(" (unread only)")
                    sb.append(":\n\n")
                    list.forEach { m ->
                        sb.append("[id ${m.uid}] ")
                        if (m.isUnread) sb.append("● ")
                        sb.append("From: ${m.from}\n")
                        sb.append("        Subject: ${m.subject.ifBlank { "(no subject)" }}\n")
                        if (m.receivedAtMillis > 0) {
                            sb.append("        Received: ${fmt.format(Date(m.receivedAtMillis))}\n")
                        }
                        sb.append("\n")
                    }
                    sb.append(
                        "Use read_email with an id to see a full message. " +
                        "Pass the EXACT id values above (e.g. ${list.first().uid}) - " +
                        "they are server ids, not row numbers."
                    )
                    sb.toString()
                }
            }
        }
    }
}
