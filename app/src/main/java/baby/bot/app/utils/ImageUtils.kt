package baby.bot.app.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Helpers to turn a content:// URI into a compressed base64 JPEG suitable
 * for sending to vision models.
 */
object ImageUtils {

    private const val MAX_DIMENSION = 1280        // keeps file small, plenty for most VLMs
    private const val JPEG_QUALITY = 82

    /**
     * Sniff the ACTUAL image format of a base64 payload from its magic
     * bytes and return the matching MIME type.
     *
     * THE FIX for the Anthropic HTTP 400:
     *   "The image was specified using the image/jpeg media type, but the
     *    image appears to be a image/png image"
     * Outbound clients used to hardcode image/jpeg for every history
     * image. Most attach paths do re-encode to JPEG, but a few (web/search
     * images stored raw, old saved conversations from before the various
     * re-encode fixes, future attach paths nobody remembered to audit)
     * can leak PNG/WebP/GIF base64 into ChatMessage.images. Anthropic
     * validates the declared media_type against the real bytes and 400s
     * on mismatch - and because history is replayed every turn, ONE bad
     * image bricks the whole conversation until that message is deleted.
     *
     * Sniffing the first bytes instead of trusting assumptions makes the
     * declared type true by construction, for every source, forever.
     * Decoding only the first 16 chars of base64 (= 12 bytes) keeps this
     * O(1) per image regardless of image size.
     *
     * Magic bytes:
     *   PNG  : 89 50 4E 47            ("\x89PNG")
     *   JPEG : FF D8 FF
     *   GIF  : 47 49 46 38            ("GIF8")
     *   WebP : 52 49 46 46 .. .. .. .. 57 45 42 50  ("RIFF....WEBP")
     *
     * Unknown/undecodable input falls back to image/jpeg - the historic
     * default, so behaviour for genuinely-JPEG payloads is unchanged.
     * All four returned types are accepted by Anthropic, Gemini and the
     * OpenAI-compatible providers.
     */
    fun sniffImageMimeFromBase64(b64: String): String {
        return try {
            // 16 base64 chars decode to 12 bytes - enough for every
            // signature above, including WebP's offset-8 "WEBP" tag.
            val head = Base64.decode(b64.take(16), Base64.DEFAULT)
            when {
                head.size >= 4 &&
                    head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
                    head[2] == 0x4E.toByte() && head[3] == 0x47.toByte() -> "image/png"
                head.size >= 3 &&
                    head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() &&
                    head[2] == 0xFF.toByte() -> "image/jpeg"
                head.size >= 4 &&
                    head[0] == 0x47.toByte() && head[1] == 0x49.toByte() &&
                    head[2] == 0x46.toByte() && head[3] == 0x38.toByte() -> "image/gif"
                head.size >= 12 &&
                    head[0] == 0x52.toByte() && head[1] == 0x49.toByte() &&
                    head[2] == 0x46.toByte() && head[3] == 0x46.toByte() &&
                    head[8] == 0x57.toByte() && head[9] == 0x45.toByte() &&
                    head[10] == 0x42.toByte() && head[11] == 0x50.toByte() -> "image/webp"
                else -> "image/jpeg"
            }
        } catch (_: Exception) {
            "image/jpeg"
        }
    }

    /**
     * Load an image from a URI, downscale, rotate by EXIF, JPEG-compress, base64-encode.
     * Returns null on failure.
     */
    fun uriToBase64Jpeg(ctx: Context, uri: Uri): String? = try {
        // 2560 px first: draw_ref wants more detail than the chat (SharpCopies)
        val big = try { decodeDownsampled(ctx, uri, SharpCopies.SIDE)?.let { applyExifOrientation(ctx, uri, it) } } catch (_: OutOfMemoryError) { null }
        val sharp = big?.takeIf { maxOf(it.width, it.height) > MAX_DIMENSION * 5 / 4 }
            ?.let { b -> ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 86, it) }.toByteArray() }
        val rotated = if (big != null) fitInside(big, MAX_DIMENSION)
            else applyExifOrientation(ctx, uri, decodeDownsampled(ctx, uri, MAX_DIMENSION) ?: return null)
        val out = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        val bytes = out.toByteArray()
        rotated.recycle()
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        if (sharp != null) SharpCopies.put(ctx, b64, sharp)
        b64
    } catch (e: Exception) {
        null
    }

    /** Scaled down to at most [side]; the given bitmap is recycled when a new one is made. */
    private fun fitInside(src: Bitmap, side: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= side) return src
        val k = side.toFloat() / longest
        val out = Bitmap.createScaledBitmap(src, (src.width * k).toInt().coerceAtLeast(1), (src.height * k).toInt().coerceAtLeast(1), true)
        if (out !== src) src.recycle()
        return out
    }

    private fun decodeDownsampled(ctx: Context, uri: Uri, limit: Int): Bitmap? {
        // First pass: get dimensions only
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, boundsOptions)
        }
        val srcW = boundsOptions.outWidth
        val srcH = boundsOptions.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        // Compute inSampleSize
        var sample = 1
        while (srcW / sample > limit * 2 || srcH / sample > limit * 2) {
            sample *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sampled: Bitmap = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOptions)
        } ?: return null

        // Secondary exact downscale so the longest side <= limit
        return fitInside(sampled, limit)
    }

    /**
     * Read EXIF orientation from the URI and rotate the bitmap to match.
     * Without this, phone photos often come out sideways.
     */
    private fun applyExifOrientation(ctx: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = readExifOrientation(ctx, uri) ?: return bitmap
        if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) {
            return bitmap
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private fun readExifOrientation(ctx: Context, uri: Uri): Int? {
        return try {
            val stream: InputStream? = ctx.contentResolver.openInputStream(uri)
            stream?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Turn a base64 JPEG back into a Bitmap for display in chat bubbles.
     */
    fun base64ToBitmap(b64: String): Bitmap? = try {
        val bytes = Base64.decode(b64, Base64.NO_WRAP or Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }

    /**
     * Download a remote image URL and convert it to a base64 JPEG. Used for
     * search-result images so we can hand them to the existing
     * ImageViewerDialog (which expects base64) and reuse its zoom/save logic.
     *
     * Downscales to MAX_DIMENSION on the longest side just like the URI
     * version. Returns null on network failure or undecodable bytes.
     */
    fun urlToBase64Jpeg(url: String): String? = try {
        val req = okhttp3.Request.Builder()
            .url(url)
            // Some image hosts block requests without a browser-like UA
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"
            )
            .get()
            .build()
        baby.bot.app.managers.HttpClientHolder.client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val bytes = response.body?.bytes() ?: return@use null
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null

            // Downscale if needed so the viewer doesn't blow memory on huge
            // hi-res images (some search results are 4000+ px wide)
            val maxSide = maxOf(raw.width, raw.height)
            val scaled = if (maxSide > MAX_DIMENSION) {
                val scale = MAX_DIMENSION.toFloat() / maxSide
                val newW = (raw.width * scale).toInt()
                val newH = (raw.height * scale).toInt()
                val s = Bitmap.createScaledBitmap(raw, newW, newH, true)
                if (s !== raw) raw.recycle()
                s
            } else raw

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            scaled.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    } catch (_: Exception) {
        null
    }

    // ===== Image memory helpers =====
    //
    // Same dimension cap as attachments (1280px max edge) and slightly lower quality
    // (q=80) because these images are for on-device storage rather than
    // sending to a vision model. The model will get the original-quality
    // chat attachment; the stored memory is for later cross-comparison.
    //
    // Uses base64ToBitmap() above (the existing helper) for decoding -
    // no need for a memory-specific decoder.

    // 1280 since Dec 2026 (was 800): saved photos are also the reference for
    // drawings now (draw_ref), and small things in them have to stay readable.
    private const val MEMORY_MAX_DIMENSION = 1280
    private const val MEMORY_JPEG_QUALITY = 80

    /**
     * Re-compress a bitmap for image-memory storage: max edge 1280px,
     * JPEG q80. The input is not modified (we create a scaled copy if
     * downscaling is needed).
     *
     * Returns the JPEG bytes ready to write to disk.
     */
    fun bitmapToMemoryJpeg(src: Bitmap, limit: Int = MEMORY_MAX_DIMENSION): ByteArray {
        val maxSide = maxOf(src.width, src.height)
        val toCompress = if (maxSide > limit) {
            val scale = limit.toFloat() / maxSide
            val w = (src.width * scale).toInt().coerceAtLeast(1)
            val h = (src.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(src, w, h, true)
        } else {
            src
        }
        val out = ByteArrayOutputStream()
        toCompress.compress(Bitmap.CompressFormat.JPEG, MEMORY_JPEG_QUALITY, out)
        if (toCompress !== src) toCompress.recycle()
        return out.toByteArray()
    }

    // ===== Side-by-side compositing =====
    //
    // Why this exists: Gemma 3 (and many smaller vision models served via
    // Ollama) are trained primarily on single-image-per-turn. Sending two
    // separate images in one request leads to unreliable behaviour - the
    // model often only attends to one, or confuses which is which. Solving
    // this by compositing both into ONE image with a clear divider and
    // labels gives the model exactly the format it was trained on:
    // "compare two halves of a single picture."

    private const val PANEL_TARGET_PX = 600
    private const val DIVIDER_PX = 8
    private const val HEADER_HEIGHT_PX = 60
    private const val LABEL_HEIGHT_PX = 36

    /**
     * Compose two bitmaps side by side with a header bar and labels for
     * each panel. Output is a JPEG byte array suitable for passing as a
     * vision input.
     *
     * Layout (approximate, h depends on input aspect ratios):
     *
     *     +----------------------------------+
     *     |   header (top): caption text     |
     *     +-----------------+----------------+
     *     | "leftLabel"     | "rightLabel"   |
     *     |                 |                |
     *     |   left image    |  right image   |
     *     |                 |                |
     *     +-----------------+----------------+
     *
     * Each image panel is up to PANEL_TARGET_PX wide. The image inside
     * is scaled to fit, preserving aspect ratio, centred in the panel.
     */
    fun composeSideBySide(
        left: Bitmap,
        right: Bitmap,
        header: String,
        leftLabel: String,
        rightLabel: String
    ): ByteArray {
        // Scale each image to fit PANEL_TARGET_PX width while preserving
        // aspect ratio. We then size the panel height to whichever image
        // ends up taller (other panel gets letterboxed).
        val leftScaled = scaleToFitWidth(left, PANEL_TARGET_PX)
        val rightScaled = scaleToFitWidth(right, PANEL_TARGET_PX)

        val panelH = maxOf(leftScaled.height, rightScaled.height)
        val totalW = PANEL_TARGET_PX * 2 + DIVIDER_PX
        val totalH = HEADER_HEIGHT_PX + LABEL_HEIGHT_PX + panelH

        val canvas = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(canvas)
        c.drawColor(android.graphics.Color.WHITE)

        // Header bar
        val headerPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#222222")
        }
        c.drawRect(0f, 0f, totalW.toFloat(), HEADER_HEIGHT_PX.toFloat(), headerPaint)

        val headerTextPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            textSize = 28f
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        c.drawText(
            header,
            (totalW / 2).toFloat(),
            (HEADER_HEIGHT_PX * 0.65f),
            headerTextPaint
        )

        // Per-panel labels (immediately below header)
        val labelPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#444444")
            textSize = 22f
            isAntiAlias = true
            isFakeBoldText = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        c.drawText(
            leftLabel,
            (PANEL_TARGET_PX / 2).toFloat(),
            (HEADER_HEIGHT_PX + LABEL_HEIGHT_PX * 0.7f),
            labelPaint
        )
        c.drawText(
            rightLabel,
            (PANEL_TARGET_PX + DIVIDER_PX + PANEL_TARGET_PX / 2).toFloat(),
            (HEADER_HEIGHT_PX + LABEL_HEIGHT_PX * 0.7f),
            labelPaint
        )

        // Divider
        val dividerPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#888888")
        }
        c.drawRect(
            PANEL_TARGET_PX.toFloat(),
            HEADER_HEIGHT_PX.toFloat(),
            (PANEL_TARGET_PX + DIVIDER_PX).toFloat(),
            totalH.toFloat(),
            dividerPaint
        )

        // Left image - centred vertically inside the image area
        val imageAreaTop = HEADER_HEIGHT_PX + LABEL_HEIGHT_PX
        val leftY = imageAreaTop + (panelH - leftScaled.height) / 2
        val leftX = (PANEL_TARGET_PX - leftScaled.width) / 2
        c.drawBitmap(leftScaled, leftX.toFloat(), leftY.toFloat(), null)

        // Right image
        val rightY = imageAreaTop + (panelH - rightScaled.height) / 2
        val rightX = PANEL_TARGET_PX + DIVIDER_PX + (PANEL_TARGET_PX - rightScaled.width) / 2
        c.drawBitmap(rightScaled, rightX.toFloat(), rightY.toFloat(), null)

        if (leftScaled !== left) leftScaled.recycle()
        if (rightScaled !== right) rightScaled.recycle()

        val out = ByteArrayOutputStream()
        canvas.compress(Bitmap.CompressFormat.JPEG, 85, out)
        canvas.recycle()
        return out.toByteArray()
    }

    /**
     * Scale a bitmap so its width equals [targetWidth], preserving
     * aspect ratio. If the input is already that width or smaller,
     * returns the original (caller must check identity to know whether
     * to recycle separately).
     */
    private fun scaleToFitWidth(src: Bitmap, targetWidth: Int): Bitmap {
        if (src.width == targetWidth) return src
        val scale = targetWidth.toFloat() / src.width
        val newH = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, targetWidth, newH, true)
    }
}
