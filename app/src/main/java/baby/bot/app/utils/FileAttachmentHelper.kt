package baby.bot.app.utils

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import baby.bot.app.model.AttachedFile
import baby.bot.app.utils.fileformats.ExtractResult
import baby.bot.app.utils.fileformats.FileFormatRegistry
import java.io.File

/**
 * Reads files attached via the system file picker into AttachedFile objects
 * suitable for sending to the LLM.
 *
 * # Architecture
 *
 * This helper is the entry point from the UI - it owns the Android-specific
 * concerns (URI resolution, MIME type lookup, content provider queries).
 * The actual format parsing is delegated to handlers in the
 * `utils.fileformats` package via [FileFormatRegistry].
 *
 * Adding a new format: implement FileFormatHandler, register it in the
 * registry. This file doesn't change.
 *
 * # Binary document preservation
 *
 * Binary documents (PDF, DOCX, XLSX, PPTX) are automatically saved to
 * Downloads/BabyBot when attached. This preserves the original bytes so
 * the file can be edited later (text extraction loses formatting/logos).
 * The [AttachedFile.savedPath] field contains the filename where the
 * original was saved.
 *
 * # Why we set a hard cap
 *
 * 200K characters is roughly 50K tokens for English text. That's a sizeable
 * chunk of context but leaves room for conversation, screen dumps, system
 * prompt, etc. on a 128K-context model. If a user attaches a War-and-Peace-
 * sized document we truncate with a note rather than blowing the context
 * window.
 */
object FileAttachmentHelper {

    // Hard cap on text content sent to the LLM. Anything bigger gets
    // truncated with a note - prevents accidentally pasting a 10MB log
    // file into the conversation.
    private const val MAX_TEXT_CHARS = 200_000

    // Binary document extensions that need byte preservation for editing
    private val BINARY_DOC_EXTENSIONS = setOf("pdf", "docx", "xlsx", "pptx")

    sealed class Result {
        data class Success(val file: AttachedFile) : Result()
        data class Failure(val reason: String) : Result()
    }

    fun read(ctx: Context, uri: Uri): Result {
        return try {
            val (name, sizeBytes) = queryNameAndSize(ctx, uri)
            val mimeType = ctx.contentResolver.getType(uri) ?: "application/octet-stream"

            // Reject obvious media types up front - point user to the right
            // attachment button.
            if (mimeType.startsWith("image/")) {
                return Result.Failure("$name is an image - use the image button for photos.")
            }
            if (mimeType.startsWith("video/") || mimeType.startsWith("audio/")) {
                return Result.Failure("$name is a media file - we can only read text/document files.")
            }

            // Find a handler. If no handler claims this file, we can't read it.
            val handler = FileFormatRegistry.findHandler(name, mimeType)
                ?: return Result.Failure(
                    "Can't read $name yet. Supported: ${FileFormatRegistry.describeSupported()}."
                )

            // Check if this is a binary document that needs byte preservation
            val ext = name.substringAfterLast('.', "").lowercase()
            val needsBytePreservation = ext in BINARY_DOC_EXTENSIONS

            // For binary documents, save the original bytes to Downloads/BabyBot
            // so the file can be edited later (text extraction loses formatting)
            var savedPath: String? = null
            if (needsBytePreservation) {
                savedPath = saveOriginalBytes(ctx, uri, name)
                // If saving fails, we still proceed with text extraction -
                // the file is readable, just not editable. We'll note this
                // in the savedPath being null.
            }

            // Hand the input stream to the handler. Use `.use` so the stream
            // closes regardless of whether the handler throws.
            val extracted = ctx.contentResolver.openInputStream(uri)?.use { stream ->
                handler.extract(stream, name, MAX_TEXT_CHARS)
            } ?: return Result.Failure("Couldn't open $name.")

            when (extracted) {
                is ExtractResult.Failure -> Result.Failure(extracted.reason)
                is ExtractResult.Success -> Result.Success(
                    AttachedFile(
                        name = name,
                        sizeBytes = sizeBytes,
                        mimeType = mimeType,
                        textContent = extracted.text,
                        truncated = extracted.truncated,
                        savedPath = savedPath
                    )
                )
            }
        } catch (e: Exception) {
            Result.Failure("Failed to read file: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Preserve the attachment for later editing. The rule (per the
     * 2026-06-13 design call): save back to the file's ORIGIN folder
     * when we can - so an edit applied via BabyBot lands in the same
     * place the user picked the file from. Origin is "knowable" only
     * when the URI came from a folder BabyBot already has a SAF tree
     * grant on; the bare photo/document picker reveals nothing useful
     * about the parent folder for security reasons. When origin can't
     * be determined, we DO NOT save - the file is still readable for
     * the model in this turn; the user can drop it into a granted
     * folder if they want lasting edits.
     *
     * Returns the path relative to whichever folder we saved into
     * (used by the AttachedFile to refer to it later), or null when
     * we didn't save.
     */
    private fun saveOriginalBytes(ctx: Context, uri: Uri, filename: String): String? {
        // Try to figure out the source folder from the URI itself, by
        // matching against our active tree grants. A match means the
        // user picked the file from a folder BabyBot can already write
        // to - save right back into it (overwrite in place, NOT
        // duplicating into Downloads/BabyBot).
        val parentTree = baby.bot.app.utils.SafFolderManager.parentTreeFolderOf(ctx, uri)
        if (parentTree != null) {
            // The picked URI IS the document URI. If a file with that
            // name already exists in the tree (the common case - the
            // user picked it from there), the document URI we already
            // have is the right write target. Nothing to copy - the
            // bytes are already there at their canonical location.
            android.util.Log.d(
                "FileAttachmentHelper",
                "attachment origin is in a granted tree - returning filename as-is"
            )
            return filename
        }

        // URI not under a granted tree - skip saving. Honest behavior:
        // the model can still see the extracted text this turn; the
        // user gets no surprise file appearing in Downloads/BabyBot.
        android.util.Log.d(
            "FileAttachmentHelper",
            "attachment from un-granted source - not saving a copy"
        )
        return null
    }

    private fun queryNameAndSize(ctx: Context, uri: Uri): Pair<String, Long> {
        var name = "file"
        var size = 0L
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) { /* fall through with defaults */ }
        return name to size
    }
}
