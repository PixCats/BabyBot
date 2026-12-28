package baby.bot.app.managers

import baby.bot.app.model.SearchImageResult
import baby.bot.app.model.SearchResult
import baby.bot.app.model.SearchResultBundle
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Web search aggregator. Picks the best provider and returns a structured
 * SearchResultBundle (text results + image results).
 *
 * Providers:
 *   - Tavily (premium, with API key): /search endpoint with include_images=true
 *   - DuckDuckGo HTML scrape (free): html.duckduckgo.com/html/?q=...
 *   - DuckDuckGo image scrape (free): duckduckgo.com/i.js using vqd token
 *
 * The DDG scrapes are technically against ToS but widely used. We send a
 * realistic User-Agent so we don't immediately get rate-limited.
 */
object SearchManager {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36"

    // ---- DDG-specific detection tokens ----
    //
    // DuckDuckGo's markup, ad URL shape, and anti-bot page text can drift.
    // Rather than sprinkle string literals through three separate functions
    // (text scrape, image scrape, vqd fetch), everything DDG-specific lives
    // here and is consumed via the isDdg*() helpers below. Adding a new
    // marker means editing one list, not hunting call sites.

    /**
     * Substrings that identify DDG's anti-bot / anomaly page. Present in
     * the HTML body of the interstitial DDG returns instead of results
     * when it decides a client is behaving like a scraper. Case-insensitive
     * match.
     */
    private val DDG_ANOMALY_MARKERS = listOf(
        "anomaly-modal",
        "Unfortunately, bots use DuckDuckGo too"
    )

    /**
     * URL fragments identifying DDG-served sponsored / ad links. These
     * appear as `<a class="result__a" href="...">` inside sponsored blocks
     * that otherwise look identical to organic results, so we reject on
     * href content before candidate ingest. `y.js` is DDG's ad redirector;
     * the ad_* query params ride on it; `/aclick` covers legacy ad paths.
     */
    private val DDG_AD_URL_MARKERS = listOf(
        "y.js",
        "ad_domain",
        "ad_provider",
        "/aclick"
    )

    /** True if [html] carries an anti-bot / anomaly marker. */
    private fun isDdgAnomalyPage(html: String): Boolean =
        DDG_ANOMALY_MARKERS.any { html.contains(it, ignoreCase = true) }

    /** True if [href] is a DDG sponsored / ad URL that should not be
     *  ingested as a search candidate. */
    private fun isDdgSponsoredHref(href: String): Boolean =
        DDG_AD_URL_MARKERS.any { href.contains(it) }

    // ---- Conversation-scoped cache ----
    //
    // LinkedHashMap with access-order = true gives us LRU eviction for free.
    // Capped at 30 entries so we don't accumulate forever in long sessions.
    // Cleared by StateManager when the user starts a new conversation, so
    // results from chat A don't leak into chat B.
    //
    // Why cache at all: the LLM often wants to re-reference earlier search
    // results in a multi-turn flow ("ok now compile those into a JSON"),
    // and without a cache we'd either lose them (if not in chat history
    // visible to the LLM) or have to re-fetch (slow, costs API quota).
    // The cache also lets us expose a `recall_search` tool for the LLM
    // to look up prior queries by name.
    private const val MAX_CACHE_ENTRIES = 30
    private val cache = object : LinkedHashMap<String, SearchResultBundle>(
        16, 0.75f, /* accessOrder = */ true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, SearchResultBundle>
        ): Boolean = size > MAX_CACHE_ENTRIES
    }

    /**
     * Full cache key including [maxResults] and [depth]. A `basic`/5 fetch is
     * not a valid response to a `deep`/20 request even for the same query
     * text, so storage keys must distinguish them - otherwise deep calls get
     * silently served the thinner basic bundle. (Audit finding: Bug 6.)
     */
    private fun cacheKey(q: String, maxResults: Int, depth: String): String =
        "${q.trim().lowercase()}|$maxResults|${depth.lowercase()}"

    /**
     * Base key used only by the LLM's recall_search tool and cachedQueries().
     * Recall doesn't know or care what maxResults/depth was used - it just
     * wants "did we search for X at all?". We do a prefix scan over the
     * (small, 30-entry) map to find any matching bundle.
     */
    private fun recallKey(q: String): String = q.trim().lowercase()

    /** Wipe cache - called on conversation reset. */
    @Synchronized
    fun clearCache() {
        cache.clear()
    }

    /**
     * Look up a cached bundle without going to the network. Used by the LLM's
     * recall_search tool - accepts the base query only, does a prefix scan
     * over the small cache map for any matching depth/maxResults variant.
     * Returns the first hit; access order in LinkedHashMap means it's the
     * most-recently-used variant of that query.
     */
    @Synchronized
    fun recallCached(query: String): SearchResultBundle? {
        val prefix = recallKey(query) + "|"
        // LinkedHashMap iterates eldest-first, so reverse to check most-recent
        // access first - matters when the LLM re-asks after a deep fetch has
        // just superseded a basic one for the same query.
        for ((k, v) in cache.entries.reversed()) {
            if (k.startsWith(prefix)) return v
        }
        return null
    }

    /**
     * Store a bundle under [query] without a network call. Used by SearchTool
     * and ResearchTopicTool to make their composite (post-merge / post-rank)
     * bundles findable via recall_search. The composite has no natural
     * maxResults/depth of its own, so we key it under a sentinel that will
     * still match recallCached's prefix scan.
     */
    @Synchronized
    fun cacheManually(query: String, bundle: SearchResultBundle) {
        cache["${recallKey(query)}|composite|composite"] = bundle
    }

    /** List recently-cached queries (most recent first) for the LLM's context. */
    @Synchronized
    fun cachedQueries(): List<String> {
        // Same reversal as recallCached so the LLM sees freshest-first, and
        // dedupe by original query string in case the same query was cached
        // under several (maxResults, depth) variants.
        val seen = mutableSetOf<String>()
        val out = mutableListOf<String>()
        for (bundle in cache.values.reversed()) {
            if (seen.add(bundle.query)) out.add(bundle.query)
        }
        return out
    }

    /**
     * Run a web search. Returns a bundle (possibly empty results) on success,
     * null if everything failed (network down).
     *
     * @param depth "basic" for fast surface-level results (default), or
     *   "advanced" for slower but more thorough crawling. Tavily uses its
     *   native search_depth flag. DDG currently ignores this parameter -
     *   the doc previously claimed DDG "approximates by fetching more
     *   pages" but that path was never wired. depth still participates in
     *   the cache key so basic and advanced don't clobber each other when
     *   both providers are in play.
     */
    suspend fun search(
        query: String,
        maxResults: Int = 10,
        depth: String = "basic"
    ): SearchResultBundle? {
        val q = query.trim()
        if (q.isBlank()) return null

        // Cache hit: return immediately. The LLM gets the same data without
        // burning a Tavily quota or waiting for DDG's slow scrape. Cached
        // results are flagged so the search-results banner can reflect this
        // (the bundle's provider gets prefixed with [cached]).
        val fullKey = cacheKey(q, maxResults, depth)
        val cached = synchronized(this@SearchManager) { cache[fullKey] }
        if (cached != null) {
            return cached.copy(provider = "${cached.provider} [cached]")
        }

        return withContext(Dispatchers.IO) {
            val bundle = run {
                // Tavily first if configured.
                //
                // takeIf { results.isNotEmpty() } fixes Bug 2 (audit) AND
                // its inverse residual R3: a Tavily response with 0 text
                // results is not a valid answer to a text-bearing search
                // just because Tavily returned 50 images alongside. The
                // earlier `|| images.isNotEmpty()` form let image-only
                // responses silently short-circuit DDG, producing bundles
                // with no sources for callers that specifically want
                // sources. Text results being empty means Tavily didn't
                // help; we fall through to DDG regardless of image count.
                // DDG's parallel image search below still contributes 50
                // image candidates from its own path, so image quantity
                // is not lost by the stricter guard.
                if (ApiKeysManager.hasTavily()) {
                    tavilySearch(q, maxResults, depth)
                        ?.takeIf { it.results.isNotEmpty() }
                        ?.let { return@run it }
                }

                // DuckDuckGo fallback - run text + image searches in parallel
                coroutineScope {
                    val textJob = async { duckDuckGoTextSearch(q, maxResults) }
                    // maxImages = 50 (not 6) so find_image_match_online has a
                    // rich pool of candidates to phash-match against the user's
                    // attached image. DDG's i.js returns 100+ results per query
                    // in a single response, so this costs zero extra network -
                    // we were just discarding the rest. The UI display layer
                    // takes its own .take(8) in SearchResultCards, so rendering
                    // stays light regardless of how many URLs are carried.
                    val imageJob = async { duckDuckGoImageSearch(q, maxImages = 50) }
                    val text = textJob.await() ?: emptyList()
                    val images = imageJob.await() ?: emptyList()
                    // Symmetric with the R3 fix on the Tavily branch above:
                    // for a text-bearing search, an image-only response is
                    // not a valid answer. Previously this branch created a
                    // bundle whenever EITHER text or images were non-empty,
                    // so DDG-image-only-success on a text query silently
                    // returned a bundle with results=[] - the same degrada-
                    // tion the audit called out for Tavily. Now text-empty
                    // means the whole call is treated as failure. The image
                    // pool is still available to find_image_match_online
                    // through its own SearchManager code path.
                    if (text.isEmpty()) {
                        null
                    } else {
                        SearchResultBundle(
                            query = q,
                            provider = "DuckDuckGo",
                            results = text,
                            images = images
                        )
                    }
                }
            }
            // Persist to cache only if we got something back. Failures
            // shouldn't poison the cache - we want to retry next time.
            if (bundle != null) {
                synchronized(this@SearchManager) {
                    cache[fullKey] = bundle
                }
            }
            bundle
        }
    }

    // ---- Tavily ----

    /**
     * Null-safe Gson accessor. Fixes Bug 1 (audit): Gson's `JsonObject.get(k)`
     * returns TWO different sentinels for missing data:
     *   - key absent      -> Kotlin null
     *   - key present, value JSON null -> JsonNull.INSTANCE (a real object)
     *
     * `?.asString` only guards the first case. On JsonNull.INSTANCE the `?.`
     * proceeds and calls JsonNull.getAsString(), which throws
     * UnsupportedOperationException. That throw unwinds out of mapNotNull,
     * out of the parse block, into the outer catch - so one null field on
     * one result discards Tavily's entire response for that query.
     *
     * This helper returns null for BOTH cases (and for non-primitive values,
     * which would also throw). Every `get(key)?.asString` in the Tavily parse
     * routes through it.
     */
    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    /**
     * Same idea as [str], one level up. Fixes residual R1: `getAsJsonArray(k)`
     * throws IllegalStateException when the key is present-but-null - the
     * same JsonNull hazard as the leaf accessor, just a different exception
     * class. Absent key returns Kotlin null (handled by `?.`); JsonNull
     * returns null via `takeIf { isJsonArray }`.
     *
     * The Bug 2 takeIf now catches the throw's aftermath (returns empty →
     * falls through to DDG), so this is no longer catastrophic — but it
     * still means every Tavily call with a present-null "results" or
     * "images" field is wasted quota. This closes that leak.
     */
    private fun JsonObject.arr(key: String): com.google.gson.JsonArray? =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun tavilySearch(query: String, maxResults: Int, depth: String): SearchResultBundle? {
        return try {
            val body = JSONObject().apply {
                put("api_key", ApiKeysManager.tavilyKey.value)
                put("query", query)
                // "advanced" tells Tavily to do deeper crawling per result
                // (at the cost of slower response). "basic" is the default
                // surface-level search.
                put("search_depth", if (depth == "advanced") "advanced" else "basic")
                put("max_results", maxResults)
                put("include_answer", false)
                put("include_images", true)
                put("include_image_descriptions", true)
            }.toString()

            val request = Request.Builder()
                .url("https://api.tavily.com/search")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()

            HttpClientHolder.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    // Surface what's actually happening so we can diagnose
                    // why Tavily isn't being used. Common causes:
                    //   - 401: key missing/invalid format
                    //   - 403: key revoked or rate-limited
                    //   - 429: monthly quota exceeded
                    //   - 5xx: Tavily having issues
                    val errorBody = try { response.body?.string()?.take(300) } catch (_: Exception) { null }
                    android.util.Log.w(
                        "SearchManager",
                        "Tavily failed: HTTP ${response.code} ${response.message} body=$errorBody"
                    )
                    return@use null
                }
                val raw = response.body?.string() ?: return@use null
                android.util.Log.d("SearchManager", "Tavily success: ${raw.length} chars")
                val obj = JsonParser.parseString(raw).asJsonObject

                val results = obj.arr("results")?.mapNotNull { el ->
                    // Guard the per-element cast the same way arr() guards
                    // the container. If Tavily ever puts a stray null or
                    // primitive in the results array, el.asJsonObject would
                    // throw IllegalStateException and take the whole
                    // response down with it - same JsonNull class of bug
                    // as Bug 1 and R1, one more level in.
                    val o = el.takeIf { it.isJsonObject }?.asJsonObject
                        ?: return@mapNotNull null
                    val title = o.str("title") ?: return@mapNotNull null
                    val url = o.str("url") ?: return@mapNotNull null
                    SearchResult(
                        title = title,
                        url = url,
                        snippet = o.str("content").orEmpty()
                    )
                } ?: emptyList()

                // Tavily images can be either string URLs or {url, description}
                // objects depending on include_image_descriptions. The image
                // branch was the most likely trigger for the JsonNull crash -
                // description is often present-but-null for stock images.
                val images = obj.arr("images")?.mapNotNull { el ->
                    when {
                        el.isJsonObject -> {
                            val o = el.asJsonObject
                            val url = o.str("url") ?: return@mapNotNull null
                            SearchImageResult(
                                url = url,
                                title = o.str("description")
                            )
                        }
                        el.isJsonPrimitive -> {
                            SearchImageResult(url = el.asString)
                        }
                        else -> null
                    }
                } ?: emptyList()

                SearchResultBundle(
                    query = query,
                    provider = "Tavily",
                    results = results,
                    images = images
                )
            }
        } catch (e: Exception) {
            android.util.Log.w("SearchManager", "Tavily exception: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    // ---- DuckDuckGo HTML scrape ----
    //
    // html.duckduckgo.com/html/ returns a no-JS HTML page with search results
    // as <div class="result"> blocks. Each has:
    //   - <a class="result__a" href="REDIRECT_URL">title</a>
    //   - <a class="result__snippet">snippet text</a>
    //
    // The href is wrapped in DDG's redirect: //duckduckgo.com/l/?uddg=ACTUAL_URL
    // We unwrap it to get the real destination.

    private fun duckDuckGoTextSearch(query: String, maxResults: Int): List<SearchResult>? {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val request = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$encoded&kl=us-en")
                .header("User-Agent", UA)
                .header("Accept-Language", "en-US,en;q=0.9")
                .get()
                .build()

            HttpClientHolder.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    // Bug 5 fix (audit): log the status code so a genuine
                    // no-results page is distinguishable from an anti-bot
                    // block. Previously both surfaced as `null` and looked
                    // identical in higher-level logs, so 18/24 rate-limited
                    // fan-outs got reported as "0 results" and looked like
                    // a search-quality issue.
                    android.util.Log.w(
                        "SearchManager",
                        "DDG failed: HTTP ${response.code} ${response.message}"
                    )
                    return@use null
                }
                val html = response.body?.string() ?: return@use null
                // DDG sometimes returns 200 OK with a challenge/anomaly page.
                // Detecting it here (before the parser sees zero results and
                // shrugs) lets callers know it's a block, not a miss. The
                // marker list lives in DDG_ANOMALY_MARKERS so a UI change
                // needs one edit, not three.
                if (isDdgAnomalyPage(html)) {
                    android.util.Log.w(
                        "SearchManager",
                        "DDG returned anomaly / anti-bot page (HTTP 200) - treating as block"
                    )
                    return@use null
                }
                parseDdgHtml(html, maxResults)
            }
        } catch (e: Exception) {
            android.util.Log.w("SearchManager", "DDG exception: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    // Split-then-parse. The prior single regex had `.*?` segments across the
    // gap between result__a and result__snippet with DOT_MATCHES_ALL enabled,
    // and nothing bounded them - so when a result block had a title but no
    // snippet, the lazy walk continued into the NEXT block and paired title
    // from block A with snippet from block B. (Audit Bug 3.)
    //
    // Splitting on the block-opening tag anchors every fragment: the anchored
    // regexes below can't cross into an adjacent result because the opening
    // tag isn't in the fragment anymore. Sponsored `y.js` links (Bug 4) get
    // filtered here too - one line instead of a second pass.
    // R4b: loosen the split boundary so DDG can insert additional
    // attributes after class="result..." without silently breaking us.
    // Today the markup is:
    //   <div class="result results_links web-result ">
    // But DDG has changed this shape several times over the years. Anchor
    // only on `<div ` and the presence of `class="result` in the tag; let
    // any other attributes (id, data-*, style) come first, last, or in
    // between. If DDG ever moves to `<article class="result...">` we'll
    // still break - but that's a bigger rewrite than a regex tweak can
    // handle anyway.
    private val ddgBlockSplit = Regex("""<div\b[^>]*\bclass="result[^"]*"[^>]*>""")
    private val ddgTitleLink = Regex(
        """<a[^>]*class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val ddgSnippetLink = Regex(
        """<a[^>]*class="result__snippet[^"]*"[^>]*>(.*?)</a>""",
        RegexOption.DOT_MATCHES_ALL
    )

    private fun parseDdgHtml(html: String, maxResults: Int): List<SearchResult> {
        val out = mutableListOf<SearchResult>()
        // First fragment is content before the first result block (page
        // header, sidebar) - drop it. The rest are one-per-result.
        val fragments = html.split(ddgBlockSplit)
        for (fragment in fragments.drop(1)) {
            if (out.size >= maxResults) break

            val titleMatch = ddgTitleLink.find(fragment) ?: continue
            val rawHref = titleMatch.groupValues[1]
            val rawTitle = titleMatch.groupValues[2]

            // Bug 4 fix (audit): reject sponsored / ad URLs BEFORE they get
            // allocated a fetch slot. DDG's sponsored blocks share the
            // result__a class, and their hrefs look like
            //   //duckduckgo.com/y.js?ad_domain=viator.com&ad_provider=...
            // Left in, they became plausible candidates that then died on
            // an ad.doubleclick.net redirect - 5 occurrences of the same
            // viator ad URL burned fetch slots in the audit's logcat. The
            // marker list lives in DDG_AD_URL_MARKERS.
            if (isDdgSponsoredHref(rawHref)) continue

            val realUrl = unwrapDdgRedirect(rawHref) ?: continue
            val title = stripHtml(rawTitle)
            if (title.isBlank() || realUrl.isBlank()) continue

            // Snippet is optional - a result block missing its snippet is
            // still a valid search hit; we just show it without one. Before
            // the split-based parse this failure mode used to poison the
            // NEXT block's snippet too, per Bug 3.
            val snippet = ddgSnippetLink.find(fragment)?.groupValues?.get(1)?.let(::stripHtml).orEmpty()

            out.add(SearchResult(title = title, url = realUrl, snippet = snippet))
        }
        return out
    }

    private fun unwrapDdgRedirect(href: String): String? {
        // href looks like //duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com&...
        // Or sometimes a direct URL.
        val cleaned = href.trim()
        if (cleaned.startsWith("http")) return cleaned
        val uddg = Regex("[?&]uddg=([^&]+)").find(cleaned)?.groupValues?.get(1)
        return if (uddg != null) {
            try { URLDecoder.decode(uddg, "UTF-8") } catch (_: Exception) { null }
        } else if (cleaned.startsWith("//")) {
            "https:$cleaned"
        } else null
    }

    private fun stripHtml(s: String): String {
        val tagStripped = s
            .replace(Regex("<[^>]+>"), "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
        // Numeric entities (R4a): DDG titles carry &#x27; and &#8217; among
        // others - decimal like &#8217; and hex like &#x27; both show up.
        // Decoding them here keeps titles readable in the digest without
        // pulling in a full HTML parser.
        //
        // NB (R4a follow-up): Kotlin's Char is 16-bit, so a naive
        // codePoint.toChar() silently drops the high bits on any
        // supplementary-plane character - which is every emoji (U+1F600
        // and up). DDG titles routinely carry emoji, so this is not
        // theoretical. Character.toChars() returns the correct 1- or
        // 2-char surrogate pair, and String(CharArray) preserves it.
        fun codePointToString(cp: Int): String? =
            if (cp in 0..0x10FFFF) String(Character.toChars(cp)) else null

        val decimalDecoded = Regex("""&#(\d+);""").replace(tagStripped) { m ->
            m.groupValues[1].toIntOrNull()?.let(::codePointToString) ?: m.value
        }
        val hexDecoded = Regex("""&#[xX]([0-9a-fA-F]+);""").replace(decimalDecoded) { m ->
            m.groupValues[1].toIntOrNull(16)?.let(::codePointToString) ?: m.value
        }
        return hexDecoded
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    // ---- DuckDuckGo image search ----
    //
    // Two-step: GET duckduckgo.com/?q=X to extract a vqd token, then GET
    // duckduckgo.com/i.js?q=X&vqd=TOKEN&o=json which returns image results.

    private fun duckDuckGoImageSearch(query: String, maxImages: Int): List<SearchImageResult>? {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")

            // Step 1: get the vqd token from the search page
            val vqd = fetchDdgVqd(encoded) ?: return null

            // Step 2: hit the image API
            val imageRequest = Request.Builder()
                .url("https://duckduckgo.com/i.js?q=$encoded&vqd=$vqd&o=json&l=us-en&p=-1&s=0")
                .header("User-Agent", UA)
                .header("Referer", "https://duckduckgo.com/")
                .header("Accept", "application/json, text/javascript, */*; q=0.01")
                .get()
                .build()

            HttpClientHolder.client.newCall(imageRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    // Mirror the text-path logging added for Bug 5. Without
                    // this, a rate-limit on the image endpoint surfaces as
                    // a thin image pool with no explanation, and the image
                    // pool is what feeds find_image_match_online - a silent
                    // degradation of a distinct capability. (Residual R2.)
                    android.util.Log.w(
                        "SearchManager",
                        "DDG image search failed: HTTP ${response.code} ${response.message}"
                    )
                    return@use null
                }
                val raw = response.body?.string() ?: return@use null
                // DDG's image endpoint returns JSON. A challenge/anomaly
                // page comes back as HTML - if the body starts with `<`
                // we're being blocked, not answered.
                if (raw.trimStart().startsWith("<")) {
                    android.util.Log.w(
                        "SearchManager",
                        "DDG image search returned HTML instead of JSON (HTTP 200) - treating as block"
                    )
                    return@use null
                }
                val obj = JSONObject(raw)
                val results = obj.optJSONArray("results") ?: return@use emptyList()
                val out = mutableListOf<SearchImageResult>()
                for (i in 0 until minOf(results.length(), maxImages)) {
                    val r = results.optJSONObject(i) ?: continue
                    val imageUrl = r.optString("image", "")
                    if (imageUrl.isBlank()) continue
                    out.add(
                        SearchImageResult(
                            url = imageUrl,
                            sourceUrl = r.optString("url", "").takeIf { it.isNotBlank() },
                            title = r.optString("title", "").takeIf { it.isNotBlank() }
                        )
                    )
                }
                out
            }
        } catch (e: Exception) {
            android.util.Log.w(
                "SearchManager",
                "DDG image search exception: ${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }

    private fun fetchDdgVqd(encodedQuery: String): String? {
        return try {
            val request = Request.Builder()
                .url("https://duckduckgo.com/?q=$encodedQuery&iar=images&iax=images&ia=images")
                .header("User-Agent", UA)
                .get()
                .build()
            HttpClientHolder.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    // Same rationale as the image endpoint above - a vqd fetch
                    // failure means no image search is possible, and previously
                    // showed up as an empty image pool with no reason logged.
                    android.util.Log.w(
                        "SearchManager",
                        "DDG vqd fetch failed: HTTP ${response.code} ${response.message}"
                    )
                    return@use null
                }
                val html = response.body?.string() ?: return@use null
                // Explicit anomaly detection, symmetric with the text-path
                // check. Before this the vqd path caught anti-bot pages
                // only implicitly (no vqd token in body) and logged them
                // as "no token in body (probable anti-bot page)". Explicit
                // marker detection lets us fail fast before running the
                // vqd regex on an obvious block.
                if (isDdgAnomalyPage(html)) {
                    android.util.Log.w(
                        "SearchManager",
                        "DDG vqd fetch: anomaly / anti-bot page (HTTP 200) - treating as block"
                    )
                    return@use null
                }
                // The page embeds vqd as either vqd="3-1234..." or vqd='3-1234...'
                // Match both quote styles.
                val m = Regex("""vqd=["']([^"']+)["']""").find(html)
                    ?: Regex("""vqd=([\d-]+)&""").find(html)
                val vqd = m?.groupValues?.get(1)
                if (vqd == null) {
                    // Page loaded, wasn't the anomaly page, but still no vqd
                    // token - probably a DDG markup change. Distinct from
                    // "we were blocked" so we can act on it in triage.
                    android.util.Log.w(
                        "SearchManager",
                        "DDG vqd fetch: HTTP 200, no anomaly markers, no vqd token found (markup change?)"
                    )
                }
                vqd
            }
        } catch (e: Exception) {
            // Previously exceptions propagated to duckDuckGoImageSearch's
            // catch and got logged as "DDG image search exception" - wrong
            // attribution, obscuring which stage actually failed. Catch
            // here and log with the correct source.
            android.util.Log.w(
                "SearchManager",
                "DDG vqd fetch exception: ${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }
}
