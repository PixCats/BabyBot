package baby.bot.app.signals

import android.util.Log
import baby.bot.app.model.ClueLabel
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Image label signal. Wraps ML Kit's bundled image labeler (the default
 * 400-generic-label model that ships with the SDK - no download required).
 *
 * Output is coarse by design: "Vehicle", "Building", "Food", "Animal".
 * Useful as a sanity check for higher-quality signals and as the ONLY
 * vision-style signal that text-only chat backends see (since OCR finds
 * text, not visual category).
 *
 * The summary format ("Image content labels (vision-derived, higher
 * confidence): Vehicle (96%), Car (89%)...") matches the old PhotoClues
 * output so model behavior stays consistent.
 *
 * Cheap (~50-150ms on typical phone shots).
 */
class LabelSignal : Signal {
    override val name = InterrogationResult.SIGNAL_LABELS

    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
    }

    override suspend fun extract(input: SignalInput): SignalResult? {
        val start = System.currentTimeMillis()
        val labels = runLabeling(input)
        if (labels.isEmpty()) return null

        val summary = buildString {
            append("Image content labels (vision-derived, higher confidence): ")
            append(labels.joinToString(", ") { "${it.label} (${it.confidencePercent}%)" })
        }

        return SignalResult(
            signalName = name,
            confidence = labels.first().confidence,  // first one is highest
            summary = summary,
            durationMs = System.currentTimeMillis() - start,
            raw = labels,
        )
    }

    private suspend fun runLabeling(input: SignalInput): List<ClueLabel> =
        suspendCancellableCoroutine { cont ->
            labeler.process(input.inputImage)
                .addOnSuccessListener { result ->
                    val mapped = result
                        .filter { it.confidence >= MIN_LABEL_CONFIDENCE }
                        .take(MAX_LABELS)
                        .map { ClueLabel(it.text, it.confidence) }
                    if (cont.isActive) cont.resume(mapped)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "labeling failed: ${e.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        }

    companion object {
        private const val TAG = "LabelSignal"

        // Match the thresholds the old ImageDecomposer used so model
        // behavior doesn't drift on the refactor.
        private const val MIN_LABEL_CONFIDENCE = 0.55f
        private const val MAX_LABELS = 5
    }
}
