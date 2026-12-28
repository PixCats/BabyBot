package baby.bot.app.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Generates an OpenStreetMap image for a given lat/lon by downloading
 * and compositing map tiles. Used by [ShowMapTool] to produce a map
 * the model can show to the user.
 *
 * OSM tile usage policy requires a User-Agent header and max 2 req/s.
 * This class inserts 500ms delays between tile downloads to comply.
 */
object MapImageGenerator {

    private const val TAG = "MapImageGenerator"

    /**
     * Generate a map image centered on [lat]/[lon] at the given [zoom]
     * level using an NxN [grid] of 256px tiles.
     *
     * Returns a base64-encoded PNG string, or null on failure.
     *
     * @param zoom OSM zoom level. 15≈city, 16≈neighborhood, 17≈street.
     * @param grid Number of tiles per axis (4 = 4x4 = 1024px, 2 = 2x2 = 512px).
     */
    fun generateMapImage(lat: Double, lon: Double, zoom: Int = 17, grid: Int = 4): String? {
        return try {
            val tileSize = 256
            val px = tileSize * grid

            val tileX = lonToTileX(lon, zoom)
            val tileY = latToTileY(lat, zoom)

            // Compute where in its tile the GPS point falls to center the grid.
            val lonFrac = (lon - lonFromTileX(tileX, zoom)) /
                (lonFromTileX(tileX + 1, zoom) - lonFromTileX(tileX, zoom))
            val latFrac = (lat - latFromTileY(tileY, zoom)) /
                (latFromTileY(tileY + 1, zoom) - latFromTileY(tileY, zoom))

            // Offset grid start so the GPS point is roughly centered.
            val halfGrid = grid / 2
            val startX = if (lonFrac < 0.5) tileX - halfGrid else tileX - halfGrid + 1
            val startY = if (latFrac < 0.5) tileY - halfGrid else tileY - halfGrid + 1

            val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)

            var downloaded = 0
            for (dy in 0 until grid) {
                for (dx in 0 until grid) {
                    val tx = startX + dx
                    val ty = startY + dy
                    if (downloaded > 0) Thread.sleep(500)
                    val tile = downloadTile(zoom, tx, ty)
                    if (tile != null) {
                        canvas.drawBitmap(tile, dx * tileSize.toFloat(), dy * tileSize.toFloat(), null)
                        tile.recycle()
                        downloaded++
                    } else {
                        Log.d(TAG, "Tile $zoom/$tx/$ty failed, continuing")
                    }
                }
            }

            if (downloaded == 0) {
                Log.w(TAG, "No tiles downloaded for lat=$lat lon=$lon zoom=$zoom")
                bitmap.recycle()
                return null
            }
            Log.d(TAG, "$grid x $grid grid: $downloaded/${grid * grid} tiles downloaded")

            // Draw pin at the GPS position within the composite.
            val pinX = ((lon - lonFromTileX(startX, zoom)) /
                (lonFromTileX(startX + grid, zoom) - lonFromTileX(startX, zoom)) * px).toFloat()
            val pinY = ((lat - latFromTileY(startY, zoom)) /
                (latFromTileY(startY + grid, zoom) - latFromTileY(startY, zoom)) * px).toFloat()
            drawPinMarker(canvas,
                pinX.coerceIn(0f, px.toFloat()),
                pinY.coerceIn(0f, px.toFloat()))

            // Encode at lossless PNG (no downscaling) for tap-to-open viewer.
            // We deliberately DO NOT use JPEG here, even at quality 100:
            //
            // JPEG's compression is optimized for photos - smooth color
            // gradients, organic shapes, gradual transitions. It treats
            // sharp edges and high-frequency detail (thin lines, small
            // text, vector strokes) as "noise" to be smoothed away. Maps
            // consist almost ENTIRELY of those features: 1-2px-wide road
            // strokes, small place labels, hairline grid lines, contour
            // tracings. At JPEG q=90 the text is visibly blurred and at
            // q=100 it's still soft compared to lossless.
            //
            // PNG keeps every pixel exactly as the OSM renderer drew it.
            // File size is ~3x larger than JPEG q=90 (around 1.2-1.5MB
            // for a 1024px composite) but text legibility goes from
            // "barely readable" to "razor-sharp" — much more important
            // for a map preview than file size.
            val pngBytes = encodeLosslessPng(bitmap)
            bitmap.recycle()

            val b64 = Base64.encodeToString(pngBytes, Base64.NO_WRAP)
            Log.i(TAG, "Map image generated: ${b64.length} chars base64, ${pngBytes.size / 1024}KB")
            b64
        } catch (e: Exception) {
            Log.w(TAG, "Map image generation failed: ${e.message}")
            null
        }
    }

    private fun downloadTile(zoom: Int, x: Int, y: Int): Bitmap? {
        return try {
            val url = "https://tile.openstreetmap.org/$zoom/$x/$y.png"
            val request = okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent", "BabyBot/1.0 (map-display)")
                .get()
                .build()

            HttpClientHolder.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.d(TAG, "Tile $zoom/$x/$y returned ${response.code}")
                    return null
                }
                val bytes = response.body?.bytes() ?: return null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Tile download failed $zoom/$x/$y: ${e.message}")
            null
        }
    }

    private fun drawPinMarker(canvas: Canvas, cx: Float, cy: Float) {
        val radius = 24f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, radius + 4f, paint)
        paint.color = 0xFFE04040.toInt()
        canvas.drawCircle(cx, cy, radius, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, 8f, paint)
    }

    private fun lonToTileX(lon: Double, zoom: Int): Int {
        val n = 1 shl zoom
        return ((lon + 180.0) / 360.0 * n).toInt().coerceIn(0, n - 1)
    }

    private fun latToTileY(lat: Double, zoom: Int): Int {
        val latRad = Math.toRadians(lat)
        val n = 1 shl zoom
        val y = ((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / Math.PI) / 2.0 * n).toInt()
        return y.coerceIn(0, n - 1)
    }

    private fun lonFromTileX(x: Int, zoom: Int): Double {
        val n = 1 shl zoom
        return x.toDouble() / n * 360.0 - 180.0
    }

    private fun latFromTileY(y: Int, zoom: Int): Double {
        val n = 1 shl zoom
        val latNorm = kotlin.math.PI * (1.0 - 2.0 * y.toDouble() / n)
        return Math.toDegrees(atan(sinh(latNorm)))
    }

    /** Encode bitmap to PNG (lossless). Preserves map text and line readability
     *  at the cost of ~3x larger file size vs JPEG. The quality parameter is
     *  ignored by PNG (it's always lossless) but we pass 100 for clarity. */
    private fun encodeLosslessPng(bitmap: Bitmap): ByteArray {
        val baos = java.io.ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        return baos.toByteArray()
    }
}