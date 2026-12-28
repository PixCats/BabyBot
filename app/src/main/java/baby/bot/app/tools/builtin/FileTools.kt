package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.BabyBotFiles
import baby.bot.app.utils.fileformats.ExtractResult
import baby.bot.app.utils.fileformats.FileFormatRegistry
import baby.bot.app.utils.fileformats.OoxmlTextEditor
import baby.bot.app.utils.fileformats.PdfTextEditor
import java.io.ByteArrayInputStream
import com.google.gson.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tool: list files BabyBot has previously created in the user's Downloads/BabyBot/
 * folder. Returns names + sizes + last modified times.
 *
 * Use cases:
 *   - User asks "what files do you have?" / "what did you create earlier?"
 *   - Model wants to know what's available before deciding which file to read
 *   - Multi-step workflow: list -> pick -> read -> edit
 */
class ListFilesTool : Tool {
    override val name = "list_files"
    override val description =
        "List the files BabyBot has previously saved to the user's Downloads/BabyBot folder, " +
            "including files in subfolders. Returns paths (e.g. 'main.py' for top-level or " +
            "'myproject/src/main.py' for files inside subfolders), sizes, and last-modified " +
            "dates - sorted newest first. Pass the returned path back as-is to read_file, " +
            "edit_file, or delete_file to operate on a specific file. Use when the user asks " +
            "'what files do you have?' or when you need to see what's available before picking " +
            "one to read or edit."

    override val parameters: JsonObject = schema { }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        return when (val r = BabyBotFiles.list(ctx)) {
            is BabyBotFiles.ListResult.Failure -> "ERROR: ${r.reason}"
            is BabyBotFiles.ListResult.Success -> {
                if (r.files.isEmpty()) {
                    "No files in Downloads/BabyBot yet. The user hasn't asked you to save anything, or they may have deleted everything."
                } else {
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.UK)
                    buildString {
                        append("Found ${r.files.size} file(s) in Downloads/BabyBot:\n")
                        for (f in r.files) {
                            val date = fmt.format(Date(f.lastModifiedMs))
                            append("  - ${f.name}  (${formatSize(f.sizeBytes)}, modified $date)\n")
                        }
                    }
                }
            }
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "${bytes / 1024}KB"
        else -> "${bytes / 1024 / 1024}MB"
    }
}

/**
 * Tool: read a file's contents back from Downloads/BabyBot/.
 *
 * Use cases:
 *   - User says "test it doesn't work, fix the bug" - model needs to see the
 *     actual code it wrote earlier
 *   - User asks "what did you put in suny.html?" - model can recall its own work
 *   - Multi-turn editing: read -> edit -> save
 *
 * The file must exist in Downloads/BabyBot/. Bare filenames only - no paths.
 * Hard cap of 1MB content read (truncation flag returned if over).
 */
private val BINARY_DOC_EXTENSIONS = setOf("pdf", "docx", "xlsx", "pptx")
private const val EXTRACT_MAX_CHARS = 60_000

class ReadFileTool : Tool {
    override val name = "read_file"
    override val description =
        "Read the contents of a file in Downloads/BabyBot. Plain text returned as-is; binary documents (.pdf, .docx, .xlsx, .pptx) have their text extracted automatically. Use when the user asks to fix, modify, or reference something in a file you created earlier - you need to see what's actually in the file before editing it. Pass the filename or relative path returned by list_files (e.g. 'suny.html' for a top-level file or 'myproject/src/main.py' for a file in a subfolder). NOTE: When binary documents (PDF/DOCX/XLSX/PPTX) are attached via the file picker, they are automatically saved to Downloads/BabyBot - you can edit them directly using edit_file with the same filename."

    override val parameters: JsonObject = schema {
        stringParam(
            "filename",
            "The filename or relative path to read. Examples: 'suny.html' (top-level) or 'myproject/src/main.py' (in a subfolder). Must already exist in Downloads/BabyBot or one of its subfolders. Use list_files first if you're not sure what's available.",
            required = true
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val filename = args.stringArg("filename")
            ?: return "ERROR: missing 'filename'"
        // Binary documents go through the format extractors - reading a
        // docx as UTF-8 yields zip garbage, not the document's words.
        val ext = filename.substringAfterLast('.', "").lowercase()
        if (ext in BINARY_DOC_EXTENSIONS) {
            val handler = FileFormatRegistry.findHandler(filename, null)
                ?: return "ERROR: no extractor available for .$ext"
            return when (val raw = BabyBotFiles.readBytes(ctx, filename)) {
                is BabyBotFiles.BytesResult.Failure -> "ERROR: ${raw.reason}"
                is BabyBotFiles.BytesResult.Success -> {
                    when (val ex = handler.extract(
                        ByteArrayInputStream(raw.bytes), filename, EXTRACT_MAX_CHARS
                    )) {
                        is ExtractResult.Failure -> "ERROR: ${ex.reason}"
                        is ExtractResult.Success -> {
                            val pages = ex.pageCount?.let { ", $it pages/sheets" } ?: ""
                            val trunc = if (ex.truncated) " - TRUNCATED at $EXTRACT_MAX_CHARS chars" else ""
                            "=== $filename (${raw.sizeBytes} bytes$pages$trunc) ===\n" + ex.text
                        }
                    }
                }
            }
        }

        return when (val r = BabyBotFiles.read(ctx, filename)) {
            is BabyBotFiles.ReadResult.Failure -> {
                "ERROR: ${r.reason}"
            }
            is BabyBotFiles.ReadResult.Success -> {
                val header = if (r.truncated) {
                    "=== $filename (${r.sizeBytes} bytes - TRUNCATED to first 1MB) ===\n"
                } else {
                    "=== $filename (${r.sizeBytes} bytes) ===\n"
                }
                header + r.content
            }
        }
    }
}

/**
 * Tool: edit an existing file in Downloads/BabyBot/. Two modes:
 *
 *   - replace_all: passes the entire new file content, replaces everything.
 *     Use for big rewrites or when you need to restructure the whole file.
 *     Costs more tokens (whole file in args) but always works.
 *
 *   - replace_text: passes oldStr and newStr, replaces all occurrences.
 *     Use for surgical edits - changing a single value, fixing one bug,
 *     adding a new section. Cheaper but oldStr must match exactly (whitespace,
 *     line endings, capitalization). If it doesn't match, you get an error
 *     telling you to read the file first.
 *
 * The file is written atomically (temp + rename, or MediaStore IS_PENDING)
 * so a crash mid-edit doesn't corrupt the original.
 */
class EditFileTool : Tool {
    override val name = "edit_file"
    override val description =
        "Edit an existing file in Downloads/BabyBot. Two modes: 'replace_all' rewrites the entire file with new_content (use for big restructures), or 'replace_text' replaces all occurrences of old_str with new_str (use for surgical edits like fixing one bug). " +
        "Word/Excel documents (.docx/.xlsx): replace_text ONLY, edited IN PLACE with all original formatting preserved. " +
        "PDFs: replace_text ONLY, edited IN PLACE - old text is covered with white and new text drawn over. Logos, images, and layout are preserved. Limitations: background should be white, single-line replacements only, uses Helvetica font (original may differ). " +
        "The file must already exist in Downloads/BabyBot - this tool refuses to create new files. Use create_file for that. " +
        "For replace_text, read_file first to get the exact text - whitespace and capitalization must match. " +
        "NOTE: When binary documents (PDF/DOCX/XLSX/PPTX) are attached via the file picker, they are automatically saved to Downloads/BabyBot - you can edit them directly using edit_file with the same filename."

    override val parameters: JsonObject = schema {
        stringParam(
            "filename",
            "The filename or relative path to edit, e.g. 'suny.html' or 'myproject/src/main.py'. Must already exist in Downloads/BabyBot.",
            required = true
        )
        stringParam(
            "mode",
            "Either 'replace_all' (rewrite whole file with new_content) or 'replace_text' (replace old_str with new_str). Defaults to 'replace_text'.",
            required = false
        )
        stringParam(
            "new_content",
            "REQUIRED for mode='replace_all'. The full new content of the file. Replaces everything that was there before.",
            required = false
        )
        stringParam(
            "old_str",
            "REQUIRED for mode='replace_text'. The exact text to find. Must match exactly including whitespace and line endings. Read the file first to get this right.",
            required = false
        )
        stringParam(
            "new_str",
            "REQUIRED for mode='replace_text'. The text that replaces old_str. Can be empty to delete old_str.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val filename = args.stringArg("filename")
            ?: return "ERROR: missing 'filename'"

        val ooxmlExt = filename.substringAfterLast('.', "").lowercase()
        if (ooxmlExt == "pdf") {
            // PDF in-place text replacement. Finds text positions using
            // PDFBox's text stripper, covers old text with white rectangle,
            // draws new text in same position. Preserves logos, layout, etc.
            // Limitation: only single-line replacements, background must be
            // white (or near-white), original font approximated with Helvetica.
            val old = args.stringArg("old_str")
                ?: return "ERROR: PDF files support mode='replace_text' only - pass old_str and new_str. " +
                    "(For a full rewrite, create_file a new PDF instead.)"
            val new = args.stringArg("new_str") ?: ""
            return when (val raw = BabyBotFiles.readBytes(ctx, filename)) {
                is BabyBotFiles.BytesResult.Failure -> {
                    "ERROR: ${raw.reason}"
                }
                is BabyBotFiles.BytesResult.Success -> {
                    when (val r = PdfTextEditor.replaceText(raw.bytes, old, new)) {
                        is PdfTextEditor.EditResult.Failure -> "ERROR: ${r.reason}"
                        is PdfTextEditor.EditResult.FontIncompatible ->
                            // Note to model reading this: this is a FINAL verdict. Don't retry
                            // this edit_file call - same result. Don't fall back to convert+edit
                            // round-trips unless the user explicitly asks - those lose all the
                            // original formatting. Just tell the user the PDF can't be edited
                            // in place and let them decide.
                            "PDF_EDIT_REFUSED: Cannot edit '$filename' in place. The PDF's font " +
                                "(${r.originalFont}) is a subset and lacks glyphs for: '${r.missingChars}'. " +
                                "This is structural - the original document only embedded the characters " +
                                "it used, so new text containing other characters cannot be drawn in the " +
                                "same font. Real-world PDFs (banks, invoices, payslips) almost all work " +
                                "this way. FINAL ANSWER: tell the user the PDF cannot be edited in place. " +
                                "Do not retry this tool call."
                        is PdfTextEditor.EditResult.Success -> {
                            val err = BabyBotFiles.overwriteBytes(ctx, filename, r.bytes)
                            if (err != null) "ERROR: $err"
                            else "Edited $filename in place: ${r.replacements} occurrence(s) replaced. " +
                                "Note: the original font was usable for this edit. " +
                                "If the result looks visually off, the alternative is to " +
                                "convert_document to docx, edit, then convert_document back."
                        }
                    }
                }
            }
        }
        if (ooxmlExt == "docx" || ooxmlExt == "xlsx") {
            // In-place OOXML edit: find/replace inside the zip's XML text
            // nodes, every other entry preserved byte-for-byte - styles,
            // images, tables all survive. replace_all is deliberately not
            // offered here (it would mean regenerating the document and
            // losing all formatting - that's create_file's job).
            val old = args.stringArg("old_str")
                ?: return "ERROR: .$ooxmlExt files support mode='replace_text' only - pass old_str and new_str. " +
                    "(For a full rewrite, create_file a new document instead.)"
            val new = args.stringArg("new_str") ?: ""
            return when (val raw = BabyBotFiles.readBytes(ctx, filename)) {
                is BabyBotFiles.BytesResult.Failure -> {
                    "ERROR: ${raw.reason}"
                }
                is BabyBotFiles.BytesResult.Success -> {
                    when (val r = OoxmlTextEditor.replaceText(raw.bytes, ooxmlExt, old, new)) {
                        is OoxmlTextEditor.EditOutcome.Failure -> "ERROR: ${r.reason}"
                        is OoxmlTextEditor.EditOutcome.Success -> {
                            val err = BabyBotFiles.overwriteBytes(ctx, filename, r.bytes)
                            if (err != null) "ERROR: $err"
                            else "Edited $filename in place: ${r.replacements} occurrence(s) replaced. " +
                                "All original formatting preserved."
                        }
                    }
                }
            }
        }

        val mode = args.stringArg("mode")?.lowercase() ?: "replace_text"

        return when (mode) {
            "replace_all", "rewrite", "all" -> {
                val newContent = args.stringArg("new_content")
                    ?: return "ERROR: mode='replace_all' requires 'new_content'"
                when (val r = BabyBotFiles.replaceAll(ctx, filename, newContent)) {
                    is BabyBotFiles.EditResult.Failure -> "ERROR: ${r.reason}"
                    is BabyBotFiles.EditResult.Success -> {
                        val f = r.file
                        "Replaced all contents of ${f.name} (${f.displaySize()}) in Downloads/BabyBot.\n\n" +
                            f.toEmbed()
                    }
                }
            }
            "replace_text", "replace", "edit" -> {
                val oldStr = args.stringArg("old_str")
                    ?: return "ERROR: mode='replace_text' requires 'old_str'"
                // new_str defaults to empty (delete-the-text case)
                val newStr = args.stringArg("new_str") ?: ""
                when (val r = BabyBotFiles.replaceText(ctx, filename, oldStr, newStr)) {
                    is BabyBotFiles.EditResult.Failure -> "ERROR: ${r.reason}"
                    is BabyBotFiles.EditResult.Success -> {
                        val f = r.file
                        val plural = if (r.matchCount == 1) "occurrence" else "occurrences"
                        "Replaced ${r.matchCount} $plural in ${f.name}.  New size: ${f.displaySize()}.\n\n" +
                            f.toEmbed()
                    }
                }
            }
            else -> "ERROR: unknown mode '$mode'. Use 'replace_all' or 'replace_text'."
        }
    }
}

/**
 * Tool: delete a file from Downloads/BabyBot/.
 *
 * Requires user confirmation - same pattern as MakeCallTool / SendSmsTool.
 * Confirmation dialog shows the filename so user knows what they're deleting.
 *
 * Once confirmed and executed, the deletion is permanent (no trash).
 */
class DeleteFileTool : Tool {
    override val name = "delete_file"
    override val description =
        "Delete a file from Downloads/BabyBot. The user will be asked to confirm before the deletion happens. Use when the user explicitly asks to delete a file by name - never delete files speculatively or without an explicit ask."

    override val parameters: JsonObject = schema {
        stringParam(
            "filename",
            "The filename or relative path to delete, e.g. 'suny.html' or 'myproject/src/main.py'. Must already exist in Downloads/BabyBot.",
            required = true
        )
    }

    override val requiresConfirmation = true

    override fun confirmationPreview(args: JsonObject): String {
        val name = args.stringArg("filename") ?: "(unknown)"
        return "Delete \"$name\" from Downloads/BabyBot?"
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val filename = args.stringArg("filename")
            ?: return "ERROR: missing 'filename'"
        return when (val r = BabyBotFiles.delete(ctx, filename)) {
            is BabyBotFiles.DeleteResult.Failure -> "ERROR: ${r.reason}"
            is BabyBotFiles.DeleteResult.Success -> "Deleted ${r.name} from Downloads/BabyBot."
        }
    }
}
