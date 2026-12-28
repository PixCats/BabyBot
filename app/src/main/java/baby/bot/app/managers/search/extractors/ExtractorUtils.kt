package baby.bot.app.managers.search.extractors

/**
 * Shared HTML and text helpers used by all extractors. Pulled out so each
 * extractor stays focused on its domain's structure.
 */
internal object ExtractorUtils {

    /**
     * Strip HTML to readable text. Removes script/style/noscript blocks,
     * decodes common entities, normalizes whitespace. NOT a real DOM parser.
     */
    fun stripHtml(html: String): String {
        var text = html
        text = text.replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
        text = text.replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
        text = text.replace(Regex("(?is)<noscript[^>]*>.*?</noscript>"), " ")
        text = text.replace(Regex("(?s)<!--.*?-->"), " ")
        text = text.replace(Regex("(?i)</(p|div|li|tr|h[1-6]|br)>"), "\n")
        text = text.replace(Regex("(?i)<br\\s*/?>"), "\n")
        text = text.replace(Regex("<[^>]+>"), " ")
        text = decodeEntities(text)
        text = text.replace(Regex("[ \\t]+"), " ")
        text = text.replace(Regex("\\n[ \\t]+"), "\n")
        text = text.replace(Regex("\\n{3,}"), "\n\n")
        return text.trim()
    }

    /**
     * Convert HTML to markdown-ish form. Preserves code blocks as fenced,
     * headings as #-prefixed, lists as bullets. Used when we want the
     * fetched content to retain SOME structure rather than being flat text.
     */
    fun htmlToMarkdown(html: String): String {
        var text = html

        // Strip noise
        text = text.replace(Regex("(?is)<script[^>]*>.*?</script>"), "")
        text = text.replace(Regex("(?is)<style[^>]*>.*?</style>"), "")
        text = text.replace(Regex("(?is)<noscript[^>]*>.*?</noscript>"), "")
        text = text.replace(Regex("(?s)<!--.*?-->"), "")

        // Code blocks first (must run before generic tag stripping)
        text = text.replace(
            Regex("(?is)<pre[^>]*>\\s*<code([^>]*)>(.*?)</code>\\s*</pre>")
        ) { match ->
            val attrs = match.groupValues[1]
            val raw = match.groupValues[2]
            val code = decodeEntities(raw.replace(Regex("<[^>]+>"), ""))
            val lang = extractLanguage(attrs) ?: ""
            "\n\n```$lang\n${code.trim()}\n```\n\n"
        }
        text = text.replace(Regex("(?is)<pre[^>]*>(.*?)</pre>")) { match ->
            val code = decodeEntities(match.groupValues[1].replace(Regex("<[^>]+>"), ""))
            "\n\n```\n${code.trim()}\n```\n\n"
        }

        // Inline code
        text = text.replace(Regex("(?is)<code[^>]*>(.*?)</code>")) { match ->
            "`${decodeEntities(match.groupValues[1].replace(Regex("<[^>]+>"), ""))}`"
        }

        // Headings
        text = text.replace(Regex("(?is)<h1[^>]*>(.*?)</h1>")) { "\n\n# ${stripTags(it.groupValues[1])}\n\n" }
        text = text.replace(Regex("(?is)<h2[^>]*>(.*?)</h2>")) { "\n\n## ${stripTags(it.groupValues[1])}\n\n" }
        text = text.replace(Regex("(?is)<h3[^>]*>(.*?)</h3>")) { "\n\n### ${stripTags(it.groupValues[1])}\n\n" }
        text = text.replace(Regex("(?is)<h4[^>]*>(.*?)</h4>")) { "\n\n#### ${stripTags(it.groupValues[1])}\n\n" }
        text = text.replace(Regex("(?is)<h[56][^>]*>(.*?)</h[56]>")) { "\n\n##### ${stripTags(it.groupValues[1])}\n\n" }

        // Bold/italic
        text = text.replace(Regex("(?is)<(?:strong|b)[^>]*>(.*?)</(?:strong|b)>")) { "**${stripTags(it.groupValues[1])}**" }
        text = text.replace(Regex("(?is)<(?:em|i)[^>]*>(.*?)</(?:em|i)>")) { "*${stripTags(it.groupValues[1])}*" }

        // List items
        text = text.replace(Regex("(?is)<li[^>]*>(.*?)</li>")) { "\n- ${stripTags(it.groupValues[1]).trim()}" }

        // Block-ish closings to newlines
        text = text.replace(Regex("(?i)</(p|div|tr|article|section)>"), "\n")
        text = text.replace(Regex("(?i)<br\\s*/?>"), "\n")

        // Strip remaining tags
        text = text.replace(Regex("<[^>]+>"), "")

        // Decode entities
        text = decodeEntities(text)

        // Normalize whitespace
        text = text.replace(Regex("[ \\t]+"), " ")
        text = text.replace(Regex("\\n[ \\t]+"), "\n")
        text = text.replace(Regex("\\n{3,}"), "\n\n")
        return text.trim()
    }

    private fun stripTags(s: String): String = s.replace(Regex("<[^>]+>"), "")

    fun decodeEntities(text: String): String = text
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .replace("&mdash;", "—")
        .replace("&ndash;", "–")
        .replace("&hellip;", "…")
        .replace(Regex("&#(\\d+);")) { match ->
            match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
        }
        .replace(Regex("&#x([0-9a-fA-F]+);")) { match ->
            match.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: match.value
        }

    fun extractLanguage(classAttr: String): String? {
        Regex("language-(\\w+)").find(classAttr)?.let { return it.groupValues[1] }
        Regex("lang-(\\w+)").find(classAttr)?.let { return it.groupValues[1] }
        Regex("highlight-source-(\\w+)").find(classAttr)?.let { return it.groupValues[1] }
        return null
    }

    /**
     * Pull a meta tag value from HTML head.
     */
    fun extractMeta(html: String, property: String): String? {
        // <meta property="X" content="Y">
        Regex(
            "(?i)<meta\\s+(?:property|name)\\s*=\\s*[\"']${Regex.escape(property)}[\"']\\s+content\\s*=\\s*[\"']([^\"']+)[\"']"
        ).find(html)?.let { return decodeEntities(it.groupValues[1]) }
        // <meta content="Y" property="X"> (reversed order)
        Regex(
            "(?i)<meta\\s+content\\s*=\\s*[\"']([^\"']+)[\"']\\s+(?:property|name)\\s*=\\s*[\"']${Regex.escape(property)}[\"']"
        ).find(html)?.let { return decodeEntities(it.groupValues[1]) }
        return null
    }

    fun extractTitle(html: String): String? {
        return Regex("(?is)<title[^>]*>(.*?)</title>").find(html)
            ?.groupValues?.get(1)?.trim()
            ?.let { decodeEntities(it).replace(Regex("\\s+"), " ") }
    }

    /**
     * Extract main content area: <article> or <main>, falling back to common
     * content-class divs, then the body. Used by docs/article extractors.
     */
    fun extractMainContent(html: String): String {
        Regex("(?is)<article[^>]*>(.*?)</article>").find(html)?.let { return it.groupValues[1] }
        Regex("(?is)<main[^>]*>(.*?)</main>").find(html)?.let { return it.groupValues[1] }
        for (cls in listOf("post-content", "article-content", "post-body", "entry-content", "markdown-body", "content-body")) {
            Regex("(?is)<(?:div|section)[^>]*class=\"[^\"]*${Regex.escape(cls)}[^\"]*\"[^>]*>(.*?)</(?:div|section)>")
                .find(html)?.let { return it.groupValues[1] }
        }
        Regex("(?is)<body[^>]*>(.*?)</body>").find(html)?.let { return it.groupValues[1] }
        return html
    }
}
