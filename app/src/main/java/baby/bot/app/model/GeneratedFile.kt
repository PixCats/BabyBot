package baby.bot.app.model

import com.google.gson.Gson
import com.google.gson.JsonParser

/**
 * A file produced by the assistant via the create_file tool. Displayed as
 * a tappable chip in the assistant's chat bubble - tap to open with the
 * Android app appropriate for its mime type.
 *
 * The file already exists at [uri] (typically Downloads/BabyBot/) by the
 * time this model is constructed - the tool wrote it before returning.
 *
 * Stored as part of ChatMessage.generatedFiles, persists across app restarts
 * via the existing message persistence (the URI string is durable as long
 * as the file exists on disk).
 */
data class GeneratedFile(
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val uri: String   // content:// or file:// URI as String
) {
    fun displaySize(): String = when {
        sizeBytes < 1024 -> "${sizeBytes}B"
        sizeBytes < 1024 * 1024 -> "%.1fKB".format(sizeBytes / 1024.0)
        else -> "%.1fMB".format(sizeBytes / (1024.0 * 1024.0))
    }

    /** Serialize for embedding in tool-bubble text. */
    fun toEmbed(): String {
        val gson = Gson()
        return "$OPEN\n${gson.toJson(this)}\n$CLOSE"
    }

    companion object {
        const val OPEN = "[[generated_file_v1]]"
        const val CLOSE = "[[/generated_file_v1]]"

        private val embedRegex = Regex(
            "\\[\\[generated_file_v1]]\\s*(.*?)\\s*\\[\\[/generated_file_v1]]",
            RegexOption.DOT_MATCHES_ALL
        )

        fun extract(text: String): GeneratedFile? {
            val match = embedRegex.find(text) ?: return null
            return try {
                val obj = JsonParser.parseString(match.groupValues[1]).asJsonObject
                GeneratedFile(
                    name = obj.get("name").asString,
                    mimeType = obj.get("mimeType").asString,
                    sizeBytes = obj.get("sizeBytes").asLong,
                    uri = obj.get("uri").asString
                )
            } catch (_: Exception) {
                null
            }
        }

        fun stripEmbed(text: String): String = embedRegex.replace(text, "").trim()
    }
}

