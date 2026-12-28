package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.SearchManager
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.search.DigestFormatter
import baby.bot.app.managers.search.SearchOrchestrator
import baby.bot.app.model.SearchDepth
import baby.bot.app.model.SearchImageResult
import baby.bot.app.model.SearchIntent
import baby.bot.app.model.SearchResult
import baby.bot.app.model.SearchResultBundle
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonObject

/**
 * The single search tool exposed to the LLM. Combines query fan-out,
 * intent-aware ranking, auto-fetching of top results, and ranked digest
 * output - all in one tool call.
 *
 * Replaces the old web_search + smart_search.
 *
 * Designed so 8B+ models can use it well:
 *   - The tool does the heavy lifting (search, score, fetch, rank, digest)
 *   - The LLM just provides a query and (optionally) intent + depth
 *   - The output is pre-digested clean markdown the model can ground on
 */
class SearchTool : Tool {
    override val name = "search"
    override val description =
        "Intent-aware search with auto-fetch of top results. Replaces plain web_search " +
            "for almost every use case. Provide a query (required), a type (recommended) " +
            "and a depth (optional). The tool fans out 1-4 sub-queries based on depth, " +
            "merges + dedupes + ranks results by host quality and content relevance, " +
            "auto-fetches the top sources in parallel, and returns a structured digest " +
            "with each source's content already cleaned to markdown - NOT raw HTML. " +
            "\n\nIMAGES: this tool ALSO returns up to 8 real web images alongside the " +
            "text digest. They appear as a horizontally-scrollable image strip in the " +
            "chat for the user. ALWAYS prefer this tool over generate_image when the " +
            "user asks to SEE existing photos of something real - 'show me pictures of " +
            "Transylvania', 'what does the Eiffel Tower look like', 'find photos of " +
            "Onyx the cat breed'. The user is asking for REAL photos, not synthetic " +
            "AI-drawn ones. Use generate_image ONLY when the user explicitly asks to " +
            "draw/create/imagine something that doesn't exist as a real photo. " +
            "\n\nType values:\n" +
            "  GENERAL - default, no host boosting\n" +
            "  CODE - programming questions; boosts SO + GitHub + official docs\n" +
            "  DOCS - documentation lookup; boosts MDN + docs.* + language refs\n" +
            "  GITHUB - github only (site-restricted)\n" +
            "  STACKOVERFLOW - SO only (site-restricted)\n" +
            "  MARKDOWN - blog/article content with code; boosts dev.to/medium/hashnode\n" +
            "\nDepth values:\n" +
            "  quick - 1 query, top 3 sources, ~5k chars total. Fast Q&A.\n" +
            "  normal - 2 queries, top 6 sources, ~12k chars total (default).\n" +
            "  deep - 4 queries, top 12 sources, ~30k chars total. For build/research.\n" +
            "\nThe digest is your source of truth - cite specific facts from it. Each " +
            "source shows a score breakdown so you can trust the ranking. If a source's " +
            "score looks low, the content is also probably low quality - weight " +
            "high-scoring sources more in your answer."

    override val parameters: JsonObject = schema {
        stringParam(
            "query",
            "The search query as the user would phrase it. Keep it natural; " +
                "the tool handles query rewriting internally.",
            required = true
        )
        stringParam(
            "type",
            "Search intent type: GENERAL, CODE, DOCS, GITHUB, STACKOVERFLOW, or MARKDOWN. " +
                "Auto-detected from the query if you omit it. Pass it explicitly when you " +
                "know the kind of source matters.",
            required = false
        )
        stringParam(
            "depth",
            "Search depth: quick / normal / deep. Default normal. Use 'quick' for " +
                "fast factual Q&A, 'deep' for build/research where breadth matters.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val query = args.stringArg("query")?.trim()
            ?: return "ERROR: missing 'query' parameter"
        if (query.isBlank()) return "ERROR: query cannot be empty"

        val intent = parseIntent(args.stringArg("type"), query)
        val depth = SearchDepth.fromString(args.stringArg("depth"))
        val conversationId = StateManager.activeConversationId.value ?: "default"
        android.util.Log.i("BabySearch", "[SearchTool] called query=\"$query\" intent=$intent depth=$depth")

        val digest = SearchOrchestrator.orchestrate(
            ctx = ctx,
            conversationId = conversationId,
            query = query,
            intent = intent,
            depth = depth
        )

        // Cache an in-memory bundle keyed by query so recall_search finds it.
        // The bundle stores the digest source URLs as SearchResults (the
        // existing visual cards system renders these). Images are carried
        // through from the orchestrator's merged image set.
        val bundle = SearchResultBundle(
            query = query,
            provider = "Search[$intent/$depth]",
            results = digest.sources.map { src ->
                SearchResult(title = src.title, url = src.url, snippet = src.markdown.take(200))
            },
            images = digest.images
        )
        SearchManager.cacheManually(query, bundle)

        // Found images are other people's work: they're shown in the card as
        // "found online", and the model must credit them, never claim them.
        val hosts = digest.images.mapNotNull { im ->
            try { java.net.URL(im.sourceUrl ?: im.url).host.removePrefix("www.") } catch (_: Exception) { null }
        }.distinct().take(6)
        val credit = if (digest.images.isNotEmpty())
            "\n\nThese are found images (from ${hosts.joinToString().ifEmpty { "the web" }}) - credit the source, never present them as your own work or as generated."
        else ""
        return DigestFormatter.format(digest) + credit + "\n\n" + bundle.toEmbed()
    }

    /**
     * Pick an intent. Explicit > auto-detect from query > GENERAL.
     */
    private fun parseIntent(typeArg: String?, query: String): SearchIntent {
        if (typeArg != null) {
            try { return SearchIntent.valueOf(typeArg.uppercase()) } catch (_: Exception) { }
        }
        return autoDetect(query)
    }

    /**
     * Light auto-detection. Only kicks in when LLM doesn't pass an explicit type.
     * Conservative - returns GENERAL unless the query strongly indicates otherwise.
     */
    private fun autoDetect(query: String): SearchIntent {
        val q = query.lowercase()
        return when {
            "site:stackoverflow" in q -> SearchIntent.STACKOVERFLOW
            "site:github" in q -> SearchIntent.GITHUB
            // Coding signals
            Regex("\\b(error|exception|traceback|syntax|null pointer|segfault)\\b").containsMatchIn(q) -> SearchIntent.CODE
            Regex("\\b(how (do|to|can) i .* (in|using) (kotlin|python|java|javascript|typescript|rust|go|swift|c\\+\\+|c#|ruby|php))\\b")
                .containsMatchIn(q) -> SearchIntent.CODE
            Regex("\\b(function|method|class|variable|loop|array|hashmap|dictionary)\\b").containsMatchIn(q) &&
                Regex("\\b(kotlin|python|java|javascript|typescript|rust|go)\\b").containsMatchIn(q) -> SearchIntent.CODE
            // Docs signals
            Regex("\\b(documentation|api reference|api docs|reference for|spec for)\\b").containsMatchIn(q) -> SearchIntent.DOCS
            else -> SearchIntent.GENERAL
        }
    }
}
