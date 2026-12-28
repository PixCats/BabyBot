package baby.bot.app.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Phash-based image matching against a list of web URLs.
 *
 * # The matching strategy
 *
 * Given a target dHash (computed from the user's attached image) and a
 * list of candidate image URLs, this utility:
 *
 *   1. Fetches each candidate's bytes via HttpClientHolder (the shared
 *      OkHttp client)
 *   2. Decodes them at a downsampled resolution (inSampleSize=4) since
 *      dHash works on a 9x8 grayscale anyway - no need to load full-res
 *      bitmaps that might be 4K
 *   3. Computes the candidate's dHash via [PerceptualHash.compute]
 *   4. Recycles the bitmap immediately - bytes are NOT kept on disk or
 *      in memory beyond the few ms needed to fingerprint
 *   5. Compares fingerprints via hamming distance
 *
 * Bytes are transient: ~50-150KB per image during the fingerprint pass,
 * freed by GC right after. 100 candidates ≈ 5-15MB peak transient
 * bandwidth, zero disk footprint.
 *
 * # Why batched parallel with early-exit
 *
 * Phone bandwidth is limited and fetches are slow (200-2000ms per URL).
 * Pure-sequential would take 30-60+ seconds for 100 candidates - too
 * long for a chat tool call. Pure-parallel-all would flood network and
 * memory with 100 concurrent decodes - bad citizen.
 *
 * Batched-parallel (default 6 concurrent) balances these. After each
 * batch we check whether ANY result is a strong match (distance ≤ 4,
 * which is "essentially the same image"). If yes, we stop early and
 * return what we have - no point fetching 80 more if we already found
 * the answer in the first 20.
 *
 * # Threshold semantics
 *
 *  - distance 0-4:   essentially identical (same source image, possibly
 *                    re-compressed) → "strong match", triggers early exit
 *  - distance 5-12:  similar (likely same scene, possibly cropped /
 *                    recolored / different angle) → "match"
 *  - distance 13+:   different images → discarded
 *
 * Default [minSimilarity] of 0.80f corresponds to distance ≤ 12. Bumping
 * up to 0.94 (distance ≤ 4) makes the matcher exact-only.
 *
 * # Threading
 *
 * Whole API is suspend. Internally pins to Dispatchers.IO since fetches
 * and bitmap decodes are blocking I/O.
 */
object WebImageMatcher {

    private const val TAG = "WebImageMatcher"

    /**
     * A single match against a fetched web image. Carries phash distance
     * AND (when the user has an embedding model active) the embedding
     * cosine similarity + hybrid score computed by [hybridRerank].
     *
     * For callers, [rankingScore] returns the best available score:
     * hybrid when embedding was used, plain phash similarity otherwise.
     * Sorting by `rankingScore` descending gives the right order in
     * both modes.
     */
    data class WebMatch(
        val url: String,
        /** 0-64. 0 = identical, 64 = totally different. Lower is better. */
        val hammingDistance: Int,
        /** Convenience: 1.0 - (hamming/64). 0.0 to 1.0 (higher = more similar). */
        val similarity: Float,
        /**
         * Embedding-based cosine similarity in [0, 1]. Null when no
         * embedding model is active or this candidate wasn't reranked
         * (only top-K phash candidates get embedding compute).
         */
        val embeddingSim: Float? = null,
        /**
         * Combined score: 0.4 * phashSim + 0.6 * embeddingSim. Null when
         * no embedding was computed for this candidate. Higher = better.
         */
        val hybridScore: Float? = null,
    ) {
        /** Best available ranking score - hybrid if computed, else phash. */
        val rankingScore: Float get() = hybridScore ?: similarity
    }

    /**
     * Walk through [urls] in batches of [batchSize], fetching each image,
     * computing its phash, and collecting matches whose distance from
     * [targetPhash] is at most maxDistance (derived from [minSimilarity]).
     *
     * Stops early if any URL in a completed batch hit [earlyExitDistance]
     * or below - the assumption is that once we have a near-exact match,
     * additional fetches would only confirm what we already know.
     *
     * @return matches sorted by ascending distance (best match first).
     *   Empty if no candidates passed the threshold or all fetches failed.
     */
    suspend fun matchOnline(
        ctx: Context,
        targetPhash: Long,
        urls: List<String>,
        // Optional embedding vector for the user's source image. When
        // provided, the matcher does a hybrid pipeline: phash filters
        // 50+ candidates down cheaply, then the top-K get re-ranked by
        // embedding cosine similarity. Embeddings catch "same product,
        // different angle/background" matches that phash misses
        // (distance ~16-25 cross-source photos that embedding scores at
        // ~0.80-0.95). Null = phash-only, current behavior.
        targetEmbedding: FloatArray? = null,
        // Default 0.50 (was 0.70) gives a much wider strict-match
        // window: distance ≤ 32 instead of ≤ 19. Real-world testing
        // showed cross-source photos of the same product landing at
        // distance 25-30 (sim 0.53-0.61) - just outside the old 0.70
        // bar. With embedding rerank gating these via hybrid score,
        // the wider phash window doesn't degrade quality - the
        // embedding catches same-shape-wrong-product false positives.
        minSimilarity: Float = 0.50f,
        earlyExitDistance: Int = 4,
        batchSize: Int = 6,
        // Top-K candidates by phash distance that get embedding compute.
        // 30 catches the typical "same product, different background/angle"
        // case where phash distance lands at 22-28 (sim 0.56-0.66, below
        // the 0.70 strict threshold but visually obvious to a model). The
        // old 15 cutoff missed candidates at distance 25+, exactly the
        // band where embedding adds the most value. With ~14ms per
        // embedding compute on MobileNet Best, 30 candidates = ~420ms
        // extra wall time on top of the phash pass - still under 1s.
        topKForRerank: Int = 30,
    ): MatchOutcome = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) {
            Log.i(TAG, "matchOnline called with empty URL list - nothing to match")
            return@withContext MatchOutcome(emptyList(), emptyList())
        }

        // Convert "min similarity" to "max hamming distance" so per-result
        // comparison is integer math. ham = 64 * (1 - sim).
        // minSimilarity 0.80 -> max distance 12.8 -> 12 (floor).
        val maxDistanceForMatch = ((1f - minSimilarity) * 64f).toInt()
        Log.i(TAG, "matchOnline starting: candidates=${urls.size} " +
                "minSim=$minSimilarity (maxDist=$maxDistanceForMatch) " +
                "earlyExitDist=$earlyExitDistance batchSize=$batchSize")

        val allMatches = mutableListOf<WebMatch>()
        // Track ALL fingerprinted results, not just those above the strict
        // threshold. Even when nothing crosses minSimilarity, knowing WHICH
        // candidate was closest (and how close) is useful diagnostic
        // information for the caller and the model: a "best of 49 was
        // distance 18" tells you the right product is probably in there,
        // dHash just can't bridge the visual gap (photo angle + background)
        // to confirm with the strict threshold. The model can use the top-N
        // closest URLs to reason about visual hints even when no strict
        // match was found. Without this list we'd be discarding useful
        // signal — the difference between "everything is distance 40+" (no
        // related images at all) and "closest was distance 16" (right
        // product likely in there, dHash just couldn't catch it) is huge.
        val allFingerprinted = mutableListOf<WebMatch>()

        // Per-url cache of decoded bitmaps. Populated ONLY when embedding
        // rerank is needed - otherwise fetchAndHashKeepBitmap recycles
        // bitmaps as soon as the phash is computed (matching the old
        // zero-memory-cost behavior). Map writes happen one-batch-at-a-
        // time from the main thread (we collect batchResults synchronously
        // after awaitAll) so a regular HashMap is fine here - no
        // concurrent modification.
        val keepBitmaps = targetEmbedding != null
        val bitmapCache = HashMap<String, Bitmap>()

        var totalFetched = 0
        var totalFailed = 0
        var earlyExitTriggered = false

        for ((batchIdx, batch) in urls.chunked(batchSize).withIndex()) {
            // Belt-and-suspenders timeout: even with okhttp callTimeout=15s on
            // each fetch, network-stack edge cases (DNS resolver stalls, TLS
            // mid-handshake hangs, kernel-level socket leaks) can sometimes
            // miss the okhttp timeout signal. Wrapping each BATCH in a
            // withTimeoutOrNull gives us a guaranteed upper bound on matcher
            // runtime: even if every single fetch in this batch hangs, we
            // cancel the whole batch after 25s and move on with whatever
            // returned. Without this, one bad URL could hang the entire
            // matchOnline() call indefinitely (we saw an 11-minute hang in
            // production before this guard existed).
            val batchResults: List<Pair<WebMatch?, Bitmap?>> = kotlinx.coroutines.withTimeoutOrNull(
                25_000L
            ) {
                coroutineScope {
                    batch.map { url ->
                        async { fetchAndHashKeepBitmap(url, targetPhash, keepBitmaps) }
                    }.map { it.await() }
                }
            } ?: run {
                Log.w(TAG, "batch ${batchIdx + 1} timed out after 25s, " +
                    "treating all ${batch.size} URLs as failed and continuing")
                List(batch.size) { Pair<WebMatch?, Bitmap?>(null, null) }
            }

            // Aggregate this batch's results
            for ((match, bitmap) in batchResults) {
                if (match == null) {
                    totalFailed++
                    // If a bitmap somehow came back without a match
                    // (shouldn't happen, but defensive), don't leak it.
                    bitmap?.recycle()
                } else {
                    totalFetched++
                    allFingerprinted.add(match)
                    if (match.hammingDistance <= maxDistanceForMatch) {
                        allMatches.add(match)
                    }
                    if (bitmap != null && keepBitmaps) {
                        bitmapCache[match.url] = bitmap
                    } else {
                        bitmap?.recycle()
                    }
                }
            }

            // Early exit check: any strong match in batch so far?
            val strongMatch = allMatches.any { it.hammingDistance <= earlyExitDistance }
            if (strongMatch) {
                Log.i(TAG, "early-exit after batch ${batchIdx + 1}: " +
                        "strong match found (distance <= $earlyExitDistance), " +
                        "skipping remaining ${urls.size - (batchIdx + 1) * batchSize} URLs")
                earlyExitTriggered = true
                break
            }
        }

        Log.i(TAG, "matchOnline phash phase done: fetched=$totalFetched " +
                "failed=$totalFailed strictMatches=${allMatches.size} " +
                "earlyExit=$earlyExitTriggered totalFingerprinted=${allFingerprinted.size}")

        // ============================================================
        // PHASE 2: embedding rerank (only when embedding is available)
        // ============================================================
        // Take top-K candidates by phash distance and recompute scores
        // using the embedding model. This catches the "same product
        // photographed differently" case that phash can't bridge:
        // phash distance 16-22 + embedding cosine 0.85+ becomes a
        // strong hybrid match.
        //
        // We only rerank the top-K (not all 50+) because embedding
        // inference is ~80ms per candidate - reranking everything
        // would add several seconds for no quality gain (candidates
        // with phash distance 40+ aren't the same product no matter
        // what the embedding says).
        val rerankedFingerprinted: List<WebMatch>
        val rerankedMatches: List<WebMatch>
        if (targetEmbedding != null && allFingerprinted.isNotEmpty()) {
            val topK = allFingerprinted.sortedBy { it.hammingDistance }.take(topKForRerank)
            val rerankStart = System.currentTimeMillis()
            val embedded = hybridRerank(ctx, topK, bitmapCache, targetEmbedding)
            val rerankMs = System.currentTimeMillis() - rerankStart
            Log.i(TAG, "matchOnline embedding rerank done: " +
                "topK=${topK.size} embedded=${embedded.count { it.hybridScore != null }} " +
                "took=${rerankMs}ms")

            // Replace the top-K entries in allFingerprinted with their
            // reranked versions; the rest keep their phash-only scores.
            val byUrl = embedded.associateBy { it.url }
            rerankedFingerprinted = allFingerprinted.map { byUrl[it.url] ?: it }

            // Hybrid threshold 0.50 (was 0.60): paired with the looser
            // phash window. A candidate scoring phash 0.55 + embedding
            // 0.65 lands at hybrid 0.30*0.55 + 0.70*0.65 = 0.62 (passes).
            // Same-category-wrong-product still fails: phash 0.65 + emb
            // 0.40 = hybrid 0.475 (excluded). The embedding remains the
            // arbiter of "is this actually the same thing?"
            val hybridThreshold = 0.50f
            rerankedMatches = rerankedFingerprinted.filter {
                if (it.hybridScore != null) {
                    it.hybridScore >= hybridThreshold
                } else {
                    it.hammingDistance <= maxDistanceForMatch
                }
            }
        } else {
            rerankedFingerprinted = allFingerprinted
            rerankedMatches = allMatches
        }

        // Release cached bitmaps now that we're done with them.
        bitmapCache.values.forEach { it.recycle() }
        bitmapCache.clear()

        // Diagnostic: print the closest 5 by ranking score (hybrid if
        // embedding rerank ran, phash sim otherwise). This is the line
        // you read in logcat when find_image_match_online returns "no
        // matches" - tells you whether the right image was in the
        // candidate set but missed the threshold, OR the search didn't
        // surface a related image at all.
        val closest = rerankedFingerprinted.sortedByDescending { it.rankingScore }.take(5)
        for ((rank, m) in closest.withIndex()) {
            val embStr = m.embeddingSim?.let { ", emb=${"%.2f".format(it)}" } ?: ""
            val hybStr = m.hybridScore?.let { ", hybrid=${"%.2f".format(it)}" } ?: ""
            Log.i(
                TAG,
                "  closest #${rank + 1}: distance=${m.hammingDistance} " +
                    "sim=${"%.2f".format(m.similarity)}$embStr$hybStr ${m.url}"
            )
        }

        MatchOutcome(
            // Sort strict matches and the full list by ranking score
            // (hybrid when embeddings ran, plain phash sim otherwise).
            // Both modes return a "best first" ordering that callers
            // can take(N) without worrying about which mode ran.
            strictMatches = rerankedMatches.sortedByDescending { it.rankingScore },
            allByDistance = rerankedFingerprinted.sortedByDescending { it.rankingScore },
        )
    }

    /**
     * Carries both the strict matches (similarity above threshold) AND
     * the full distance-sorted list of everything that was fingerprinted.
     *
     * Callers should prefer [strictMatches] when they need a confident
     * answer, but can fall back to [allByDistance].take(N) when the
     * strict set is empty and they want to surface "closest candidates,
     * couldn't reach the threshold but here's what's nearby" to the user.
     * The fallback is especially useful for product photos where the
     * user's photo is on a desk and the web photo is on a white studio
     * background - same product, distance ~16-20, just below the 0.80
     * strict threshold but still strong signal about what the product is.
     */
    data class MatchOutcome(
        val strictMatches: List<WebMatch>,
        val allByDistance: List<WebMatch>
    )

    /**
     * Fetch [url], decode it as a downsampled bitmap, compute phash,
     * compare to [targetPhash], return the resulting [WebMatch] and
     * (if [keepBitmap] is true) the decoded bitmap for later use in
     * the embedding rerank phase.
     *
     * Returns Pair(null, null) on any failure (HTTP error, decode
     * error, etc). When keepBitmap is false, the bitmap is always
     * recycled before returning - the caller gets only the WebMatch.
     *
     * IMPORTANT: When the second element is non-null, the caller owns
     * that bitmap and is responsible for recycling it.
     */
    private fun fetchAndHashKeepBitmap(
        url: String,
        targetPhash: Long,
        keepBitmap: Boolean,
    ): Pair<WebMatch?, Bitmap?> {
        return try {
            val req = Request.Builder()
                .url(url)
                .header(
                    // Same UA as SearchResultCards.fetchBitmap - matches what
                    // the display layer uses for these same URLs, so any
                    // server-side allowlist that lets the display path
                    // through will also let us through.
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"
                )
                .get()
                .build()

            HttpClientHolder.shortClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "HTTP ${response.code} for $url")
                    return Pair(null, null)
                }
                val bytes = response.body?.bytes() ?: return Pair(null, null)

                // Downsample on decode. Phash works on 9x8 grayscale - no
                // benefit to loading a 4K bitmap when we'll throw away
                // 99.99% of pixels. inSampleSize=4 means each dimension
                // is 1/4 - so a 2000x1500 image decodes as 500x375.
                // MobileNet embedding handles its own 224x224 rescaling
                // internally, so a 500x375 bitmap is fine for both
                // phash AND embedding inference.
                val options = BitmapFactory.Options().apply {
                    inSampleSize = 4
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                if (bitmap == null) {
                    Log.w(TAG, "decode returned null for $url (not an image?)")
                    return Pair(null, null)
                }

                val candidatePhash = PerceptualHash.computeSquare(bitmap)
                val distance = PerceptualHash.hammingDistance(candidatePhash, targetPhash)
                val similarity = 1.0f - (distance / 64.0f)
                val match = WebMatch(url, distance, similarity)

                if (keepBitmap) {
                    Pair(match, bitmap)
                } else {
                    bitmap.recycle()
                    Pair(match, null)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetch/hash failed for $url: ${e.message}")
            Pair(null, null)
        }
    }

    /**
     * Compute embeddings for the top-K phash candidates and re-rank
     * them by hybrid (phash + embedding) score.
     *
     * For each entry in [topK]:
     *   1. Looks up the cached bitmap from [bitmapCache] by URL
     *   2. Calls [VisualEmbedder.embed] to get the candidate's embedding
     *   3. Computes cosine similarity against [targetEmbedding]
     *   4. Computes hybrid score: 0.4 * phashSim + 0.6 * embeddingSim
     *
     * Returns the same candidates with [WebMatch.embeddingSim] and
     * [WebMatch.hybridScore] populated. If embedding compute fails for
     * a candidate (bitmap missing from cache, embedder returned null),
     * that candidate keeps its original WebMatch unchanged - its
     * hybridScore stays null and rankingScore falls back to phash sim.
     *
     * # Weighting rationale (0.3 / 0.7)
     *
     * Embedding cosine is the strongest SEMANTIC signal - it identifies
     * same-object across different angles, backgrounds, lighting. Phash
     * is a coarser pixel-level signal - useful for catching near-
     * duplicates but easily fooled by background/lighting changes.
     * Original weighting was 0.4/0.6 but real-world testing showed
     * phash was still letting "same-shape-wrong-product" candidates
     * (other gaming controllers) score high enough to dominate. 0.3/0.7
     * lets the embedding override phash's mistakes while still rewarding
     * pixel-level near-duplicates (when both signals agree, hybrid is
     * near 1.0 regardless of weighting).
     *
     *   - Identical image (re-compressed): phash 1.0, embedding 1.0,
     *     hybrid 1.0 ✓ (match)
     *   - Same product, different photo: phash 0.61 (dist 25),
     *     embedding 0.85, hybrid 0.30*0.61 + 0.70*0.85 = 0.78 (match)
     *   - Different product, similar shape: phash 0.71 (dist 18),
     *     embedding 0.45, hybrid 0.30*0.71 + 0.70*0.45 = 0.53 (correctly
     *     excluded - this is the "same category, wrong specific item"
     *     case the embedding catches that phash alone can't)
     *   - Random unrelated: phash 0.30, embedding 0.20, hybrid 0.23
     *     (correctly not a match)
     */
    private suspend fun hybridRerank(
        ctx: Context,
        topK: List<WebMatch>,
        bitmapCache: Map<String, Bitmap>,
        targetEmbedding: FloatArray,
    ): List<WebMatch> {
        return topK.map { match ->
            val bitmap = bitmapCache[match.url]
            if (bitmap == null) {
                // Shouldn't happen if Phase 1 ran correctly, but
                // defensive: keep the phash-only WebMatch.
                return@map match
            }
            val candidateEmbedding = VisualEmbedder.embed(ctx, bitmap)
            if (candidateEmbedding == null) {
                // Embedder failed for this candidate (rare - inference
                // exception, model unloaded mid-rerank). Keep phash-only.
                return@map match
            }
            val embSim = VisualEmbedder.cosineSimilarity(targetEmbedding, candidateEmbedding)
                .coerceIn(0f, 1f)  // negative cosines aren't useful here - clamp
            val hybrid = 0.3f * match.similarity + 0.7f * embSim
            match.copy(embeddingSim = embSim, hybridScore = hybrid)
        }
    }
}
