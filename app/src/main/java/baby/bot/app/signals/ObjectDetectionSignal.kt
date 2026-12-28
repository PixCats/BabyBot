package baby.bot.app.signals

import android.util.Log
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Object detection signal. Wraps ML Kit's bundled object detector.
 *
 * NEW capability not present in the pre-signal codebase. ML Kit Object
 * Detection returns bounding boxes for distinct objects in the image,
 * which gives us SPATIAL structure even when no individual object can
 * be named (the bundled detector's default classifier is weak - labels
 * are mostly "0" or generic terms - but the BOXES themselves are useful).
 *
 * What this signal contributes:
 *   - A count of distinct regions ("6 regions detected").
 *   - Bounding boxes for downstream per-region search (next session's
 *     "match each region online separately" pipeline - tonight we just
 *     surface them so the model knows the image has structure).
 *   - A coarse spatial layout description ("4 large, 2 small").
 *
 * What this signal does NOT contribute:
 *   - Specific object naming (the bundled model is too weak - "8BitDo
 *     controller" / "ULN2003 driver" require a real vision LLM or
 *     downloaded embedding model).
 *
 * Configuration: STREAM_MODE + multiple-object + classification. Stream
 * mode is the fastest single-image config (despite the name - it just
 * means the detector returns the result synchronously rather than batched).
 * Multiple-object lets us see all N objects, not just the largest one.
 *
 * Performance: ~80-200ms on typical phone shots. Slower on dense scenes
 * with many objects but bounded by the detector's internal cap (5
 * objects by default).
 */
class ObjectDetectionSignal : Signal {
    override val name = InterrogationResult.SIGNAL_OBJECT_DETECTION

    private val detector by lazy {
        val opts = ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .enableClassification()  // attempts coarse classification; often weak
            .build()
        ObjectDetection.getClient(opts)
    }

    override suspend fun extract(input: SignalInput): SignalResult? {
        val start = System.currentTimeMillis()
        val boxes = runDetection(input)
        if (boxes.isEmpty()) return null

        // Sort largest-first so the summary mentions the most visually
        // dominant objects first. The model can use the ordering as a
        // hint about which region matters most.
        val sorted = boxes.sortedByDescending { it.area }

        // Build a coarse spatial description. Avoid claiming specific
        // object identities (the bundled detector's classification is
        // unreliable) - just describe count + relative size + position.
        val summary = buildString {
            append("Detected regions (object detection): ")
            append("${sorted.size} distinct ")
            append(if (sorted.size == 1) "region " else "regions ")

            // Bucket by relative size (vs image area).
            val imgArea = input.bitmap.width.toLong() * input.bitmap.height
            val (large, small) = sorted.partition {
                it.area.toLong() * 100 / imgArea >= 10  // ≥10% of image area
            }
            if (large.isNotEmpty() && small.isNotEmpty()) {
                append("(${large.size} large, ${small.size} small)")
            } else if (large.isNotEmpty()) {
                append("(all large)")
            } else {
                append("(all small)")
            }

            // Spatial layout hint. Top-left vs bottom-right gives the
            // model a sense of composition.
            val imgW = input.bitmap.width
            val imgH = input.bitmap.height
            val spread = describeSpread(sorted, imgW, imgH)
            if (spread.isNotBlank()) {
                append(", $spread")
            }

            // Any non-trivial labels the bundled classifier produced.
            // Usually empty or generic ("Fashion good", "Plant"), but
            // when it gets something specific it can be useful.
            val withLabels = sorted.mapNotNull { it.label?.takeIf { l -> l != "0" } }
                .distinct()
            if (withLabels.isNotEmpty()) {
                append(". Coarse class guesses: ")
                append(withLabels.joinToString(", "))
            }
        }

        return SignalResult(
            signalName = name,
            confidence = sorted.maxOf { it.confidence },
            summary = summary,
            regions = sorted,
            durationMs = System.currentTimeMillis() - start,
            raw = sorted,
        )
    }

    /**
     * Describe how the detected regions are spread across the image.
     * Lets the model distinguish "one object filling the frame" from
     * "objects scattered across a wide scene" from "stacked vertically".
     */
    private fun describeSpread(boxes: List<BoundingBox>, w: Int, h: Int): String {
        if (boxes.size < 2) return ""
        val centersX = boxes.map { (it.left + it.right) / 2 }
        val centersY = boxes.map { (it.top + it.bottom) / 2 }
        val xSpan = (centersX.max() - centersX.min()).toFloat() / w
        val ySpan = (centersY.max() - centersY.min()).toFloat() / h
        return when {
            xSpan > 0.5f && ySpan > 0.5f -> "spread across the frame"
            xSpan > 0.5f && ySpan <= 0.3f -> "arranged horizontally"
            xSpan <= 0.3f && ySpan > 0.5f -> "stacked vertically"
            xSpan <= 0.3f && ySpan <= 0.3f -> "clustered together"
            else -> ""
        }
    }

    private suspend fun runDetection(input: SignalInput): List<BoundingBox> =
        suspendCancellableCoroutine { cont ->
            detector.process(input.inputImage)
                .addOnSuccessListener { detected ->
                    val mapped = detected.map { obj ->
                        val rect = obj.boundingBox
                        // The bundled classifier often returns one or more
                        // labels with confidences; we pick the highest and
                        // bail to null if it's the meaningless "0" label.
                        val topLabel = obj.labels.maxByOrNull { it.confidence }
                        BoundingBox(
                            left = rect.left,
                            top = rect.top,
                            right = rect.right,
                            bottom = rect.bottom,
                            label = topLabel?.text,
                            confidence = topLabel?.confidence ?: 0.5f,
                        )
                    }
                    if (cont.isActive) cont.resume(mapped)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "object detection failed: ${e.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        }

    companion object {
        private const val TAG = "ObjectDetectionSignal"
    }
}
