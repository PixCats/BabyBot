package baby.bot.app.tools.builtin

import android.Manifest
import android.content.Context
import baby.bot.app.managers.PermissionManager
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.ContactsHelper
import com.google.gson.JsonObject

class LookupContactTool : Tool {
    override val name = "lookup_contact"
    override val description =
        "Look up phone numbers from the user's contacts by name. Use this whenever the user wants to call or text someone by name (e.g. 'call mum', 'text Anna'). Returns matching contacts and their numbers."
    override val parameters: JsonObject = schema {
        stringParam("name", "Name or partial name to search for (e.g. 'Adi', 'Mum', 'John Smith').", required = true)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val name = args.stringArg("name")?.trim()
            ?: return "ERROR: missing 'name'"

        val granted = PermissionManager.request(ctx, Manifest.permission.READ_CONTACTS)
        if (!granted) {
            return "Contacts permission was denied. The user needs to grant contacts access to look up numbers by name."
        }

        val matches = ContactsHelper.search(ctx, name)
        if (matches.isEmpty()) {
            return "No contacts found matching '$name'."
        }

        if (matches.size == 1) {
            val c = matches[0]
            return if (c.numbers.size == 1) {
                "Found: ${c.displayName} — ${c.numbers[0].number} (${c.numbers[0].label})"
            } else {
                buildString {
                    append("Found ${c.displayName} with ${c.numbers.size} numbers: ")
                    append(c.numbers.joinToString("; ") { "${it.label}: ${it.number}" })
                    append(". Ask the user which one to use.")
                }
            }
        }

        // Multiple contacts matched - list them so the LLM can ask the user which
        return buildString {
            append("Found ${matches.size} matches for '$name':\n")
            matches.forEach { c ->
                append("- ${c.displayName}: ")
                append(c.numbers.joinToString(", ") { "${it.number} (${it.label})" })
                append("\n")
            }
            append("Ask the user which person/number to use.")
        }
    }
}
