package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.FileWriter
import baby.bot.app.utils.fileformats.FileFormatRegistry
import baby.bot.app.utils.fileformats.WriteContent
import baby.bot.app.utils.fileformats.WriteResult
import java.io.ByteArrayOutputStream
import com.google.gson.JsonObject

/**
 * Tool: write a text file to the user's Downloads/BabyBot folder.
 *
 * Use cases the LLM should pick this up for:
 *   - "save this code as a file"
 *   - "give me a file with X" / "write me a script that..."
 *   - "export this to JSON/CSV/markdown"
 *
 * The file content is whatever the LLM passes in. The tool writes it to
 * disk and returns a tool-bubble message containing an embedded
 * GeneratedFile JSON block - ChatHistoryPanel detects the embed and
 * renders a tappable file chip in the chat bubble.
 *
 * Limitations: text content only. Binary files (images, PDFs) need a
 * different tool path - the LLM can't usefully produce raw bytes inline.
 */
class CreateFileTool : Tool {
    override val name = "create_file"
    override val description =
        "Save a file to the user's Downloads/BabyBot folder. Text files (code, notes, JSON, CSV, markdown, config) are written as-is. Real documents are also supported: a filename ending in .pdf creates a proper PDF, .docx a Word document, .xlsx an Excel spreadsheet (pass plain text content; for .xlsx use CSV-style lines). Use when the user asks to save, export, or download something as a file. The file appears in the chat as a tappable chip the user can open. " +
            "If you're scaffolding a project or want the file in a subfolder, pass the optional 'directory' parameter (e.g. directory='myproject/src', filename='main.py' -> saves to Downloads/BabyBot/myproject/src/main.py). The folder will be created automatically. " +
            "If 'directory' is omitted, the file goes straight into Downloads/BabyBot/. Use create_directory first if you specifically want an empty folder to exist before adding files."

    override val parameters: JsonObject = schema {
        stringParam(
            "filename",
            "Filename including extension, e.g. 'hello.py', 'notes.md', 'config.json'. Don't include path separators - put any folders in the 'directory' parameter instead.",
            required = true
        )
        stringParam(
            "content",
            "The full text content to write into the file. Code, JSON, markdown, plain text, etc.",
            required = true
        )
        stringParam(
            "directory",
            "Optional subfolder under Downloads/BabyBot/ where the file should be placed (e.g. 'myproject/src'). Use relative paths only, no leading slash, no '..' segments. Folders are created automatically. Omit this to write directly to Downloads/BabyBot/.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val filename = args.stringArg("filename")
            ?: return "ERROR: missing 'filename'"
        val content = args.stringArg("content")
            ?: return "ERROR: missing 'content'"
        val directory = args.stringArg("directory")?.takeIf { it.isNotBlank() }

        // Document formats: render real bytes via the format handlers
        // instead of dumping text into a wrongly-suffixed file.
        val docExt = filename.substringAfterLast('.', "").lowercase()
        if (docExt in setOf("pdf", "docx", "xlsx")) {
            val handler = FileFormatRegistry.findHandler(filename, null)
                ?: return "ERROR: no writer available for .$docExt"
            val buf = ByteArrayOutputStream()
            val w = handler.write(
                WriteContent(text = content, title = filename.substringBeforeLast('.')),
                buf
            )
            return when (w) {
                is WriteResult.Unsupported -> "ERROR: ${w.reason}"
                is WriteResult.Failure -> "ERROR: ${w.reason}"
                WriteResult.Success -> {
                    when (val r = FileWriter.writeBytes(ctx, filename, buf.toByteArray(), directory)) {
                        is FileWriter.Result.Success -> {
                            val f = r.file
                            "Saved ${f.name} (${f.displaySize()}) to Downloads/BabyBot.\n\n" + f.toEmbed()
                        }
                        is FileWriter.Result.Failure -> "ERROR: ${r.reason}"
                    }
                }
            }
        }

        val result = FileWriter.writeText(ctx, filename, content, directory)
        return when (result) {
            is FileWriter.Result.Success -> {
                val f = result.file
                // Plain text part is what the LLM sees (so it knows the file
                // exists and can reference it conversationally). The embed
                // is what ChatHistoryPanel picks up to render the chip.
                "Saved ${f.name} (${f.displaySize()}) to Downloads/BabyBot.\n\n" + f.toEmbed()
            }
            is FileWriter.Result.Failure -> "ERROR: ${result.reason}"
        }
    }
}
