package baby.bot.app.utils.fileformats

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream

/**
 * Microsoft PowerPoint (.pptx) handler.
 *
 * # Format primer
 *
 * .pptx is a ZIP. Slides live in `ppt/slides/slide1.xml`, `slide2.xml`,
 * etc. Inside each slide, text appears in shapes:
 *
 *   <p:sp>                            <!-- shape -->
 *     <p:txBody>                      <!-- text body -->
 *       <a:p>                         <!-- paragraph -->
 *         <a:r>                       <!-- run -->
 *           <a:t>Hello world</a:t>    <!-- actual text -->
 *
 * Note the namespaces switch from 'p:' (presentation) to 'a:' (drawing)
 * once we're inside a text body. We don't bother enforcing this in the
 * parser - we just pull all <t> elements regardless of namespace, because
 * any <t> in a pptx is text we want.
 *
 * # Output shape
 *
 *   === Slide 1 ===
 *   Quarterly Review
 *   Q3 2024
 *
 *   === Slide 2 ===
 *   Revenue grew 15% YoY...
 *
 * Slides separated by their number, paragraphs by newlines. Speaker notes
 * (in `ppt/notesSlides/notesSlide{N}.xml`) are NOT extracted today - rare
 * for the LLM to need them. Add later if users ask.
 *
 * # Slide ordering
 *
 * The pptx spec orders slides via `ppt/_rels/presentation.xml.rels` and
 * `ppt/presentation.xml` rather than file naming. In practice though,
 * tools always name them slide1, slide2, etc in order. We use that
 * convention - sort entries by their numeric suffix and iterate. This is
 * 99% reliable; for the rare edge case the user gets slides in the wrong
 * order, which is recoverable.
 */
class PptxHandler : FileFormatHandler {

    override val name = "PowerPoint presentation"

    override val extensions: Set<String> = setOf("pptx")

    override val mimeTypes: Set<String> = setOf(
        "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    )

    override fun extract(input: InputStream, fileName: String, maxChars: Int): ExtractResult {
        return try {
            val slideXmls = readSlideXmls(input)
            if (slideXmls.isEmpty()) {
                return ExtractResult.Failure(
                    "$fileName has no slides or isn't a valid .pptx."
                )
            }

            val out = StringBuilder()
            var truncated = false

            for ((index, xmlBytes) in slideXmls.withIndex()) {
                if (out.length >= maxChars) {
                    truncated = true
                    break
                }
                if (out.isNotEmpty()) appendIfRoom(out, "\n\n", maxChars)
                appendIfRoom(out, "=== Slide ${index + 1} ===\n", maxChars)
                val slideTrunc = parseSlideXml(xmlBytes, out, maxChars)
                if (slideTrunc) {
                    truncated = true
                    break
                }
            }

            val text = out.toString().trim()
            if (text.isEmpty()) {
                ExtractResult.Failure("$fileName has no readable text content.")
            } else {
                ExtractResult.Success(
                    text = text,
                    truncated = truncated,
                    pageCount = slideXmls.size
                )
            }
        } catch (e: Exception) {
            ExtractResult.Failure("Couldn't read $fileName: ${e.message ?: "unknown error"}")
        }
    }

    override fun write(content: WriteContent, output: OutputStream): WriteResult =
        WriteResult.Unsupported(
            "Writing .pptx files isn't supported yet."
        )

    /**
     * Walk the zip, collecting bytes for every `ppt/slides/slide*.xml`
     * entry. Sort by slide number to recover presentation order. Returns
     * an empty list if no slide entries found.
     *
     * Why we sort: zip entries aren't required to be in any particular
     * order. We've seen pptx files in the wild with slide entries
     * interleaved with theme/master files in arbitrary order.
     */
    private fun readSlideXmls(input: InputStream): List<ByteArray> {
        // Map of slide number -> xml bytes, then we sort by key.
        val slides = mutableMapOf<Int, ByteArray>()
        val pattern = Regex("""ppt/slides/slide(\d+)\.xml""")

        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val match = pattern.matchEntire(entry.name)
                if (match != null) {
                    val n = match.groupValues[1].toInt()
                    slides[n] = zip.readBytes()
                }
                entry = zip.nextEntry
            }
        }
        return slides.toSortedMap().values.toList()
    }

    /**
     * Parse a single slide's XML, appending all <t> text runs to `out`.
     * Adds newlines at paragraph (<a:p>) boundaries.
     *
     * Returns true if we stopped early due to maxChars.
     */
    private fun parseSlideXml(xml: ByteArray, out: StringBuilder, maxChars: Int): Boolean {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }
        val parser = factory.newPullParser()
        parser.setInput(xml.inputStream(), "UTF-8")

        var inText = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (out.length >= maxChars) return true

            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "t") inText = true
                }
                XmlPullParser.TEXT -> {
                    if (inText) {
                        val txt = parser.text ?: ""
                        val room = maxChars - out.length
                        if (txt.length > room) {
                            out.append(txt, 0, room)
                            return true
                        }
                        out.append(txt)
                    }
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "t" -> inText = false
                    "p" -> appendIfRoom(out, "\n", maxChars)
                    "br" -> appendIfRoom(out, "\n", maxChars)
                }
            }
        }
        return false
    }

    private fun appendIfRoom(sb: StringBuilder, s: String, maxChars: Int) {
        if (sb.length + s.length <= maxChars) sb.append(s)
    }
}
