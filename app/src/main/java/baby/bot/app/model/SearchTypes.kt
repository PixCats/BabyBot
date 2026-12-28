package baby.bot.app.model

/**
 * Intent type for a search. Drives:
 *   - Which queries get fanned out (site filters etc)
 *   - Which host categories get boosted in scoring
 *   - Which content shapes are preferred (e.g. CODE wants code blocks)
 *   - TTL on the persistent cache
 *
 * Picked by the LLM via the `type` parameter on the `search` tool. Auto-
 * detected from the query string if the model omits it.
 */
enum class SearchIntent {
    /** Plain web search, no boosting. Default fallback. */
    GENERAL,

    /** Programming/code questions. Boosts SO, GitHub, official language docs. */
    CODE,

    /** Documentation lookup. Boosts official docs, MDN, language refs. */
    DOCS,

    /** GitHub-specific. Site-restricted. */
    GITHUB,

    /** Stack Overflow Q&A only. Site-restricted. */
    STACKOVERFLOW,

    /** Article/blog content with code blocks. Boosts dev.to, medium, hashnode. */
    MARKDOWN
}

/**
 * How thorough a search should be. Drives:
 *   - Number of fan-out queries
 *   - Number of pages auto-fetched after search
 *   - Total digest size budget
 *
 * Adaptive so small models on cheap hardware can pick `quick` and still get
 * useful output, while big models can pick `deep` and get a full briefing.
 */
enum class SearchDepth(
    val fanoutQueries: Int,
    val fetchTopN: Int,
    val perSourceCharBudget: Int,
    val totalCharBudget: Int
) {
    /** Fast Q&A. 1 query, top 3 fetched, ~5k chars total. */
    QUICK(fanoutQueries = 1, fetchTopN = 3, perSourceCharBudget = 1500, totalCharBudget = 5000),

    /** Default balance. 2 queries, top 6 fetched, ~12k chars total. */
    NORMAL(fanoutQueries = 2, fetchTopN = 6, perSourceCharBudget = 2000, totalCharBudget = 12000),

    /** Build/research. 4 queries, top 12 fetched, ~30k chars total. */
    DEEP(fanoutQueries = 4, fetchTopN = 12, perSourceCharBudget = 2500, totalCharBudget = 30000);

    companion object {
        fun fromString(s: String?): SearchDepth = when (s?.uppercase()) {
            "QUICK" -> QUICK
            "DEEP" -> DEEP
            else -> NORMAL
        }
    }
}

/**
 * Bucket-style classification of a host. Used by the scorer instead of
 * per-host numeric scores - easier to extend (just add a host to a category)
 * and easier to reason about (no magic numbers spread across the codebase).
 */
enum class HostCategory {
    /** Official documentation: docs.*, MDN, kotlinlang.org, python.org, etc. */
    OFFICIAL_DOCS,

    /** Q&A community: SO, stackexchange. */
    Q_AND_A,

    /** Code hosts: GitHub, GitLab, gist. */
    CODE_HOST,

    /** Encyclopedic: Wikipedia, Wiktionary. */
    ENCYCLOPEDIA,

    /** Package registries: PyPI, npm, crates.io, mavencentral. */
    PACKAGE_REGISTRY,

    /** High-quality dev blogs: dev.to, hashnode, freeCodeCamp. */
    BLOG_HIGH_QUALITY,

    /** Discussion forums with often-useful content: Reddit, HackerNews. */
    COMMUNITY,

    /** Generic blogs: medium, substack, personal sites. */
    BLOG,

    /** Academic: arxiv, scholar, researchgate. */
    ACADEMIC,

    /** Known low-quality SEO mills: w3schools, tutorialspoint, geeksforgeeks. */
    LOW_QUALITY,

    /** Anything not yet classified. */
    UNKNOWN
}

/**
 * The pre-fetch ranking score for a single search result. Decomposed so
 * the LLM (and us, debugging) can see WHY something ranked where it did.
 */
data class HostScore(
    val category: HostCategory,
    val hostScore: Int,           // 0-100 from category × intent priority
    val snippetScore: Int,        // 0-100 from keyword density in snippet
    val total: Int = hostScore + snippetScore
)

/**
 * The post-fetch enrichment score for a single fetched page.
 */
data class ContentScore(
    val contentRelevance: Int,    // 0-100 keyword density in fetched content
    val structureBonus: Int,      // 0-50 has-code-blocks for CODE, has-headings for DOCS
    val lengthSanity: Int,        // 0-30 not too thin, not enormous boilerplate
    val total: Int = contentRelevance + structureBonus + lengthSanity
)

/**
 * Final composite score visible to the LLM. The breakdown is rendered
 * inline in the digest so the LLM can trust the ranking.
 */
data class CombinedScore(
    val host: HostScore,
    val content: ContentScore?,    // null if fetch failed
    val total: Int = host.total + (content?.total ?: 0)
)

/**
 * One source in a research digest. The LLM never sees raw HTML or unranked
 * search results - it sees a list of these, ordered by score, with content
 * already cleaned and capped.
 */
data class DigestSource(
    val rank: Int,                  // 1-indexed
    val rankLabel: String,          // "Top match", "2nd match", etc.
    val title: String,
    val url: String,
    val score: CombinedScore,
    val markdown: String,           // already capped to perSourceCharBudget
    val contentType: String         // "github", "stackoverflow", "docs", etc.
)

/**
 * The complete output of a search call. Serialized to text for the LLM and
 * also rendered as visual cards in the chat UI.
 */
data class ResearchDigest(
    val originalQuery: String,
    val intent: SearchIntent,
    val depth: SearchDepth,
    val fanoutQueries: List<String>,
    val sources: List<DigestSource>,
    val images: List<SearchImageResult> = emptyList(),  // collected from SearchManager bundles
    val totalCandidates: Int,        // how many results were considered before ranking
    val skippedFetches: Int          // how many fetches failed
)
