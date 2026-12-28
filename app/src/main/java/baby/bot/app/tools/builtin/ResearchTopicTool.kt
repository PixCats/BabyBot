package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.search.DigestFormatter
import baby.bot.app.managers.search.SearchOrchestrator
import baby.bot.app.model.SearchDepth
import baby.bot.app.model.SearchIntent
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Orchestrated multi-stage research tool. The LLM provides:
 *   - topic: short phrase describing the overall research goal
 *   - sub_questions: an array of specific things it needs to know
 *   - depth (optional)
 *
 * The tool then runs `search` once per sub-question (in parallel), each
 * with intent auto-detected per sub-q. Returns one consolidated digest
 * with sub-question section headers.
 *
 * Generic by design: no hardcoded topics, sources, or sub-questions.
 * The LLM decides what to research; the tool just does the work.
 *
 * Why have this separate from `search`: model can express research as
 * "I need to know A, B, C and D" and get all answered in one tool call,
 * rather than having to do search → fetch → search → fetch... in a loop.
 * Saves tool-call rounds and gives small models a clearer mental model.
 */
class ResearchTopicTool : Tool {
    override val name = "research_topic"
    override val description =
        "Multi-stage research orchestrator. Use this for build tasks, planning " +
            "tasks, or any request where you need to know SEVERAL related things " +
            "before answering. You provide:\n" +
            "  - topic: a short phrase describing what you're researching\n" +
            "  - sub_questions: an array of specific questions you need answered\n" +
            "  - depth (optional): quick / normal / deep\n" +
            "The tool runs a search per sub-question in parallel, fetches the " +
            "best sources for each, and returns a single digest organized by " +
            "sub-question. Each section has its own ranked sources with score " +
            "breakdowns. Use the digest as your source of truth.\n\n" +
            "IMAGES: this tool ALSO returns up to 12 real web images aggregated " +
            "across all the sub-questions, deduped by URL. They show in the chat as " +
            "a horizontally-scrollable image strip. So if the user asks something " +
            "like 'plan a 2-week Romania road trip' or 'tell me about hiking the " +
            "Cotswolds', they get both the written plan AND real photos of the " +
            "places mentioned - no need to call generate_image separately. " +
            "Use generate_image ONLY for synthetic AI-drawn imagery the user " +
            "explicitly asks for ('draw me X', 'create an image of Y').\n\n" +
            "Examples of when to use this:\n" +
            "  - User asks you to BUILD something complex - decompose into the " +
            "concepts/libraries/patterns you need, research each.\n" +
            "  - User asks for a PLAN - decompose into the data points needed " +
            "(distances, times, options, etc.), research each.\n" +
            "  - User asks a research question that has multiple distinct parts.\n" +
            "When NOT to use this: simple lookups (use `search` instead), " +
            "questions with one obvious answer (use `search` quick depth), " +
            "or any request you can already answer without research."

    override val parameters: JsonObject = schema {
        stringParam(
            "topic",
            "Short phrase describing the overall research goal. Used as the " +
                "header in the output and for caching.",
            required = true
        )
        arrayParam(
            "sub_questions",
            "Array of SPECIFIC information needs to research. 2-8 entries. " +
                "Each sub-question must be a CONCRETE thing whose answer is " +
                "a fact, library, API detail, code pattern, technique, or " +
                "data point you can paste into a plan. NOT a rephrasing of " +
                "the user's prompt. The user's prompt is the GOAL; sub_" +
                "questions are the SPECIFIC GAPS IN YOUR KNOWLEDGE you need " +
                "filled to reach that goal.\n" +
                "\n" +
                "DECOMPOSE BEFORE FILLING THIS FIELD. Ask yourself: what " +
                "specific facts / libraries / code patterns / data don't I " +
                "already know that I'd need to build or answer this? Each " +
                "of those gaps is one sub-question.\n" +
                "\n" +
                "Example - user asks 'build a 3D earth-moon simulation in a " +
                "single HTML file for Chrome':\n" +
                "  BAD (lazy echo): ['3D earth moon simulation', '3D earth " +
                "moon javascript', 'three.js earth moon']\n" +
                "  GOOD (decomposed needs): ['earth and moon relative size " +
                "and orbital distance for a non-to-scale but plausible " +
                "visualisation', 'three.js single-file setup with importmap " +
                "for no-build use', 'creating a glowing sun light source " +
                "with three.js PointLight + bloom', 'simple textured sphere " +
                "without external image dependencies in three.js']\n" +
                "\n" +
                "Order entries by importance: if the digest hits the size " +
                "budget, later entries get cut.",
            required = true
        )
        stringParam(
            "depth",
            "Depth per sub-question: quick / normal / deep. Default normal. " +
                "Use 'quick' if you have many sub-questions to keep total budget " +
                "manageable; 'deep' for fewer, more thorough sub-questions.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val topic = args.stringArg("topic")?.trim()
            ?: return "ERROR: missing 'topic' parameter"
        if (topic.isBlank()) return "ERROR: topic cannot be empty"

        val subs = parseSubQuestions(args)
            ?: return "ERROR: 'sub_questions' must be a non-empty array of strings"

        val depth = SearchDepth.fromString(args.stringArg("depth"))
        val conversationId = StateManager.activeConversationId.value ?: "default"
        android.util.Log.i("BabySearch", "[ResearchTopic] called topic=\"$topic\" subs=${subs.size} depth=$depth")
        subs.forEachIndexed { i, q -> android.util.Log.d("BabySearch", "[ResearchTopic]   sub-q${i + 1}: \"$q\"") }

        // Run all sub-question searches in parallel
        val digests = withContext(Dispatchers.IO) {
            coroutineScope {
                subs.map { subQ ->
                    async {
                        val intent = autoDetect(subQ)
                        val d = SearchOrchestrator.orchestrate(
                            ctx = ctx,
                            conversationId = conversationId,
                            query = subQ,
                            intent = intent,
                            depth = depth
                        )
                        subQ to d
                    }
                }.map { it.await() }
            }
        }

        // Cache each sub-question's bundle individually under the sub-q text,
        // so the user (and the LLM via recall_search) can later pull up
        // results for a specific sub-question. Plus a merged bundle keyed
        // under the topic so calling recall_search with the topic returns
        // a representative slice of everything.
        for ((subQ, digest) in digests) {
            val subBundle = baby.bot.app.model.SearchResultBundle(
                query = subQ,
                provider = "Research[${digest.intent}/${digest.depth}]",
                results = digest.sources.map { src ->
                    baby.bot.app.model.SearchResult(
                        title = src.title,
                        url = src.url,
                        snippet = src.markdown.take(200)
                    )
                },
                // Each sub-q's own image set (carried through from search)
                images = digest.images
            )
            baby.bot.app.managers.SearchManager.cacheManually(subQ, subBundle)
        }

        // Build a merged bundle for the chat-card UI: top 2 sources per
        // sub-question, deduped by URL, capped at 12 cards total. Keyed
        // under the topic so it renders as one cohesive card row.
        // Images are aggregated across all sub-questions, deduped by URL,
        // capped at 12 - so the chat shows visual context too.
        val mergedResults = mutableListOf<baby.bot.app.model.SearchResult>()
        val seenUrls = mutableSetOf<String>()
        for ((_, digest) in digests) {
            digest.sources.take(2).forEach { src ->
                if (src.url !in seenUrls) {
                    seenUrls.add(src.url)
                    mergedResults.add(
                        baby.bot.app.model.SearchResult(
                            title = src.title,
                            url = src.url,
                            snippet = src.markdown.take(200)
                        )
                    )
                }
            }
        }
        val mergedImagesByUrl = linkedMapOf<String, baby.bot.app.model.SearchImageResult>()
        for ((_, digest) in digests) {
            for (img in digest.images) {
                if (img.url !in mergedImagesByUrl) {
                    mergedImagesByUrl[img.url] = img
                }
            }
        }
        val topicBundle = baby.bot.app.model.SearchResultBundle(
            query = topic,
            provider = "Research[$depth, ${subs.size} sub-questions]",
            results = mergedResults.take(12),
            images = mergedImagesByUrl.values.take(12).toList()
        )
        baby.bot.app.managers.SearchManager.cacheManually(topic, topicBundle)

        // Build LLM-facing digest text + the embed block for the UI.
        val digestText = buildString {
            append("===== RESEARCH BUNDLE: $topic =====\n\n")
            append("Researched ${subs.size} sub-question(s) in parallel. Each section ")
            append("below has its own ranked sources with score breakdowns. Treat the ")
            append("entire bundle as your source of truth - reference specific facts ")
            append("from it. Sub-questions are ordered as you provided them.\n\n")
            digests.forEachIndexed { idx, (subQ, digest) ->
                append("\n## Sub-question ${idx + 1}: $subQ\n\n")
                append(DigestFormatter.format(digest))
                append("\n")
            }
            append("===== END RESEARCH BUNDLE =====\n")
        }
        // Append the embed block - the chat UI scans for this and renders
        // the bundle as visual cards. Without this, the user sees no cards
        // at all even though research was successful.
        return digestText + "\n\n" + topicBundle.toEmbed()
    }

    /**
     * Parse sub_questions array. Accepts JSON string array. Trims & dedupes.
     */
    private fun parseSubQuestions(args: JsonObject): List<String>? {
        val el = args.get("sub_questions") ?: return null
        if (!el.isJsonArray) return null
        val arr: JsonArray = el.asJsonArray
        val result = mutableListOf<String>()
        for (i in 0 until arr.size()) {
            val item = arr[i]
            if (item.isJsonPrimitive && item.asJsonPrimitive.isString) {
                val s = item.asString.trim()
                if (s.isNotEmpty() && s !in result) result.add(s)
            }
        }
        return if (result.isEmpty()) null else result.take(8)
    }

    /**
     * Auto-detect intent per sub-question. Matches SearchTool's logic.
     */
    private fun autoDetect(query: String): SearchIntent {
        val q = query.lowercase()
        return when {
            "site:stackoverflow" in q -> SearchIntent.STACKOVERFLOW
            "site:github" in q -> SearchIntent.GITHUB
            Regex("\\b(error|exception|traceback|syntax|null pointer|segfault)\\b").containsMatchIn(q) -> SearchIntent.CODE
            Regex("\\b(how (do|to|can) i .* (in|using) (kotlin|python|java|javascript|typescript|rust|go|swift|c\\+\\+|c#|ruby|php))\\b")
                .containsMatchIn(q) -> SearchIntent.CODE
            Regex("\\b(function|method|class|variable|loop|array|hashmap|dictionary)\\b").containsMatchIn(q) &&
                Regex("\\b(kotlin|python|java|javascript|typescript|rust|go)\\b").containsMatchIn(q) -> SearchIntent.CODE
            Regex("\\b(documentation|api reference|api docs|reference for|spec for)\\b").containsMatchIn(q) -> SearchIntent.DOCS
            else -> SearchIntent.GENERAL
        }
    }
}
