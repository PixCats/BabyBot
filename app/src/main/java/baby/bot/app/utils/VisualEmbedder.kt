package baby.bot.app.utils

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import baby.bot.app.managers.ModelDownloadManager
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedderResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/**
 * Image embedding inference.
 *
 * Wraps MediaPipe's [ImageEmbedder] task. The .tflite model file is
 * loaded from app filesDir (not assets) - the file got there via
 * [ModelDownloadManager] when the user opted in. Loads lazily, caches
 * the embedder instance across calls so per-image inference is just
 * the model forward pass (~30-80ms depending on which model is active),
 * not the load (~200-500ms).
 *
 * # Lifecycle
 *
 * 1. Caller invokes [embed] with a bitmap.
 * 2. [ensureLoaded] checks if the currently-loaded model matches the
 *    [ModelDownloadManager.activeSpec]. Reloads if it's changed.
 * 3. Inference runs, returns the embedding vector or null.
 *
 * If no model is active (user hasn't picked one in Settings), [embed]
 * returns null. Callers fall back to non-embedding behavior - typically
 * phash-only similarity matching in WebImageMatcher.
 *
 * # Thread safety
 *
 * Embedder load/swap is mutex-protected to handle the case where two
 * parallel signal extractions both hit embed() at the same time after
 * a model swap. Inference itself is single-threaded inside MediaPipe
 * (creates a worker thread internally) so multiple calls serialize on
 * that thread - acceptable for the volume we'd ever generate.
 */
object VisualEmbedder {

    private const val TAG = "VisualEmbedder"

    // The currently-loaded embedder. Null when no model is active OR
    // when a model was active but loading failed.
    private var embedder: ImageEmbedder? = null

    // The id of the loaded model - matched against active id to detect
    // when we need to reload.
    private var loadedModelId: String? = null

    // Guards load/swap. Inference doesn't need it (MediaPipe serializes
    // internally) but load/swap does to avoid double-loading.
    private val loadMutex = Mutex()

    /**
     * Compute the embedding vector for [bitmap]. Returns null if:
     *   - no model is selected as active in Settings
     *   - the active model file is missing on disk
     *   - MediaPipe failed to load the model
     *   - inference threw
     *
     * In all null cases, callers should fall back to non-embedding
     * behavior (typically phash similarity).
     *
     * Wall-clock: ~200-500ms first call (model load), ~30-80ms steady
     * state per image.
     */
    suspend fun embed(ctx: Context, bitmap: Bitmap): FloatArray? = withContext(Dispatchers.IO) {
        val emb = ensureLoaded(ctx) ?: return@withContext null
        try {
            val mpImage = BitmapImageBuilder(bitmap).build()
            val result: ImageEmbedderResult = emb.embed(mpImage)
            val embedding = result.embeddingResult().embeddings().firstOrNull()
                ?: return@withContext null
            embedding.floatEmbedding()
        } catch (e: Exception) {
            Log.w(TAG, "embed: inference failed - ${e.message}")
            null
        }
    }

    /**
     * Make sure an embedder is loaded for the current active model.
     * Reloads if the active model changed since last call. Returns the
     * loaded embedder, or null if anything went wrong.
     */
    private suspend fun ensureLoaded(ctx: Context): ImageEmbedder? = loadMutex.withLock {
        val activeSpec = ModelDownloadManager.activeSpec()
        if (activeSpec == null) {
            // User has no model selected. Release any cached embedder so
            // we don't hold the file open and waste memory.
            if (embedder != null) {
                Log.i(TAG, "ensureLoaded: no active model, releasing cached embedder")
                embedder?.close()
                embedder = null
                loadedModelId = null
            }
            return@withLock null
        }

        // Fast path: already loaded the right model.
        if (loadedModelId == activeSpec.id && embedder != null) {
            return@withLock embedder
        }

        // Need to (re)load. Release any previous embedder first.
        embedder?.close()
        embedder = null
        loadedModelId = null

        val file = activeSpec.fileIn(ctx)
        if (!file.exists()) {
            Log.w(TAG, "ensureLoaded: active model file missing: ${file.path}")
            return@withLock null
        }

        try {
            val start = System.currentTimeMillis()
            // MediaPipe wants either a file asset path (relative to
            // assets/) or a ByteBuffer for in-memory model bytes. We're
            // loading from filesDir, so ByteBuffer. Allocate direct so
            // MediaPipe can use it without copying.
            val bytes = file.readBytes()
            val buffer = ByteBuffer.allocateDirect(bytes.size).apply {
                put(bytes)
                rewind()
            }

            val baseOptions = BaseOptions.builder()
                .setModelAssetBuffer(buffer)
                .build()
            val options = ImageEmbedder.ImageEmbedderOptions.builder()
                .setBaseOptions(baseOptions)
                .setQuantize(false)
                // L2-normalize the output so cosine similarity becomes a
                // dot product. Saves a normalize step in every consumer.
                .setL2Normalize(true)
                .build()

            embedder = ImageEmbedder.createFromOptions(ctx, options)
            loadedModelId = activeSpec.id
            val took = System.currentTimeMillis() - start
            Log.i(TAG, "ensureLoaded: ${activeSpec.id} loaded in ${took}ms")
            embedder
        } catch (e: Exception) {
            Log.w(TAG, "ensureLoaded: failed to load ${activeSpec.id} - ${e.message}")
            embedder = null
            loadedModelId = null
            null
        }
    }

    /**
     * Cosine similarity between two embeddings. With L2-normalized
     * embeddings (our config) this simplifies to the dot product.
     *
     * @return value in [-1, 1]. 1 = identical, 0 = unrelated, -1 = opposite.
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum.coerceIn(-1f, 1f)
    }

    /**
     * True if a model is currently selected as active AND its file
     * exists on disk. Cheaper than calling [embed] to check availability.
     */
    fun isAvailable(ctx: Context): Boolean {
        val spec = ModelDownloadManager.activeSpec() ?: return false
        return spec.fileIn(ctx).exists()
    }
}
