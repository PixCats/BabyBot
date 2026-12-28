package baby.bot.app.tools.builtin

import android.content.Context
import android.graphics.Bitmap
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.BabyBotFiles
import baby.bot.app.utils.FileWriter
import com.google.gson.JsonObject
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.rendering.PDFRenderer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * PDF power tools. PdfBox-Android gives us everything except true text
 * editing (which needs a layout engine no mobile library has):
 *
 *  - extract_pdf_images: pull embedded raster images out as PNG files
 *  - pdf_pages: page surgery - extract a range to a new pdf, delete
 *    pages, rotate pages, or RENDER pages to PNG (the honest answer to
 *    "extract the vector graphics/charts" - vectors live in content
 *    streams, not as objects, so we rasterize the page at high DPI)
 *  - merge_pdfs: stitch several PDFs into one
 *
 * All operations write NEW files (never mutate the source) - cheap
 * insurance against a bad page spec destroying someone's only copy.
 */

// ---------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------

private fun loadPdf(ctx: Context, filename: String): Pair<PDDocument?, String?> {
    PDFBoxResourceLoader.init(ctx.applicationContext)  // idempotent
    if (!filename.lowercase().endsWith(".pdf")) {
        return null to "ERROR: '$filename' is not a .pdf file"
    }
    return when (val raw = BabyBotFiles.readBytes(ctx, filename)) {
        is BabyBotFiles.BytesResult.Failure -> null to "ERROR: ${raw.reason}"
        is BabyBotFiles.BytesResult.Success -> try {
            val doc = PDDocument.load(ByteArrayInputStream(raw.bytes))
            if (doc.isEncrypted) {
                doc.close()
                null to "ERROR: $filename is password-protected"
            } else doc to null
        } catch (e: Exception) {
            null to "ERROR: couldn't open $filename as a PDF: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}

/** Parse "1-3,5,9-10" into sorted 1-based page numbers, validated. */
private fun parsePageSpec(spec: String, pageCount: Int): Pair<List<Int>?, String?> {
    val pages = sortedSetOf<Int>()
    for (part in spec.split(',')) {
        val s = part.trim()
        if (s.isEmpty()) continue
        val range = s.split('-')
        try {
            when (range.size) {
                1 -> pages.add(range[0].trim().toInt())
                2 -> {
                    val a = range[0].trim().toInt()
                    val b = range[1].trim().toInt()
                    if (a > b) return null to "ERROR: bad range '$s' (start > end)"
                    (a..b).forEach { pages.add(it) }
                }
                else -> return null to "ERROR: can't parse page spec part '$s'"
            }
        } catch (_: NumberFormatException) {
            return null to "ERROR: can't parse page spec part '$s' - use forms like '2', '1-3', '1-3,7'"
        }
    }
    if (pages.isEmpty()) return null to "ERROR: page spec selected no pages"
    val bad = pages.filter { it < 1 || it > pageCount }
    if (bad.isNotEmpty()) {
        return null to "ERROR: page(s) $bad out of range - the document has $pageCount page(s)"
    }
    return pages.toList() to null
}

private fun pngBytes(bitmap: Bitmap): ByteArray {
    val buf = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, buf)
    return buf.toByteArray()
}

private fun saveResult(r: FileWriter.Result, what: String): String = when (r) {
    is FileWriter.Result.Success ->
        "$what -> ${r.file.name} (${r.file.displaySize()})\n" + r.file.toEmbed()
    is FileWriter.Result.Failure -> "ERROR saving $what: ${r.reason}"
}

// ---------------------------------------------------------------------
// Tool: extract_pdf_images
// ---------------------------------------------------------------------

class ExtractPdfImagesTool : Tool {
    override val name = "extract_pdf_images"
    override val description =
        "Extract all embedded raster images (photos, logos, scans) from a PDF in Downloads/BabyBot, " +
            "saved as PNG files. Use when the user wants the pictures OUT of a PDF. " +
            "Note: vector graphics (charts, line art) aren't stored as images inside PDFs - " +
            "to capture those, use pdf_pages with operation='render' to rasterize the page instead."

    override val parameters: JsonObject = schema {
        stringParam("source", "The .pdf filename or relative path in Downloads/BabyBot.", required = true)
        stringParam("directory", "Optional subfolder under Downloads/BabyBot for the extracted images.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val source = args.stringArg("source") ?: return "ERROR: missing 'source'"
        val directory = args.stringArg("directory")?.takeIf { it.isNotBlank() }
        val (doc, err) = loadPdf(ctx, source)
        if (doc == null) return err ?: "ERROR: couldn't open PDF"
        val base = source.substringAfterLast('/').substringBeforeLast('.')
        val outputs = StringBuilder()
        var count = 0
        doc.use { d ->
            for (pageIdx in 0 until d.numberOfPages) {
                val res = d.getPage(pageIdx).resources ?: continue
                for (xname: COSName in res.xObjectNames) {
                    val xobj = try { res.getXObject(xname) } catch (_: Exception) { continue }
                    if (xobj is PDImageXObject) {
                        val bmp = try { xobj.image } catch (_: Exception) { null } ?: continue
                        // Skip 1x1 tracking pixels / tiny spacer artifacts
                        if (bmp.width < 8 || bmp.height < 8) continue
                        count++
                        val fname = "${base}_p${pageIdx + 1}_img$count.png"
                        val r = FileWriter.writeBytes(ctx, fname, pngBytes(bmp), directory)
                        outputs.append(saveResult(r, "image $count (page ${pageIdx + 1}, ${bmp.width}x${bmp.height})"))
                        outputs.append('\n')
                    }
                }
            }
        }
        return if (count == 0) {
            "No embedded raster images found in $source. If the visuals are charts/diagrams " +
                "(vector art), use pdf_pages operation='render' to rasterize those pages as PNGs."
        } else {
            "Extracted $count image(s) from $source:\n$outputs"
        }
    }
}

// ---------------------------------------------------------------------
// Tool: pdf_pages
// ---------------------------------------------------------------------

class PdfPagesTool : Tool {
    override val name = "pdf_pages"
    override val description =
        "Page operations on a PDF in Downloads/BabyBot. Operations: " +
            "'extract' saves the selected pages as a NEW pdf (e.g. pull pages 2-4 out of a report); " +
            "'delete' saves a copy WITHOUT the selected pages; " +
            "'rotate' rotates the selected pages by 'degrees' (90/180/270) into a new pdf; " +
            "'render' rasterizes each selected page to a PNG image at 'dpi' (default 150, 300 for print quality) - " +
            "also how to capture vector charts/diagrams as images. " +
            "The source file is never modified - every operation writes new files."

    override val parameters: JsonObject = schema {
        stringParam("source", "The .pdf filename or relative path in Downloads/BabyBot.", required = true)
        stringParam("operation", "One of: extract, delete, rotate, render.", required = true)
        stringParam("pages", "Page selection, 1-based: '2', '1-3', '1-3,7,9-10'.", required = true)
        stringParam("target", "Optional output filename for extract/delete/rotate (defaults to '<source>_<operation>.pdf').", required = false)
        stringParam("degrees", "For rotate: 90, 180 or 270. Default 90.", required = false)
        stringParam("dpi", "For render: output resolution, 36-600. Default 150.", required = false)
        stringParam("directory", "Optional subfolder under Downloads/BabyBot for outputs.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val source = args.stringArg("source") ?: return "ERROR: missing 'source'"
        val op = args.stringArg("operation")?.lowercase() ?: return "ERROR: missing 'operation'"
        val spec = args.stringArg("pages") ?: return "ERROR: missing 'pages'"
        val directory = args.stringArg("directory")?.takeIf { it.isNotBlank() }
        val base = source.substringAfterLast('/').substringBeforeLast('.')

        val (doc, err) = loadPdf(ctx, source)
        if (doc == null) return err ?: "ERROR: couldn't open PDF"

        doc.use { d ->
            val (pages, perr) = parsePageSpec(spec, d.numberOfPages)
            if (pages == null) return perr ?: "ERROR: bad page spec"

            when (op) {
                "extract" -> {
                    val buf = ByteArrayOutputStream()
                    PDDocument().use { out ->
                        for (p in pages) out.importPage(d.getPage(p - 1))
                        out.save(buf)
                    }
                    val target = args.stringArg("target")?.takeIf { it.isNotBlank() }
                        ?: "${base}_pages.pdf"
                    return saveResult(
                        FileWriter.writeBytes(ctx, target, buf.toByteArray(), directory),
                        "Extracted ${pages.size} page(s)"
                    )
                }
                "delete" -> {
                    if (pages.size >= d.numberOfPages) {
                        return "ERROR: that would delete every page. Nothing saved."
                    }
                    // Remove from the highest index down so earlier
                    // removals don't shift the later targets.
                    pages.sortedDescending().forEach { d.removePage(it - 1) }
                    val buf = ByteArrayOutputStream()
                    d.save(buf)
                    val target = args.stringArg("target")?.takeIf { it.isNotBlank() }
                        ?: "${base}_edited.pdf"
                    return saveResult(
                        FileWriter.writeBytes(ctx, target, buf.toByteArray(), directory),
                        "Deleted ${pages.size} page(s), ${d.numberOfPages} remain"
                    )
                }
                "rotate" -> {
                    val deg = args.stringArg("degrees")?.trim()?.toIntOrNull() ?: 90
                    if (deg !in setOf(90, 180, 270)) return "ERROR: degrees must be 90, 180 or 270"
                    for (p in pages) {
                        val page = d.getPage(p - 1)
                        page.rotation = (page.rotation + deg) % 360
                    }
                    val buf = ByteArrayOutputStream()
                    d.save(buf)
                    val target = args.stringArg("target")?.takeIf { it.isNotBlank() }
                        ?: "${base}_rotated.pdf"
                    return saveResult(
                        FileWriter.writeBytes(ctx, target, buf.toByteArray(), directory),
                        "Rotated ${pages.size} page(s) by $deg degrees"
                    )
                }
                "render" -> {
                    val dpi = args.stringArg("dpi")?.trim()?.toFloatOrNull() ?: 150f
                    if (dpi < 36f || dpi > 600f) return "ERROR: dpi must be between 36 and 600"
                    if (pages.size > 20) {
                        return "ERROR: rendering ${pages.size} pages at once risks running out " +
                            "of memory - select at most 20 pages per call."
                    }
                    val renderer = PDFRenderer(d)
                    val outputs = StringBuilder()
                    for (p in pages) {
                        val bmp = renderer.renderImageWithDPI(p - 1, dpi)
                        val r = FileWriter.writeBytes(
                            ctx, "${base}_page$p.png", pngBytes(bmp), directory
                        )
                        outputs.append(saveResult(r, "Page $p (${bmp.width}x${bmp.height})"))
                        outputs.append('\n')
                        bmp.recycle()
                    }
                    return "Rendered ${pages.size} page(s) at ${dpi.toInt()} DPI:\n$outputs"
                }
                else -> return "ERROR: unknown operation '$op' - use extract, delete, rotate or render"
            }
        }
    }
}

// ---------------------------------------------------------------------
// Tool: merge_pdfs
// ---------------------------------------------------------------------

class MergePdfsTool : Tool {
    override val name = "merge_pdfs"
    override val description =
        "Merge two or more PDFs from Downloads/BabyBot into one, in the order given. " +
            "Pass sources as a comma-separated list of filenames. The originals are untouched."

    override val parameters: JsonObject = schema {
        stringParam("sources", "Comma-separated .pdf filenames in merge order, e.g. 'cover.pdf, report.pdf, annex.pdf'.", required = true)
        stringParam("target", "Output filename. Defaults to 'merged.pdf'.", required = false)
        stringParam("directory", "Optional subfolder under Downloads/BabyBot for the output.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val sourcesArg = args.stringArg("sources") ?: return "ERROR: missing 'sources'"
        val names = sourcesArg.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (names.size < 2) return "ERROR: need at least two PDFs to merge"
        val directory = args.stringArg("directory")?.takeIf { it.isNotBlank() }
        val target = args.stringArg("target")?.takeIf { it.isNotBlank() } ?: "merged.pdf"

        val docs = ArrayList<PDDocument>(names.size)
        try {
            var totalPages = 0
            for (n in names) {
                val (doc, err) = loadPdf(ctx, n)
                if (doc == null) return err ?: "ERROR: couldn't open $n"
                docs.add(doc)
                totalPages += doc.numberOfPages
            }
            val buf = ByteArrayOutputStream()
            PDDocument().use { out ->
                for (doc in docs) {
                    for (i in 0 until doc.numberOfPages) {
                        out.importPage(doc.getPage(i))
                    }
                }
                out.save(buf)
            }
            return saveResult(
                FileWriter.writeBytes(ctx, target, buf.toByteArray(), directory),
                "Merged ${names.size} PDFs ($totalPages pages)"
            )
        } finally {
            docs.forEach { runCatching { it.close() } }
        }
    }
}
