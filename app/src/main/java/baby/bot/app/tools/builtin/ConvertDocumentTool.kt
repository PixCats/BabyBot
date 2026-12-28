package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.BabyBotFiles
import baby.bot.app.utils.FileWriter
import baby.bot.app.utils.fileformats.ExtractResult
import baby.bot.app.utils.fileformats.FileFormatRegistry
import baby.bot.app.utils.fileformats.WriteContent
import baby.bot.app.utils.fileformats.WriteResult
import com.google.gson.JsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Convert a document from one format to another via text extraction.
 *
 * read side:  anything the extractors speak - pdf, docx, xlsx, pptx,
 *             plus all plain-text formats.
 * write side: pdf, docx, xlsx and any text extension (.txt, .md, .csv...).
 *
 * The pipeline is extract -> write, so the OUTPUT is a clean rebuild from
 * text content: source formatting (fonts, images, layout) does not survive
 * the trip. That's inherent to conversion - for editing a docx/xlsx while
 * KEEPING formatting, edit_file's in-place mode is the right tool. This
 * one is for "get the text out of this pdf into a docx" type jobs.
 */
class ConvertDocumentTool : Tool {
    override val name = "convert_document"
    override val description =
        "Convert a document in Downloads/BabyBot to another format by extracting its text. " +
            "Reads: .pdf, .docx, .xlsx, .pptx and any text file. Writes: .pdf, .docx, .xlsx " +
            "and any text extension (.txt, .md, .csv...). Examples: pdf->docx to make a PDF's " +
            "text editable, docx->pdf to publish, pptx->txt to extract slide text. NOTE: this " +
            "rebuilds the output from extracted text - source formatting/images don't carry over. " +
            "To edit a docx/xlsx while KEEPING its formatting, use edit_file instead."

    override val parameters: JsonObject = schema {
        stringParam(
            "source",
            "Filename or relative path of the document to convert (must exist in Downloads/BabyBot).",
            required = true
        )
        stringParam(
            "target",
            "Output filename - its extension decides the format (e.g. 'report.docx', 'notes.txt').",
            required = true
        )
        stringParam(
            "directory",
            "Optional subfolder under Downloads/BabyBot for the output file.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val source = args.stringArg("source") ?: return "ERROR: missing 'source'"
        val target = args.stringArg("target") ?: return "ERROR: missing 'target'"
        val directory = args.stringArg("directory")?.takeIf { it.isNotBlank() }

        if (source.substringAfterLast('.', "").equals(
                target.substringAfterLast('.', ""), ignoreCase = true
            )
        ) {
            return "ERROR: source and target have the same extension - nothing to convert. " +
                "Use edit_file to modify it, or pick a different target format."
        }

        // ---- extract ----
        val srcHandler = FileFormatRegistry.findHandler(source, null)
            ?: return "ERROR: can't read .${source.substringAfterLast('.', "?")} files"
        val text = when (val raw = BabyBotFiles.readBytes(ctx, source)) {
            is BabyBotFiles.BytesResult.Failure -> return "ERROR: ${raw.reason}"
            is BabyBotFiles.BytesResult.Success -> {
                when (val ex = srcHandler.extract(
                    ByteArrayInputStream(raw.bytes), source, CONVERT_MAX_CHARS
                )) {
                    is ExtractResult.Failure -> return "ERROR: extracting $source: ${ex.reason}"
                    is ExtractResult.Success -> {
                        if (ex.truncated) {
                            return "ERROR: $source is too large to convert in one pass " +
                                "(content exceeds $CONVERT_MAX_CHARS chars)."
                        }
                        ex.text
                    }
                }
            }
        }
        if (text.isBlank()) return "ERROR: no text could be extracted from $source"

        // ---- write ----
        val tgtExt = target.substringAfterLast('.', "").lowercase()
        if (tgtExt in setOf("pdf", "docx", "xlsx")) {
            val tgtHandler = FileFormatRegistry.findHandler(target, null)
                ?: return "ERROR: can't write .$tgtExt files"
            val buf = ByteArrayOutputStream()
            return when (val w = tgtHandler.write(
                WriteContent(text = text, title = target.substringBeforeLast('.')), buf
            )) {
                is WriteResult.Unsupported -> "ERROR: ${w.reason}"
                is WriteResult.Failure -> "ERROR: ${w.reason}"
                WriteResult.Success -> finishWrite(
                    FileWriter.writeBytes(ctx, target, buf.toByteArray(), directory), source
                )
            }
        }
        return finishWrite(FileWriter.writeText(ctx, target, text, directory), source)
    }

    private fun finishWrite(r: FileWriter.Result, source: String): String = when (r) {
        is FileWriter.Result.Success -> {
            val f = r.file
            "Converted $source -> ${f.name} (${f.displaySize()}).\n\n" + f.toEmbed()
        }
        is FileWriter.Result.Failure -> "ERROR: ${r.reason}"
    }

    companion object {
        private const val CONVERT_MAX_CHARS = 200_000
    }
}
