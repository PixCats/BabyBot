package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.SearchManager
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonObject

/**
 * Look up the results of a previous web_search WITHOUT going to the network.
 *
 * SearchManager keeps an LRU cache (30 entries) of recent searches in this
 * conversation. This tool exposes that cache to the LLM. Useful when the
 * user asks a follow-up question that wants the same data already fetched
 * earlier ("ok now compile those into a JSON" / "from the diesel data,
 * what's the cheapest").
 *
 * Cache is cleared when the user switches/starts a new conversation.
 *
 * Two modes:
 *   - With `query`: returns the cached bundle for that exact query (or a
 *     close match). Format mirrors web_search output.
 *   - Without `query`: lists all cached query strings so the LLM can see
 *     what's available.
 */
class RecallSearchTool : Tool {
    override val name = "recall_search"
    override val description =
        "Recall results from a PREVIOUS web_search in this conversation without re-running it. Use this when the user references earlier search data ('compile those', 'from those results') and you want to ground in the same snippets without burning another search. With `query` arg = retrieve that specific search; without = list all cached search queries so you can see what's available."

    override val parameters: JsonObject = schema {
        stringParam(
            "query",
            "The original search query you want to recall. Optional - if omitted, returns the list of cached queries.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val q = args.stringArg("query")?.trim()
        val conversationId = baby.bot.app.managers.StateManager.activeConversationId.value

        // List mode: combine in-memory and on-disk queries
        if (q.isNullOrBlank()) {
            val memQueries = SearchManager.cachedQueries()
            val diskQueries = if (conversationId != null) {
                baby.bot.app.managers.search.PersistentSearchCache.listQueries(ctx, conversationId)
            } else emptyList()
            val combined = (memQueries + diskQueries).distinct()
            return if (combined.isEmpty()) {
                "No previous searches cached in this conversation."
            } else {
                buildString {
                    append("Cached searches (most recent first):\n")
                    combined.forEachIndexed { idx, query ->
                        append("${idx + 1}. \"$query\"\n")
                    }
                    append("\nCall recall_search with one of these query strings to retrieve the results.")
                }
            }
        }

        // Recall mode: in-memory exact -> in-memory fuzzy -> on-disk exact
        val direct = SearchManager.recallCached(q)
        val bundle = direct ?: run {
            val words = q.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
            SearchManager.cachedQueries().firstNotNullOfOrNull { cached ->
                if (words.all { it in cached.lowercase() }) {
                    SearchManager.recallCached(cached)
                } else null
            }
        } ?: run {
            if (conversationId != null) {
                baby.bot.app.managers.search.PersistentSearchCache.loadBundle(ctx, conversationId, q)
                    ?.also { SearchManager.cacheManually(q, it) }   // rehydrate in-memory
            } else null
        } ?: return "No cached results for \"$q\". Either the query was never searched " +
            "in this conversation, or it was evicted. Run `search` or `research_topic` to fetch fresh."

        // Format identically to a fresh web_search summary so the LLM treats it
        // the same way (grounding rules apply).
        return buildString {
            append("=== CACHED SEARCH RESULTS - USE THESE ===\n")
            append("These are real results from a previous search in this conversation. ")
            append("Treat them as your source of truth. Use specific facts, numbers, ")
            append("dates from the snippets. If a snippet is too short, call web_fetch ")
            append("on the URL for the full page.\n\n")
            append("Query: \"")
            append(bundle.query)
            append("\" (originally via ")
            append(bundle.provider.removeSuffix(" [cached]"))
            append(", now from cache)\n\n")
            if (bundle.results.isEmpty() && bundle.images.isEmpty()) {
                append("(no results were stored)")
            } else {
                bundle.results.forEachIndexed { idx, r ->
                    append("${idx + 1}. ${r.title}\n")
                    append("   url: ${r.url}\n")
                    if (r.snippet.isNotBlank()) {
                        append("   snippet: ${r.snippet.take(500)}\n")
                    }
                    append("\n")
                }
                if (bundle.images.isNotEmpty()) {
                    append("(${bundle.images.size} image results also available)\n")
                }
            }
            append("=== END CACHED RESULTS ===")
        }
    }
}
