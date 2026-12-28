package baby.bot.app.managers.search.extractors

/**
 * Common interface for all per-domain extractors. Each extractor:
 *   1. Decides if the URL is one it can handle (matches)
 *   2. Given the page HTML (or its own fetched content for cases like
 *      GitHub which use APIs instead of scraping), returns clean markdown.
 *
 * Why an interface instead of object methods: makes the dispatcher trivially
 * iterable, and makes it possible to stub extractors for tests.
 */
internal interface Extractor {
    /** True if this extractor handles [url]. */
    fun matches(url: String): Boolean

    /**
     * Fetch and extract content for [url]. May make additional network
     * calls (e.g. GitHub uses raw + API). Returns null if extraction fails.
     *
     * Implementations should be safe to call from any thread - the
     * dispatcher runs them on Dispatchers.IO.
     */
    fun extract(url: String, htmlIfFetched: String?): ExtractedContent?
}

/**
 * Output of an extractor. Always markdown-shaped, with a contentType label
 * so downstream consumers (the digest builder) know where it came from.
 */
internal data class ExtractedContent(
    val title: String,
    val markdown: String,
    val contentType: String   // "github", "stackoverflow", "docs", "wikipedia" etc.
)
