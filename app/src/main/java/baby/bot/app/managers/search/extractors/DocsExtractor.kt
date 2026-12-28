package baby.bot.app.managers.search.extractors

import android.util.Log

/**
 * Generic documentation extractor for docs sites: docs.python.org, MDN,
 * developer.android.com, kotlinlang.org, etc. These pages share a common
 * structure: <main> or <article> with the doc body, <pre><code> for examples.
 *
 * MDN gets a slight bonus: extracts the canonical "summary" paragraph
 * from MDN's specific "summary" container before falling back to the
 * generic main-content extraction.
 */
internal object DocsExtractor : Extractor {

    override fun matches(url: String): Boolean {
        val u = url.lowercase()
        return "docs." in u ||
            "/docs/" in u ||
            "/documentation/" in u ||
            "developer.mozilla.org" in u ||
            "developer.android.com" in u ||
            "developer.apple.com" in u ||
            "kotlinlang.org" in u ||
            "python.org" in u ||
            "doc.rust-lang.org" in u ||
            "go.dev" in u ||
            "pkg.go.dev" in u ||
            ".readthedocs.io" in u
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val title = ExtractorUtils.extractMeta(html, "og:title")
                ?: ExtractorUtils.extractTitle(html)
                ?: return null

            // MDN-specific summary block, if present
            val mdnSummary = if ("developer.mozilla.org" in url) {
                Regex("(?is)<article[^>]*class=\"[^\"]*main-page-content[^\"]*\"[^>]*>(.*?)</article>")
                    .find(html)?.groupValues?.get(1)
            } else null

            val mainHtml = mdnSummary ?: ExtractorUtils.extractMainContent(html)
            val markdown = ExtractorUtils.htmlToMarkdown(mainHtml)
            if (markdown.isBlank()) return null

            val site = try { java.net.URI(url).host?.removePrefix("www.") ?: url } catch (_: Exception) { url }
            ExtractedContent(
                title = title,
                markdown = "_from ${site}_\n\n$markdown",
                contentType = "docs"
            )
        } catch (e: Exception) {
            Log.w("BabySearch", "[DocsExtractor] " + "extract failed: ${e.message}")
            null
        }
    }
}

/**
 * Article extractor for blogs and tutorial sites: dev.to, medium, hashnode,
 * substack, /blog/ paths. Pulls out body + code blocks as fenced markdown.
 */
internal object ArticleExtractor : Extractor {

    override fun matches(url: String): Boolean {
        val u = url.lowercase()
        return "dev.to/" in u ||
            "medium.com" in u ||
            ".medium.com" in u ||
            "hashnode" in u ||
            "/blog/" in u ||
            ".substack.com" in u ||
            "css-tricks.com" in u ||
            "smashingmagazine.com" in u ||
            "freecodecamp.org" in u ||
            "web.dev" in u
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val title = ExtractorUtils.extractMeta(html, "og:title")
                ?: ExtractorUtils.extractTitle(html)
                ?: return null
            val author = ExtractorUtils.extractMeta(html, "author")
                ?: ExtractorUtils.extractMeta(html, "article:author")
            val mainHtml = ExtractorUtils.extractMainContent(html)
            val markdown = ExtractorUtils.htmlToMarkdown(mainHtml)
            if (markdown.isBlank()) return null

            val full = buildString {
                if (author != null) append("_by ${author}_\n\n")
                append(markdown)
            }
            ExtractedContent(title = title, markdown = full, contentType = "article")
        } catch (e: Exception) {
            Log.w("BabySearch", "[ArticleExtractor] " + "extract failed: ${e.message}")
            null
        }
    }
}
