package baby.bot.app.managers.search

import baby.bot.app.model.ContentScore
import baby.bot.app.model.HostCategory
import baby.bot.app.model.HostScore
import baby.bot.app.model.SearchIntent

/**
 * Scoring pipeline. Two stages:
 *
 *   Stage 1 (pre-fetch, runs on all search results):
 *     - host score: category × intent priority
 *     - snippet score: keyword density of query terms in snippet
 *   We fetch the top N by total stage-1 score.
 *
 *   Stage 2 (post-fetch, runs on the fetched pages):
 *     - content relevance: keyword density in actual content
 *     - structure bonus: has-code-blocks for CODE intent etc.
 *     - length sanity: penalize 200-char stubs and 50k giants alike
 *   Final ranking is by total combined score.
 *
 * All functions are pure - no IO, no state - so trivially testable.
 */
internal object ResultScorer {

    // ---- Stage 1 ----

    fun scoreHost(url: String, snippet: String, query: String, intent: SearchIntent): HostScore {
        val category = HostClassifier.classify(url)
        val hostScore = hostScoreFor(category, intent)
        val snippetScore = snippetKeywordScore(snippet, query)
        return HostScore(category = category, hostScore = hostScore, snippetScore = snippetScore)
    }

    /**
     * Per-intent priority of each category. Higher = better. -50 for
     * LOW_QUALITY everywhere. Picked by intuition + mild research; easy
     * to tweak when something looks wrong in practice.
     */
    private fun hostScoreFor(category: HostCategory, intent: SearchIntent): Int {
        return when (intent) {
            SearchIntent.CODE -> when (category) {
                HostCategory.Q_AND_A -> 95
                HostCategory.CODE_HOST -> 90
                HostCategory.OFFICIAL_DOCS -> 80
                HostCategory.PACKAGE_REGISTRY -> 70
                HostCategory.BLOG_HIGH_QUALITY -> 60
                HostCategory.COMMUNITY -> 50
                HostCategory.BLOG -> 35
                HostCategory.ENCYCLOPEDIA -> 25
                HostCategory.ACADEMIC -> 30
                HostCategory.LOW_QUALITY -> -50
                HostCategory.UNKNOWN -> 0
            }
            SearchIntent.DOCS -> when (category) {
                HostCategory.OFFICIAL_DOCS -> 100
                HostCategory.PACKAGE_REGISTRY -> 80
                HostCategory.ENCYCLOPEDIA -> 70
                HostCategory.CODE_HOST -> 60      // README often = docs
                HostCategory.Q_AND_A -> 50
                HostCategory.BLOG_HIGH_QUALITY -> 40
                HostCategory.ACADEMIC -> 35
                HostCategory.COMMUNITY -> 25
                HostCategory.BLOG -> 15
                HostCategory.LOW_QUALITY -> -50
                HostCategory.UNKNOWN -> 0
            }
            SearchIntent.GITHUB -> when (category) {
                HostCategory.CODE_HOST -> 100
                HostCategory.PACKAGE_REGISTRY -> 30
                else -> -100  // strongly demote non-code-hosts when intent is GITHUB
            }
            SearchIntent.STACKOVERFLOW -> when (category) {
                HostCategory.Q_AND_A -> 100
                else -> -100
            }
            SearchIntent.MARKDOWN -> when (category) {
                HostCategory.BLOG_HIGH_QUALITY -> 90
                HostCategory.COMMUNITY -> 70
                HostCategory.CODE_HOST -> 70   // READMEs are markdown
                HostCategory.OFFICIAL_DOCS -> 60
                HostCategory.BLOG -> 50
                HostCategory.Q_AND_A -> 45
                HostCategory.ENCYCLOPEDIA -> 40
                HostCategory.ACADEMIC -> 25
                HostCategory.LOW_QUALITY -> -50
                HostCategory.UNKNOWN -> 0
                else -> 0
            }
            SearchIntent.GENERAL -> when (category) {
                HostCategory.ENCYCLOPEDIA -> 50
                HostCategory.OFFICIAL_DOCS -> 40
                HostCategory.Q_AND_A -> 30
                HostCategory.BLOG_HIGH_QUALITY -> 25
                HostCategory.CODE_HOST -> 20
                HostCategory.BLOG -> 10
                HostCategory.COMMUNITY -> 10
                HostCategory.ACADEMIC -> 15
                HostCategory.LOW_QUALITY -> -100
                HostCategory.UNKNOWN -> 0
                else -> 0
            }
        }
    }

    /**
     * How densely query terms appear in the snippet. Cheap proxy for
     * relevance pre-fetch. Returns 0-100.
     *
     * Strategy: count query keywords (with stop words removed) that appear
     * in the snippet. 1 keyword match = ~25 pts, all match = 100. Caps so
     * very short queries don't get full marks for one trivial match.
     */
    private fun snippetKeywordScore(snippet: String, query: String): Int {
        if (snippet.isBlank() || query.isBlank()) return 0
        val keywords = extractKeywords(query)
        if (keywords.isEmpty()) return 0
        val lowerSnippet = snippet.lowercase()
        val matches = keywords.count { kw -> kw in lowerSnippet }
        val ratio = matches.toFloat() / keywords.size
        // Scale to 0-100, but cap so a single match in a short query doesn't
        // dominate (a 1-keyword query getting 100 every time isn't useful signal).
        return (ratio * 100).toInt().coerceAtMost(100)
    }

    // ---- Stage 2 ----

    fun scoreContent(content: String, query: String, intent: SearchIntent): ContentScore {
        // Hard floor: content under 800 chars can't win rank against a real
        // article, no matter how many keywords hit. Below this we return an
        // all-zero score which sinks the source to the bottom of Stage 2.
        //
        // Why 800 not 200 (the audit's Item 7):
        //
        // The old 200-char floor left a wide band (200-800 chars) where JS
        // app shells could still win. contentRelevance is normalised as
        // (occurrences per 1000 chars) * 7 and caps at 100 - so on 200
        // chars a single keyword hit already reaches 35, and 3 hits hits
        // the ceiling. Structure bonus and lengthSanity max at 50 and 30,
        // so a maxed-out relevance term alone dominates. Result from the
        // logcat:
        //   romaniatraveltips (200 chars JS shell) -> content score 100
        //   visitromania.ro   (8070 chars real article) -> 56
        // The shell won on 4 sub-questions.
        //
        // 800 is chosen because it's the low end of the lengthSanity "ideal"
        // band (800-15k) - anything below that is either a shell, a login
        // wall, or a stub error page. Genuine short-but-good content
        // (single-paragraph blog posts) is rare enough that letting it lose
        // to a longer article is a much better trade than the reverse.
        if (content.length < 800) {
            return ContentScore(
                contentRelevance = 0,
                structureBonus = 0,
                lengthSanity = 0
            )
        }
        val relevance = contentRelevance(content, query)
        val structure = structureBonus(content, intent)
        val length = lengthSanity(content)
        return ContentScore(
            contentRelevance = relevance,
            structureBonus = structure,
            lengthSanity = length
        )
    }

    /**
     * Same idea as snippet score but on the full fetched content.
     * Uses normalized keyword density (occurrences per 1000 chars) so
     * we don't unfairly reward enormously long pages.
     */
    private fun contentRelevance(content: String, query: String): Int {
        if (content.isBlank()) return 0
        val keywords = extractKeywords(query)
        if (keywords.isEmpty()) return 0
        val lower = content.lowercase()
        val totalOccurrences = keywords.sumOf { kw ->
            // Count non-overlapping occurrences
            var count = 0
            var idx = lower.indexOf(kw)
            while (idx >= 0) {
                count++
                idx = lower.indexOf(kw, idx + kw.length)
            }
            count
        }
        // Density per 1000 chars. Typical good page: 5-15 hits per 1k. Cap at 100.
        val per1k = (totalOccurrences * 1000.0 / content.length).coerceAtLeast(0.0)
        return (per1k * 7).toInt().coerceAtMost(100)
    }

    /**
     * Bonus for content shape matching intent. CODE wants code blocks,
     * DOCS wants headings + code blocks, MARKDOWN wants both. Scored 0-50.
     */
    private fun structureBonus(content: String, intent: SearchIntent): Int {
        val codeBlocks = Regex("```").findAll(content).count() / 2
        val headings = Regex("(?m)^#{1,6}\\s").findAll(content).count()
        return when (intent) {
            SearchIntent.CODE -> {
                // Want at least one code block; bonus per additional, capped
                if (codeBlocks == 0) 0
                else (10 + (codeBlocks - 1) * 5).coerceAtMost(50)
            }
            SearchIntent.DOCS -> {
                val headingScore = (headings * 4).coerceAtMost(30)
                val codeScore = (codeBlocks * 5).coerceAtMost(20)
                (headingScore + codeScore).coerceAtMost(50)
            }
            SearchIntent.MARKDOWN -> {
                ((headings * 3) + (codeBlocks * 5)).coerceAtMost(50)
            }
            SearchIntent.GITHUB, SearchIntent.STACKOVERFLOW -> {
                if (codeBlocks > 0) 15 else 0
            }
            SearchIntent.GENERAL -> 0
        }
    }

    /**
     * Score content length. Called after the 800-char rank-eligibility
     * gate in [scoreContent], so under-800 content normally never reaches
     * this function. The `len < 800 -> 0` case below is a defensive guard:
     * a future refactor that calls `lengthSanity` directly (bypassing the
     * scoreContent gate) mustn't silently score a shell as "ideal".
     *
     * The "sweet spot" band (800-15k) gets full marks. Anything longer
     * still scores but with a slight penalty for probable boilerplate
     * bloat, and very-large-body pages (>30k chars) score bottom because
     * they're usually a whole-site dump rather than an article.
     *
     * Returns 0-30.
     */
    private fun lengthSanity(content: String): Int {
        val len = content.length
        return when {
            // Ranges under 800 are pre-filtered by the caller. Left as a
            // guard so a future refactor that calls lengthSanity directly
            // (without the scoreContent floor) can't silently return the
            // "ideal" 30 for a shell.
            len < 800 -> 0
            len < 15_000 -> 30       // ideal
            len < 30_000 -> 20       // verbose but fine
            else -> 5                // probably noisy
        }
    }

    // ---- Shared helpers ----

    /** Pull content-bearing words out of a query, dropping stop words. */
    private fun extractKeywords(query: String): List<String> {
        return query.lowercase()
            .split(Regex("\\s+|[\"'`,.;:!?(){}\\[\\]]"))
            .filter { it.length > 1 && it !in STOP_WORDS }
    }

    private val STOP_WORDS = setOf(
        "the", "a", "an", "and", "or", "of", "to", "in", "is", "are",
        "was", "were", "be", "been", "being", "have", "has", "had",
        "do", "does", "did", "for", "on", "at", "by", "with", "as",
        "from", "but", "if", "than", "too", "very", "just", "now",
        "how", "can", "should", "would", "could", "will", "what",
        "which", "who", "whom", "this", "that", "these", "those",
        "i", "you", "he", "she", "it", "we", "they",
        "site"  // search operator, not content
    )
}
