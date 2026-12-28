package baby.bot.app.managers.search.extractors

import android.util.Log

/**
 * Wikipedia article extractor. Wikipedia's HTML structure is exceptionally
 * stable, so we can be precise: pull the lead paragraphs, the infobox
 * key-value pairs (when present), and a few section headings + opening
 * paragraphs.
 *
 * Output is much more digestible than scraping the whole article.
 */
internal object WikipediaExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://[a-z]+\\.wikipedia\\.org/wiki/").containsMatchIn(url) ||
            Regex("^https?://(?:www\\.)?wikipedia\\.org/wiki/").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val title = ExtractorUtils.extractMeta(html, "og:title")
                ?: extractFirstHeading(html)
                ?: ExtractorUtils.extractTitle(html)
                ?: return null

            // Get the parser-output container - main article body
            val articleBody = Regex("(?is)<div[^>]*class=\"[^\"]*mw-parser-output[^\"]*\"[^>]*>(.*?)<div[^>]*id=\"catlinks\"")
                .find(html)?.groupValues?.get(1)
                ?: ExtractorUtils.extractMainContent(html)

            val infobox = extractInfobox(articleBody)
            val lead = extractLead(articleBody)
            val sections = extractSections(articleBody)

            val markdown = buildString {
                append("# $title\n\n")
                if (infobox.isNotEmpty()) {
                    append("## Quick Facts\n\n")
                    infobox.take(8).forEach { (k, v) -> append("- **$k:** $v\n") }
                    append("\n")
                }
                if (lead.isNotEmpty()) {
                    append("## Summary\n\n")
                    append(lead)
                    append("\n\n")
                }
                sections.take(5).forEach { (heading, body) ->
                    append("## $heading\n\n")
                    append(body)
                    append("\n\n")
                }
            }
            ExtractedContent(
                title = title.removeSuffix(" - Wikipedia"),
                markdown = markdown,
                contentType = "wikipedia"
            )
        } catch (e: Exception) {
            Log.w("BabySearch", "[WikipediaExtractor] " + "extract failed: ${e.message}")
            null
        }
    }

    private fun extractFirstHeading(html: String): String? {
        Regex("(?is)<h1[^>]*id=\"firstHeading\"[^>]*>(.*?)</h1>")
            .find(html)?.let {
                return ExtractorUtils.decodeEntities(it.groupValues[1].replace(Regex("<[^>]+>"), "")).trim()
            }
        return null
    }

    private fun extractInfobox(articleBody: String): List<Pair<String, String>> {
        // Infoboxes are <table class="infobox ...">. Each row has <th> label and <td> value.
        val infoboxHtml = Regex("(?is)<table[^>]*class=\"[^\"]*infobox[^\"]*\"[^>]*>(.*?)</table>")
            .find(articleBody)?.groupValues?.get(1) ?: return emptyList()
        val pairs = mutableListOf<Pair<String, String>>()
        for (row in Regex("(?is)<tr[^>]*>(.*?)</tr>").findAll(infoboxHtml)) {
            val rowHtml = row.groupValues[1]
            val th = Regex("(?is)<th[^>]*>(.*?)</th>").find(rowHtml)?.groupValues?.get(1)
            val td = Regex("(?is)<td[^>]*>(.*?)</td>").find(rowHtml)?.groupValues?.get(1)
            if (th != null && td != null) {
                val key = ExtractorUtils.stripHtml(th).trim()
                val value = ExtractorUtils.stripHtml(td).trim().take(120)
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    pairs.add(key to value)
                }
            }
        }
        return pairs
    }

    private fun extractLead(articleBody: String): String {
        // Lead = paragraphs before the first <h2>. Take the first 2-3.
        val beforeFirstH2 = articleBody.substringBefore("<h2")
        val paragraphs = Regex("(?is)<p[^>]*>(.*?)</p>")
            .findAll(beforeFirstH2)
            .map { ExtractorUtils.stripHtml(it.groupValues[1]).trim() }
            .filter { it.length > 50 }
            .take(3)
            .toList()
        return paragraphs.joinToString("\n\n")
    }

    private fun extractSections(articleBody: String): List<Pair<String, String>> {
        // Each <h2> with content up to the next <h2>.
        val sections = mutableListOf<Pair<String, String>>()
        val pattern = Regex("(?is)<h2[^>]*>(.*?)</h2>(.*?)(?=<h2|\\z)")
        for (match in pattern.findAll(articleBody)) {
            val heading = ExtractorUtils.stripHtml(match.groupValues[1])
                .replace(Regex("\\[edit\\]"), "")
                .trim()
            // Skip noise sections
            if (heading.lowercase() in setOf("references", "external links", "see also", "notes", "further reading", "bibliography")) continue
            val body = ExtractorUtils.stripHtml(match.groupValues[2])
                .take(800)
                .trim()
            if (body.length > 100) sections.add(heading to body)
        }
        return sections
    }
}
