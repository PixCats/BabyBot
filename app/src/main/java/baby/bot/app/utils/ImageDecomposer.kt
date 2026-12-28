package baby.bot.app.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import baby.bot.app.model.ClueLabel
import baby.bot.app.model.PhotoClues
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Image decomposition pipeline (Pass 3 of image identification work).
 *
 * Extracts deterministic visual clues from a user-attached image using
 * Google ML Kit on-device models:
 *
 *  - Text recognition: every visible text block (signs, banners, plaques,
 *    storefronts, plates, captions). Critical for small models that can't
 *    reliably OCR themselves - "GRAND HOTEL ASTORIA" or "STARBUCKS" is a
 *    free identification that doesn't depend on the LLM being good at vision.
 *
 *  - Image labeling: top-K generic object/scene labels ("building",
 *    "architecture", "landmark", "food", "dog"). Coarse-grained but useful
 *    for steering search queries when there's no visible text to anchor on.
 *
 * Both run via the bundled (offline) ML Kit variants: no Play Services
 * download dance, no network roundtrips. Decompose() runs in parallel to
 * EXIF extraction on Dispatchers.IO, so the user doesn't see latency when
 * attaching.
 *
 * # Logging strategy (verbose on purpose)
 *
 * Tag: "ImageDecomposer". Logs per call:
 *  - START with URI
 *  - InputImage dimensions
 *  - Text recognition block count + duration
 *  - Image labeling kept/total count + duration
 *  - DONE with total duration + useful=true/false summary
 *  - Preview of the first 5 text strings and 5 labels (truncated to avoid
 *    spamming logcat on image-heavy attachments)
 *  - FAILED with the exception message on error
 *
 * # Dependencies (build.gradle additions required)
 *
 *   implementation 'com.google.mlkit:text-recognition:16.0.1'
 *   implementation 'com.google.mlkit:image-labeling:17.0.9'
 *
 * Both are bundled (not Play Services backed) so they work fully offline
 * once the APK is installed - matches BabyBot's local-first philosophy.
 */
object ImageDecomposer {
    private const val TAG = "ImageDecomposer"

    /**
     * Max number of labels to keep. ML Kit returns up to 10 by default;
     * confidence drops off sharply after the first 4-5, so we keep at most
     * 8 to avoid feeding noise to the model.
     */
    private const val MAX_LABELS = 8

    /**
     * Confidence floor for labels. ML Kit returns labels down to ~0.5;
     * anything below 0.55 tends to be misleading ("bird" tagged on a
     * picture of a sky). 0.55 is the on-device labeler's documented
     * recommended threshold.
     */
    private const val MIN_LABEL_CONFIDENCE = 0.55f

    /**
     * Max characters of a single text block we'll print to logcat in the
     * preview line. Keeps log entries readable when the model OCRs a
     * paragraph of text from a poster or menu.
     */
    private const val LOG_TEXT_PREVIEW_CHARS = 40

    /**
     * Target maximum long-edge dimension for the bitmap we feed into ML
     * Kit. Anything significantly larger gets downscaled at decode time
     * via inSampleSize (a 2x power-of-two decimation that costs ~zero
     * CPU because it operates during JPEG decode, not after).
     *
     * Why 4000px: everything in this pipeline runs on-device - no
     * upload, no bandwidth, no per-token cost. Compressing for OCR
     * destroys signal for no benefit. ML Kit's Latin recognizer reads
     * stylized brand logos (8BitDo, 7-Eleven, etc) far more reliably
     * when the logo glyphs are ≥60px tall than when they're ≥30px tall.
     * A 4000px decode target keeps typical 12MP phone shots
     * (4000x3000) at FULL RESOLUTION while still bringing 100+ MP
     * panoramas down to a tractable size for processing.
     *
     * Why not just "no downscale, ever": ML Kit's internal models are
     * not infinite. On a 200MP source the InputImage allocation alone
     * is ~800MB which the GC will hate. 4000px is the sweet spot where
     * ML Kit is happy AND every common phone-shot resolution gets full
     * detail.
     *
     * Tuning history:
     *   v1: 1600px - too aggressive, crushed 4000x1868 product photos
     *       down to 1000x467 (sampleSize=4) which made stylized brand
     *       logos like "8BitDo" unreadable to ML Kit OCR. The model
     *       then hallucinated brand names ("Shibdo") from raw visual.
     *   v2: 1920px - matched ML Kit's documented upper bound but still
     *       lost detail on 4000px sources at sampleSize=2 (2000x934).
     *       OCR read "8BitDo" as "SBitDo" because the stylized 8 was
     *       only ~40px tall after downscaling.
     *   v3: 4000px - everything on-device, no reason to lose pixels.
     *       Typical phone shots decode at FULL res. Panoramas still
     *       fast at sampleSize=4. OCR sees full logo detail.
     *   v4: 8192px - tried bumping for ultra-wide panoramas (plate
     *       glyphs were only ~25-30px tall at 4000px sampleSize=4).
     *       Production testing showed this BROKE more than it fixed:
     *       "sps timber" became "sps timiber" (extra 'i'), "HSS Hire"
     *       became "HSsHire" (concatenated/weird case), "YGII BXJ"
     *       collapsed to "YGI BXJ" (one digit dropped). The extra
     *       resolution gave ML Kit more whitespace artifacts to
     *       misinterpret across the WHOLE image, not just plate glyphs.
     *       Net negative on real photos.
     *   v5: 4000px - reverted to v3. Verified working on streetscape
     *       panoramas in production. The "more pixels = better OCR"
     *       intuition doesn't hold past the resolution where ML Kit
     *       was trained.
     */
    private const val MAX_INPUT_LONG_EDGE_PX = 4000

    // ML Kit recognisers/labellers are designed to be reused across calls.
    // Initialize lazily so the cost is only paid the first time an image
    // is decomposed - not at app startup.
    private val textRecognizer by lazy {
        Log.d(TAG, "Initializing ML Kit text recognizer (Latin script, bundled)")
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val imageLabeler by lazy {
        Log.d(TAG, "Initializing ML Kit image labeler (default bundled model, 400 generic labels)")
        ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
    }

    /**
     * Decompose an image URI into visual clues. Safe to call from any
     * coroutine context - internally switches to Dispatchers.IO. Never
     * throws: on any error returns an empty PhotoClues with the duration
     * still recorded, so callers can see in logcat that decomposition
     * was attempted (and how long it took to fail).
     */
    suspend fun decompose(ctx: Context, uri: Uri): PhotoClues = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        Log.i(TAG, "decompose() START uri=$uri")

        try {
            // Decode the bitmap. ML Kit's InputImage.fromFilePath(uri)
            // decodes the FULL resolution unconditionally - for very
            // large images (100+ MP panoramas, long screenshots, modern
            // 200MP camera modes) this allocates hundreds of MB and
            // takes multiple seconds. We saw a 7612x16320
            // (124-megapixel) image take 5.4 seconds JUST to decode.
            //
            // BUT we don't want to over-correct: this is all on-device
            // (no upload, no bandwidth concern, no per-token cost), so
            // there's NO reason to crush detail for "normal" shots. ML
            // Kit's Latin recognizer reads stylized brand logos far
            // more reliably at higher resolution. We target 4000px on
            // the long edge which keeps typical 12MP phone shots
            // (4000x3000) at full resolution while still bringing huge
            // panoramas down to a tractable size in fast power-of-two
            // decimation steps.
            val bitmap = decodeDownscaled(ctx, uri, MAX_INPUT_LONG_EDGE_PX)
            if (bitmap == null) {
                Log.w(TAG, "decompose() FAILED: could not decode bitmap " +
                    "from uri $uri")
                return@withContext PhotoClues(
                    visibleText = emptyList(),
                    rawTextJoined = "",
                    labels = emptyList(),
                    textBlockCount = 0,
                    durationMs = System.currentTimeMillis() - start
                )
            }
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            Log.d(TAG, "  InputImage created: ${inputImage.width}x${inputImage.height}px " +
                "(downscaled from on-disk full-res)")

            // Run text recognition and image labeling in parallel - they
            // share the same input bitmap and don't contend for resources.
            // Wrapping in coroutineScope means if one throws, both cancel.
            val (visibleText, labels) = coroutineScope {
                val textJob = async { runTextRecognition(inputImage) }
                val labelJob = async { runImageLabeling(inputImage) }
                textJob.await() to labelJob.await()
            }

            val duration = System.currentTimeMillis() - start
            val clues = PhotoClues(
                visibleText = visibleText,
                rawTextJoined = visibleText.joinToString(" "),
                labels = labels,
                textBlockCount = visibleText.size,
                durationMs = duration
            )

            Log.i(
                TAG,
                "decompose() DONE in ${duration}ms - " +
                    "textBlocks=${visibleText.size} labels=${labels.size} " +
                    "useful=${clues.hasUsefulClues()}"
            )

            // Per-call previews. Capped at 5 each to keep logcat readable
            // even when a menu/poster image yields dozens of text blocks.
            if (visibleText.isNotEmpty()) {
                val preview = visibleText.take(5).joinToString(" | ") {
                    if (it.length > LOG_TEXT_PREVIEW_CHARS) {
                        it.substring(0, LOG_TEXT_PREVIEW_CHARS) + "…"
                    } else it
                }
                val more = if (visibleText.size > 5) " (+${visibleText.size - 5} more)" else ""
                Log.d(TAG, "  text preview: $preview$more")
            }
            if (labels.isNotEmpty()) {
                Log.d(
                    TAG,
                    "  labels: " + labels.take(5).joinToString(", ") {
                        "${it.label}(${it.confidencePercent}%)"
                    }
                )
            }

            clues
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            Log.w(TAG, "decompose() FAILED in ${duration}ms: ${e.message}", e)
            PhotoClues(durationMs = duration)
        }
    }

    /**
     * Public entry-point for the signal pipeline ([ImageInterrogator])
     * to decode bitmaps with the same downscaling logic [decompose] uses.
     *
     * Don't recycle the returned bitmap externally - the interrogator
     * shares it across all signals concurrently and recycling it from
     * one signal would crash the others.
     *
     * Returns null on any decode failure (logged internally).
     */
    fun decodeForSignals(ctx: Context, uri: Uri): Bitmap? =
        decodeDownscaled(ctx, uri, MAX_INPUT_LONG_EDGE_PX)

    /**
     * Run ML Kit text recognition. Returns a list of text BLOCKS (e.g. one
     * sign = one block, even when the sign has multiple lines, which are
     * normalised to spaces). Empty list on failure or if no text was
     * detected.
     *
     * Wraps ML Kit's Task<Text> in a coroutine-friendly suspend function.
     */
    private suspend fun runTextRecognition(image: InputImage): List<String> =
        suspendCancellableCoroutine { cont ->
            val t0 = System.currentTimeMillis()
            textRecognizer.process(image)
                .addOnSuccessListener { visionText ->
                    val blocks = visionText.textBlocks
                        .map { it.text.replace("\n", " ").trim() }
                        .filter { it.isNotBlank() }
                    Log.d(
                        TAG,
                        "  text recognition: ${blocks.size} blocks in " +
                            "${System.currentTimeMillis() - t0}ms"
                    )
                    if (cont.isActive) cont.resume(blocks)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "  text recognition failed: ${e.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        }

    /**
     * Run ML Kit image labeling. Returns labels with confidence >=
     * MIN_LABEL_CONFIDENCE, capped at MAX_LABELS. Empty list on failure
     * or when no high-confidence labels were detected.
     */
    private suspend fun runImageLabeling(image: InputImage): List<ClueLabel> =
        suspendCancellableCoroutine { cont ->
            val t0 = System.currentTimeMillis()
            imageLabeler.process(image)
                .addOnSuccessListener { labels ->
                    val mapped = labels
                        .filter { it.confidence >= MIN_LABEL_CONFIDENCE }
                        .take(MAX_LABELS)
                        .map { ClueLabel(it.text, it.confidence) }
                    Log.d(
                        TAG,
                        "  image labeling: ${mapped.size}/${labels.size} kept " +
                            "(threshold ${(MIN_LABEL_CONFIDENCE * 100).toInt()}%) in " +
                            "${System.currentTimeMillis() - t0}ms"
                    )
                    if (cont.isActive) cont.resume(mapped)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "  image labeling failed: ${e.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        }

    /**
     * Decode a bitmap from [uri] downscaled so that the long edge fits
     * within [maxLongEdgePx]. Two-pass decode:
     *
     *   Pass 1: open the stream with [BitmapFactory.Options.inJustDecodeBounds]
     *           = true. This reads only the JPEG/PNG header (~1ms, no
     *           pixel allocation) to populate outWidth and outHeight.
     *
     *   Pass 2: compute the smallest power-of-two sample size such that
     *           the decoded long edge is <= maxLongEdgePx, then decode
     *           with that inSampleSize. The decoder does the
     *           downsampling DURING the JPEG decode itself, so we never
     *           allocate a full-resolution bitmap. For a 7612x16320
     *           input that means sampleSize=8 → 952x2040 output, ~30MB
     *           allocation instead of ~500MB.
     *
     * Returns null on any I/O or decode failure. Both passes log so
     * logcat shows that downscaling actually fired.
     */
    private fun decodeDownscaled(
        ctx: Context,
        uri: Uri,
        maxLongEdgePx: Int
    ): Bitmap? {
        // Pass 1: dimensions only, no pixel allocation.
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        try {
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
        } catch (e: Exception) {
            Log.w(TAG, "  bounds decode failed: ${e.message}")
            return null
        }
        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) {
            Log.w(TAG, "  bounds decode returned invalid dimensions " +
                "${srcW}x${srcH}")
            return null
        }
        val longEdge = maxOf(srcW, srcH)

        // Compute inSampleSize: smallest power-of-two such that the
        // decoded long edge is within 1.25x of our target. The 25%
        // overshoot tolerance is important - a strict "must be UNDER
        // target" rule wastes a whole halving for tiny overshoots:
        //
        //   4000px source, target 1920px:
        //     sampleSize=1: 4000 (108% over target - too big)
        //     sampleSize=2: 2000 (4% over target - PERFECT)
        //     sampleSize=4: 1000 (way under, loses detail)
        //
        //   Old strict rule picked sampleSize=4 → 1000px. This crushed
        //   stylized brand text (8BitDo, etc) below ML Kit's readable
        //   threshold and the model hallucinated brand names. New
        //   tolerant rule picks sampleSize=2 → 2000px which keeps the
        //   logo legible while still being a fast decode.
        //
        //   124MP panorama (16320px) is unaffected: even at sampleSize=8
        //   the decoded long edge is 2040px which is within tolerance
        //   of 1920px, so we still pick 8 and decode is still fast.
        val tolerantTarget = (maxLongEdgePx * 1.25).toInt()
        var sampleSize = 1
        while (longEdge / sampleSize > tolerantTarget) {
            sampleSize *= 2
        }

        Log.d(TAG, "  source ${srcW}x${srcH}, target long-edge " +
            "${maxLongEdgePx}px, picked inSampleSize=$sampleSize " +
            "(decoded will be ≈${srcW / sampleSize}x${srcH / sampleSize})")

        // Pass 2: actual decode with the chosen sample size.
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            // Use ARGB_8888 explicitly: ML Kit expects 32-bit color
            // input. Older devices sometimes default to RGB_565 which
            // can confuse the labeler.
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        } catch (e: Exception) {
            Log.w(TAG, "  downscaled decode failed: ${e.message}")
            null
        }
    }
}
