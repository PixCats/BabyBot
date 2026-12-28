package baby.bot.draw.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.media.FaceDetector
import android.util.Log
import baby.bot.draw.core.Box
import kotlin.math.max
import kotlin.math.roundToInt

// ============================================================
// Offline face finder on Android's built-in android.media.FaceDetector
// (no library, no network). It gives the eye midpoint + eye distance;
// from those we build a HEAD box (hair to chin) normalised to the
// image, biggest face first.
// ============================================================

object FaceFinder {

    private const val MAX_FACES = 6

    fun find(src: Bitmap): List<Box> {
        return try {
            val long = max(src.width, src.height)
            val k = if (long > 720) 720f / long else 1f
            var w = (src.width * k).roundToInt().coerceAtLeast(2)
            if (w % 2 == 1) w -= 1
            val h = (src.height * k).roundToInt().coerceAtLeast(2)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
            Canvas(bmp).drawBitmap(Bitmap.createScaledBitmap(src, w, h, true), 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            val faces = arrayOfNulls<FaceDetector.Face>(MAX_FACES)
            val n = FaceDetector(w, h, MAX_FACES).findFaces(bmp, faces)
            bmp.recycle()
            val out = ArrayList<Box>()
            val mid = PointF()
            for (i in 0 until n) {
                val f = faces[i] ?: continue
                if (f.confidence() < 0.3f) continue
                f.getMidPoint(mid)
                val ed = f.eyesDistance()
                val hw = ed * 1.35f
                val top = mid.y - ed * 1.9f
                val bottom = mid.y + ed * 2.0f
                out.add(Box((mid.x - hw) / w, top / h, hw * 2 / w, (bottom - top) / h))
            }
            out.sortedByDescending { it.w * it.h }
        } catch (e: Throwable) {
            Log.w("BabyDraw", "face detection failed: ${e.message}")
            emptyList()
        }
    }
}
