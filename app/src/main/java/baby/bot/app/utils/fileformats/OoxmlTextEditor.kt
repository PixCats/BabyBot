package baby.bot.app.utils.fileformats

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * In-place text editing for OOXML documents (docx/xlsx) WITHOUT losing
 * formatting.
 *
 * An OOXML file is a zip of XML parts. All visible text lives in a few
 * known entries (word/document.xml for docx body text, xl/sharedStrings.xml
 * for xlsx cell text). We unpack the zip in memory, run the find/replace
 * ONLY inside those entries' XML, and repack every other entry
 * byte-for-byte untouched - styles, images, themes, tables and fonts all
 * survive because we never parse or regenerate them.
 *
 * This is fundamentally different from extract-then-rewrite (what the
 * write() handlers do): that produces a fresh minimal document and throws
 * the original's formatting away. This edits the original.
 *
 * For DOCX files, we handle text that is SPLIT across multiple <w:t> elements
 * within the same paragraph. Word frequently splits text at arbitrary points
 * (spell-check regions, edit tracking, etc.) so "07700900123" might be stored
 * as <w:t>077009</w:t><w:t>00123</w:t>. We reconstruct the full paragraph text,
 * find the match, and update only the affected <w:t> nodes.
 *
 * Honest limitations:
 * - Replacement is plain text - words only, no formatting injection.
 * - xlsx: only shared-string cells are editable (how virtually all text
 *   cells are stored). Inline strings and formula results aren't touched.
 * - For DOCX, the match must NOT span paragraph boundaries (<w:p>) - each
 *   paragraph is processed independently.
 */
internal object OoxmlTextEditor {

    private fun isDocxTextEntry(name: String): Boolean =
        name == "word/document.xml" ||
            (name.startsWith("word/header") && name.endsWith(".xml")) ||
            (name.startsWith("word/footer") && name.endsWith(".xml")) ||
            name == "word/footnotes.xml" ||
            name == "word/endnotes.xml"

    private fun isXlsxTextEntry(name: String): Boolean =
        name == "xl/sharedStrings.xml"

    sealed class EditOutcome {
        data class Success(val bytes: ByteArray, val replacements: Int) : EditOutcome()
        data class Failure(val reason: String) : EditOutcome()
    }

    fun replaceText(
        zipBytes: ByteArray,
        extension: String,
        oldText: String,
        newText: String,
    ): EditOutcome {
        val isTextEntry: (String) -> Boolean = when (extension.lowercase()) {
            "docx" -> ::isDocxTextEntry
            "xlsx" -> ::isXlsxTextEntry
            else -> return EditOutcome.Failure("Unsupported container: .$extension")
        }

        // Text inside XML nodes is stored ESCAPED (& as &amp; etc), so
        // both the needle and the replacement must be escaped the same
        // way or matches silently fail / output breaks.
        val needle = xmlEscape(oldText)
        val replacement = xmlEscape(newText)
        if (needle.isEmpty()) return EditOutcome.Failure("Search text is empty")

        return try {
            val entries = LinkedHashMap<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zin ->
                var e: ZipEntry? = zin.nextEntry
                while (e != null) {
                    if (!e.isDirectory) entries[e.name] = zin.readBytes()
                    zin.closeEntry()
                    e = zin.nextEntry
                }
            }
            if (entries.isEmpty()) return EditOutcome.Failure("Not a valid document (empty container)")

            var total = 0
            for ((name, bytes) in entries) {
                if (!isTextEntry(name)) continue
                val xml = String(bytes, Charsets.UTF_8)
                val (newXml, count) = if (extension.lowercase() == "docx") {
                    // For DOCX, use paragraph-aware replacement that handles split text
                    replaceInDocxParagraphs(xml, needle, replacement)
                } else {
                    // For XLSX and others, use simple string replacement
                    var c = 0
                    var idx = xml.indexOf(needle)
                    while (idx >= 0) {
                        c++
                        idx = xml.indexOf(needle, idx + needle.length)
                    }
                    xml.replace(needle, replacement) to c
                }
                if (count > 0) {
                    entries[name] = newXml.toByteArray(Charsets.UTF_8)
                    total += count
                }
            }
            if (total == 0) {
                return EditOutcome.Failure(
                    "No occurrences of the search text found. The text may span " +
                        "paragraph boundaries or not exist in the document. " +
                        "Try read_file first to verify the exact text, and use " +
                        "shorter, plain text fragments that don't cross formatting changes."
                )
            }

            val out = ByteArrayOutputStream(zipBytes.size + 1024)
            ZipOutputStream(out).use { zout ->
                for ((name, bytes) in entries) {
                    zout.putNextEntry(ZipEntry(name))
                    zout.write(bytes)
                    zout.closeEntry()
                }
            }
            EditOutcome.Success(out.toByteArray(), total)
        } catch (e: Exception) {
            EditOutcome.Failure("Edit failed: ${e.javaClass.simpleName} ${e.message ?: ""}")
        }
    }

    /**
     * DOCX-specific replacement that handles text split across multiple <w:t> elements.
     *
     * Word often splits text across runs even within the same formatting:
     *   <w:p>
     *     <w:r><w:t>Tele</w:t></w:r>
     *     <w:r><w:t>phone: </w:t></w:r>
     *     <w:r><w:t>077009</w:t></w:r>
     *     <w:r><w:t>00123</w:t></w:r>
     *   </w:p>
     *
     * We reconstruct each paragraph's full text, find matches, then map
     * character positions back to <w:t> elements for targeted replacement.
     */
    private fun replaceInDocxParagraphs(xml: String, needle: String, replacement: String): Pair<String, Int> {
        var totalReplacements = 0
        val result = StringBuilder()

        // Regex to find paragraph boundaries - we process each <w:p> independently
        // to avoid matching across paragraph boundaries.
        val pPattern = Regex("""(<w:p[^>]*>.*?</w:p>)""", RegexOption.DOT_MATCHES_ALL)
        var lastEnd = 0

        for (match in pPattern.findAll(xml)) {
            // Append everything before this paragraph
            result.append(xml.substring(lastEnd, match.range.first))
            lastEnd = match.range.last + 1

            val paragraph = match.value
            val (newParagraph, count) = replaceInParagraph(paragraph, needle, replacement)
            result.append(newParagraph)
            totalReplacements += count
        }
        // Append any remaining content after the last paragraph
        result.append(xml.substring(lastEnd))

        return result.toString() to totalReplacements
    }

    /**
     * Replace text within a single <w:p> paragraph element.
     * Handles text split across multiple <w:t> elements.
     */
    private fun replaceInParagraph(paragraph: String, needle: String, replacement: String): Pair<String, Int> {
        // Find all <w:t>...</w:t> elements and their positions
        val tPattern = Regex("""<w:t[^>]*>([^<]*(?:<(?!/w:t>)[^<]*)*)</w:t>""")
        val tElements = tPattern.findAll(paragraph).toList()

        if (tElements.isEmpty()) {
            // No text elements in this paragraph
            return paragraph to 0
        }

        // Build the full concatenated text and track positions
        val textSegments = mutableListOf<TextSegment>()
        var globalOffset = 0

        for (match in tElements) {
            val fullMatch = match.value
            val content = match.groupValues[1]
            // Un-escape the XML content for matching
            val unescapedContent = xmlUnescape(content)
            textSegments.add(TextSegment(
                fullMatch = fullMatch,
                content = content,
                unescapedContent = unescapedContent,
                startIndex = globalOffset,
                matchRange = match.range
            ))
            globalOffset += unescapedContent.length
        }

        val fullText = textSegments.joinToString("") { it.unescapedContent }

        // Find all occurrences of needle in the full text
        val needleUnescaped = xmlUnescape(needle)
        val matches = mutableListOf<IntRange>()
        var idx = 0
        while (true) {
            val found = fullText.indexOf(needleUnescaped, idx)
            if (found < 0) break
            matches.add(found until found + needleUnescaped.length)
            idx = found + 1
        }

        if (matches.isEmpty()) {
            return paragraph to 0
        }

        // For each match, determine which <w:t> elements are affected and update them
        // We need to process matches in reverse order to preserve indices
        var resultParagraph = paragraph
        var replacements = 0

        for (matchRange in matches.reversed()) {
            val replacementResult = applyReplacement(
                resultParagraph,
                textSegments,
                matchRange,
                needleUnescaped,
                replacement
            )
            if (replacementResult != null) {
                resultParagraph = replacementResult.first
                replacements++
            }
        }

        return resultParagraph to replacements
    }

    private data class TextSegment(
        val fullMatch: String,
        val content: String,        // XML-escaped content inside <w:t>
        val unescapedContent: String, // Unescaped version for matching
        val startIndex: Int,          // Start position in full paragraph text
        val matchRange: IntRange       // Range of fullMatch in the paragraph XML
    )

    /**
     * Apply a single replacement, handling split text across multiple <w:t> elements.
     *
     * Strategy:
     * 1. Find which <w:t> element(s) contain the match
     * 2. If the match spans multiple <w:t> elements, we need to consolidate:
     *    - The first <w:t> gets all the text before the match + replacement
     *    - Intermediate <w:t> elements are emptied
     *    - The last <w:t> (if different from first) gets text after the match
     * 3. If match is within a single <w:t>, just replace in that element
     */
    private fun applyReplacement(
        paragraph: String,
        segments: List<TextSegment>,
        matchRange: IntRange,
        needle: String,
        replacement: String
    ): Pair<String, IntRange>? {
        val matchStart = matchRange.first
        val matchEnd = matchRange.last + 1

        // Find segments that contain parts of the match
        val affectedSegments = segments.filter { seg ->
            val segEnd = seg.startIndex + seg.unescapedContent.length
            seg.startIndex < matchEnd && segEnd > matchStart
        }

        if (affectedSegments.isEmpty()) return null

        val firstSeg = affectedSegments.first()
        val lastSeg = affectedSegments.last()

        // Calculate the replacement position in the paragraph XML
        val firstContentStart = firstSeg.matchRange.first + (firstSeg.fullMatch.indexOf(firstSeg.content))
        val lastContentEnd = lastSeg.matchRange.first + (lastSeg.fullMatch.indexOf(lastSeg.content)) + lastSeg.content.length

        if (affectedSegments.size == 1) {
            // Simple case: match is within a single <w:t> element
            val seg = firstSeg
            val localMatchStart = matchStart - seg.startIndex
            val localMatchEnd = matchEnd - seg.startIndex

            val newContent = xmlEscape(
                seg.unescapedContent.substring(0, localMatchStart) +
                xmlUnescape(replacement) +
                seg.unescapedContent.substring(localMatchEnd)
            )

            val oldElement = seg.fullMatch
            val newElement = oldElement.replace(seg.content, newContent)
            return paragraph.replaceRange(seg.matchRange, newElement) to seg.matchRange
        }

        // Complex case: match spans multiple <w:t> elements
        // Strategy: put replacement in first element, empty intermediate ones,
        // put remaining text after match in last element

        val replacementUnescaped = xmlUnescape(replacement)
        val replacementEscaped = replacement // already escaped by caller

        // Text before match in first segment
        val beforeMatch = firstSeg.unescapedContent.substring(0, matchStart - firstSeg.startIndex)
        // Text after match in last segment
        val afterMatch = lastSeg.unescapedContent.substring(matchEnd - lastSeg.startIndex)

        // Build the new paragraph by modifying affected segments
        var result = paragraph

        // Process in reverse order to preserve indices
        for (i in affectedSegments.indices.reversed()) {
            val seg = affectedSegments[i]
            val contentStartInMatch = seg.matchRange.first + (seg.fullMatch.indexOf(seg.content))

            if (i == 0) {
                // First segment: beforeMatch + replacement + afterMatch (if same as last)
                val newContent = if (firstSeg == lastSeg) {
                    xmlEscape(beforeMatch + replacementUnescaped + afterMatch)
                } else {
                    xmlEscape(beforeMatch + replacementUnescaped)
                }
                val newElement = seg.fullMatch.replace(seg.content, newContent)
                result = result.replaceRange(seg.matchRange, newElement)
            } else if (i == affectedSegments.lastIndex && firstSeg != lastSeg) {
                // Last segment (if different from first): just afterMatch
                val newContent = xmlEscape(afterMatch)
                val newElement = seg.fullMatch.replace(seg.content, newContent)
                result = result.replaceRange(seg.matchRange, newElement)
            } else {
                // Intermediate segments: empty them (replace content with empty)
                // But keep the <w:t> tags to maintain structure
                val newElement = seg.fullMatch.replace(seg.content, "")
                result = result.replaceRange(seg.matchRange, newElement)
            }
        }

        // Return with updated range (approximate since indices shifted)
        return result to IntRange(0, 0)
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun xmlUnescape(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}
