package baby.bot.app.tools.builtin

import android.content.Context
import android.os.Environment
import android.util.Log
import baby.bot.app.email.EmailAccountManager
import baby.bot.app.email.EmailAttachment
import baby.bot.app.email.EmailClientFactory
import baby.bot.app.email.EmailResult
import baby.bot.app.email.EmailTemplateLoader
import baby.bot.app.tools.Tool
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/**
 * Send an email via the user's configured SMTP account.
 *
 * Supports three body shapes:
 *   1. Inline HTML (model writes the HTML directly)
 *   2. Inline plain text
 *   3. Template (loads /Downloads/BabyBot/templates/{name}.html and
 *      substitutes {{vars}})
 *
 * Plus attachments via file paths under /Downloads/BabyBot/.
 *
 * # Multiple accounts
 *
 * The tool defaults to the user's active account (EmailAccountManager.
 * getActive()). The optional account_name arg lets the model override
 * when the user says "send work email..." or "from my personal..." -
 * matching is case-insensitive on the account's user-facing name.
 *
 * # Why no automated tests in v1
 *
 * Real SMTP sending requires real credentials and network access. The
 * tool is structured so unit tests against a fake EmailClient would
 * work, but that's deferred until there's an actual harness.
 */
class SendEmailTool : Tool {

    private val tag = "SendEmailTool"

    override val name: String = "send_email"

    override val description: String =
        "Send an email via the user's configured SMTP account. " +
        "Supports HTML bodies (with images, headers, branded layouts), " +
        "plain text bodies, or both as a multipart/alternative message. " +
        "Also supports pre-built HTML templates with variable substitution " +
        "(stored in /Downloads/BabyBot/templates/<name>.html), and file " +
        "attachments. " +
        "\n\n" +
        "BODY SOURCES (pick ONE pattern):\n" +
        "  • Inline HTML: pass body_html with the full HTML. You can " +
        "    write rich content - hero images, headers, styled buttons. " +
        "    Use inline CSS (style=\"...\") for email-client compatibility; " +
        "    external stylesheets and <style> blocks are unreliable in " +
        "    email clients like Outlook.\n" +
        "  • Inline plain text: pass body_text for a no-formatting message.\n" +
        "  • Both: pass body_html AND body_text together. Recipients see " +
        "    HTML in modern clients, plain text in CLI/accessibility tools. " +
        "    Best practice for professional sends.\n" +
        "  • Template: pass template_name (e.g. \"welcome\") to load " +
        "    /Downloads/BabyBot/templates/welcome.html. Use template_vars " +
        "    (JSON object) to fill {{placeholders}}. CRITICAL: you MUST " +
        "    provide a value for EVERY {{placeholder}} the template " +
        "    references - the send will FAIL with a list of missing keys " +
        "    if you forget any. To leave a value blank, pass an empty " +
        "    string (\"key\": \"\") rather than omitting the key. If you " +
        "    are uncertain which placeholders a template uses, call " +
        "    describe_email_template FIRST with the template name - it " +
        "    returns the full required-variables list so you can " +
        "    populate template_vars correctly on the first send_email " +
        "    call. Don't try to read template files via read_file - " +
        "    that tool can't access the templates directory.\n" +
        "\n" +
        "RECIPIENTS: 'to' is required. Pass a single email string or an " +
        "array of strings. cc and bcc are optional, same shape.\n" +
        "\n" +
        "ATTACHMENTS: optional array of file paths. Paths are interpreted " +
        "relative to /Downloads/BabyBot/, or as absolute paths. Each entry " +
        "can be a plain string path, OR an object {path: \"...\", " +
        "filename: \"override.pdf\"} if you want the recipient to see a " +
        "different name than the local file.\n" +
        "\n" +
        "ACCOUNT OVERRIDE: 'account_name' picks which configured account to " +
        "send from (case-insensitive). Default: the user's active account. " +
        "Use this when the user says 'send work email to ...' or 'from my " +
        "personal account ...'. Account names are visible in Settings → " +
        "Email Accounts.\n" +
        "\n" +
        "FAILURE MODES surface clearly: authentication errors include " +
        "Gmail App Password guidance when relevant; network errors say " +
        "what host/port failed; missing-account errors prompt the user to " +
        "configure one. Read the tool result and relay it accurately."

    override val parameters: JsonObject = JsonParser.parseString(
        """
        {
          "type": "object",
          "properties": {
            "to": {
              "description": "Recipient email address, or array of addresses",
              "oneOf": [
                { "type": "string" },
                { "type": "array", "items": { "type": "string" } }
              ]
            },
            "subject": {
              "type": "string",
              "description": "Email subject line"
            },
            "body_html": {
              "type": "string",
              "description": "Optional HTML body. Use inline CSS for compatibility."
            },
            "body_text": {
              "type": "string",
              "description": "Optional plain-text body. Combine with body_html for multipart/alternative."
            },
            "template_name": {
              "type": "string",
              "description": "Optional - load /Downloads/BabyBot/templates/<name>.html instead of inline body"
            },
            "template_vars": {
              "type": "object",
              "description": "Variable substitutions for the template ({{key}} -> value)"
            },
            "cc": {
              "description": "Optional CC recipients - string or array",
              "oneOf": [
                { "type": "string" },
                { "type": "array", "items": { "type": "string" } }
              ]
            },
            "bcc": {
              "description": "Optional BCC recipients - string or array",
              "oneOf": [
                { "type": "string" },
                { "type": "array", "items": { "type": "string" } }
              ]
            },
            "attachments": {
              "type": "array",
              "description": "Optional file attachments. Each entry is either a string path or {path: ..., filename: ...}",
              "items": {
                "oneOf": [
                  { "type": "string" },
                  {
                    "type": "object",
                    "properties": {
                      "path": { "type": "string" },
                      "filename": { "type": "string" }
                    },
                    "required": ["path"]
                  }
                ]
              }
            },
            "account_name": {
              "type": "string",
              "description": "Optional - override the active account by name (case-insensitive)"
            }
          },
          "required": ["to", "subject"]
        }
        """.trimIndent()
    ).asJsonObject

    override val requiresConfirmation: Boolean = false

    override fun confirmationPreview(args: JsonObject): String {
        val to = args.get("to")?.let { stringifyRecipients(it) } ?: "(no recipient)"
        val subj = args.get("subject")?.asString?.takeIf { it.isNotBlank() } ?: "(no subject)"
        return "Send email to $to: \"$subj\""
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        // Defensive init - if StateManager's init order didn't reach
        // EmailAccountManager yet, this kicks it.
        EmailAccountManager.init(ctx)

        // ---- Resolve recipients
        val to = parseRecipients(args.get("to")) ?: emptyList()
        if (to.isEmpty()) {
            return "Couldn't send: no recipient email address. Pass 'to' as " +
                "a string or array of strings."
        }
        val cc = parseRecipients(args.get("cc")) ?: emptyList()
        val bcc = parseRecipients(args.get("bcc")) ?: emptyList()

        val subject = args.get("subject")?.asString?.trim().orEmpty()

        // ---- Resolve body (inline or template)
        val templateName = args.get("template_name")?.asString?.trim()?.takeIf { it.isNotBlank() }
        val templateVars = args.get("template_vars")?.takeIf { it.isJsonObject }?.asJsonObject

        var htmlBody: String? = args.get("body_html")?.asString?.takeIf { it.isNotBlank() }
        val textBody: String? = args.get("body_text")?.asString?.takeIf { it.isNotBlank() }

        if (templateName != null) {
            val vars = mutableMapOf<String, String>()
            if (templateVars != null) {
                for ((k, v) in templateVars.entrySet()) {
                    vars[k] = if (v.isJsonPrimitive) v.asString else v.toString()
                }
            }
            when (val result = EmailTemplateLoader.render(ctx, templateName, vars)) {
                is EmailTemplateLoader.RenderResult.Success -> {
                    htmlBody = result.html
                }
                is EmailTemplateLoader.RenderResult.NotFound -> {
                    val available = EmailTemplateLoader.listAvailable(ctx)
                    val hint = if (available.isEmpty()) {
                        "No templates installed at /Downloads/BabyBot/templates/."
                    } else {
                        "Available templates: ${available.joinToString(", ")}."
                    }
                    return "Couldn't send: template '$templateName' not found. $hint"
                }
                is EmailTemplateLoader.RenderResult.MissingVariables -> {
                    // Surface the gap clearly so the model retries with
                    // every required key. The model needs three pieces
                    // of info to self-correct:
                    //   1. The template ISN'T sent (so it knows to retry)
                    //   2. WHICH vars it forgot (the immediate fix)
                    //   3. The FULL required set (so it doesn't forget
                    //      a different one on the retry)
                    return "Couldn't send: template '$templateName' has " +
                        "${result.missing.size} unfilled placeholder(s). " +
                        "You did not pass a value for: " +
                        "${result.missing.joinToString(", ")}. " +
                        "The template requires ALL of these keys in " +
                        "template_vars: ${result.required.joinToString(", ")}. " +
                        "Re-call send_email with template_vars containing " +
                        "EVERY required key. Use an empty string \"\" for " +
                        "any value you want blank rather than leaving the " +
                        "key out - leaving a key out causes the placeholder " +
                        "to appear literally in the recipient's email."
                }
            }
        }

        if (htmlBody.isNullOrBlank() && textBody.isNullOrBlank()) {
            return "Couldn't send: email body is empty. Pass body_html, " +
                "body_text, or template_name."
        }

        // ---- Resolve attachments
        val attachments = parseAttachments(ctx, args.get("attachments"))
        if (attachments is AttachmentParse.Error) {
            return "Couldn't send: ${attachments.message}"
        }
        val attachmentList = (attachments as AttachmentParse.Ok).list

        // ---- Resolve account
        val accountName = args.get("account_name")?.asString?.trim()?.takeIf { it.isNotBlank() }
        val account = if (accountName != null) {
            EmailAccountManager.getByName(accountName)
        } else {
            EmailAccountManager.getActive()
        }
        if (account == null) {
            return if (accountName != null) {
                "Couldn't send: no email account named '$accountName' is " +
                    "configured. Open Settings → Email Accounts to add one, " +
                    "or omit account_name to use the active account."
            } else {
                "Couldn't send: no email account is configured. Open " +
                    "Settings → Email Accounts and add one (SMTP host, " +
                    "port, username, password, from-email)."
            }
        }
        if (!account.isValid()) {
            return "Couldn't send: account '${account.name}' is missing " +
                "required fields. Open Settings → Email Accounts and " +
                "complete the host, port, username, password, and " +
                "from-email fields."
        }

        // ---- Send
        Log.d(tag, "send via account '${account.name}' to=${to.size} cc=${cc.size} " +
            "bcc=${bcc.size} html=${htmlBody != null} text=${textBody != null} " +
            "attachments=${attachmentList.size}")

        val client = EmailClientFactory.forAccount(account)
        val result = client.sendEmail(
            to = to,
            subject = subject,
            htmlBody = htmlBody,
            textBody = textBody,
            cc = cc,
            bcc = bcc,
            attachments = attachmentList,
        )

        return when (result) {
            is EmailResult.Success -> {
                val recipientPreview = to.joinToString(", ")
                "Email sent to $recipientPreview from ${account.fromEmail} " +
                    "(via ${account.name})."
            }
            is EmailResult.Failure -> {
                "Email send failed: ${result.reason}"
            }
        }
    }

    // ---- Helpers below ----

    private fun parseRecipients(elem: com.google.gson.JsonElement?): List<String>? {
        if (elem == null || elem.isJsonNull) return null
        return when {
            elem.isJsonPrimitive -> {
                val raw = elem.asString
                // Allow comma-separated string as a convenience:
                // "a@x.com, b@y.com" -> ["a@x.com", "b@y.com"]
                raw.split(",", ";").map { it.trim() }.filter { it.isNotBlank() }
            }
            elem.isJsonArray -> {
                elem.asJsonArray.mapNotNull {
                    if (it.isJsonPrimitive) it.asString.trim().takeIf { s -> s.isNotBlank() }
                    else null
                }
            }
            else -> null
        }
    }

    private fun stringifyRecipients(elem: com.google.gson.JsonElement): String {
        val list = parseRecipients(elem) ?: return "(invalid)"
        return when (list.size) {
            0 -> "(none)"
            1 -> list.first()
            2 -> "${list[0]} and ${list[1]}"
            else -> "${list.first()} and ${list.size - 1} others"
        }
    }

    private sealed class AttachmentParse {
        data class Ok(val list: List<EmailAttachment>) : AttachmentParse()
        data class Error(val message: String) : AttachmentParse()
    }

    /**
     * Parse the attachments arg. Returns a list of EmailAttachment with
     * file bytes loaded, or an error message ready to surface to the
     * user. Paths can be:
     *
     *   - absolute (/sdcard/Download/foo.pdf)
     *   - relative to /Downloads/BabyBot/ (foo.pdf, reports/q3.pdf)
     *
     * Filename override lets the model rename the file as seen by
     * recipients without copying it locally first.
     */
    private fun parseAttachments(
        ctx: Context,
        elem: com.google.gson.JsonElement?,
    ): AttachmentParse {
        if (elem == null || elem.isJsonNull) return AttachmentParse.Ok(emptyList())
        if (!elem.isJsonArray) {
            return AttachmentParse.Error("'attachments' must be an array.")
        }
        val out = mutableListOf<EmailAttachment>()
        val downloads = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )
        val baseDir = File(downloads, "BabyBot")
        for ((i, item) in (elem as JsonArray).withIndex()) {
            val (path, overrideName) = when {
                item.isJsonPrimitive -> item.asString to null
                item.isJsonObject -> {
                    val obj = item.asJsonObject
                    val p = obj.get("path")?.asString
                        ?: return AttachmentParse.Error(
                            "Attachment #${i + 1} is missing 'path'."
                        )
                    val n = obj.get("filename")?.asString
                    p to n
                }
                else -> return AttachmentParse.Error(
                    "Attachment #${i + 1} must be a string path or an object with 'path'."
                )
            }

            val file = resolveAttachmentFile(baseDir, path)
            if (!file.exists() || !file.canRead()) {
                return AttachmentParse.Error(
                    "Attachment file not found or unreadable: '$path' " +
                        "(resolved to ${file.absolutePath})."
                )
            }
            if (file.length() > MAX_ATTACHMENT_BYTES) {
                return AttachmentParse.Error(
                    "Attachment '${file.name}' is ${file.length() / 1024 / 1024}MB, " +
                        "over the ${MAX_ATTACHMENT_BYTES / 1024 / 1024}MB per-file limit."
                )
            }

            val bytes = try {
                file.readBytes()
            } catch (e: Throwable) {
                return AttachmentParse.Error("Couldn't read '${file.name}': ${e.message}")
            }
            val mime = guessMime(file.name)
            val displayName = overrideName?.takeIf { it.isNotBlank() } ?: file.name
            out.add(EmailAttachment(filename = displayName, mimeType = mime, data = bytes))
        }
        return AttachmentParse.Ok(out)
    }

    private fun resolveAttachmentFile(baseDir: File, path: String): File {
        val raw = path.trim()
        // Absolute path - use as-is.
        if (raw.startsWith("/")) return File(raw)
        // Relative - under /Downloads/BabyBot/
        return File(baseDir, raw)
    }

    private fun guessMime(filename: String): String {
        val lower = filename.lowercase()
        return when {
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".txt") -> "text/plain"
            lower.endsWith(".csv") -> "text/csv"
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".md") -> "text/markdown"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".doc") -> "application/msword"
            lower.endsWith(".docx") -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            lower.endsWith(".xls") -> "application/vnd.ms-excel"
            lower.endsWith(".xlsx") -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            lower.endsWith(".ppt") -> "application/vnd.ms-powerpoint"
            lower.endsWith(".pptx") -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            lower.endsWith(".zip") -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    companion object {
        /** Per-attachment cap. SMTP servers commonly enforce 25MB total
         *  message size; keep per-file at 20MB so a single huge file +
         *  a body fits comfortably. */
        private const val MAX_ATTACHMENT_BYTES: Long = 20L * 1024 * 1024
    }
}
