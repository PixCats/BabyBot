package baby.bot.app.tools.builtin

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import baby.bot.app.managers.PermissionManager
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.ContactsHelper
import com.google.gson.JsonObject

/**
 * Resolves a "contact" input to a phone number, consulting contacts if it's not
 * already a number-like string.
 *
 * Returns either:
 *   Pair(resolvedNumber, displayForPreview) - if the input was a direct number,
 *     display is just the number; if it was a name, display is "Name (number)"
 *   null - if the name matched 0 or many contacts (caller should bail and tell
 *     the LLM to disambiguate)
 */
private suspend fun resolveContact(
    ctx: Context,
    input: String
): Triple<String, String, String?>? {
    val trimmed = input.trim()
    // Heuristic: if the input is number-like, treat it as a direct number.
    // Allows +, digits, spaces, parens, dashes.
    val numberPattern = Regex("^[+\\d][\\d\\s()\\-]{4,}$")
    if (numberPattern.matches(trimmed)) {
        return Triple(trimmed, trimmed, null)
    }

    // Otherwise try contacts lookup
    val granted = PermissionManager.request(ctx, Manifest.permission.READ_CONTACTS)
    if (!granted) {
        return Triple("", "", "Contacts permission was denied - can't look up '$trimmed' by name.")
    }

    val matches = ContactsHelper.search(ctx, trimmed)
    when {
        matches.isEmpty() ->
            return Triple("", "", "No contact found matching '$trimmed'.")
        matches.size > 1 ->
            return Triple("", "", "Multiple contacts match '$trimmed' (${matches.joinToString(", ") { it.displayName }}). Ask the user which one.")
    }
    val match = matches[0]
    if (match.numbers.size > 1) {
        return Triple("", "", "${match.displayName} has ${match.numbers.size} numbers (${match.numbers.joinToString(", ") { it.label }}). Ask the user which one.")
    }

    val number = match.numbers[0].number
    return Triple(number, "${match.displayName} ($number)", null)
}

class MakeCallTool : Tool {
    override val name = "make_call"
    override val description =
        "Open the phone dialer with a number pre-filled so the user can start a call. Accepts either a phone number OR a contact name (name will be looked up in the user's contacts)."
    override val parameters: JsonObject = schema {
        stringParam("contact", "Phone number OR contact name (e.g. '07700 900900' or 'Anna' or 'Mum').", required = true)
    }
    override val requiresConfirmation = false

    // Holds the resolved number between execute() and confirmationPreview()
    // so we don't do the contacts query twice.
    // Keyed by the full arg JSON so simultaneous calls don't collide.
    private val resolutionCache = mutableMapOf<String, Triple<String, String, String?>>()

    override fun confirmationPreview(args: JsonObject): String {
        val cached = resolutionCache[args.toString()]
        return if (cached != null && cached.third == null) {
            "Call ${cached.second}"
        } else {
            "Call ${args.stringArg("contact") ?: "?"}"
        }
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val input = args.stringArg("contact")
            ?: return "ERROR: missing 'contact'"

        val resolved = resolveContact(ctx, input)
            ?: return "Couldn't resolve contact."
        resolutionCache[args.toString()] = resolved

        val (number, display, error) = resolved
        if (error != null) return error

        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            "Dialer opened for $display."
        } catch (_: ActivityNotFoundException) {
            "No dialer available."
        } finally {
            resolutionCache.remove(args.toString())
        }
    }
}

class SendSmsTool : Tool {
    override val name = "send_sms"
    override val description =
        "Open the SMS composer with a number and message pre-filled for the user to review and send. Accepts either a phone number OR a contact name for the recipient."
    override val parameters: JsonObject = schema {
        stringParam("contact", "Phone number OR contact name of the recipient.", required = true)
        stringParam("message", "Message text.", required = true)
    }
    override val requiresConfirmation = false

    private val resolutionCache = mutableMapOf<String, Triple<String, String, String?>>()

    override fun confirmationPreview(args: JsonObject): String {
        val contactInput = args.stringArg("contact") ?: "?"
        val msg = args.stringArg("message") ?: ""
        val preview = if (msg.length > 60) msg.take(60) + "…" else msg
        val cached = resolutionCache[args.toString()]
        val recipient = if (cached != null && cached.third == null) cached.second else contactInput
        return "SMS to $recipient: \"$preview\""
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val contactInput = args.stringArg("contact")
            ?: return "ERROR: missing 'contact'"
        val message = args.stringArg("message")
            ?: return "ERROR: missing 'message'"

        val resolved = resolveContact(ctx, contactInput)
            ?: return "Couldn't resolve contact."
        resolutionCache[args.toString()] = resolved

        val (number, display, error) = resolved
        if (error != null) return error

        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            "SMS composer opened for $display."
        } catch (_: ActivityNotFoundException) {
            "No messaging app available."
        } finally {
            resolutionCache.remove(args.toString())
        }
    }
}
