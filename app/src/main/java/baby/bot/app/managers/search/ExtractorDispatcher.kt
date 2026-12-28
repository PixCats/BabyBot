package baby.bot.app.managers.search

import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import baby.bot.app.managers.search.extractors.ArticleExtractor
import baby.bot.app.managers.search.extractors.ArxivExtractor
import baby.bot.app.managers.search.extractors.DocsExtractor
import baby.bot.app.managers.search.extractors.ExtractedContent
import baby.bot.app.managers.search.extractors.Extractor
import baby.bot.app.managers.search.extractors.GenericExtractor
import baby.bot.app.managers.search.extractors.InstagramExtractor
import baby.bot.app.managers.search.extractors.TikTokExtractor
import baby.bot.app.managers.search.extractors.YouTubeExtractor
import baby.bot.app.managers.search.extractors.GitHubExtractor
import baby.bot.app.managers.search.extractors.HackerNewsExtractor
import baby.bot.app.managers.search.extractors.PackageRegistryExtractor
import baby.bot.app.managers.search.extractors.RedditExtractor
import baby.bot.app.managers.search.extractors.StackOverflowExtractor
import baby.bot.app.managers.search.extractors.WikipediaExtractor
import okhttp3.Request

/**
 * Routes a URL to the right extractor.
 *
 * Iteration order matters: more specific extractors before more generic
 * ones, and GenericExtractor LAST since it always matches as a fallback.
 *
 * Some extractors (GitHub, Reddit, HackerNews) make their own network
 * calls instead of consuming the page HTML - they get null for the html
 * argument and handle fetching themselves. Everyone else gets the page
 * HTML downloaded once here.
 */
internal object ExtractorDispatcher {

    /**
     * Order: most specific first. GenericExtractor is the catch-all and
     * MUST be last (its matches() returns true for everything).
     */
    private val extractors: List<Extractor> = listOf(
        GitHubExtractor,         // skips HTML download
        StackOverflowExtractor,
        WikipediaExtractor,
        ArxivExtractor,
        RedditExtractor,         // skips HTML download (uses .json API)
        HackerNewsExtractor,     // skips HTML download (uses HN API)
        PackageRegistryExtractor,
        DocsExtractor,
        ArticleExtractor,
        InstagramExtractor,      // pulls og: meta tags, skips bloated body
        TikTokExtractor,         // pulls og: meta tags, skips bloated body
        YouTubeExtractor,        // pulls og: + itemprop meta tags
        GenericExtractor         // last-resort fallback
    )

    /**
     * Extractors that fetch their own data via API and don't need the page HTML.
     *
     * Instagram and TikTok are in here because they need a specific
     * crawler User-Agent (facebookexternalhit/1.1) to receive rich og: tags
     * - the dispatcher's default browser UA gets back a JS SPA shell.
     * YouTube DOES work with the default UA so it's not in this set.
     */
    private val skipHtmlDownload = setOf<Extractor>(
        GitHubExtractor, RedditExtractor, HackerNewsExtractor,
        InstagramExtractor, TikTokExtractor
    )

    /**
     * Hosts we genuinely CAN'T extract content from - either because they
     * return an empty <body> with no useful metadata (codesandbox, glitch)
     * or because they gate all content behind login (twitter, facebook,
     * linkedin). When one of these turns up in search results, fetching
     * just wastes a network round-trip and ends up with garbage in the
     * digest.
     *
     * NOTE: Instagram, TikTok, and YouTube used to be on this list but
     * now have dedicated site-specific extractors (InstagramExtractor /
     * TikTokExtractor / YouTubeExtractor) that pull clean caption /
     * description text from og: meta tags. Don't add them back without
     * removing the extractors too.
     *
     * If the user explicitly passes a URL via web_fetch we'll still try -
     * this list only short-circuits during search-driven auto-fetching.
     */
    private val skipForAutoFetch: List<Regex> = listOf(
        Regex("^https?://codesandbox\\.io/"),                  // React-rendered, empty <body>
        Regex("^https?://(?:www\\.)?codingstella\\.com/"),     // ad-wall page that returns ~86 chars
        Regex("^https?://stackblitz\\.com/"),                  // also JS-rendered
        Regex("^https?://(?:www\\.)?glitch\\.com/"),
        Regex("^https?://twitter\\.com/"),                     // x.com / twitter need auth
        Regex("^https?://x\\.com/"),
        Regex("^https?://(?:www\\.)?linkedin\\.com/"),         // gates content behind login
        Regex("^https?://(?:www\\.)?facebook\\.com/"),
        Regex("^https?://discourse\\."),                       // Discourse forums (JS-rendered)
        Regex("^https?://[^/]*\\.discourse\\..*"),
        Regex("^https?://typpo\\.github\\.io/spacekit/?$"),    // demo page, empty body
        Regex("^https?://storage\\.googleapis\\.com/")         // raw blob storage, no useful HTML
    )

    /**
     * Binary file extensions that should NEVER auto-fetch. Even if Tavily
     * or DDG returns a .pdf URL as a "result", fetching it as HTML produces
     * a multi-megabyte byte stream that GenericExtractor strips as if it
     * were text - giving us garbage AND eating 10-25 seconds per file.
     *
     * Real-world impact from logs: a single NASA PDF took 24 SECONDS and
     * returned 2.85 million chars of stripped binary. Stage 2 keyword
     * scoring on that is also wasted CPU. Cheapest fix is just refuse to
     * fetch these by URL.
     *
     * If a user explicitly passes a PDF URL via web_fetch the raw fallback
     * still runs - so this only blocks auto-fetch from search results.
     */
    private val binaryExtensions = setOf(
        "pdf", "zip", "tar", "gz", "tgz", "bz2", "xz", "rar", "7z",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "ico", "tiff",
        "mp4", "mp3", "wav", "ogg", "webm", "mov", "avi", "mkv", "flv",
        "exe", "dmg", "pkg", "deb", "rpm", "apk", "msi",
        "epub", "mobi",
        "csv", "tsv"  // technically text but never useful as auto-fetch content
    )

    /**
     * True if [url] is on the known-fail-for-auto-fetch list.
     * Made public so SearchOrchestrator can skip these candidates
     * BEFORE adding them to the fetch queue - more efficient than
     * letting them fail silently mid-pipeline.
     */
    fun shouldSkipAutoFetch(url: String): Boolean {
        if (skipForAutoFetch.any { it.containsMatchIn(url) }) return true
        // Check binary extensions on the path (ignore query string + fragment)
        val path = try {
            java.net.URI(url).path?.lowercase() ?: return false
        } catch (_: Exception) { return false }
        val ext = path.substringAfterLast('.', "")
        return ext.isNotEmpty() && ext in binaryExtensions
    }

    /**
     * Try each extractor in priority order. Returns the first non-null result.
     * Returns null if everything failed (network down, page is binary, etc).
     */
    fun extract(url: String): ExtractedContent? {
        // Find the first extractor that matches. Most matches are mutually
        // exclusive in practice (a github URL doesn't match SO etc), so
        // there's no real ambiguity.
        val firstMatch = extractors.firstOrNull { it.matches(url) } ?: return null
        Log.d("BabySearch", "[Dispatcher] ${firstMatch.javaClass.simpleName} matched $url")

        // Download HTML if this extractor needs it
        val html = if (firstMatch in skipHtmlDownload) null else fetchHtml(url) ?: return null
        if (html != null) {
            Log.d("BabySearch", "[Dispatcher] downloaded ${html.length} chars of HTML for $url")
        }

        // Try the matching extractor
        firstMatch.extract(url, html)?.let { return it }
        Log.d("BabySearch", "[Dispatcher] ${firstMatch.javaClass.simpleName} returned null, trying fallbacks")

        // Fall through to other matchers if the first one failed (e.g.
        // SO page that doesn't match the question template). Skip the
        // first-match since we already tried it.
        for (ext in extractors) {
            if (ext === firstMatch) continue
            if (!ext.matches(url)) continue
            val ehtml = if (ext in skipHtmlDownload) null else (html ?: fetchHtml(url))
            ext.extract(url, ehtml)?.let {
                Log.d("BabySearch", "[Dispatcher] fallback ${ext.javaClass.simpleName} succeeded")
                return it
            }
        }
        Log.w("BabySearch", "[Dispatcher] all extractors failed for $url")
        return null
    }

    /**
     * Per-fetch HTTP client with strict timeouts. Derived from the streaming
     * HttpClientHolder.client so it shares the connection pool, but with a
     * total call timeout so a slow server (or a 5MB PDF on a college FTP
     * mirror) can't hang the whole research_topic pipeline.
     *
     * 8 seconds is enough for any normal HTML page on a normal connection
     * but tight enough that a runaway response gets aborted.
     */
    private val fetchClient: okhttp3.OkHttpClient by lazy {
        HttpClientHolder.client.newBuilder()
            .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /**
     * Hard cap on response body size for auto-fetched pages. Anything bigger
     * is almost certainly binary garbage, an unbounded download, or a multi-
     * megabyte SPA bundle - none of which are useful as text content.
     */
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024  // 2 MB

    private fun fetchHtml(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-GB,en;q=0.9")
                .build()
            fetchClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w("BabySearch", "[Dispatcher] HTTP ${resp.code} for $url")
                    return null
                }
                // Skip non-HTML content types - server told us this is binary
                // even though the URL didn't have a known extension.
                val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                if (contentType.isNotEmpty() &&
                    !contentType.contains("html") &&
                    !contentType.contains("xml") &&
                    !contentType.contains("text/plain") &&
                    !contentType.contains("application/json")) {
                    Log.w("BabySearch", "[Dispatcher] skipping non-HTML content-type=$contentType for $url")
                    return null
                }
                // Check declared content-length BEFORE reading body. If a server
                // says it's about to send 5MB, we're not interested - probably
                // a PDF or video that snuck past the URL extension check.
                val declaredLen = resp.header("Content-Length")?.toLongOrNull()
                if (declaredLen != null && declaredLen > MAX_RESPONSE_BYTES) {
                    Log.w("BabySearch", "[Dispatcher] skipping oversize response (Content-Length=$declaredLen) for $url")
                    return null
                }
                // Read the body. Call timeout (8s, set on fetchClient) protects
                // us from a server that streams forever. After reading, if the
                // result is somehow still over the size cap (multi-MB page that
                // arrived inside 8s), truncate to keep downstream cheap.
                val body = resp.body?.string() ?: return null
                if (body.length > MAX_RESPONSE_BYTES) {
                    Log.w("BabySearch", "[Dispatcher] truncating ${body.length}-char response to $MAX_RESPONSE_BYTES for $url")
                    body.substring(0, MAX_RESPONSE_BYTES)
                } else {
                    body
                }
            }
        } catch (e: java.net.SocketTimeoutException) {
            Log.w("BabySearch", "[Dispatcher] timeout fetching $url")
            null
        } catch (e: java.io.InterruptedIOException) {
            Log.w("BabySearch", "[Dispatcher] call timeout fetching $url")
            null
        } catch (e: Exception) {
            Log.w("BabySearch", "[Dispatcher] fetch failed for $url: ${e.message}")
            null
        }
    }
}
