package baby.bot.app.model

import com.google.gson.Gson
import com.google.gson.JsonParser

/**
 * One search result returned from the web_search tool. Carried through the
 * pipeline as JSON embedded in the tool-bubble text - the chat history view
 * extracts these blocks and renders them as visual cards.
 *
 * The entire tool result is serialized as:
 *
 *   [[search_results_v1]]
 *   { "query": "...", "provider": "...", "results": [...], "images": [...] }
 *   [[/search_results_v1]]
 *
 * Plain text before/after the block is also preserved for the LLM's summary.
 */
data class SearchResult(
    val title: String,
    val url: String,
    val snippet: String,
    val thumbnailUrl: String? = null
)

data class SearchImageResult(
    val url: String,
    val sourceUrl: String? = null,
    val title: String? = null
)

data class SearchResultBundle(
    val query: String,
    val provider: String,
    val results: List<SearchResult> = emptyList(),
    val images: List<SearchImageResult> = emptyList()
) {
    /** Wrap as a serialized block embeddable in chat text. */
    fun toEmbed(): String {
        val gson = Gson()
        val json = gson.toJson(this)
        return "$OPEN\n$json\n$CLOSE"
    }

    companion object {
        const val OPEN = "[[search_results_v1]]"
        const val CLOSE = "[[/search_results_v1]]"

        // Regex matches the embedded block - DOTALL so multi-line JSON works
        private val embedRegex = Regex(
            "\\[\\[search_results_v1]]\\s*(.*?)\\s*\\[\\[/search_results_v1]]",
            RegexOption.DOT_MATCHES_ALL
        )

        /** Extract a bundle from text containing a serialized embed. */
        fun extract(text: String): SearchResultBundle? {
            val match = embedRegex.find(text) ?: return null
            return try {
                val json = match.groupValues[1]
                val obj = JsonParser.parseString(json).asJsonObject
                val results = obj.getAsJsonArray("results")?.map {
                    val o = it.asJsonObject
                    SearchResult(
                        title = o.get("title")?.asString.orEmpty(),
                        url = o.get("url")?.asString.orEmpty(),
                        snippet = o.get("snippet")?.asString.orEmpty(),
                        thumbnailUrl = o.get("thumbnailUrl")?.let { t ->
                            if (t.isJsonNull) null else t.asString
                        }
                    )
                } ?: emptyList()
                val images = obj.getAsJsonArray("images")?.map {
                    val o = it.asJsonObject
                    SearchImageResult(
                        url = o.get("url")?.asString.orEmpty(),
                        sourceUrl = o.get("sourceUrl")?.let { t ->
                            if (t.isJsonNull) null else t.asString
                        },
                        title = o.get("title")?.let { t ->
                            if (t.isJsonNull) null else t.asString
                        }
                    )
                } ?: emptyList()
                SearchResultBundle(
                    query = obj.get("query")?.asString.orEmpty(),
                    provider = obj.get("provider")?.asString.orEmpty(),
                    results = results,
                    images = images
                )
            } catch (_: Exception) {
                null
            }
        }

        /** Strip the embed block from text, leaving any plain text around it. */
        fun stripEmbed(text: String): String {
            return embedRegex.replace(text, "").trim()
        }
    }
}
