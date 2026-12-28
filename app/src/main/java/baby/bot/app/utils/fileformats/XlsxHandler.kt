package baby.bot.app.utils.fileformats

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Microsoft Excel (.xlsx) handler.
 *
 * # Format primer
 *
 * An .xlsx file is a ZIP. Relevant parts:
 *  - `xl/sharedStrings.xml` - a deduplicated string table. Most string
 *    cells reference an index into here rather than embedding the string.
 *  - `xl/workbook.xml` - lists sheets in order, with their display names
 *    and rId references.
 *  - `xl/worksheets/sheet1.xml`, `sheet2.xml`, etc - the actual cell data.
 *  - `xl/_rels/workbook.xml.rels` - maps rIds to file paths.
 *
 * # Strategy
 *
 * Single-pass over the zip is awkward because shared strings might not
 * come first in the zip order. We do a two-pass approach:
 *
 *  1. Read all relevant entries into memory (small overhead, files are
 *     usually <20MB even for big spreadsheets).
 *  2. Parse sharedStrings.xml first if present.
 *  3. Parse workbook.xml to get sheet names + order.
 *  4. For each sheet, parse its XML and emit rows as TSV.
 *
 * # Output shape for the LLM
 *
 *   === Sheet: Q3 Sales ===
 *   Region\tQuarter\tRevenue
 *   North\tQ3\t125000
 *   South\tQ3\t98500
 *
 *   === Sheet: Customers ===
 *   ...
 *
 * Tab-separated because cells can contain commas. The LLM handles this
 * fine - tables in TSV are clearer than CSV with quoting.
 *
 * # Cell types we handle
 *
 * - Inline string (`t="inlineStr"`): text inside <is><t>...
 * - Shared string (`t="s"`): <v> contains an integer index into the SST
 * - Number (no t= or `t="n"`): <v> contains the number as text
 * - Boolean (`t="b"`): <v> is "0" or "1", we render as "false"/"true"
 * - Error (`t="e"`): <v> is like "#DIV/0!", we render as-is
 * - Formula cells: we read the cached <v> value, ignore the <f> formula
 *
 * # Limitations
 *
 * - No date detection. Dates in Excel are stored as numeric serials and
 *   the date type is in a separate styles.xml. We render them as numbers.
 *   The LLM is generally able to figure out dates from context.
 * - No empty row collapsing - very tall sparse sheets produce many blank
 *   lines. Acceptable for now.
 */
class XlsxHandler : FileFormatHandler {

    override val name = "Excel spreadsheet"

    override val extensions: Set<String> = setOf("xlsx")

    override val mimeTypes: Set<String> = setOf(
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    )

    override fun extract(input: InputStream, fileName: String, maxChars: Int): ExtractResult {
        return try {
            val zipEntries = readAllZipEntries(input)

            val sst = zipEntries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) }
                ?: emptyList()

            val workbookXml = zipEntries["xl/workbook.xml"]
                ?: return ExtractResult.Failure(
                    "$fileName doesn't look like a valid .xlsx (missing xl/workbook.xml)"
                )

            val sheets = parseWorkbookSheets(workbookXml)

            val out = StringBuilder()
            var truncated = false
            var sheetCount = 0

            for ((sheetName, sheetPath) in sheets) {
                if (out.length >= maxChars) {
                    truncated = true
                    break
                }
                val sheetXml = zipEntries[sheetPath] ?: continue
                sheetCount++

                if (out.isNotEmpty()) appendIfRoom(out, "\n\n", maxChars)
                appendIfRoom(out, "=== Sheet: $sheetName ===\n", maxChars)

                val sheetTrunc = parseSheetXml(sheetXml, sst, out, maxChars)
                if (sheetTrunc) {
                    truncated = true
                    break
                }
            }

            val text = out.toString().trim()
            if (text.isEmpty()) {
                ExtractResult.Failure("$fileName has no readable cell data.")
            } else {
                ExtractResult.Success(
                    text = text,
                    truncated = truncated,
                    pageCount = sheetCount
                )
            }
        } catch (e: Exception) {
            ExtractResult.Failure("Couldn't read $fileName: ${e.message ?: "unknown error"}")
        }
    }

    override fun write(content: WriteContent, output: OutputStream): WriteResult =
        try {
            // Produce a minimal valid .xlsx. Cells are inlineStr (no shared
            // string table needed for the simple case). Rows are split on \n,
            // columns on comma (CSV semantics; users wanting commas inside
            // cells should use .csv via writeText instead - .xlsx is for when
            // they specifically want an Excel file).
            ZipOutputStream(output).use { zout ->
                fun put(name: String, body: String) {
                    zout.putNextEntry(ZipEntry(name))
                    zout.write(body.toByteArray(Charsets.UTF_8))
                    zout.closeEntry()
                }
                put("[Content_Types].xml", XLSX_CONTENT_TYPES)
                put("_rels/.rels", XLSX_ROOT_RELS)
                put("xl/_rels/workbook.xml.rels", XLSX_WB_RELS)
                put("xl/workbook.xml", XLSX_WORKBOOK)
                put("xl/worksheets/sheet1.xml", buildXlsxSheet(content.text))
            }
            WriteResult.Success
        } catch (e: Exception) {
            WriteResult.Failure("XLSX generation failed: ${e.message ?: e.javaClass.simpleName}")
        }

    /**
     * Read entire zip into a name -> bytes map. Inefficient memory-wise but
     * trivial code; XLSX parsing has cross-file dependencies (sheets ref
     * shared strings) that make streaming awkward.
     */
    private fun readAllZipEntries(input: InputStream): Map<String, ByteArray> {
        val out = mutableMapOf<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    out[entry.name] = zip.readBytes()
                }
                entry = zip.nextEntry
            }
        }
        return out
    }

    /**
     * Shared strings table. Each <si> element has either:
     *   <t>simple text</t>
     * or for rich text:
     *   <r><t>part1</t></r><r><t>part2</t></r>
     * We concatenate all <t> text inside each <si>.
     */
    private fun parseSharedStrings(xml: ByteArray): List<String> {
        val parser = newParser(xml)
        val out = mutableListOf<String>()
        var current: StringBuilder? = null
        var inText = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> current = StringBuilder()
                    "t" -> inText = true
                }
                XmlPullParser.TEXT -> if (inText && current != null) {
                    current.append(parser.text ?: "")
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "t" -> inText = false
                    "si" -> {
                        out.add(current?.toString() ?: "")
                        current = null
                    }
                }
            }
        }
        return out
    }

    /**
     * Parse workbook.xml to get an ordered list of (display name, sheet xml path).
     * The path is conventionally `xl/worksheets/sheet{N}.xml` where N is the
     * sheet index. We use sheetId as a proxy for that index - works for
     * standard files. Could be more rigorous by parsing _rels but the
     * common case covers 99% of files.
     */
    private fun parseWorkbookSheets(xml: ByteArray): List<Pair<String, String>> {
        val parser = newParser(xml)
        val sheets = mutableListOf<Pair<String, String>>()
        var index = 1

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "sheet") {
                val name = parser.getAttributeValue(null, "name") ?: "Sheet$index"
                val path = "xl/worksheets/sheet$index.xml"
                sheets.add(name to path)
                index++
            }
        }
        return sheets
    }

    /**
     * Parse a single sheet, emitting cells as TSV rows. Returns true if
     * we stopped early due to maxChars.
     *
     * Cell structure:
     *   <c r="A1" t="s">     <!-- A1, type=shared-string -->
     *     <v>42</v>           <!-- index 42 in the SST -->
     *   </c>
     *   <c r="B1">           <!-- no t means numeric -->
     *     <v>3.14</v>
     *   </c>
     */
    private fun parseSheetXml(
        xml: ByteArray,
        sst: List<String>,
        out: StringBuilder,
        maxChars: Int
    ): Boolean {
        val parser = newParser(xml)

        var rowNeedsNewline = false
        var firstCellInRow = true

        var inCell = false
        var cellType: String? = null
        var inValue = false
        var valueBuilder: StringBuilder? = null

        var inIs = false  // inline-string container
        var inIsText = false
        var isTextBuilder: StringBuilder? = null

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (out.length >= maxChars) return true

            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        if (rowNeedsNewline) appendIfRoom(out, "\n", maxChars)
                        rowNeedsNewline = true
                        firstCellInRow = true
                    }
                    "c" -> {
                        inCell = true
                        cellType = parser.getAttributeValue(null, "t")
                    }
                    "v" -> if (inCell) {
                        inValue = true
                        valueBuilder = StringBuilder()
                    }
                    "is" -> if (inCell) {
                        inIs = true
                        isTextBuilder = StringBuilder()
                    }
                    "t" -> if (inIs) inIsText = true
                }
                XmlPullParser.TEXT -> {
                    if (inValue) valueBuilder?.append(parser.text ?: "")
                    if (inIsText) isTextBuilder?.append(parser.text ?: "")
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "v" -> inValue = false
                    "t" -> inIsText = false
                    "is" -> inIs = false
                    "c" -> {
                        // Resolve the cell's display value
                        val raw = valueBuilder?.toString() ?: isTextBuilder?.toString() ?: ""
                        val display = when (cellType) {
                            "s" -> raw.toIntOrNull()?.let { sst.getOrNull(it) } ?: ""
                            "b" -> if (raw == "1") "true" else "false"
                            "inlineStr" -> isTextBuilder?.toString() ?: ""
                            else -> raw  // number, error, default
                        }
                        if (!firstCellInRow) appendIfRoom(out, "\t", maxChars)
                        appendIfRoom(out, display, maxChars)
                        firstCellInRow = false

                        inCell = false
                        cellType = null
                        valueBuilder = null
                        isTextBuilder = null
                    }
                }
            }
        }
        return false
    }

    private fun newParser(xml: ByteArray): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false  // XLSX has many ns prefixes; ignore for our purposes
        }
        return factory.newPullParser().apply {
            setInput(xml.inputStream(), "UTF-8")
        }
    }

    private fun appendIfRoom(sb: StringBuilder, s: String, maxChars: Int) {
        if (sb.length + s.length <= maxChars) sb.append(s)
    }


    // ------------------------------------------------------------------
    // OOXML scaffolding for write()
    // ------------------------------------------------------------------

    /**
     * The four skeleton XML files that every .xlsx needs (content types,
     * root rels, workbook rels, workbook). Hoisted into a companion
     * object because Kotlin requires `const val` to live at top-level,
     * in objects, or in companion objects - not in class body.
     */
    private companion object {
        const val XLSX_CONTENT_TYPES =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>"""

        const val XLSX_ROOT_RELS =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

        const val XLSX_WB_RELS =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
</Relationships>"""

        const val XLSX_WORKBOOK =
            """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
</workbook>"""
    }

    /**
     * Convert column index (0-based) to A1 column letters: 0->A, 25->Z, 26->AA.
     */
    private fun colName(idx: Int): String {
        var n = idx
        val sb = StringBuilder()
        while (true) {
            sb.insert(0, ('A' + (n % 26)))
            n = n / 26 - 1
            if (n < 0) break
        }
        return sb.toString()
    }

    /**
     * Build xl/worksheets/sheet1.xml from text. Lines = rows, commas split
     * cells. Each cell is an inlineStr so we don't need a sharedStrings part.
     */
    private fun buildXlsxSheet(text: String): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        val lines = text.split('\n')
        for ((rowIdx, line) in lines.withIndex()) {
            if (line.isEmpty()) continue
            val rowNum = rowIdx + 1
            sb.append("<row r=\"$rowNum\">")
            val cells = line.split(',')
            for ((colIdx, cell) in cells.withIndex()) {
                val ref = colName(colIdx) + rowNum
                sb.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                sb.append(escapeXml(cell))
                sb.append("</t></is></c>")
            }
            sb.append("</row>")
        }
        sb.append("</sheetData></worksheet>")
        return sb.toString()
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

}
