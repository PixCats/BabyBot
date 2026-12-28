package baby.bot.app.utils.fileformats

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Microsoft Word (.docx) handler.
 *
 * # Format primer
 *
 * A .docx file is a ZIP archive containing several XML parts. We care about
 * one: `word/document.xml`. Inside, the structure is:
 *
 *   <w:document>
 *     <w:body>
 *       <w:p>                          <!-- paragraph -->
 *         <w:r>                        <!-- run (style boundary) -->
 *           <w:t>Hello</w:t>           <!-- text -->
 *         </w:r>
 *         <w:r>
 *           <w:t> world</w:t>
 *         </w:r>
 *       </w:p>
 *       <w:tbl>                        <!-- table -->
 *         <w:tr>                       <!-- row -->
 *           <w:tc>                     <!-- cell -->
 *             <w:p>...                 <!-- paragraphs nested inside cells -->
 *
 * Strategy: walk the parser, accumulating text from <w:t> elements. Insert
 * a newline after every closing </w:p>. For tables, prepend a tab between
 * cells. This gives us readable plain text without trying to preserve full
 * formatting (which the LLM doesn't need anyway).
 *
 * # Why XmlPullParser, not DOM
 *
 * DOM loads the whole document tree into memory. For a 50-page report
 * that's wasteful. XmlPullParser is event-based - we walk elements one at
 * a time and just emit text. Memory stays flat regardless of doc size.
 *
 * # Why we don't use POI
 *
 * Honest answer: POI on Android is a bigger integration than we need
 * today. ~150 lines of pull-parser code gets us text extraction that's
 * good enough for "summarise this document" / "what does this say".
 * If we add formatted writing later, that's where POI starts paying for
 * its weight.
 *
 * # Limitations
 *
 * - Headers/footers in `word/header*.xml` / `word/footer*.xml` are NOT
 *   extracted. They're rarely critical. Add later if needed.
 * - Comments in `word/comments.xml` likewise skipped.
 * - Tracked changes appear as their final accepted text (we read <w:t>
 *   regardless of whether it's inside a <w:ins> or <w:del>); this is
 *   good enough for "what does this doc say".
 */
class DocxHandler : FileFormatHandler {

    override val name = "Word document"

    override val extensions: Set<String> = setOf("docx")

    override val mimeTypes: Set<String> = setOf(
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    )

    override fun extract(input: InputStream, fileName: String, maxChars: Int): ExtractResult {
        return try {
            val documentXml = readZipEntry(input, "word/document.xml")
                ?: return ExtractResult.Failure(
                    "$fileName doesn't look like a valid .docx (missing word/document.xml)"
                )

            val (text, truncated) = parseDocumentXml(documentXml, maxChars)
            if (text.isBlank()) {
                ExtractResult.Failure("$fileName has no readable text content.")
            } else {
                ExtractResult.Success(text = text, truncated = truncated)
            }
        } catch (e: Exception) {
            ExtractResult.Failure("Couldn't read $fileName: ${e.message ?: "unknown error"}")
        }
    }

    override fun write(content: WriteContent, output: OutputStream): WriteResult =
        try {
            // Produce a Word-Mobile-compatible .docx by packing the nine
            // OOXML parts Word's parser expects: content types, the two
            // rels files, word/document.xml, and the four ancillary parts
            // (styles/settings/fontTable/docProps) that Word Mobile checks
            // even when they hold nothing but stubs.
            //
            // History: the earlier four-part scaffolding (content types,
            // two rels, document.xml) opened cleanly in LibreOffice,
            // Google Docs, and validated against python-docx / lxml - but
            // Word Mobile refused it as "corrupt". Cross-referencing
            // against a docx that Word Mobile DID open showed those four
            // ancillary parts present. Adding them here fixed the reject,
            // confirmed on-device. The parts themselves are tiny stubs
            // (Normal style, default tab stop, one font entry, empty
            // metadata) - all the ~1KB of overhead the fix costs.
            ZipOutputStream(output).use { zout ->
                fun put(name: String, body: String) {
                    zout.putNextEntry(ZipEntry(name))
                    zout.write(body.toByteArray(Charsets.UTF_8))
                    zout.closeEntry()
                }
                put("[Content_Types].xml", DOCX_CONTENT_TYPES)
                put("_rels/.rels", DOCX_ROOT_RELS)
                put("word/_rels/document.xml.rels", DOCX_DOC_RELS)
                put("word/document.xml", buildDocxDocument(content.text))
                put("word/styles.xml", DOCX_STYLES)
                put("word/settings.xml", DOCX_SETTINGS)
                put("word/fontTable.xml", DOCX_FONT_TABLE)
                put("docProps/core.xml", DOCX_CORE_PROPS)
                put("docProps/app.xml", DOCX_APP_PROPS)
            }
            WriteResult.Success
        } catch (e: Exception) {
            WriteResult.Failure("DOCX generation failed: ${e.message ?: e.javaClass.simpleName}")
        }

    /**
     * Parse the document.xml content into readable text.
     *
     * State machine:
     *  - On <w:t> we start capturing characters
     *  - On </w:t> we flush captured chars to the output
     *  - On </w:p> we append a newline (paragraph boundary)
     *  - On </w:tc> we append a tab (cell boundary inside a table)
     *  - On </w:tr> we append a newline (row boundary)
     *
     * We bail on the next <w:t> close if our output has reached maxChars,
     * setting truncated=true. We don't bail mid-element to keep the output
     * well-formed.
     */
    private fun parseDocumentXml(xml: ByteArray, maxChars: Int): Pair<String, Boolean> {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val parser = factory.newPullParser()
        parser.setInput(xml.inputStream(), "UTF-8")

        val out = StringBuilder()
        var inTextElement = false
        var truncated = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            // Stop pulling new content if we've hit the cap; let the loop
            // unwind naturally to avoid mid-tag corruption.
            if (out.length >= maxChars && !truncated) {
                truncated = true
                break
            }

            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "t" && isWordNamespace(parser.namespace)) {
                        inTextElement = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inTextElement) {
                        val txt = parser.text ?: ""
                        // Don't pad past maxChars - truncate the text we
                        // emit if it would overflow.
                        val room = maxChars - out.length
                        if (txt.length > room) {
                            out.append(txt, 0, room)
                            truncated = true
                        } else {
                            out.append(txt)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (isWordNamespace(parser.namespace)) {
                        when (parser.name) {
                            "t" -> inTextElement = false
                            "p" -> appendIfRoom(out, "\n", maxChars)
                            "tc" -> appendIfRoom(out, "\t", maxChars)
                            "tr" -> appendIfRoom(out, "\n", maxChars)
                            "br" -> appendIfRoom(out, "\n", maxChars)
                        }
                    }
                }
            }
        }

        // Squash multiple consecutive blank lines - paragraph breaks plus
        // table rows often produce them and they make the LLM context noisy.
        val cleaned = out.toString().replace(Regex("\\n{3,}"), "\n\n").trim()
        return cleaned to truncated
    }

    private fun appendIfRoom(sb: StringBuilder, s: String, maxChars: Int) {
        if (sb.length + s.length <= maxChars) sb.append(s)
    }

    /**
     * The Word XML namespace. The 'w' prefix used in DOCX maps to:
     *   http://schemas.openxmlformats.org/wordprocessingml/2006/main
     * We check this explicitly because <t> alone could appear in other
     * namespaces (e.g. drawing tables, math) and we don't want those.
     */
    private fun isWordNamespace(ns: String?): Boolean {
        return ns == "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    }

    /**
     * Pull a single named entry out of a ZIP stream. Returns null if the
     * entry isn't found. Reads the entry fully into memory - DOCX files
     * are typically <10MB and we only do this for one entry.
     */
    private fun readZipEntry(input: InputStream, entryName: String): ByteArray? {
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == entryName) {
                    return zip.readBytes()
                }
                entry = zip.nextEntry
            }
        }
        return null
    }


    // ------------------------------------------------------------------
    // OOXML scaffolding for write()
    // ------------------------------------------------------------------

    /**
     * The OOXML skeleton parts every .docx we produce needs. Hoisted into
     * a companion object because Kotlin requires `const val` to live at
     * top-level, in objects, or in companion objects - not in class body.
     *
     * The four ancillary parts (styles / settings / fontTable / docProps)
     * carry no user content - they exist because Word Mobile refuses to
     * open documents that omit them, even though the OOXML spec technically
     * doesn't require them. Each is the smallest stub that still parses:
     * one default style, one default tab stop, one Calibri font, and
     * placeholder metadata.
     */
    private companion object {
        const val DOCX_CONTENT_TYPES =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
<Override PartName="/word/settings.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml"/>
<Override PartName="/word/fontTable.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.fontTable+xml"/>
<Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>
<Override PartName="/docProps/app.xml" ContentType="application/vnd.openxmlformats-officedocument.extended-properties+xml"/>
</Types>"""

        // Root rels now advertises the two docProps parts alongside the
        // main document. Without these Relationship entries Word Mobile
        // parses the docProps files as orphan parts and rejects the doc.
        const val DOCX_ROOT_RELS =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>
<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties" Target="docProps/app.xml"/>
</Relationships>"""

        // Document rels declares the three word/ ancillary parts. rIds
        // here are LOCAL to this rels file; they don't collide with the
        // root rels' rIds.
        const val DOCX_DOC_RELS =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/settings" Target="settings.xml"/>
<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/fontTable" Target="fontTable.xml"/>
</Relationships>"""

        // Minimum viable styles.xml: docDefaults (font/size/language) and
        // a single "Normal" default paragraph style. Word Mobile requires
        // at least the Normal style to exist before it will render body
        // text; anything more is optional. Calibri 11pt en-GB matches the
        // Word Mobile default so opened files look native.
        const val DOCX_STYLES =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:docDefaults>
<w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Calibri"/><w:sz w:val="22"/><w:szCs w:val="22"/><w:lang w:val="en-GB" w:eastAsia="en-GB" w:bidi="ar-SA"/></w:rPr></w:rPrDefault>
<w:pPrDefault><w:pPr><w:spacing w:after="160" w:line="259" w:lineRule="auto"/></w:pPr></w:pPrDefault>
</w:docDefaults>
<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style>
</w:styles>"""

        // Settings.xml stub. compatSetting val=15 declares "Word 2013+
        // rendering mode" - the same default modern Word uses.
        const val DOCX_SETTINGS =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:settings xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:defaultTabStop w:val="720"/>
<w:compat><w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="15"/></w:compat>
</w:settings>"""

        // FontTable.xml stub. One entry (Calibri) is enough to satisfy
        // Word Mobile's part-existence check; it falls back to system
        // fonts for anything actually rendered.
        const val DOCX_FONT_TABLE =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:fonts xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:font w:name="Calibri"><w:panose1 w:val="020F0502020204030204"/><w:charset w:val="00"/><w:family w:val="swiss"/><w:pitch w:val="variable"/></w:font>
</w:fonts>"""

        // docProps/core.xml stub. Dates are fixed placeholders rather
        // than System.currentTimeMillis so the byte output is
        // deterministic - useful for tests. Word doesn't display these
        // to the user in the reader view; they only show up in File →
        // Info if the user goes looking.
        const val DOCX_CORE_PROPS =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
<dc:creator>BabyBot</dc:creator>
<cp:lastModifiedBy>BabyBot</cp:lastModifiedBy>
<dcterms:created xsi:type="dcterms:W3CDTF">2026-01-01T00:00:00Z</dcterms:created>
<dcterms:modified xsi:type="dcterms:W3CDTF">2026-01-01T00:00:00Z</dcterms:modified>
</cp:coreProperties>"""

        // docProps/app.xml stub. Just the application name; everything
        // else Word Mobile invents at open time.
        const val DOCX_APP_PROPS =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/extended-properties" xmlns:vt="http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes">
<Application>BabyBot</Application>
</Properties>"""
    }

    /**
     * Build word/document.xml from plain text. Each line becomes a paragraph
     * (<w:p><w:r><w:t>...</w:t></w:r></w:p>). Blank lines become empty
     * paragraphs (visual spacing). XML special chars are escaped.
     *
     * # Word Desktop compat notes
     *
     * The <w:body> ends with a <w:sectPr> block declaring page size and
     * margins. Microsoft Word Desktop treats a body with no section
     * properties as corrupt and refuses to open the file (or offers
     * recovery, which annoys users). LibreOffice and Google Docs are
     * lenient and synthesise a default section in memory - that's why
     * the earlier minimal-scaffolding version opened everywhere EXCEPT
     * Word. A4 page size (11906x16838 twentieths of a point = 210x297mm)
     * with 1-inch margins is the safe default. Letter-sized locales still
     * see the content fine; they just adjust page size on first save.
     *
     * The xmlns:r declaration on <w:document> is unused today (no
     * relationships from document.xml), but Word's parser expects it in
     * documents authored by anything modern and warns without it. Cheap
     * to include, no downside.
     */
    private fun buildDocxDocument(text: String): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><w:body>""")
        for (rawLine in text.split('\n')) {
            // Preserve runs of spaces (xml:space="preserve") so indentation
            // in code or addresses survives the trip.
            if (rawLine.isEmpty()) {
                sb.append("<w:p/>")
            } else {
                sb.append("<w:p><w:r><w:t xml:space=\"preserve\">")
                sb.append(escapeXml(rawLine))
                sb.append("</w:t></w:r></w:p>")
            }
        }
        // Required by Word Desktop - see docstring above.
        sb.append("<w:sectPr>")
        sb.append("<w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
        sb.append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/>")
        sb.append("<w:cols w:space=\"720\"/>")
        sb.append("<w:docGrid w:linePitch=\"360\"/>")
        sb.append("</w:sectPr>")
        sb.append("</w:body></w:document>")
        return sb.toString()
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

}
