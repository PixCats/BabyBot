package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.HttpClientHolder
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.search.PersistentSearchCache
import baby.bot.app.managers.search.ExtractorDispatcher
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Fetch a webpage by URL and return clean structured markdown content.
 *
 * Internally routes through ExtractorDispatcher:
 *   - github.com  → GitHubExtractor (raw + API, skips HTML scrape)
 *   - SO          → StackOverflowExtractor (Q + accepted + top voted)
 *   - wikipedia   → WikipediaExtractor (infobox + summary + sections)
 *   - reddit      → RedditExtractor (uses .json API)
 *   - HN          → HackerNewsExtractor (uses HN API)
 *   - arxiv       → ArxivExtractor (title + authors + abstract)
 *   - docs sites  → DocsExtractor (main content + code blocks)
 *   - blogs       → ArticleExtractor (article body + code)
 *   - PyPI/npm    → PackageRegistryExtractor (package metadata + README)
 *   - other       → GenericExtractor (clean HTML strip)
 *
 * All paths return clean markdown, never raw HTML. Per-URL persistent cache
 * means same URL fetched twice in a conversation hits cache, doesn't re-download.
 */
class WebFetchTool : Tool {
    override val name = "web_fetch"
    override val description =
        "Fetch a webpage by URL and read its content as clean structured markdown. " +
            "URLs from github.com, stackoverflow.com, wikipedia.org, reddit.com, " +
            "hacker news, arxiv, docs.* sites, dev.to, medium and similar are " +
            "automatically routed through specialised extractors that pull just " +
            "the relevant content (e.g. README + repo metadata + file tree for " +
            "GitHub, question + accepted answer for SO, infobox + summary for " +
            "Wikipedia). " +
            "GitHub WORKFLOW for reading source code: " +
            "(1) fetch github.com/OWNER/REPO to see the README and top-level file tree, " +
            "(2) fetch github.com/OWNER/REPO/tree/BRANCH/SUBDIR to list files in a subdirectory, " +
            "(3) fetch github.com/OWNER/REPO/blob/BRANCH/PATH to read a specific file's source. " +
            "BRANCH is usually 'main' or 'master'. " +
            "Use this when you have ONE specific URL to read - e.g. when search " +
            "results pointed at something specific or the user gave you a URL. " +
            "For broader research use the `search` or `research_topic` tools."

    override val parameters: JsonObject = schema {
        stringParam(
            "url",
            "Full URL of the page to fetch, including https://. Must be a valid URL.",
            required = true
        )
        intParam(
            "max_chars",
            "Maximum characters of content to return. Defaults to 8000. Range 500-30000.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val url = args.stringArg("url")?.trim()
            ?: return "ERROR: missing 'url' parameter"
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "ERROR: url must start with http:// or https://"
        }
        val maxChars = (args.intArg("max_chars") ?: 8000).coerceIn(500, 30000)
        val conversationId = StateManager.activeConversationId.value ?: "default"
        val tStart = System.currentTimeMillis()
        android.util.Log.i("BabySearch", "[WebFetch] called url=$url maxChars=$maxChars")

        return withContext(Dispatchers.IO) {
            // Persistent cache check
            PersistentSearchCache.loadFetch(ctx, conversationId, url)?.let { cached ->
                val md = cached.markdown
                val truncated = if (md.length > maxChars) {
                    md.substring(0, maxChars) +
                        "\n\n[... ${md.length - maxChars} more chars - increase max_chars]"
                } else md
                android.util.Log.i(
                    "BabySearch",
                    "[WebFetch] CACHE-HIT type=${cached.contentType} " +
                        "stored=${md.length} returned=${truncated.length} url=$url"
                )
                return@withContext buildString {
                    append("Fetched: $url (cached)\n")
                    append("Content type: ${cached.contentType}\n")
                    append("Content (${truncated.length} chars):\n\n")
                    append(truncated)
                }
            }

            // Route through dispatcher (per-domain extractors)
            val extracted = ExtractorDispatcher.extract(url)
            if (extracted != null) {
                PersistentSearchCache.saveFetch(
                    ctx, conversationId, url, extracted.markdown, extracted.contentType
                )
                val md = extracted.markdown
                val truncated = if (md.length > maxChars) {
                    md.substring(0, maxChars) +
                        "\n\n[... ${md.length - maxChars} more chars - increase max_chars]"
                } else md
                android.util.Log.i(
                    "BabySearch",
                    "[WebFetch] EXTRACTED type=${extracted.contentType} " +
                        "extracted=${md.length} returned=${truncated.length} " +
                        "took=${System.currentTimeMillis() - tStart}ms url=$url"
                )
                return@withContext buildString {
                    append("Fetched: $url\n")
                    append("Content type: ${extracted.contentType}\n")
                    append("Content (${truncated.length} chars):\n\n")
                    append(truncated)
                }
            }

            // Last-ditch raw fallback: non-HTML content (JSON APIs, plain text,
            // RSS, etc.) where the extractors can't help.
            android.util.Log.w(
                "BabySearch",
                "[WebFetch] no extractor matched, using raw fallback url=$url"
            )
            val raw = rawFallback(url, maxChars)
            android.util.Log.i(
                "BabySearch",
                "[WebFetch] RAW-FALLBACK done returned=${raw.length} " +
                    "took=${System.currentTimeMillis() - tStart}ms url=$url"
            )
            raw
        }
    }

    private fun rawFallback(url: String, maxChars: Int): String {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36")
                .header("Accept", "*/*")
                .header("Accept-Language", "en-GB,en;q=0.9")
                .build()
            HttpClientHolder.client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return "ERROR: HTTP ${resp.code} ${resp.message} fetching $url"
                }
                val body = resp.body?.string() ?: return "ERROR: empty response body"
                val cleaned = body.replace(Regex("[ \\t]+"), " ").trim()
                val truncated = if (cleaned.length > maxChars) {
                    cleaned.substring(0, maxChars) + "\n\n[... ${cleaned.length - maxChars} more chars truncated.]"
                } else cleaned
                buildString {
                    append("Fetched: $url\n")
                    append("Content type: raw\n")
                    append("Content (${truncated.length} chars):\n\n")
                    append(truncated)
                }
            }
        } catch (e: Exception) {
            "ERROR: failed to fetch $url - ${e.javaClass.simpleName}: ${e.message ?: "no details"}"
        }
    }
}
