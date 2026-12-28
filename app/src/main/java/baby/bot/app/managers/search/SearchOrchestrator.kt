package baby.bot.app.managers.search

import android.content.Context
import android.util.Log
import baby.bot.app.managers.SearchManager
// ExtractorDispatcher lives in this same package so no import needed
import baby.bot.app.model.CombinedScore
import baby.bot.app.model.ContentScore
import baby.bot.app.model.DigestSource
import baby.bot.app.model.HostScore
import baby.bot.app.model.ResearchDigest
import baby.bot.app.model.SearchDepth
import baby.bot.app.model.SearchIntent
import baby.bot.app.model.SearchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Heart of the search subsystem.
 *
 * Pipeline for orchestrate(query, intent, depth):
 *   1. Cache check (full digest under (query, intent, depth)) - return if hit
 *   2. Plan fan-out queries (depth.fanoutQueries variants)
 *   3. Run all sub-queries in parallel via SearchManager
 *   4. Merge + dedupe (URL normalization)
 *   5. Score every result Stage 1 (host × intent + snippet relevance)
 *   6. Take top depth.fetchTopN candidates
 *   7. Fetch them in parallel via ExtractorDispatcher
 *   8. Re-score Stage 2 (content relevance + structure + length sanity)
 *   9. Sort by combined score, build DigestSource list
 *   10. Cache digest, return
 *
 * Designed for 8B+ models: heavy lifting is here, model just provides
 * (query, intent, depth) and gets back a ranked, structured digest.
 */
internal object SearchOrchestrator {

    /**
     * In-flight fetch coalescer. When multiple sub-questions running in
     * parallel both want the same URL, only one actually fires the network
     * call - the others await the shared Deferred and get the same result.
     *
     * Without this, research_topic with 4 sub-questions could trigger 3-4
     * fetches of the same dev.to article that surfaces in everyone's results.
     * The persistent disk cache helps after the first write completes, but
     * doesn't help when N coroutines hit the same URL within milliseconds
     * of each other.
     *
     * Keyed by (conversationId + normalized URL). Entries are removed once
     * the fetch completes - this map only holds in-flight requests, not
     * completed ones (those go in PersistentSearchCache).
     */
    private val inFlightFetches = ConcurrentHashMap<String, CompletableDeferred<FetchedContent?>>()

    // ---- Global concurrency gates ----
    //
    // Audit follow-up (verification pass): these were previously function-local
    // `val` inside orchestrate(), so each concurrent orchestration got its own
    // pair of 8-permit Semaphores. ResearchTopicTool runs its sub-questions
    // via `subs.map { async { orchestrate(...) } }` - so a 6-sub-question DEEP
    // research fan-out ran with 6 * 8 = 48 in-flight permits instead of 8.
    // The logcat's 36-fetches-in-335ms burst pattern matched that math, not
    // the intended cap.
    //
    // The coalescer (`inFlightFetches` above) is already object-level - the
    // throttle was written call-local by oversight, not by design. Moving
    // both gates here makes the cap truly global.
    //
    // Object identity: `SearchOrchestrator` is a Kotlin `object`, so these
    // vals exist exactly once per process. The two gates are separate
    // instances, so the cap is "8 per stage" not "8 total" - one
    // orchestration searching (up to 8 permits) while another is fetching
    // (up to 8 permits) can put 16 requests in flight across the two
    // stages. That's still a large improvement over the previous ~48 and
    // matches how OkHttp pools connections per-host, but it's worth being
    // honest about: the ceiling is 8 concurrent searches AND 8 concurrent
    // fetches, not 8 combined.
    private val searchGate = Semaphore(8)
    private val fetchGate = Semaphore(8)

    private data class FetchedContent(val markdown: String, val contentType: String)

    /**
     * Optional callback for progress UI. Phase is one of:
     *   "searching" (query N/total)
     *   "fetching" (url N/total)
     */
    fun interface ProgressListener {
        fun onProgress(phase: String, current: Int, total: Int, label: String)
    }

    suspend fun orchestrate(
        ctx: Context,
        conversationId: String,
        query: String,
        intent: SearchIntent,
        depth: SearchDepth,
        progress: ProgressListener? = null
    ): ResearchDigest {
        val cleanedQuery = query.trim()
        val t0 = System.currentTimeMillis()
        Log.i("BabySearch", "[Orchestrator] === START === query='$cleanedQuery' intent=$intent depth=$depth")

        // 1. Cache check
        val cacheKey = PersistentSearchCache.digestKey(cleanedQuery, intent, depth.name)
        PersistentSearchCache.loadDigest(ctx, conversationId, cacheKey, intent)?.let {
            Log.i("BabySearch", "[Orchestrator] CACHE HIT - returning cached digest with ${it.sources.size} sources")
            return it
        }
        Log.d("BabySearch", "[Orchestrator] cache miss, running fresh pipeline")

        // 2. Plan fan-out queries
        val planned = planFanout(cleanedQuery, intent, depth)
        Log.i("BabySearch", "[Orchestrator] Stage1: planned ${planned.size} fan-out queries:")
        planned.forEachIndexed { i, q -> Log.d("BabySearch", "[Orchestrator]   q${i + 1}: \"$q\"") }

        // 3. Run searches in parallel, capped and staggered.
        //
        // Audit Item 8: without a cap, DEEP * 6 sub-questions = 24 concurrent
        // SearchManager.search calls, each hitting DDG. DDG saw the burst
        // (24 requests inside 1ms in the logcat) and rate-limited most - 18
        // of 24 returned empty inside 1.5s, which then surfaced as "no
        // results" rather than "throttled" (Bug 5 fixes the surfacing;
        // this fixes the trigger).
        //
        // searchGate is the object-level Semaphore(8) declared above -
        // a truly global cap across all concurrent orchestrations. Adding
        // the per-permit delay below spreads wave 1 over 175ms so DDG
        // doesn't see 8 requests land in the same millisecond. Wave 2+
        // permits release naturally staggered by request duration; only
        // wave 1 needs artificial spreading.
        //
        // The delay is placed INSIDE the permit so total inflight can't
        // exceed 8 even briefly. Cost: permits are held ~25ms longer per
        // idx position on the initial wave, negligible against a ~400ms
        // DDG response time.
        progress?.onProgress("searching", 0, planned.size, cleanedQuery)
        val tSearch = System.currentTimeMillis()
        val bundles = withContext(Dispatchers.IO) {
            coroutineScope {
                planned.mapIndexed { idx, q ->
                    async {
                        searchGate.withPermit {
                            // Modulo the permit count so wave 2+ don't
                            // inherit ever-growing delays - each wave gets
                            // the same 0-175ms spread within itself.
                            if (idx > 0) delay((idx % 8) * 25L)
                            // Map orchestrator depth to provider depth.
                            // Previously this was hardcoded "basic", so a
                            // DEEP research call fanned out wider (4 vari-
                            // ants per sub-question) but never asked Tavily
                            // for its "advanced" search - meaning Tavily's
                            // per-result deep crawl was unreachable from
                            // the research pipeline. QUICK/BASIC map to
                            // "basic" (fast surface search); DEEP maps to
                            // "advanced" (Tavily crawls each hit more
                            // thoroughly). DDG ignores this parameter today
                            // - the doc comment on SearchManager.search
                            // used to claim DDG "approximates by fetching
                            // more pages" but that's not implemented; the
                            // comment there has been updated to match.
                            val providerDepth = when (depth) {
                                SearchDepth.DEEP -> "advanced"
                                else -> "basic"
                            }
                            val r = SearchManager.search(q, maxResults = 8, depth = providerDepth)
                            Log.d("BabySearch", "[Orchestrator] q${idx + 1} returned ${r?.results?.size ?: 0} results from ${r?.provider ?: "?"}")
                            progress?.onProgress("searching", idx + 1, planned.size, q)
                            r
                        }
                    }
                }.mapNotNull { it.await() }
            }
        }
        Log.i("BabySearch", "[Orchestrator] Stage1 done in ${System.currentTimeMillis() - tSearch}ms, ${bundles.size}/${planned.size} sub-queries returned bundles")

        if (bundles.isEmpty()) {
            Log.w("BabySearch", "[Orchestrator] ABORT - no bundles, network down or all queries empty")
            return ResearchDigest(
                originalQuery = cleanedQuery, intent = intent, depth = depth,
                fanoutQueries = planned, sources = emptyList(),
                images = emptyList(),
                totalCandidates = 0, skippedFetches = 0
            )
        }

        // 4. Merge + dedupe by normalized URL.
        // Also collect images across all sub-query bundles - search providers
        // (Tavily / DDG image scrape) return image hits separately from text
        // results. These render as visual image cards in the chat UI.
        val merged = mutableMapOf<String, SearchResult>()
        val mergedImagesByUrl = linkedMapOf<String, baby.bot.app.model.SearchImageResult>()
        for (b in bundles) {
            for (r in b.results) {
                val normalized = normalizeUrl(r.url)
                if (normalized !in merged) {
                    merged[normalized] = r
                }
            }
            for (img in b.images) {
                if (img.url !in mergedImagesByUrl) {
                    mergedImagesByUrl[img.url] = img
                }
            }
        }
        val candidates = merged.values.toList()
        // 50 (not 12) so the find_image_match_online tool has a richer
        // URL pool to match against. The UI takes its own .take(8) at
        // display time (SearchResultCards.kt) so rendering stays light
        // regardless of how many URLs the digest carries. In practice
        // DDG image bundles cap around 30-50 unique URLs per query, so
        // 50 is effectively "everything we got" without arbitrary loss.
        val mergedImages = mergedImagesByUrl.values.take(50).toList()
        Log.i("BabySearch", "[Orchestrator] Stage2: merged + deduped to ${candidates.size} unique text candidates and ${mergedImages.size} unique images")

        // 5. Score Stage 1
        val scored = candidates.map { r ->
            r to ResultScorer.scoreHost(r.url, r.snippet, cleanedQuery, intent)
        }.sortedByDescending { it.second.total }
        Log.i("BabySearch", "[Orchestrator] Stage1 scoring complete - top 5 candidates:")
        scored.take(5).forEachIndexed { i, (r, s) ->
            Log.d("BabySearch", "[Orchestrator]   #${i + 1} [host:${s.hostScore} (${s.category}) snippet:${s.snippetScore} total:${s.total}] ${r.url}")
        }

        // 6. Take top N for fetching - filter out negatively-scored hosts
        // AND known-fail-for-auto-fetch hosts (JS-rendered, login-walled, etc).
        // We don't want a 86-char extracted-from-empty-body output ranking in
        // our digest just because a JS site appeared in search results.
        val toFetch = scored
            .filter { it.second.total > 0 }
            .filterNot { (r, _) ->
                if (ExtractorDispatcher.shouldSkipAutoFetch(r.url)) {
                    Log.d("BabySearch", "[Orchestrator] skipping auto-fetch (JS-only/login-walled): ${r.url}")
                    true
                } else false
            }
            .take(depth.fetchTopN)
        Log.i("BabySearch", "[Orchestrator] Will fetch top ${toFetch.size} (filtered ${scored.size - toFetch.size} with score <= 0 or known-fail host)")

        // 7. Fetch in parallel via the in-flight coalescer, capped globally.
        //
        // Same rationale as the search-stage cap above (Item 8). fetchGate
        // is the object-level Semaphore declared alongside searchGate, so
        // concurrent orchestrations share the same 8-permit ceiling on the
        // fetch stage too. Without this the audit's DEEP run hit 36 distinct
        // HTTP fetches in 335ms. OkHttp's default per-host pool caps at 5
        // anyway - so above that point we're queueing behind ourselves
        // rather than fanning out.
        progress?.onProgress("fetching", 0, toFetch.size, "")
        val tFetch = System.currentTimeMillis()
        val fetched = withContext(Dispatchers.IO) {
            coroutineScope {
                toFetch.mapIndexed { idx, (result, hostScore) ->
                    async {
                        fetchGate.withPermit {
                        val tThis = System.currentTimeMillis()
                        // Check skip list FIRST - even before cache. Old cache entries
                        // from before the skip list was last updated would otherwise
                        // get served up as 'successful' fetches (with the 73-char
                        // garbage YouTube returns). We want those URLs to drop entirely.
                        if (ExtractorDispatcher.shouldSkipAutoFetch(result.url)) {
                            Log.d("BabySearch", "[Fetch ${idx + 1}/${toFetch.size}] SKIP-CACHE (host on skip list) ${result.url}")
                            progress?.onProgress("fetching", idx + 1, toFetch.size, result.title)
                            return@async FetchResult(result, hostScore, null, "")
                        }
                        // Persistent disk cache check first - if we've fetched this URL
                        // in this conversation before, return instantly.
                        val cached = PersistentSearchCache.loadFetch(ctx, conversationId, result.url)
                        if (cached != null) {
                            Log.d("BabySearch", "[Fetch ${idx + 1}/${toFetch.size}] CACHE HIT (${cached.markdown.length} chars, type=${cached.contentType}) ${result.url}")
                            progress?.onProgress("fetching", idx + 1, toFetch.size, result.title)
                            return@async FetchResult(result, hostScore, cached.markdown, cached.contentType)
                        }
                        // In-flight coalescer: if another sub-question is already
                        // fetching this URL, await its result instead of duplicating.
                        val coalesceKey = "$conversationId|${result.url}"
                        val (deferred, isOwner) = run {
                            val newDeferred = CompletableDeferred<FetchedContent?>()
                            val existing = inFlightFetches.putIfAbsent(coalesceKey, newDeferred)
                            if (existing != null) (existing to false) else (newDeferred to true)
                        }

                        val content: FetchedContent? = if (isOwner) {
                            // We own this URL - do the actual fetch + extract.
                            try {
                                Log.d("BabySearch", "[Fetch ${idx + 1}/${toFetch.size}] fetching ${result.url}")
                                val extracted = ExtractorDispatcher.extract(result.url)
                                val out = if (extracted != null) {
                                    PersistentSearchCache.saveFetch(
                                        ctx, conversationId, result.url,
                                        extracted.markdown, extracted.contentType
                                    )
                                    Log.i("BabySearch", "[Fetch ${idx + 1}/${toFetch.size}] OK type=${extracted.contentType} chars=${extracted.markdown.length} took=${System.currentTimeMillis() - tThis}ms ${result.url}")
                                    FetchedContent(extracted.markdown, extracted.contentType)
                                } else {
                                    Log.w("BabySearch", "[Fetch ${idx + 1}/${toFetch.size}] FAILED ${result.url}")
                                    null
                                }
                                deferred.complete(out)
                                out
                            } catch (e: CancellationException) {
                                // Structured-concurrency correctness: cancellation
                                // is a normal control signal, not an error. Catching
                                // it in the Throwable branch below would leave this
                                // coroutine running after its scope has been
                                // cancelled - the whole point of coroutineScope
                                // structured cancellation is that children stop when
                                // told to. Complete the deferred so awaiters don't
                                // hang, then rethrow.
                                deferred.complete(null)
                                throw e
                            } catch (e: Throwable) {
                                // Complete the deferred so any coalesced
                                // awaiters see null, then log and swallow.
                                //
                                // Before this: `throw e` bubbled the
                                // exception out of async, into the plain
                                // coroutineScope on line above, which
                                // cancelled all sibling children -
                                // ONE unexpected extractor throw discarded
                                // every OTHER source that had already been
                                // fetched successfully in this run. And
                                // the throw was on the "unexpected" path
                                // exactly - ExtractorDispatcher.extract
                                // returns null for the expected failure
                                // shapes (404, timeout, etc.), so only
                                // genuinely-novel bugs took this branch.
                                // Novel bugs cancelling the whole research
                                // run is the exact opposite of what we
                                // want: those are the runs where partial
                                // results matter most.
                                //
                                // Fix: treat the throw as "this ONE fetch
                                // failed" and let the siblings finish.
                                // The deferred is already completed on
                                // the line above so awaiters are safe.
                                deferred.complete(null)
                                Log.w(
                                    "BabySearch",
                                    "[Fetch ${idx + 1}/${toFetch.size}] EXCEPTION ${result.url}: ${e.javaClass.simpleName}: ${e.message}",
                                    e
                                )
                                null
                            } finally {
                                // Remove from in-flight regardless of success - the
                                // persistent cache now has it (if successful), so any
                                // subsequent fetches will hit cache instead of waiting.
                                inFlightFetches.remove(coalesceKey)
                            }
                        } else {
                            // Someone else is fetching this URL. Await their result.
                            Log.d("BabySearch", "[Fetch ${idx + 1}/${toFetch.size}] COALESCED (waiting on in-flight) ${result.url}")
                            val out = deferred.await()
                            if (out != null) {
                                Log.d("BabySearch", "[Fetch ${idx + 1}/${toFetch.size}] coalesced result ready, ${out.markdown.length} chars")
                            }
                            out
                        }

                        progress?.onProgress("fetching", idx + 1, toFetch.size, result.title)
                        FetchResult(
                            result = result,
                            hostScore = hostScore,
                            markdown = content?.markdown,
                            contentType = content?.contentType ?: ""
                        )
                        }
                    }
                }.map { it.await() }
            }
        }
        val fetchFailures = fetched.count { it.markdown == null }
        Log.i("BabySearch", "[Orchestrator] Fetch phase done in ${System.currentTimeMillis() - tFetch}ms - ${fetched.size - fetchFailures}/${fetched.size} succeeded ($fetchFailures failed)")

        // 8. Score Stage 2 + filter out fetch failures + drop sub-floor sources.
        //
        // The sub-floor filter (`filter { it.contentScore.total > 0 }`) closes
        // an audit gap: ResultScorer.scoreContent zeros contentScore when
        // content is under 800 chars, but the final sort was
        // `hostScore.total + contentScore.total`, and hostScore keeps the
        // pre-fetch snippet score - which the floor can't touch. A shell
        // page on a high-category host (ENCYCLOPEDIA scores 50 on GENERAL)
        // could retain 50 + a dense snippet score of 100 = 150, outrank a
        // genuine 20KB article at ~122, and still get labelled "Top match".
        // Dropping zero-content sources outright means shells can't rank at
        // all - not last, not anywhere. If the floor said "this source has
        // no usable content", the digest doesn't get to show it.
        val readyForRanking = fetched.mapNotNull { fr ->
            val md = fr.markdown ?: return@mapNotNull null
            val contentScore = ResultScorer.scoreContent(md, cleanedQuery, intent)
            ScoredFetch(fr, contentScore)
        }
            .filter { it.contentScore.total > 0 }
            .sortedByDescending { it.fetchResult.hostScore.total + it.contentScore.total }
        // Sub-floor drops are fetches that succeeded (markdown != null) but
        // scored zero content and got filtered above. Counted separately from
        // fetchFailures so a thin digest doesn't lie about which stage lost
        // the sources - a "3 failed" log for a run where 8 actually got
        // dropped (5 sub-floor + 3 fetch fail) makes diagnosis harder than
        // it needs to be. See audit residual #6.
        val subFloorDrops = fetched.size - fetchFailures - readyForRanking.size
        Log.i(
            "BabySearch",
            "[Orchestrator] Stage2 scoring complete - final ranking " +
                "(${readyForRanking.size} sources above content floor, " +
                "$subFloorDrops sub-floor drops, $fetchFailures fetch failures):"
        )
        readyForRanking.take(5).forEachIndexed { i, sf ->
            val hs = sf.fetchResult.hostScore
            val cs = sf.contentScore
            Log.d("BabySearch", "[Orchestrator]   #${i + 1} [host:${hs.total} content:${cs.total} TOTAL:${hs.total + cs.total}] ${sf.fetchResult.result.url}")
        }

        // 9. Build digest sources, capping per-source content size
        val sources = readyForRanking.mapIndexed { idx, sf ->
            val combined = CombinedScore(host = sf.fetchResult.hostScore, content = sf.contentScore)
            val truncated = truncate(sf.fetchResult.markdown ?: "", depth.perSourceCharBudget)
            DigestSource(
                rank = idx + 1,
                rankLabel = rankLabelFor(idx),
                title = sf.fetchResult.result.title,
                url = sf.fetchResult.result.url,
                score = combined,
                markdown = truncated,
                contentType = sf.fetchResult.contentType.ifEmpty { "generic" }
            )
        }

        // 10. Build & cache digest.
        //
        // Audit residual #6: skippedFetches is the sum of fetch failures and
        // sub-floor drops now, so downstream consumers of the digest see the
        // real "how much got discarded" number, not just the fetch-stage
        // portion.
        val digest = ResearchDigest(
            originalQuery = cleanedQuery, intent = intent, depth = depth,
            fanoutQueries = planned, sources = sources,
            images = mergedImages,
            totalCandidates = candidates.size,
            skippedFetches = fetchFailures + subFloorDrops
        )
        // Audit residual #2: don't cache an empty digest. Otherwise a
        // transient failure (network hiccup mid-fetch, host burst-blocking
        // us for 30s) becomes a permanent cached "nothing here" for the
        // rest of the conversation. The empty-bundles path above (Stage 1
        // returns early on line ~180) already avoids caching by returning
        // before this point; this guard closes the same hole on the
        // Stage-2-to-empty path.
        if (sources.isEmpty()) {
            Log.w(
                "BabySearch",
                "[Orchestrator] === DONE === no usable sources for '$cleanedQuery' " +
                    "($fetchFailures fetch failures, $subFloorDrops sub-floor) - NOT CACHING, next call will retry"
            )
            return digest
        }
        PersistentSearchCache.saveDigest(ctx, conversationId, cacheKey, digest)
        val totalChars = sources.sumOf { it.markdown.length }
        Log.i("BabySearch", "[Orchestrator] === DONE === ${sources.size} sources, $totalChars chars total, took ${System.currentTimeMillis() - t0}ms")
        return digest
    }

    /**
     * Plan the fan-out queries. Pure rule-based - no second LLM call.
     * The model already gets to plan its OWN sub-questions via research_topic
     * if it wants more sophisticated decomposition; this is just the
     * within-one-query expansion.
     */
    private fun planFanout(query: String, intent: SearchIntent, depth: SearchDepth): List<String> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        // For QUICK depth, just one query
        if (depth.fanoutQueries == 1) return listOf(q)

        val keywords = pruneStopWords(q)
        val variants = mutableListOf(q)

        when (intent) {
            SearchIntent.CODE -> {
                variants.add("site:stackoverflow.com $keywords")
                if (depth.fanoutQueries >= 3) variants.add("site:github.com $keywords example")
                if (depth.fanoutQueries >= 4) variants.add("$keywords tutorial example")
            }
            SearchIntent.DOCS -> {
                variants.add("$q official documentation")
                if (depth.fanoutQueries >= 3) variants.add("$keywords API reference")
                if (depth.fanoutQueries >= 4) variants.add("$keywords guide")
            }
            SearchIntent.GITHUB -> {
                variants.clear()
                variants.add("site:github.com $keywords")
                variants.add("site:github.com $keywords example")
                if (depth.fanoutQueries >= 3) variants.add("site:github.com $keywords README")
                if (depth.fanoutQueries >= 4) variants.add("site:github.com $keywords tutorial")
            }
            SearchIntent.STACKOVERFLOW -> {
                variants.clear()
                variants.add("site:stackoverflow.com $keywords")
                variants.add("site:stackoverflow.com $keywords solution")
                if (depth.fanoutQueries >= 3) variants.add("site:stackoverflow.com $keywords accepted answer")
                if (depth.fanoutQueries >= 4) variants.add("site:stackoverflow.com $keywords error")
            }
            SearchIntent.MARKDOWN -> {
                variants.add("site:dev.to $keywords")
                if (depth.fanoutQueries >= 3) variants.add("$q tutorial blog")
                if (depth.fanoutQueries >= 4) variants.add("$keywords article")
            }
            SearchIntent.GENERAL -> {
                // For general, we keep the original query and add a slightly
                // different framing if depth wants more variants.
                if (depth.fanoutQueries >= 2) variants.add(keywords)
                if (depth.fanoutQueries >= 3) variants.add("$q overview")
                if (depth.fanoutQueries >= 4) variants.add("$keywords explained")
            }
        }
        return variants.take(depth.fanoutQueries).distinct()
    }

    /**
     * Drop English stop words. Search ranking already weights these low,
     * but pruning them lets substantive words dominate site-restricted queries.
     */
    private val STOP_WORDS = setOf(
        "the", "a", "an", "and", "or", "of", "to", "in", "is", "are",
        "was", "were", "for", "on", "at", "by", "with", "as", "from",
        "but", "if", "than", "how", "can", "should", "would", "could",
        "will", "what", "which", "who", "this", "that", "these", "those"
    )

    private fun pruneStopWords(q: String): String {
        return q.split(Regex("\\s+"))
            .filter { it.lowercase() !in STOP_WORDS && it.isNotBlank() }
            .joinToString(" ")
            .trim()
            .ifBlank { q }
    }

    /**
     * Tracking / analytics query parameter names to strip when normalising
     * a URL. Kept as a companion-level list (not a Regex) so a UI change
     * or a new tracker family is one addition, not a regex tweak.
     *
     * Matched by exact lowercase name after `=`-splitting - safer than a
     * substring check because it can't accidentally match a legitimate
     * `?category=utm_source_analysis` or similar.
     */
    private val TRACKING_PARAM_NAMES = setOf(
        // Google / GA4 UTM family - covers utm_source, utm_medium,
        // utm_campaign, utm_term, utm_content, utm_id, and any future
        // utm_* additions via prefix check below.
        "ref", "referrer",
        // Ad-click IDs
        "fbclid",   // Facebook
        "gclid",    // Google Ads
        "gbraid", "wbraid",   // Google enhanced conversions
        "msclkid",  // Microsoft Ads
        "yclid",    // Yandex
        "dclid",    // Google Display
        "ttclid",   // TikTok
        // Email marketing
        "mc_cid", "mc_eid",   // Mailchimp
        // Analytics session IDs
        "_ga", "_gid", "_gl",
        "igshid"    // Instagram share id
    )

    private fun isTrackingParam(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("utm_") || lower in TRACKING_PARAM_NAMES
    }

    /**
     * Normalize URLs so we don't double-count the same page under different
     * campaigns / trailing slashes / repo-view paths.
     *
     * Improvements over the earlier version (audit follow-up):
     *  - Tracking params are stripped by NAME anywhere in the query string,
     *    not only when they happen to be the first param. Previously
     *    `?foo=1&utm_source=x` survived intact and double-counted; now it
     *    normalises to the same URL as `?foo=1`.
     *  - The list of tracking names lives in TRACKING_PARAM_NAMES above,
     *    keeping site/tool-specific knowledge in one place.
     *
     * Other transformations preserved:
     *   github.com/x/y/tree/main = github.com/x/y
     *   trailing slashes stripped
     *   fragment (#...) dropped
     *   final result lowercased for dedupe compatibility
     */
    private fun normalizeUrl(url: String): String {
        var u = url.trim().substringBefore("#")

        // Parse query string properly if present.
        val questionIdx = u.indexOf('?')
        if (questionIdx >= 0) {
            val base = u.substring(0, questionIdx)
            val query = u.substring(questionIdx + 1)
            val kept = query.split('&').filter { param ->
                if (param.isBlank()) return@filter false
                val name = param.substringBefore('=')
                !isTrackingParam(name)
            }
            u = if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
        }

        u = u.trimEnd('/')
        // GitHub /tree/main on root = repo root
        u = u.replace(Regex("(github\\.com/[^/]+/[^/]+)/tree/(?:main|master)/?$"), "$1")
        return u.lowercase()
    }

    private fun rankLabelFor(idx: Int): String = when (idx) {
        0 -> "Top match"
        1 -> "2nd match"
        2 -> "3rd match"
        else -> "${idx + 1}th match"
    }

    private fun truncate(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        return s.substring(0, maxChars).trimEnd() + "\n\n[... source truncated, ${s.length - maxChars} chars more]"
    }

    // ---- Internal types ----

    private data class FetchResult(
        val result: SearchResult,
        val hostScore: HostScore,
        val markdown: String?,
        val contentType: String
    )

    private data class ScoredFetch(
        val fetchResult: FetchResult,
        val contentScore: ContentScore
    )
}
