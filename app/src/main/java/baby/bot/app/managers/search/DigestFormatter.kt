package baby.bot.app.managers.search

import baby.bot.app.model.ResearchDigest

/**
 * Renders a ResearchDigest as text for the LLM. Format is designed so 8B
 * models can parse it easily:
 *
 *   === SEARCH RESULTS [intent=CODE depth=NORMAL] ===
 *   Original query: "..."
 *   Fan-out queries used: ...
 *   Found N candidate URLs, fetched M, skipped K (failed).
 *
 *   === Top match — Title ===
 *   url: https://...
 *   [host:90 (CODE_HOST) · snippet:42 · content:78 · total:210]
 *   contentType: github
 *
 *   <markdown content here>
 *
 *   === 2nd match — Title ===
 *   url: https://...
 *   [host:80 (OFFICIAL_DOCS) · snippet:35 · content:65 · total:180]
 *   ...
 *
 *   === END SEARCH RESULTS ===
 *
 * Total output is capped to digest.depth.totalCharBudget.
 */
internal object DigestFormatter {

    fun format(digest: ResearchDigest): String {
        val sb = StringBuilder()
        sb.append("=== SEARCH RESULTS [intent=${digest.intent} depth=${digest.depth}] ===\n")
        sb.append("Original query: \"${digest.originalQuery}\"\n")
        if (digest.fanoutQueries.size > 1) {
            sb.append("Fan-out queries used (${digest.fanoutQueries.size}):\n")
            digest.fanoutQueries.forEach { sb.append("  - $it\n") }
        }
        sb.append("Found ${digest.totalCandidates} candidate URLs, ")
        sb.append("fetched ${digest.sources.size}")
        if (digest.skippedFetches > 0) sb.append(", skipped ${digest.skippedFetches} (fetch failed)")
        sb.append(".\n\n")

        if (digest.sources.isEmpty()) {
            sb.append("(No usable results. Possible causes: network down, all candidates failed to fetch, ")
            sb.append("or the search returned nothing useful for this intent. Consider rephrasing or trying a different type.)\n")
            sb.append("=== END SEARCH RESULTS ===\n")
            return sb.toString()
        }

        sb.append("Results below are MERGED, DEDUPED and RANKED. Higher-scored sources appear first. ")
        sb.append("Each source has a score breakdown showing:\n")
        sb.append("  host:N (CATEGORY)  - host quality for this intent (max 100)\n")
        sb.append("  snippet:N          - keyword density in search snippet (max 100)\n")
        sb.append("  content:N          - keyword density + structure of fetched content (max 180)\n")
        sb.append("  total:N            - sum, used for ranking\n\n")
        sb.append("Use this content as your source of truth. Cite specific facts from it.\n\n")

        val totalBudget = digest.depth.totalCharBudget
        var used = sb.length

        for (source in digest.sources) {
            val header = buildString {
                append("=== ${source.rankLabel} — ${source.title} ===\n")
                append("url: ${source.url}\n")
                val hs = source.score.host
                val cs = source.score.content
                append("[host:${hs.hostScore} (${hs.category}) · snippet:${hs.snippetScore}")
                if (cs != null) append(" · content:${cs.total}")
                append(" · total:${source.score.total}]\n")
                append("contentType: ${source.contentType}\n\n")
            }
            val body = source.markdown
            val footer = "\n\n"

            val needed = header.length + body.length + footer.length
            if (used + needed > totalBudget) {
                // Cut body to fit, leave at least 200 chars for the source
                val available = (totalBudget - used - header.length - footer.length).coerceAtLeast(0)
                if (available < 200) {
                    sb.append("(${digest.sources.size - source.rank + 1} more sources omitted - total budget exceeded)\n")
                    break
                }
                sb.append(header)
                sb.append(body.take(available))
                sb.append("\n\n[... budget cap reached]")
                sb.append(footer)
                used += header.length + available + footer.length + 25
                break
            }
            sb.append(header)
            sb.append(body)
            sb.append(footer)
            used += needed
        }

        sb.append("=== END SEARCH RESULTS ===\n")
        return sb.toString()
    }
}
