package baby.bot.app.email

import android.content.Context
import android.util.Log
import baby.bot.app.utils.BabyBotFiles

/**
 * Loads HTML email templates from disk and substitutes variables.
 *
 * # Where templates live
 *
 *   /Downloads/BabyBot/templates/{name}.html
 *
 * The .html extension is added automatically if not present. So a tool
 * call with template_name="welcome" loads "welcome.html" from the
 * templates folder.
 *
 * # Variable substitution
 *
 * Templates use Mustache-style placeholders: {{first_name}}, {{order_id}}.
 * The tool passes a template_vars JSON object, this loader does string
 * substitution.
 *
 * # Why fail-fast on missing variables
 *
 * Earlier versions silently left unfilled {{placeholders}} in the
 * rendered output. Result: every state-of-the-art model (GPT, Claude,
 * Gemini) would sometimes forget to fill all the vars, the send would
 * succeed, the recipient would get an email with literal "{{name}}"
 * in it, and the user would have to ask the model to fix it.
 *
 * The fix is structural, not prompt-engineering: render() returns a
 * sealed [RenderResult] with a [RenderResult.MissingVariables] case
 * that the tool layer surfaces as a tool failure. The model sees
 * "you forgot foo, bar, baz" and self-corrects on the next attempt.
 * Three model tries instead of an angry user.
 *
 * # Why so simple
 *
 * No Mustache library, no Handlebars - those add 200KB+ for features
 * BabyBot doesn't need (loops, conditionals, partials). The 90% case
 * is "Hi {{name}}, your order {{order}} shipped" and plain regex
 * substitution covers it. Power users who need control flow can have
 * the model generate the HTML inline instead.
 */
object EmailTemplateLoader {

    private const val TAG = "EmailTemplateLoader"

    /**
     * Regex for {{variable}} placeholders. Allows whitespace inside
     * braces, requires the name to be a valid identifier (letters,
     * digits, underscores, leading letter/underscore). Used by both
     * [extractPlaceholders] and [substitute].
     */
    private val PLACEHOLDER_REGEX =
        Regex("""\{\{\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*\}\}""")

    /**
     * Outcome of a template render. Callers (typically SendEmailTool)
     * branch on this:
     *   - [Success]            -> use [Success.html] as the email body
     *   - [NotFound]           -> tell the user / model the template name is wrong
     *   - [MissingVariables]   -> tell the model exactly which keys are missing
     *                             so it self-corrects on the next attempt
     */
    sealed class RenderResult {
        data class Success(val html: String) : RenderResult()

        data class NotFound(val templateName: String) : RenderResult()

        /**
         * @param missing  variables the template uses but [render]'s
         *                 [vars] argument didn't provide
         * @param required full list of variables the template declares,
         *                 sorted alphabetically - the model can use this
         *                 to see the complete contract, not just the gap
         */
        data class MissingVariables(
            val missing: List<String>,
            val required: List<String>,
        ) : RenderResult()
    }

    /**
     * Display name for the templates folder. Used by the UI / docs.
     * Returns a path relative to the granted folder (whatever the user
     * picked) - not an absolute filesystem path - because absolute paths
     * stopped meaning anything when MANAGE_EXTERNAL_STORAGE was removed.
     */
    const val TEMPLATES_SUBFOLDER = "templates"


    /**
     * Load and render a template. Validates that every {{placeholder}}
     * in the template has a corresponding entry in [vars] BEFORE
     * substituting - if any are missing, returns
     * [RenderResult.MissingVariables] with the gap list so the caller
     * can surface a clear error.
     *
     * @param name  template name, with or without ".html" extension
     * @param vars  variable substitutions ({{key}} -> value)
     */
    fun render(ctx: Context, name: String, vars: Map<String, String>): RenderResult {
        val filename = if (name.endsWith(".html", ignoreCase = true)) name else "$name.html"
        val path = "$TEMPLATES_SUBFOLDER/$filename"
        // Goes through BabyBotFiles so the SAF grant, filesystem, and
        // MediaStore paths are all tried. Previously this used a direct
        // File() open against /storage/.../Download/BabyBot/templates/
        // which fails on R+ for files BabyBot didn't create itself -
        // why a user-dropped girl.html was invisible (observed
        // 2026-06-13 07:47 in EmailAutonomyEngine logs).
        val source = when (val r = BabyBotFiles.read(ctx, path)) {
            is BabyBotFiles.ReadResult.Success -> r.content
            is BabyBotFiles.ReadResult.Failure -> {
                Log.d(TAG, "render: template not found at $path - ${r.reason}")
                return RenderResult.NotFound(name)
            }
        }

        // Inspect the template for required vars BEFORE substituting.
        // Missing keys are a hard error - the model needs to know what
        // it forgot, not have its send silently break.
        val required = extractPlaceholders(source).sorted()
        val provided = vars.keys
        val missing = required.filter { it !in provided }
        if (missing.isNotEmpty()) {
            Log.w(
                TAG,
                "render: template '$name' is missing ${missing.size} var(s): " +
                    missing.joinToString(", ")
            )
            return RenderResult.MissingVariables(
                missing = missing,
                required = required,
            )
        }

        return RenderResult.Success(substitute(source, vars))
    }

    /**
     * Inspect a template's variables without rendering it. Used by the
     * "describe templates" auto-context path - so the model can know
     * what each template expects before composing a send.
     *
     * Returns null if the template doesn't exist; otherwise the sorted,
     * de-duped list of placeholder names.
     */
    fun requiredVars(ctx: Context, name: String): List<String>? {
        val filename = if (name.endsWith(".html", ignoreCase = true)) name else "$name.html"
        val path = "$TEMPLATES_SUBFOLDER/$filename"
        val source = when (val r = BabyBotFiles.read(ctx, path)) {
            is BabyBotFiles.ReadResult.Success -> r.content
            is BabyBotFiles.ReadResult.Failure -> return null
        }
        return extractPlaceholders(source).sorted()
    }

    /**
     * List available templates by base name (without .html extension).
     * Used by the model-discovery path - if the user says "use the
     * welcome template" we can verify it exists before sending.
     */
    fun listAvailable(ctx: Context): List<String> {
        val result = BabyBotFiles.listSubfolder(ctx, TEMPLATES_SUBFOLDER)
        if (result !is BabyBotFiles.ListResult.Success) return emptyList()
        return result.files
            .map { it.name.substringAfterLast('/') } // strip "templates/" prefix
            .filter { it.endsWith(".html", ignoreCase = true) }
            .map { it.substringBeforeLast(".") }
            .distinct()
            .sorted()
    }

    /**
     * Return the set of unique placeholder names referenced in
     * [source]. {{ foo }}, {{foo}}, {{  foo  }} all collapse to "foo".
     */
    private fun extractPlaceholders(source: String): Set<String> {
        return PLACEHOLDER_REGEX.findAll(source)
            .map { it.groupValues[1] }
            .toSet()
    }

    /**
     * Replace every {{key}} with vars[key]. Whitespace inside braces is
     * tolerated: {{ key }} and {{  key }} both match {{key}}. Only
     * called after [render] has verified that every required key has
     * a value, so the elvis-fallback to match.value is a defensive
     * no-op and shouldn't actually trigger.
     */
    private fun substitute(source: String, vars: Map<String, String>): String {
        return PLACEHOLDER_REGEX.replace(source) { match ->
            val key = match.groupValues[1]
            vars[key] ?: match.value
        }
    }
}
