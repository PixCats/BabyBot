package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.email.EmailTemplateLoader
import baby.bot.app.tools.Tool
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Inspect email templates installed under /Downloads/BabyBot/templates/
 * without actually sending. Returns the list of required variables
 * each template declares, so the model knows exactly what to pass in
 * template_vars when it calls send_email.
 *
 * # Why this exists
 *
 * read_file is restricted to BabyBot's own scratch directory; it can't
 * see /Downloads/BabyBot/templates/. Without this tool, the model had
 * no programmatic way to discover what placeholders a template uses
 * before calling send_email. Result: send_email would fail with a
 * "missing variables" error on the first attempt, the model would
 * retry with the listed names, eventually succeed. Functional, but
 * one wasted round-trip per email.
 *
 * With this tool, the model can call describe_email_template FIRST,
 * see the required vars, then call send_email once with the full set.
 * One round-trip instead of two, and the user doesn't see a confusing
 * "failed-then-succeeded" sequence in the log.
 *
 * # Modes
 *
 *  - No args                  -> list every template + its var list
 *  - template_name="foo"      -> describe just "foo"
 *  - template_name="missing"  -> say it's missing + list available
 *
 * # Why not bundled into send_email
 *
 * Separate tool means the model can ALSO use it for general discovery
 * - "what templates do I have available?" - without composing a send.
 * It's also cheap and read-only, so no confirmation gate needed.
 */
class DescribeEmailTemplateTool : Tool {

    override val name: String = "describe_email_template"

    override val description: String =
        "Inspect email templates installed under " +
        "/Downloads/BabyBot/templates/ to see what {{placeholder}} " +
        "variables they declare. Call this BEFORE send_email when you " +
        "want to use template_name and aren't sure which keys to pass " +
        "in template_vars.\n" +
        "\n" +
        "MODES:\n" +
        "  • No template_name arg: returns the list of all available " +
        "    templates, each with its required variables enumerated. " +
        "    Use when you want to survey what's installed.\n" +
        "  • With template_name: returns just that template's required " +
        "    variable list, plus usage guidance.\n" +
        "\n" +
        "RETURNS plain text - the model reads the var names and then " +
        "calls send_email with template_vars containing EVERY listed " +
        "name. Use \"\" (empty string) for any variable you want to " +
        "render blank; omitting a key leaves the literal " +
        "\"{{placeholder}}\" text in the recipient's email.\n" +
        "\n" +
        "This tool is read-only and free to call - use it whenever " +
        "you're uncertain. No network, no side effects."

    override val parameters: JsonObject = JsonParser.parseString(
        """
        {
          "type": "object",
          "properties": {
            "template_name": {
              "type": "string",
              "description": "Optional. Specific template to describe (with or without .html extension). Omit to list all templates."
            }
          }
        }
        """.trimIndent()
    ).asJsonObject

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val templateName = args.get("template_name")
            ?.asString
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        return if (templateName != null) {
            describeOne(ctx, templateName)
        } else {
            listAll(ctx)
        }
    }

    /**
     * Describe a single named template. If the template doesn't exist,
     * report that plus the list of available alternatives so the model
     * can pick a near-match.
     */
    private fun describeOne(ctx: Context, name: String): String {
        val required = EmailTemplateLoader.requiredVars(ctx, name)
        if (required == null) {
            val available = EmailTemplateLoader.listAvailable(ctx)
            return if (available.isEmpty()) {
                "Template '$name' not found. There are no templates " +
                    "installed at /Downloads/BabyBot/templates/. " +
                    "Either add one to that folder, or send the email " +
                    "with body_html / body_text instead of template_name."
            } else {
                "Template '$name' not found. Available templates: " +
                    "${available.joinToString(", ")}. Call this tool " +
                    "again with one of those names, or send the email " +
                    "with body_html / body_text inline."
            }
        }

        if (required.isEmpty()) {
            return "Template '$name' has no {{placeholders}} - it " +
                "renders identically every time. Call send_email with " +
                "template_name=\"$name\" and an empty (or omitted) " +
                "template_vars object."
        }

        val numbered = required.joinToString("\n") { "  - $it" }
        return "Template '$name' requires ${required.size} variable(s). " +
            "When you call send_email, pass template_vars containing " +
            "EVERY one of these keys (use \"\" for blank values):\n" +
            "\n" +
            "$numbered\n" +
            "\n" +
            "Omitting any of these keys causes the literal " +
            "\"{{placeholder}}\" text to appear in the recipient's " +
            "email. The send will be rejected with an error listing " +
            "the gap, so you'll find out quickly - but it's faster " +
            "to get them all on the first try."
    }

    /**
     * List every installed template with its required variables.
     * One pass over the templates dir, one EmailTemplateLoader call
     * per file - cheap, all on-device, no network.
     */
    private fun listAll(ctx: Context): String {
        val templates = EmailTemplateLoader.listAvailable(ctx)
        if (templates.isEmpty()) {
            return "No email templates installed. The templates folder " +
                "is /Downloads/BabyBot/templates/ - drop .html files " +
                "with {{placeholder}} variables there to make them " +
                "available. For inline (no-template) sends, pass " +
                "body_html or body_text directly to send_email."
        }

        val rendered = templates.joinToString("\n\n") { name ->
            val vars = EmailTemplateLoader.requiredVars(ctx, name)
            when {
                vars == null -> "  • $name (unreadable - check file permissions)"
                vars.isEmpty() -> "  • $name (no placeholders - static template)"
                else -> "  • $name (${vars.size} vars): ${vars.joinToString(", ")}"
            }
        }

        return "Available email templates (${templates.size} total):\n" +
            "\n" +
            "$rendered\n" +
            "\n" +
            "To use one, call send_email with template_name=\"<name>\" " +
            "and template_vars containing every listed variable for " +
            "that template. Call describe_email_template again with a " +
            "specific template_name for usage details on that one."
    }
}
