package baby.bot.app.managers.search.extractors

import android.util.Log

/**
 * Parses Stack Overflow question pages. Output structure:
 *   # Question title
 *   Tags: kotlin, coroutines
 *   Score: 47
 *   ## Question
 *   ...question body, code blocks preserved...
 *   ## ✓ Accepted Answer
 *   ...answer body, code preserved...
 *   ## Other Top Answers
 *   ### Answer 1
 *   ...
 *
 * Strategy: regex out the structural blocks (question div, answer divs,
 * accepted-answer marker class), preserve code blocks as fenced markdown,
 * strip everything else cleanly. We don't try full DOM parsing because
 * SO HTML has known landmarks that are easy to grep.
 */
internal object StackOverflowExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://(?:www\\.)?stackoverflow\\.com/questions/").containsMatchIn(url) ||
            Regex("^https?://[a-z]+\\.stackexchange\\.com/questions/").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val title = extractTitle(html) ?: return null
            val tags = extractTags(html)
            val score = extractScore(html)
            val questionBody = extractQuestionBody(html) ?: return null
            val (accepted, others) = extractAnswers(html)

            val markdown = buildString {
                append("# $title\n\n")
                if (tags.isNotEmpty()) append("Tags: ${tags.joinToString(", ")}\n")
                if (score != null) append("Score: $score\n")
                append("\n## Question\n\n")
                append(questionBody)
                if (accepted != null) {
                    append("\n\n## ✓ Accepted Answer\n\n")
                    append(accepted)
                }
                if (others.isNotEmpty()) {
                    append("\n\n## Other Top Answers\n")
                    others.take(3).forEachIndexed { i, body ->
                        append("\n### Answer ${i + 1}\n\n")
                        append(body)
                    }
                }
            }
            ExtractedContent(title = title, markdown = markdown, contentType = "stackoverflow")
        } catch (e: Exception) {
            Log.w("BabySearch", "[SOExtractor] " + "extract failed: ${e.message}")
            null
        }
    }

    private fun extractTitle(html: String): String? {
        Regex("(?is)<a[^>]*class=\"[^\"]*question-hyperlink[^\"]*\"[^>]*>(.*?)</a>")
            .find(html)?.let { return ExtractorUtils.decodeEntities(stripTags(it.groupValues[1])).trim() }
        ExtractorUtils.extractTitle(html)?.let { full ->
            return full.substringBefore(" - Stack Overflow")
                .substringBefore(" - Stack Exchange")
                .trim()
        }
        return null
    }

    private fun extractTags(html: String): List<String> {
        return Regex("(?is)<a[^>]*class=\"[^\"]*post-tag[^\"]*\"[^>]*>([^<]+)</a>")
            .findAll(html)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    private fun extractScore(html: String): Int? {
        Regex("(?is)<span[^>]*itemprop=\"upvoteCount\"[^>]*>(\\d+)</span>")
            .find(html)?.let { return it.groupValues[1].toIntOrNull() }
        Regex("(?is)<div[^>]*class=\"[^\"]*question[^\"]*\"[^>]*data-score=\"(-?\\d+)\"")
            .find(html)?.let { return it.groupValues[1].toIntOrNull() }
        return null
    }

    private fun extractQuestionBody(html: String): String? {
        val section = Regex(
            "(?is)<div[^>]*id=\"question\"[^>]*>(.*?)<div[^>]*id=\"answers\""
        ).find(html)?.groupValues?.get(1)
            ?: Regex(
                "(?is)<div[^>]*class=\"[^\"]*question[^\"]*\"[^>]*>(.*?)(?:<div[^>]*class=\"[^\"]*answer[^\"]*\"|<div[^>]*id=\"answers\")"
            ).find(html)?.groupValues?.get(1)
            ?: return null
        return cleanPostBody(section)
    }

    private fun extractAnswers(html: String): Pair<String?, List<String>> {
        // Each answer block. Match up to next answer block, or end-of-answers section.
        val answerRegex = Regex(
            "(?is)<div[^>]*class=\"([^\"]*\\banswer\\b[^\"]*)\"[^>]*>(.*?)(?=<div[^>]*class=\"[^\"]*answer\\b|</article>|<aside|<div[^>]*id=\"sidebar\")"
        )
        var accepted: String? = null
        val others = mutableListOf<String>()
        for (match in answerRegex.findAll(html)) {
            val classes = match.groupValues[1]
            val body = cleanPostBody(match.groupValues[2])
            if (body.isBlank()) continue
            if ("accepted-answer" in classes && accepted == null) {
                accepted = body
            } else {
                others.add(body)
            }
        }
        return accepted to others
    }

    private fun cleanPostBody(html: String): String {
        // Pull out the s-prose / post-text inner content
        val inner = Regex("(?is)<div[^>]*class=\"[^\"]*(?:s-prose|post-text)[^\"]*\"[^>]*>(.*?)</div>\\s*(?:</div>|<div[^>]*class=\"[^\"]*post-tag)")
            .find(html)?.groupValues?.get(1) ?: html

        // Replace <pre><code> with fenced markdown
        var out = inner.replace(
            Regex("(?is)<pre[^>]*>\\s*<code([^>]*)>(.*?)</code>\\s*</pre>")
        ) { match ->
            val attrs = match.groupValues[1]
            val code = ExtractorUtils.decodeEntities(stripTags(match.groupValues[2]))
            val lang = ExtractorUtils.extractLanguage(attrs) ?: ""
            "\n\n```$lang\n${code.trim()}\n```\n\n"
        }
        // Inline code
        out = out.replace(Regex("(?is)<code[^>]*>(.*?)</code>")) { m ->
            "`${ExtractorUtils.decodeEntities(stripTags(m.groupValues[1]))}`"
        }
        return ExtractorUtils.stripHtml(out).take(4000)
    }

    private fun stripTags(html: String): String = html.replace(Regex("<[^>]+>"), "")
}
