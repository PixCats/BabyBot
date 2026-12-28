package baby.bot.app.signals

import android.util.Log
import baby.bot.app.managers.ModelDownloadManager
import baby.bot.app.utils.VisualEmbedder

/**
 * Visual embedding signal.
 *
 * Computes an embedding vector for the input image via the user's chosen
 * ML model (loaded from filesDir, opt-in via Settings → Visual Intelligence).
 *
 * # What this signal contributes
 *
 *   - A note to the model that high-quality visual matching is enabled
 *     for this image. Useful for the model to know it can expect cross-
 *     angle / cross-source matches that pure phash would miss.
 *
 *   - [SignalResult.raw] holds the [FloatArray] embedding so downstream
 *     consumers can use it for similarity computation. The main consumer
 *     is `WebImageMatcher`'s hybrid pipeline: phash gets top-N candidates
 *     cheaply, then embedding distance reranks them for final ordering.
 *
 * # What this signal does NOT contribute
 *
 *   - Suggested search queries. Embeddings are dense vectors, not text -
 *     they're for similarity computation, not query generation.
 *   - Bounding boxes. Whole-image only. Per-region embeddings could be
 *     a future signal (one per object-detection box) but that's a
 *     separate, larger feature.
 *
 * # When this signal does NOT run
 *
 *   - User has no model selected in Settings (returns null silently).
 *   - The selected model's file is missing on disk (returns null, logs warn).
 *   - MediaPipe failed to load the model (returns null, logs warn).
 *   - Inference threw on this particular bitmap (returns null, logs warn).
 *
 * All four paths are recoverable - the rest of the pipeline carries on
 * without this signal, falling back to phash-only matching.
 */
class EmbeddingMatchSignal : Signal {
    override val name = SIGNAL_NAME

    override suspend fun extract(input: SignalInput): SignalResult? {
        // Cheap availability check first - lets us skip the bitmap
        // shuffle when no model is active. Same answer as embed()
        // returning null but ~1000x cheaper.
        if (!VisualEmbedder.isAvailable(input.ctx)) {
            return null
        }

        val start = System.currentTimeMillis()
        val embedding = VisualEmbedder.embed(input.ctx, input.bitmap)
        if (embedding == null) {
            Log.d(TAG, "extract: embedder returned null - falling back to no signal")
            return null
        }

        val spec = ModelDownloadManager.activeSpec()
        val modelName = spec?.displayName ?: "embedding model"

        // Brief summary - the model just needs to know better matching
        // is available; it doesn't need to see the actual 1024+ floats.
        // Plain-language wording so the model doesn't parrot "embedding"
        // or "vector" terminology back at the user.
        val summary = "Enhanced visual similarity matching is enabled " +
            "($modelName, ${embedding.size}-feature model). " +
            "Online image matching can identify cross-angle / cross-source " +
            "matches that simple pixel comparison would miss."

        return SignalResult(
            signalName = name,
            confidence = 1.0f,
            summary = summary,
            durationMs = System.currentTimeMillis() - start,
            // Raw is the actual embedding - WebImageMatcher reads this
            // to perform the hybrid rerank.
            raw = embedding,
        )
    }

    companion object {
        const val SIGNAL_NAME = "embedding"
        private const val TAG = "EmbeddingMatchSignal"
    }
}
