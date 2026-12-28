package baby.bot.app.utils.fileformats

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.OutputStream

/**
 * Generates a basic text-content PDF from a [WriteContent].
 *
 * # Layout
 *
 * - A4 page (595 x 842 pt, ISO standard)
 * - 50pt margins all sides → 495pt usable width, 742pt usable height
 * - Helvetica 11pt body, 14pt bold title (if title set)
 * - 14pt line height → ~52 lines per page
 * - Word-wrap on whitespace
 * - Auto page-break when current Y goes below the bottom margin
 *
 * # Why Helvetica
 *
 * It's one of the 14 "Standard 14" fonts that every PDF reader has built-
 * in. Using it means the output PDF has zero embedded font data - smaller
 * file, no font-licensing concerns, renders identically everywhere.
 *
 * # Why not Markdown/HTML rendering
 *
 * Tempting but not in scope today. PdfBox doesn't have a built-in
 * markdown renderer; we'd need an HTML→PDF library (Flying Saucer,
 * iText XHTML) or to write our own line-by-line formatter for headers/
 * lists/tables. For "save my edited bank statement as PDF" or "save
 * these notes" we just need the text to come out readable. We can add
 * a richer pipeline later if users ask for "save with formatting".
 *
 * # Long-word handling
 *
 * If a single word is wider than the page width (e.g. a 200-char URL),
 * we hard-break it at character boundaries rather than overflowing the
 * margin. Ugly but at least the content stays on the page.
 */
internal object PdfWriter {

    private const val PAGE_MARGIN_LEFT = 50f
    private const val PAGE_MARGIN_RIGHT = 50f
    private const val PAGE_MARGIN_TOP = 50f
    private const val PAGE_MARGIN_BOTTOM = 50f

    private const val BODY_FONT_SIZE = 11f
    private const val TITLE_FONT_SIZE = 16f
    private const val LINE_HEIGHT = 14f
    private const val TITLE_LINE_HEIGHT = 22f

    fun writeBasicTextPdf(content: WriteContent, output: OutputStream) {
        val doc = PDDocument()
        try {
            val pageSize = PDRectangle.A4
            val maxX = pageSize.width - PAGE_MARGIN_RIGHT
            val minX = PAGE_MARGIN_LEFT
            val maxY = pageSize.height - PAGE_MARGIN_TOP
            val minY = PAGE_MARGIN_BOTTOM

            val bodyFont: PDFont = PDType1Font.HELVETICA
            val titleFont: PDFont = PDType1Font.HELVETICA_BOLD
            val usableWidth = maxX - minX

            // Mutable state shared across pages: current page, content stream,
            // current Y position. wrapped in a small helper class for clarity.
            val ctx = WriterCtx(doc, pageSize, maxY)

            // Title first, if present.
            content.title?.takeIf { it.isNotBlank() }?.let { title ->
                ctx.ensureRoom(TITLE_LINE_HEIGHT, minY)
                ctx.beginText(titleFont, TITLE_FONT_SIZE, minX, ctx.y)
                ctx.showText(title.take(200))  // hard-cap absurd titles
                ctx.endText()
                ctx.y -= TITLE_LINE_HEIGHT
                // Blank line of separation between title and body
                ctx.y -= LINE_HEIGHT
            }

            // Body: process paragraph-by-paragraph (split on blank lines),
            // each paragraph word-wrapped to page width.
            val paragraphs = content.text.split(Regex("\\n\\s*\\n"))
            for ((paraIndex, paragraph) in paragraphs.withIndex()) {
                // Each line within a paragraph respects newlines (so the
                // user's intentional line breaks survive) but each line is
                // word-wrapped if too wide.
                val lines = paragraph.split('\n')
                for (line in lines) {
                    val wrapped = wordWrap(line, bodyFont, BODY_FONT_SIZE, usableWidth)
                    for (wrappedLine in wrapped) {
                        ctx.ensureRoom(LINE_HEIGHT, minY)
                        ctx.beginText(bodyFont, BODY_FONT_SIZE, minX, ctx.y)
                        // showText fails on certain control chars / non-WinAnsi
                        // chars. Sanitise to keep PdfBox happy.
                        ctx.showText(sanitiseForWinAnsi(wrappedLine))
                        ctx.endText()
                        ctx.y -= LINE_HEIGHT
                    }
                }
                // Inter-paragraph spacing: skip a line, except after last.
                if (paraIndex < paragraphs.size - 1) {
                    ctx.y -= LINE_HEIGHT
                }
            }

            ctx.finalize()
            doc.save(output)
        } finally {
            doc.close()
        }
    }

    /**
     * Word-wrap `text` to lines that fit within `maxWidth` points using
     * the metrics of `font` at `fontSize`. Splits on whitespace; words
     * longer than maxWidth are hard-split at character boundaries so
     * they don't overflow.
     */
    private fun wordWrap(text: String, font: PDFont, fontSize: Float, maxWidth: Float): List<String> {
        if (text.isEmpty()) return listOf("")
        val words = text.split(Regex("\\s+"))
        val out = mutableListOf<String>()
        val currentLine = StringBuilder()

        for (word in words) {
            if (word.isEmpty()) continue
            val candidate = if (currentLine.isEmpty()) word else "${currentLine} $word"
            val width = stringWidth(candidate, font, fontSize)
            if (width <= maxWidth) {
                currentLine.clear()
                currentLine.append(candidate)
            } else {
                // Doesn't fit. Flush current line if non-empty, then handle
                // the new word. If THE WORD ITSELF is too wide, hard-split.
                if (currentLine.isNotEmpty()) {
                    out.add(currentLine.toString())
                    currentLine.clear()
                }
                if (stringWidth(word, font, fontSize) <= maxWidth) {
                    currentLine.append(word)
                } else {
                    out.addAll(hardSplit(word, font, fontSize, maxWidth))
                }
            }
        }
        if (currentLine.isNotEmpty()) out.add(currentLine.toString())
        if (out.isEmpty()) out.add("")
        return out
    }

    /**
     * Split a word that's wider than the page into character-bounded
     * chunks. Worst case for ridiculous long URLs / hex blobs.
     */
    private fun hardSplit(word: String, font: PDFont, fontSize: Float, maxWidth: Float): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in word) {
            current.append(ch)
            if (stringWidth(current.toString(), font, fontSize) > maxWidth) {
                // Back off the last char and flush.
                current.deleteCharAt(current.length - 1)
                out.add(current.toString())
                current.clear()
                current.append(ch)
            }
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out
    }

    /**
     * Compute string width in points. PdfBox returns it in 1/1000 of an
     * em-unit; we scale to point units by * fontSize / 1000.
     */
    private fun stringWidth(s: String, font: PDFont, fontSize: Float): Float {
        return try {
            font.getStringWidth(s) / 1000f * fontSize
        } catch (_: Exception) {
            // If a char isn't in the font's encoding, pretend it's
            // average-width. Better than crashing the whole write.
            s.length * fontSize * 0.5f
        }
    }

    /**
     * Replace characters that PDType1Font.HELVETICA's WinAnsiEncoding
     * can't represent (smart quotes, em-dashes, emoji) with ASCII fall-
     * backs. Without this, showText throws IllegalArgumentException and
     * the entire write fails.
     *
     * Not exhaustive - just the common offenders that come up in chat
     * output. For full Unicode we'd need to embed a TrueType font
     * (significant size cost).
     */
    private fun sanitiseForWinAnsi(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val mapped = when (ch.code) {
                // Smart quotes -> straight quotes
                0x2018, 0x2019, 0x201A, 0x201B -> '\''
                0x201C, 0x201D, 0x201E, 0x201F -> '"'
                // Various dashes -> hyphen
                0x2010, 0x2011, 0x2012, 0x2013, 0x2014, 0x2015 -> '-'
                // Bullet -> asterisk
                0x2022, 0x2023, 0x25E6 -> '*'
                // Ellipsis -> three dots... but as one char ellipsis it
                // is in WinAnsi (0x85). Leave it alone if so.
                0x2026 -> {
                    // U+2026 not in WinAnsi - replace with three dots
                    sb.append("...")
                    continue
                }
                // Non-breaking space -> regular space
                0x00A0 -> ' '
                else -> {
                    // Allow ASCII + Latin-1 Supplement (most of WinAnsi).
                    // Anything beyond that we replace with '?'.
                    if (ch.code in 0x20..0x7E || ch.code in 0xA0..0xFF) ch
                    else if (ch == '\t') ' '  // tab → space
                    else '?'
                }
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    /**
     * Holds mutable rendering state across pages.
     */
    private class WriterCtx(
        private val doc: PDDocument,
        private val pageSize: PDRectangle,
        private val pageTopY: Float
    ) {
        var y: Float = pageTopY
        private var contentStream: PDPageContentStream? = null
        private var currentPage: PDPage? = null

        init {
            startNewPage()
        }

        fun beginText(font: PDFont, fontSize: Float, x: Float, baselineY: Float) {
            val cs = contentStream ?: return
            cs.beginText()
            cs.setFont(font, fontSize)
            cs.newLineAtOffset(x, baselineY)
        }

        fun showText(s: String) {
            contentStream?.showText(s)
        }

        fun endText() {
            contentStream?.endText()
        }

        /**
         * Ensure there's at least `lineHeight` worth of room on the
         * current page. If not, finish this page and start a fresh one.
         */
        fun ensureRoom(lineHeight: Float, bottomMargin: Float) {
            if (y - lineHeight < bottomMargin) {
                startNewPage()
            }
        }

        fun finalize() {
            contentStream?.close()
            contentStream = null
        }

        private fun startNewPage() {
            // Close previous page's content stream if any
            contentStream?.close()
            val page = PDPage(pageSize)
            doc.addPage(page)
            currentPage = page
            contentStream = PDPageContentStream(doc, page)
            y = pageTopY
        }
    }
}
