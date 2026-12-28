package baby.bot.app.signals

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage

/**
 * One piece of evidence about an attached image.
 *
 * Every signal does ONE thing and produces a [SignalResult] of the same
 * shape, so the orchestrator ([ImageInterrogator]) can run them in parallel
 * and the synthesizer ([InterrogationResult.toModelPromptText]) can format
 * them uniformly.
 *
 * The "multi-signal" idea is that no single ML model (small, big, cloud)
 * can identify everything users throw at the bot - schematics, car parts,
 * mystery hardware, plants, etc. But many CHEAP signals running in
 * parallel produce a rich fingerprint, and the web (queried with that
 * fingerprint) becomes the encyclopedia. Each signal answers "what can
 * I cheaply notice about this image?" - OCR finds text, labels find
 * coarse category, object detection finds regions, etc. The model then
 * synthesizes from whatever made it through.
 *
 * Signals MUST handle their own errors. Returning null means "I had
 * nothing useful to contribute" and the orchestrator drops them silently.
 * Throwing means a real bug that should be surfaced - the orchestrator
 * catches throws but logs them as warnings.
 */
interface Signal {
    /** Stable name used in logs and synthesis. Examples: "exif", "ocr". */
    val name: String

    /**
     * Extract this signal from the given input. Return null if the signal
     * has nothing useful to contribute (e.g., OCR found no text, EXIF has
     * no readable fields). The orchestrator drops null results silently.
     */
    suspend fun extract(input: SignalInput): SignalResult?
}

/**
 * Everything a signal might need to do its work. The orchestrator decodes
 * the bitmap and constructs the ML Kit InputImage ONCE, then shares them
 * across all signals - decoding a 4000-pixel image takes ~400ms which
 * isn't free, so we pay it once not per-signal.
 *
 * Signals that don't need [bitmap] or [inputImage] (e.g., ExifSignal
 * reads directly from URI metadata) simply ignore those fields.
 */
data class SignalInput(
    val ctx: Context,
    val uri: Uri,
    /** Already-downscaled bitmap. Shared - DO NOT recycle from a signal. */
    val bitmap: Bitmap,
    /** ML Kit wrapper around [bitmap]. Shared. */
    val inputImage: InputImage,
)

/**
 * One signal's contribution.
 *
 * @param signalName who produced this (matches [Signal.name]).
 * @param confidence 0..1, how sure the signal is about its result. Used
 *   by synthesis to decide ordering and emphasis. Signals that don't
 *   have a natural confidence score should return 1.0f when they
 *   succeed - the synthesis doesn't currently filter by confidence
 *   but the field is there for future weighting.
 * @param summary human-readable text the synthesizer will include in
 *   the model's context block. Should be SHORT - 1-5 lines typically.
 *   The synthesizer concatenates multiple signals' summaries into one
 *   coherent block, so keep your summary focused on YOUR signal's
 *   contribution, not preamble or signposting.
 * @param suggestedQueries search queries derived from this signal that
 *   the model could plausibly use with find_image_match_online. The
 *   model decides which (if any) to actually run.
 * @param regions optional bounding boxes within the image. Used by
 *   ObjectDetectionSignal to flag distinct regions; other signals
 *   leave this empty.
 * @param durationMs how long this signal took. For diagnostics.
 * @param raw signal-specific structured data, e.g. the [PhotoMetadata]
 *   that ExifSignal produces. Lets consumers downstream (PhotoMatchTools,
 *   ShowMapTool) get at the structured form without re-parsing the
 *   summary string.
 */
data class SignalResult(
    val signalName: String,
    val confidence: Float,
    val summary: String,
    val suggestedQueries: List<String> = emptyList(),
    val regions: List<BoundingBox> = emptyList(),
    val durationMs: Long = 0L,
    val raw: Any? = null,
)

/**
 * Bounding box in image pixel coordinates. Top-left origin.
 *
 * @param label optional class label (e.g., "Vehicle", "Sign"). ML Kit's
 *   Object Detection in its base configuration doesn't label boxes
 *   meaningfully (always "0" or generic labels), so this is often null
 *   or generic. The bounding box itself is the useful output.
 */
data class BoundingBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val label: String? = null,
    val confidence: Float = 1.0f,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Int get() = width * height
}
