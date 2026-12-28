package baby.bot.app.utils.fileformats

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.InputStream
import java.io.OutputStream

/**
 * PDF handler using PdfBox-Android (Tom Roush's port of Apache PDFBox).
 *
 * # Why PdfBox not Android's PdfRenderer
 *
 * PdfRenderer (built into Android) renders PDFs to bitmaps. To get TEXT
 * out, you'd have to OCR each page - slow, lossy, and pointless when
 * the PDF has a real text layer (which 95% of PDFs do; only scanned
 * documents lack one).
 *
 * PdfBox extracts the actual text layer. Fast, accurate, preserves
 * reading order. Apache 2.0 licence (clean for our uses).
 *
 * Cost: ~5MB on the binary. One gradle line. Worth it.
 *
 * # PDFBoxResourceLoader.init()
 *
 * PdfBox needs to load some bundled resources (font metrics, CMaps). On
 * Android it can't find these via the standard classpath, so we have to
 * hand it a Context once at startup. The init() call is idempotent so
 * calling it multiple times is fine. We rely on the Application class
 * (BabyBotApp) calling it before any handler runs.
 *
 * If init() hasn't been called, PdfBox throws a fairly opaque error.
 * We catch and rewrap so the user sees something useful.
 *
 * # Limitations
 *
 * - Scanned PDFs (no text layer) come back empty. We detect this and
 *   return a clear error rather than blank text.
 * - Heavily-laid-out PDFs (academic papers with sidebars, magazines)
 *   sometimes produce out-of-order text. PdfBox does its best with the
 *   PDF coordinate system but it's not magic.
 * - Encrypted/password-protected PDFs are rejected with an error.
 * - Forms aren't filled - PdfBox can read form values but our extractor
 *   only takes the rendered text.
 */
class PdfHandler : FileFormatHandler {

    override val name = "PDF"

    override val extensions: Set<String> = setOf("pdf")

    override val mimeTypes: Set<String> = setOf("application/pdf")

    override fun extract(input: InputStream, fileName: String, maxChars: Int): ExtractResult {
        return try {
            // PDDocument.load reads the entire PDF into memory. For very
            // large PDFs we could use a temp file approach, but for typical
            // chat-attachment sized PDFs (a few MB) this is fine.
            PDDocument.load(input).use { doc ->
                if (doc.isEncrypted) {
                    return ExtractResult.Failure(
                        "$fileName is encrypted - can't read password-protected PDFs."
                    )
                }

                val stripper = PDFTextStripper().apply {
                    // Sort by position so multi-column PDFs read top-to-bottom
                    // within columns rather than mixing across columns.
                    sortByPosition = true
                    // Add page-break markers so the LLM can refer to specific
                    // pages. Otherwise PDFs read as one giant blob of text.
                    pageStart = "\n=== Page %d ===\n".replace("%d", "%s")
                    // Actually the above isn't ideal because PDFTextStripper
                    // doesn't substitute %d. Use the start-page hooks instead
                    // to get proper page numbers - but that's overkill for
                    // today. Strip out the placeholder and just use blank
                    // separation for now.
                    pageStart = "\n\n"
                    pageEnd = ""
                }

                val full = stripper.getText(doc)
                if (full.isBlank()) {
                    return ExtractResult.Failure(
                        "$fileName has no extractable text - it might be a scanned image."
                    )
                }

                val (text, truncated) = if (full.length > maxChars) {
                    full.substring(0, maxChars) to true
                } else {
                    full to false
                }

                ExtractResult.Success(
                    text = text.trim(),
                    truncated = truncated,
                    pageCount = doc.numberOfPages
                )
            }
        } catch (e: NoClassDefFoundError) {
            ExtractResult.Failure(
                "PDF support isn't initialised. Please report this to the developer."
            )
        } catch (e: Exception) {
            ExtractResult.Failure(
                "Couldn't read $fileName: ${e.message ?: "PDF parsing failed"}"
            )
        }
    }

    override fun write(content: WriteContent, output: OutputStream): WriteResult = try {
        // PdfWriter handles word-wrap, page breaks, font fallback for
        // characters outside WinAnsiEncoding. The handler is just the
        // adapter; the real work lives in PdfWriter.writeBasicTextPdf.
        PdfWriter.writeBasicTextPdf(content, output)
        WriteResult.Success
    } catch (e: Exception) {
        WriteResult.Failure("PDF generation failed: ${e.message ?: e.javaClass.simpleName}")
    }

    companion object {
        /**
         * One-shot initialisation. Call this from Application.onCreate()
         * before any PDF reads happen. Safe to call multiple times.
         */
        fun init(ctx: android.content.Context) {
            PDFBoxResourceLoader.init(ctx.applicationContext)
        }
    }
}
