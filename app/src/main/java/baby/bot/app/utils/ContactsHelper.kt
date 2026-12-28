package baby.bot.app.utils

import android.content.Context
import android.provider.ContactsContract

/**
 * Queries the phone's contacts database. Assumes READ_CONTACTS is already granted.
 */
object ContactsHelper {

    data class PhoneNumber(
        val number: String,
        val label: String  // "Mobile", "Home", "Work", or custom
    )

    data class ContactMatch(
        val displayName: String,
        val numbers: List<PhoneNumber>
    )

    /**
     * Search contacts by partial name match (case-insensitive).
     * Returns up to 10 matches.
     */
    fun search(ctx: Context, query: String): List<ContactMatch> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val resolver = ctx.contentResolver
        val matches = mutableMapOf<Long, MutableList<PhoneNumber>>()
        val names = mutableMapOf<Long, String>()

        // Query the Phone table filtering by display name LIKE %query%
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("%$trimmed%")

        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
            val labelIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)

            while (cursor.moveToNext() && matches.size < 10) {
                val id = cursor.getLong(idIdx)
                val name = cursor.getString(nameIdx) ?: continue
                val number = cursor.getString(numberIdx) ?: continue
                val type = cursor.getInt(typeIdx)
                val customLabel = if (labelIdx >= 0) cursor.getString(labelIdx) else null
                val typeLabel = phoneTypeLabel(ctx, type, customLabel)

                names.putIfAbsent(id, name)
                matches.getOrPut(id) { mutableListOf() }.add(
                    PhoneNumber(number = number, label = typeLabel)
                )
            }
        }

        return matches.map { (id, numbers) ->
            ContactMatch(
                displayName = names[id] ?: "Unknown",
                numbers = numbers.distinctBy { it.number }
            )
        }
    }

    private fun phoneTypeLabel(ctx: Context, type: Int, customLabel: String?): String {
        val res = ctx.resources
        val labelRes = ContactsContract.CommonDataKinds.Phone.getTypeLabelResource(type)
        return try {
            val s = res.getString(labelRes)
            if (s.equals("Custom", ignoreCase = true) && !customLabel.isNullOrBlank()) customLabel
            else s
        } catch (_: Exception) {
            customLabel ?: "Phone"
        }
    }
}
