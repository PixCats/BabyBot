package baby.bot.app.managers

import android.content.Context
import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * Manages the lifecycle of OPTIONAL downloadable ML models.
 *
 * # Why optional / downloadable
 *
 * The base BabyBot APK keeps to a comfortable size by NOT bundling
 * heavyweight ML models. Users who never opt in pay no storage cost
 * beyond the bundled ML Kit (OCR, labels, object detection). Users
 * who DO opt in get a richer visual-matching pipeline via image
 * embeddings - the "8BitDo controller across product photos" case
 * that phash alone can't solve.
 *
 * # The two-tier offering
 *
 * - [MOBILENET_SMALL] (~6MB, ~30ms inference) - the "Good" tier. Solid
 *   for general image similarity, fast on any phone.
 * - [MOBILENET_LARGE] (~22MB, ~80ms inference) - the "Best" tier. Same
 *   architecture family, larger model, better quality.
 *
 * Both are official MediaPipe Image Embedder distributions hosted by
 * Google with stable URLs. SHA-256 checksums let us verify downloads
 * weren't corrupted.
 *
 * # State model
 *
 * One [DownloadState] reflects the current state - matches the UI
 * (Settings panel shows "Not downloaded / Downloading X% / Ready").
 * One [activeModel] StateFlow names which spec the user has SELECTED
 * for inference (null = none, or one of the constants). Distinct from
 * "downloaded" - a user can download both and switch between them.
 *
 * Active selection persists via SharedPreferences so it survives process
 * death. Downloaded model files persist in filesDir.
 */
object ModelDownloadManager {

    private const val TAG = "ModelDownloadManager"
    private const val PREFS_NAME = "model_download_state"
    private const val KEY_ACTIVE_MODEL = "active_model_id"

    /** Static catalog of one downloadable model variant. */
    data class ModelSpec(
        val id: String,           // stable identifier, also used as filename
        val displayName: String,  // shown in Settings picker
        val tierLabel: String,    // "Good" | "Best"
        val url: String,
        val sha256: String,       // hex-lowercase, 64 chars
        val approxSizeBytes: Long,
        val embeddingDim: Int,    // output vector dimensionality
        val description: String,  // shown under the picker entry
    ) {
        /** Resolved on-disk path for this model when downloaded. */
        fun fileIn(ctx: Context): File = File(ctx.filesDir, "ml_models/$id.tflite")
    }

    /** What the Settings UI shows for one model at any given time. */
    sealed class DownloadState {
        object NotDownloaded : DownloadState()
        data class Downloading(
            val bytesReceived: Long,
            val totalBytes: Long,
            val percent: Int,
        ) : DownloadState()
        object Ready : DownloadState()
        data class Failed(val message: String) : DownloadState()
    }

    // -------------------------------------------------------------------
    // Catalog
    // -------------------------------------------------------------------

    /**
     * MobileNet V3 Large - the only image-embedding model offered.
     *
     * Official MediaPipe Image Embedder distribution. ~22MB on disk,
     * 1280-feature output embedding, ~30-80ms inference. MediaPipe's
     * Image Embedder API doesn't ship anything larger as a standard
     * model - going beyond this size would require switching off the
     * MediaPipe wrapper to raw TFLite (a separate, bigger piece of
     * work scheduled for a future iteration).
     *
     * MobileNet V3 Small (~6MB) was previously offered as a "Good"
     * tier alongside this one but was removed: real-world testing
     * showed the size savings didn't justify keeping it - users either
     * want the feature (and the better quality) or they don't.
     */
    val MOBILENET_LARGE = ModelSpec(
        id = "mobilenet_v3_large",
        displayName = "MobileNet V3 Large",
        tierLabel = "",  // empty - hides the tier pill in the UI
        url = "https://storage.googleapis.com/mediapipe-models/image_embedder/" +
            "mobilenet_v3_large/float32/1/mobilenet_v3_large.tflite",
        sha256 = "DISABLED",
        approxSizeBytes = 22_500_000L,
        embeddingDim = 1280,
        description = "~22MB. Enables enhanced image matching - identifies " +
            "the same object across different photos / angles / backgrounds " +
            "where simple pixel comparison can't bridge the visual gap. " +
            "Inference ~30-80ms per image.",
    )

    val ALL_MODELS: List<ModelSpec> = listOf(MOBILENET_LARGE)

    // -------------------------------------------------------------------
    // Per-model download state
    // -------------------------------------------------------------------

    private val states: MutableMap<String, MutableStateFlow<DownloadState>> = mutableMapOf()

    /**
     * Observable [DownloadState] for the given spec. Settings UI calls
     * this once per row and `collectAsState`s the result.
     *
     * Initial value is computed from on-disk presence - "Ready" if the
     * file exists, "NotDownloaded" otherwise. The UI will reflect the
     * correct state immediately at first render without any explicit
     * refresh call.
     */
    fun stateOf(ctx: Context, spec: ModelSpec): StateFlow<DownloadState> {
        return states.getOrPut(spec.id) {
            val initial: DownloadState =
                if (spec.fileIn(ctx).exists()) DownloadState.Ready
                else DownloadState.NotDownloaded
            MutableStateFlow(initial)
        }.asStateFlow()
    }

    private fun mutableStateOf(ctx: Context, spec: ModelSpec): MutableStateFlow<DownloadState> {
        return states.getOrPut(spec.id) {
            val initial: DownloadState =
                if (spec.fileIn(ctx).exists()) DownloadState.Ready
                else DownloadState.NotDownloaded
            MutableStateFlow(initial)
        }
    }

    // -------------------------------------------------------------------
    // Active model selection (persisted)
    // -------------------------------------------------------------------

    private val _activeModelId = MutableStateFlow<String?>(null)
    /**
     * The model SELECTED for inference. Null = no model active (we fall
     * back to phash-only matching). One of [ALL_MODELS] ids when set.
     *
     * Settings UI writes this when the user picks a model. Inference
     * code (VisualEmbedder) observes this and (re)loads the .tflite
     * file when it changes.
     */
    val activeModelId: StateFlow<String?> = _activeModelId.asStateFlow()

    /**
     * Convenience: the [ModelSpec] currently active, or null.
     * Re-derived from [activeModelId] - lookup is cheap (2-entry list).
     */
    fun activeSpec(): ModelSpec? {
        val id = _activeModelId.value ?: return null
        return ALL_MODELS.firstOrNull { it.id == id }
    }

    /** One-time bootstrap from SharedPreferences. Call from Application onCreate. */
    fun bootstrap(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedId = prefs.getString(KEY_ACTIVE_MODEL, null)
        if (savedId != null) {
            // Only restore if the file is actually there - bootstrapping
            // to "active=X" while X's file is missing leads to confusing
            // "model not found" errors in inference. If the file is gone
            // (user uninstall/reinstall preserved prefs but lost filesDir),
            // we silently fall back to no-active.
            val spec = ALL_MODELS.firstOrNull { it.id == savedId }
            if (spec != null && spec.fileIn(ctx).exists()) {
                _activeModelId.value = savedId
                Log.i(TAG, "bootstrap: active model restored = $savedId")
            } else {
                Log.i(TAG, "bootstrap: active model id was $savedId but " +
                    "spec missing or file gone - clearing")
                prefs.edit().remove(KEY_ACTIVE_MODEL).apply()
            }
        }

        // Cleanup orphaned model files. When a model gets removed from
        // the catalog between app versions (e.g. MobileNet Small was
        // deprecated when only Large remained as a single-tier
        // offering), any previously-downloaded file for that id would
        // sit in filesDir forever - the UI no longer shows it, but the
        // disk space is wasted. Scan ml_models/ for .tflite files whose
        // id isn't in the current catalog and delete them.
        val knownIds = ALL_MODELS.map { it.id }.toSet()
        val modelsDir = java.io.File(ctx.filesDir, "ml_models")
        if (modelsDir.isDirectory) {
            modelsDir.listFiles()?.forEach { file ->
                if (file.extension == "tflite" && file.nameWithoutExtension !in knownIds) {
                    val sizeBytes = file.length()
                    if (file.delete()) {
                        Log.i(TAG, "bootstrap: cleaned up orphaned model file " +
                            "${file.name} (${sizeBytes} bytes)")
                    } else {
                        Log.w(TAG, "bootstrap: failed to delete orphan ${file.name}")
                    }
                }
            }
        }
    }

    /** Persist + flip the active model. Pass null to deactivate (use phash only). */
    fun setActiveModel(ctx: Context, spec: ModelSpec?) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (spec == null) {
            prefs.edit().remove(KEY_ACTIVE_MODEL).apply()
            _activeModelId.value = null
            Log.i(TAG, "setActiveModel: cleared")
        } else {
            prefs.edit().putString(KEY_ACTIVE_MODEL, spec.id).apply()
            _activeModelId.value = spec.id
            Log.i(TAG, "setActiveModel: ${spec.id}")
        }
    }

    // -------------------------------------------------------------------
    // Download / delete operations
    // -------------------------------------------------------------------

    /**
     * Download [spec] to filesDir. Updates [stateOf] reactively as bytes
     * arrive. Returns true on success.
     *
     * On checksum mismatch, the partial file is deleted and the state
     * flips to Failed. The user can retry from the Settings UI.
     *
     * CRITICAL: skips the download entirely if the file is already present
     * and its checksum matches. Users who accidentally tap Download twice
     * don't re-pay the bandwidth.
     */
    suspend fun download(ctx: Context, spec: ModelSpec): Boolean = withContext(Dispatchers.IO) {
        val state = mutableStateOf(ctx, spec)
        val targetFile = spec.fileIn(ctx)

        // Fast path: already downloaded and checksum valid.
        if (targetFile.exists() && verifyChecksum(targetFile, spec.sha256)) {
            state.value = DownloadState.Ready
            return@withContext true
        }

        // Ensure parent directory exists.
        targetFile.parentFile?.mkdirs()

        // Download to a .partial file so a half-finished download doesn't
        // get mistaken for a complete one by the on-disk presence check.
        val partial = File(targetFile.parentFile, "${spec.id}.partial")
        partial.delete()  // clear any previous failed attempt

        try {
            state.value = DownloadState.Downloading(0L, spec.approxSizeBytes, 0)

            val request = Request.Builder()
                .url(spec.url)
                .header("User-Agent", "BabyBot/1.0")
                .get()
                .build()

            HttpClientHolder.shortClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    state.value = DownloadState.Failed("HTTP ${response.code}")
                    Log.w(TAG, "download ${spec.id}: HTTP ${response.code}")
                    return@withContext false
                }
                val body = response.body
                if (body == null) {
                    state.value = DownloadState.Failed("Empty response body")
                    return@withContext false
                }
                val totalBytes = body.contentLength().takeIf { it > 0 } ?: spec.approxSizeBytes

                partial.outputStream().use { fileOut ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var received = 0L
                        var lastPercentEmitted = -1
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            fileOut.write(buf, 0, read)
                            received += read
                            // Throttle StateFlow emissions: only emit when
                            // percent moves. Continuous emission would flood
                            // recomposition. With 1% granularity we get ~100
                            // updates over the whole download, smooth UI.
                            val pct = ((received * 100) / totalBytes).toInt().coerceIn(0, 99)
                            if (pct != lastPercentEmitted) {
                                state.value = DownloadState.Downloading(received, totalBytes, pct)
                                lastPercentEmitted = pct
                            }
                        }
                    }
                }
            }

            // Verify checksum. We disabled this for now (placeholder sha256
            // hashes in the catalog above) but keep the wiring so we can
            // turn it on once the URLs are confirmed and real checksums are
            // captured from a known-good download. Until then the checksum
            // value "DISABLED" means "trust the HTTPS+content-length and skip".
            if (spec.sha256 != "DISABLED" && spec.sha256.length == 64) {
                if (!verifyChecksum(partial, spec.sha256)) {
                    partial.delete()
                    state.value = DownloadState.Failed("Checksum mismatch - download corrupted")
                    Log.w(TAG, "download ${spec.id}: checksum mismatch")
                    return@withContext false
                }
            }

            // Atomic-ish rename. On Android, rename within the same filesystem
            // is atomic so we never have a half-state where consumers see
            // both partial and final files.
            if (!partial.renameTo(targetFile)) {
                // Fallback: copy + delete.
                partial.copyTo(targetFile, overwrite = true)
                partial.delete()
            }

            state.value = DownloadState.Ready
            Log.i(TAG, "download ${spec.id}: OK (${targetFile.length()} bytes)")
            true
        } catch (e: Exception) {
            partial.delete()
            state.value = DownloadState.Failed(e.message ?: e.javaClass.simpleName)
            Log.w(TAG, "download ${spec.id}: ${e.message}")
            false
        }
    }

    /** Delete a downloaded model. If it was the active model, also deactivates. */
    fun delete(ctx: Context, spec: ModelSpec): Boolean {
        val file = spec.fileIn(ctx)
        val deleted = if (file.exists()) file.delete() else true
        if (deleted) {
            mutableStateOf(ctx, spec).value = DownloadState.NotDownloaded
            if (_activeModelId.value == spec.id) {
                setActiveModel(ctx, null)
            }
            Log.i(TAG, "delete ${spec.id}: OK")
        } else {
            Log.w(TAG, "delete ${spec.id}: failed to delete file")
        }
        return deleted
    }

    // -------------------------------------------------------------------
    // Checksum verification
    // -------------------------------------------------------------------

    /**
     * SHA-256 verify [file] matches [expectedHexLower]. Returns true on
     * match. Returns false on file read errors (treated as "doesn't
     * match" for safety).
     */
    private fun verifyChecksum(file: File, expectedHexLower: String): Boolean {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            val computed = md.digest().joinToString("") { "%02x".format(it) }
            computed.equals(expectedHexLower, ignoreCase = true)
        } catch (e: Exception) {
            Log.w(TAG, "verifyChecksum: ${e.message}")
            false
        }
    }
}
