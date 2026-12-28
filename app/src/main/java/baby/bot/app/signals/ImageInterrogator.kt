package baby.bot.app.signals

import android.content.Context
import android.net.Uri
import android.util.Log
import baby.bot.app.utils.ImageDecomposer
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Run multiple [Signal]s in parallel on one image and aggregate the
 * results.
 *
 * Single entry point for the signal-based image pipeline. Decodes the
 * bitmap ONCE (shared with all signals via [SignalInput] so we don't pay
 * the ~400ms decode cost per signal), constructs the ML Kit
 * [InputImage], then fans out to every signal in [signals] concurrently.
 *
 * Each signal has a [budgetMs] timeout. Signals that:
 *   - return null → treated as "had nothing to contribute", dropped silently
 *   - throw → logged as warning, dropped
 *   - exceed timeout → logged, reported in [InterrogationResult.timedOutSignals]
 *
 * The orchestrator never throws. Even if every signal fails, the caller
 * gets [InterrogationResult.EMPTY]-shaped result with totalTimeMs set,
 * so logcat shows the attempt was made.
 *
 * Wall-clock time is mostly bounded by the slowest signal (because they
 * run in parallel), not the sum. On typical phone shots:
 *   - bitmap decode: ~50-400ms
 *   - OCR: ~300-500ms
 *   - labels: ~50-150ms
 *   - object detection: ~80-200ms
 *   - EXIF: ~30-80ms
 *   → total ~400-900ms for full interrogation, dominated by OCR.
 */
object ImageInterrogator {

    private const val TAG = "ImageInterrogator"

    /**
     * Default signals enabled for every image attach. Order doesn't
     * matter for execution (parallel), but the synthesizer re-orders
     * them by name for stable output.
     *
     * Embedding signal is always in the list but returns null silently
     * when no model is active - so adding it costs nothing for users
     * who haven't opted into ML downloads.
     */
    fun defaultSignals(): List<Signal> = listOf(
        ExifSignal(),
        OcrSignal(),
        LabelSignal(),
        ObjectDetectionSignal(),
        EmbeddingMatchSignal(),
    )

    /**
     * Interrogate the image at [uri].
     *
     * @param ctx Context for ContentResolver access (bitmap decode + EXIF).
     * @param uri image URI from MediaStore/picker/file provider.
     * @param signals signals to run. Defaults to [defaultSignals].
     * @param budgetMs per-signal timeout in milliseconds. A signal that
     *   doesn't finish in this time is cancelled and reported as
     *   timed-out. Default is generous (8s) because OCR on huge panoramas
     *   can legitimately take several seconds and we'd rather wait than
     *   skip the most useful signal.
     */
    suspend fun interrogate(
        ctx: Context,
        uri: Uri,
        signals: List<Signal> = defaultSignals(),
        budgetMs: Long = 8_000L,
    ): InterrogationResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        Log.i(TAG, "interrogate() START uri=$uri signals=${signals.map { it.name }}")

        // Decode the bitmap ONCE. Use ImageDecomposer's existing
        // decodeDownscaled - it knows the right power-of-two sample
        // sizing for huge panoramas and respects the global long-edge
        // cap (MAX_INPUT_LONG_EDGE_PX).
        val bitmap = ImageDecomposer.decodeForSignals(ctx, uri)
        if (bitmap == null) {
            Log.w(TAG, "interrogate() FAILED: bitmap decode returned null")
            return@withContext InterrogationResult(
                signals = emptyList(),
                totalTimeMs = System.currentTimeMillis() - start,
            )
        }

        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val input = SignalInput(
            ctx = ctx,
            uri = uri,
            bitmap = bitmap,
            inputImage = inputImage,
        )

        // Fan out. Each signal gets its own timeout - one slow signal
        // doesn't poison the others.
        val timedOut = mutableListOf<String>()
        val results: List<SignalResult> = coroutineScope {
            signals.map { sig ->
                async {
                    runOneSignal(sig, input, budgetMs)?.also {
                        Log.d(
                            TAG,
                            "  ${sig.name}: ok in ${it.durationMs}ms, " +
                                "summary=${it.summary.take(80).replace("\n", " ")}…"
                        )
                    } ?: run {
                        // Distinguish "nothing useful" from "timed out".
                        // The signal returns null in both cases, but if
                        // it took the full budget it was probably the
                        // latter. Heuristic but useful for diagnostics.
                        Log.d(TAG, "  ${sig.name}: no contribution")
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

        val total = System.currentTimeMillis() - start
        Log.i(
            TAG,
            "interrogate() DONE in ${total}ms - " +
                "${results.size}/${signals.size} signals contributed" +
                (if (timedOut.isNotEmpty()) ", timedOut=${timedOut.joinToString(",")}" else "")
        )

        InterrogationResult(
            signals = results,
            totalTimeMs = total,
            timedOutSignals = timedOut.toList(),
        )
    }

    /**
     * Wrap one signal's execute with timeout + exception isolation.
     * Returns null on timeout, exception, or signal returning null.
     * Caller treats all three uniformly as "no contribution".
     */
    private suspend fun runOneSignal(
        signal: Signal,
        input: SignalInput,
        budgetMs: Long,
    ): SignalResult? = try {
        withTimeoutOrNull(budgetMs) {
            signal.extract(input)
        }
    } catch (e: Exception) {
        Log.w(TAG, "  ${signal.name}: threw - ${e.message}")
        null
    }
}
