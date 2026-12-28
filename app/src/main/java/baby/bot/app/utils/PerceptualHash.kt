package baby.bot.app.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect

/**
 * Perceptual image hashing using the dHash algorithm.
 *
 * # What dHash does
 *
 * 1. Resize the image to 9x8 grayscale (72 pixels)
 * 2. For each row, compare each pixel to the one immediately to its
 *    right - "is left brighter than right?" yes=1, no=0
 * 3. 8 rows * 8 horizontal-comparisons = 64 bits
 *
 * The output is a 64-bit fingerprint where similar images produce
 * similar hashes. Two visually-identical photos save with the same hash.
 * Two visually-similar photos save with hashes differing by a few bits.
 * Two unrelated photos save with hashes differing by ~32 bits (random).
 *
 * # Why dHash not aHash or pHash
 *
 * - aHash (average hash) is the simplest but easily fooled by global
 *   brightness shifts.
 * - pHash (DCT-based) is most robust but needs a DCT library and is
 *   meaningfully slower for a marginal accuracy win on phone-camera
 *   shots that aren't being deliberately attacked.
 * - dHash is fast, simple, robust to compression and scaling, and
 *   produces good Hamming-distance behaviour. Best balance for our
 *   use case (dedup user-attached photos).
 *
 * # Usage
 *
 *   val a = PerceptualHash.compute(bitmap1)
 *   val b = PerceptualHash.compute(bitmap2)
 *   val distance = PerceptualHash.hammingDistance(a, b)
 *   // distance 0-5: probably the same image
 *   // distance 6-15: similar (e.g. cropped/edited)
 *   // distance 16+: different images
 *
 * # Threading
 *
 * compute() is CPU-bound (a few ms typically); call from a background
 * dispatcher, not the main thread. Returns a plain Long so it's easy
 * to persist in a JSON metadata blob.
 */
object PerceptualHash {

    private const val HASH_W = 9   // 9 pixels wide so we can do 8 left-right comparisons per row
    private const val HASH_H = 8   // 8 rows = 64 bits total

    /**
     * Compute the 64-bit dHash of [src]. The input is not modified;
     * we render a downscaled grayscale copy into a small bitmap,
     * extract pixels, and compare neighbours.
     */
    fun compute(src: Bitmap): Long {
        // Render a 9x8 grayscale version. We use Canvas + ColorMatrix
        // rather than getPixel-and-average so the GPU/native scaler
        // does the heavy lifting.
        val small = Bitmap.createBitmap(HASH_W, HASH_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(small)
        val grayscale = ColorMatrix().apply { setSaturation(0f) }
        val paint = Paint().apply {
            isAntiAlias = true
            isFilterBitmap = true
            colorFilter = ColorMatrixColorFilter(grayscale)
        }
        val srcRect = Rect(0, 0, src.width, src.height)
        val dstRect = Rect(0, 0, HASH_W, HASH_H)
        canvas.drawBitmap(src, srcRect, dstRect, paint)

        // Pull pixels out as ints. Each entry is ARGB; since we
        // grayscaled, R == G == B so we can use any channel as the
        // "luminance".
        val pixels = IntArray(HASH_W * HASH_H)
        small.getPixels(pixels, 0, HASH_W, 0, 0, HASH_W, HASH_H)
        small.recycle()

        // Build the 64-bit hash. For each row, walk left-to-right and
        // emit a bit per neighbouring pair: 1 if left > right.
        var hash = 0L
        var bitIndex = 0
        for (y in 0 until HASH_H) {
            for (x in 0 until HASH_W - 1) {
                val left = Color.red(pixels[y * HASH_W + x])
                val right = Color.red(pixels[y * HASH_W + x + 1])
                if (left > right) {
                    hash = hash or (1L shl bitIndex)
                }
                bitIndex++
            }
        }
        return hash
    }

    /**
     * dHash with a center-crop pre-step. Use this for cross-source image
     * matching where the user's photo and the candidates have different
     * aspect ratios — e.g. matching a 4000x1868 phone photo against
     * 1500x1500 product photos on the web.
     *
     * # Why this exists
     *
     * Plain [compute] scales the source non-uniformly to 9x8 (aspect ~1.125).
     * A 4000x1868 landscape phone photo (aspect 2.14) gets horizontally
     * compressed by ~2x relative to a 1500x1500 product photo. The SAME
     * subject — say, an 8BitDo controller — therefore produces very
     * different dHash values across the two photos because its outline,
     * button-cluster geometry, and grip-region brightness pattern are
     * squished differently in each.
     *
     * Center-cropping to a square BEFORE scaling makes the subject occupy
     * the same proportional area in both, so the resulting 9x8 patterns
     * encode the same visual structure. Practical effect: hamming distances
     * for "same product different photo" pairs drop from ~25-35 (untestable)
     * to ~10-18 (matchable with a reasonable threshold).
     *
     * # Trade-off
     *
     * Center-cropping discards the edges of the source. For photos where
     * the subject is dead-centered (typical product shots, typical
     * controller-in-hand shots), the discarded edges are just background
     * and the crop helps. For photos where the subject is off-center
     * (lifestyle shots, action shots), this can actually hurt. The
     * matcher accepts that trade-off — its primary use case is identifying
     * centered objects in user photos.
     *
     * # Compatibility
     *
     * This is a NEW hash function. Hashes computed by [computeSquare] are
     * NOT comparable to hashes computed by [compute]. Don't mix them in
     * the same comparison or you'll get garbage hamming distances.
     *
     * Memory matching (find_matching_memory) currently uses [compute] on
     * both saved memories and the user's query photo — internally
     * consistent because the user's own photos tend to have similar
     * aspect ratios across sessions. Web image matching uses
     * [computeSquare] on both the user's photo and the web candidates
     * because they cross sources with very different aspect ratios.
     */
    fun computeSquare(src: Bitmap): Long {
        val size = minOf(src.width, src.height)
        val left = (src.width - size) / 2
        val top = (src.height - size) / 2
        // Bitmap.createBitmap(src, x, y, w, h) returns a new bitmap
        // backed by an independent pixel buffer when w/h < source
        // dimensions. Safe to recycle.
        val squareSrc = Bitmap.createBitmap(src, left, top, size, size)
        val hash = compute(squareSrc)
        if (squareSrc !== src) squareSrc.recycle()
        return hash
    }

    /**
     * Number of bits that differ between two hashes. Range 0..64.
     * Lower = more similar. Implemented with [Long.countOneBits] on
     * the XOR which is a single hardware popcount on modern CPUs.
     */
    fun hammingDistance(a: Long, b: Long): Int {
        return java.lang.Long.bitCount(a xor b)
    }
}
