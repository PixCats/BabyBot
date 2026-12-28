package baby.bot.app.model

/**
 * A non-image file attached to an outgoing message. Stores the extracted
 * textual representation - not the raw bytes - because most LLMs only accept
 * text input for files.
 *
 * For text files this is the file contents directly. For PDFs (future) it
 * will be the extracted text. Binary files we don't support are rejected
 * before they get this far.
 *
 * Binary documents (PDF, DOCX, XLSX, PPTX) are automatically saved to
 * Downloads/BabyBot when attached so they can be edited later. The
 * [savedPath] field contains the filename where the original bytes were
 * saved, or null for text files that don't need preservation.
 */
data class AttachedFile(
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val textContent: String,
    val truncated: Boolean = false,
    /** For binary documents: the filename where the original bytes were saved in Downloads/BabyBot.
     * Null for text files (they don't need byte preservation). */
    val savedPath: String? = null
) {
    /** Used to render the attachment chip - e.g. "main.kt · 4.2KB" */
    fun displaySize(): String {
        return when {
            sizeBytes < 1024 -> "${sizeBytes}B"
            sizeBytes < 1024 * 1024 -> "%.1fKB".format(sizeBytes / 1024.0)
            else -> "%.1fMB".format(sizeBytes / (1024.0 * 1024.0))
        }
    }

    /** Format for inclusion in the LLM prompt */
    fun toPromptBlock(): String {
        val truncNote = if (truncated) "\n[file was truncated - showing first portion only]" else ""
        val savedNote = if (savedPath != null) {
            "\n[file saved to Downloads/BabyBot/$savedPath - you can edit it with edit_file]"
        } else {
            ""
        }
        return "[File: $name]$savedNote\n$textContent$truncNote\n[End of file: $name]"
    }
}
