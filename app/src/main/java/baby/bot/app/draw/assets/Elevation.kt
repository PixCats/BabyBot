package baby.bot.draw.assets

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
// Real terrain: AWS Terrain Tiles (Mapzen / Tilezen "terrarium" PNGs).
// Free, no key, global: 3DEP (US, ~10 m), SRTM (~30 m), GMTED, ETOPO1.
// Display requires attribution (CREDIT below, shown with the image).
//
// Terrarium decode: metres = (R * 256 + G + B / 256) - 32768
// Tiles are 256 px Web Mercator; we pick the zoom that matches the
// requested area, fetch at most 4x4 tiles, stitch and resample them to an
// N x N grid in local metres (x = east, z = south, y = up, centre = 0).
// ============================================================

class Heightfield(
    val n: Int,                 // grid is n x n samples
    val size: Float,            // side length in metres (centred on 0,0)
    val h: FloatArray,          // metres, row-major, row = z (north -> south), col = x (west -> east)
    val minH: Float, val maxH: Float,
    val maxSlope: Float,        // steepest gradient (rise / run) in the grid
    val lat: Double, val lon: Double, val metersPerSample: Float,
    val label: String
) {
    // bilinear, clamped at the edges (CPU mirror of the shader's terrainH)
    fun sample(x: Float, z: Float): Float {
        val gx = ((x / size + 0.5f) * (n - 1)).coerceIn(0f, n - 1.001f)
        val gz = ((z / size + 0.5f) * (n - 1)).coerceIn(0f, n - 1.001f)
        val ix = gx.toInt(); val iz = gz.toInt()
        val fx = gx - ix; val fz = gz - iz
        val a = h[iz * n + ix]; val b = h[iz * n + ix + 1]; val c = h[(iz + 1) * n + ix]; val d = h[(iz + 1) * n + ix + 1]
        return (a + (b - a) * fx) + ((c + (d - c) * fx) - (a + (b - a) * fx)) * fz
    }

    // packed normals (x, z in 0..255 around 128, y implied) for a smooth-shading texture
    fun normalsRgba(): ByteArray {
        val out = ByteArray(n * n * 4)
        val cell = size / (n - 1)
        for (j in 0 until n) for (i in 0 until n) {
            val l = h[j * n + max(0, i - 1)]; val r = h[j * n + min(n - 1, i + 1)]
            val u = h[max(0, j - 1) * n + i]; val d = h[min(n - 1, j + 1) * n + i]
            val dx = (r - l) / (cell * (if (i == 0 || i == n - 1) 1f else 2f))
            val dz = (d - u) / (cell * (if (j == 0 || j == n - 1) 1f else 2f))
            var nx = -dx; var ny = 1f; var nz = -dz
            val len = sqrt(nx * nx + ny * ny + nz * nz); nx /= len; ny /= len; nz /= len
            val o = (j * n + i) * 4
            out[o] = ((nx * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255).toByte()
            out[o + 1] = ((ny * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255).toByte()
            out[o + 2] = ((nz * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255).toByte()
            out[o + 3] = 255.toByte()
        }
        return out
    }
}

object Elevation {

    const val CREDIT = "Terrain: Mapzen Terrain Tiles on AWS - 3DEP, SRTM and GMTED2010 courtesy of the U.S. Geological Survey, ETOPO1 courtesy of NOAA, EU-DEM produced using Copernicus data (and other sources: github.com/tilezen/joerd attribution)"
    private const val URL = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/%d/%d/%d.png"

    fun terrarium(argb: Int): Float {
        val r = (argb ushr 16) and 0xFF; val g = (argb ushr 8) and 0xFF; val b = argb and 0xFF
        return (r * 256f + g + b / 256f) - 32768f
    }

    fun encodeTerrarium(m: Float): Int {
        val v = (m + 32768f).coerceIn(0f, 65535.99f)
        val r = (v / 256f).toInt(); val g = (v - r * 256f).toInt(); val b = ((v - r * 256f - g) * 256f).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    // global pixel coordinates at zoom z (256 px tiles)
    fun lonToPx(lon: Double, z: Int) = (lon + 180.0) / 360.0 * 256.0 * (1 shl z)
    fun latToPx(lat: Double, z: Int): Double {
        val r = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * 256.0 * (1 shl z)
    }
    fun pxToLat(py: Double, z: Int): Double = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * py / (256.0 * (1 shl z))))))
    fun metersPerPx(lat: Double, z: Int) = 156543.03392 * cos(Math.toRadians(lat)) / (1 shl z)

    // tile fetcher returns the decoded tile (256x256 ARGB) or null (missing tile)
    fun build(lat: Double, lon: Double, sizeM: Float, n: Int, label: String, tile: (z: Int, x: Int, y: Int) -> Img?): Heightfield {
        val want = sizeM / (n - 1)
        var z = floor(ln(156543.03392 * cos(Math.toRadians(lat)) / want) / ln(2.0)).toInt().coerceIn(1, 14)
        // at most 4 x 4 tiles
        while (z > 1) {
            val span = sizeM / metersPerPx(lat, z) / 256.0
            if (span <= 3.0) break
            z--
        }
        val cx = lonToPx(lon, z); val cy = latToPx(lat, z)
        val mpp = metersPerPx(lat, z)
        val halfPx = sizeM / 2.0 / mpp
        val tx0 = floor((cx - halfPx) / 256).toInt(); val tx1 = floor((cx + halfPx) / 256).toInt()
        val ty0 = floor((cy - halfPx) / 256).toInt(); val ty1 = floor((cy + halfPx) / 256).toInt()
        val nTiles = 1 shl z
        val tiles = HashMap<Long, Img?>()
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            val wx = ((tx % nTiles) + nTiles) % nTiles
            if (ty < 0 || ty >= nTiles) continue
            tiles[(ty.toLong() shl 32) or (tx.toLong() and 0xffffffffL)] = tile(z, wx, ty)
        }
        if (tiles.values.all { it == null }) throw AssetException("no elevation tiles for $label")
        fun elevAt(gx: Double, gy: Double): Float? {
            val tx = floor(gx / 256).toInt(); val ty = floor(gy / 256).toInt()
            val t = tiles[(ty.toLong() shl 32) or (tx.toLong() and 0xffffffffL)] ?: return null
            val ix = (gx - tx * 256.0).toInt().coerceIn(0, t.w - 1); val iy = (gy - ty * 256.0).toInt().coerceIn(0, t.h - 1)
            return terrarium(t.argb[iy * t.w + ix])
        }
        fun bil(gx: Double, gy: Double): Float? {
            val x0 = floor(gx - 0.5); val y0 = floor(gy - 0.5)
            val fx = (gx - 0.5 - x0).toFloat(); val fy = (gy - 0.5 - y0).toFloat()
            val a = elevAt(x0 + 0.5, y0 + 0.5) ?: return null
            val b = elevAt(x0 + 1.5, y0 + 0.5) ?: a; val c = elevAt(x0 + 0.5, y0 + 1.5) ?: a; val d = elevAt(x0 + 1.5, y0 + 1.5) ?: a
            return (a + (b - a) * fx) * (1 - fy) + (c + (d - c) * fx) * fy
        }
        val out = FloatArray(n * n)
        var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
        var missing = 0
        for (j in 0 until n) for (i in 0 until n) {
            val ex = (i.toDouble() / (n - 1) - 0.5) * sizeM
            val ez = (j.toDouble() / (n - 1) - 0.5) * sizeM
            val v = bil(cx + ex / mpp, cy + ez / mpp)
            if (v == null) { missing++; out[j * n + i] = Float.NaN; continue }
            out[j * n + i] = v
            lo = min(lo, v); hi = max(hi, v)
        }
        if (missing > 0) for (k in out.indices) if (out[k].isNaN()) out[k] = lo
        // the sea is at least 0 (bathymetry would make lakes into pits)
        for (k in out.indices) if (out[k] < 0f && hi > 0f) out[k] = max(out[k], -2f)
        lo = out.minOrNull() ?: 0f; hi = out.maxOrNull() ?: 0f
        val cell = sizeM / (n - 1)
        var ms = 0f
        for (j in 0 until n - 1) for (i in 0 until n - 1) {
            val a = out[j * n + i]
            ms = max(ms, max(kotlin.math.abs(out[j * n + i + 1] - a), kotlin.math.abs(out[(j + 1) * n + i] - a)) / cell)
        }
        return Heightfield(n, sizeM, out, lo, hi, ms, lat, lon, cell, label)
    }

    fun tileUrl(z: Int, x: Int, y: Int) = String.format(java.util.Locale.US, URL, z, x, y)

    // the grid turned by ang (radians) about its centre: new(x, z) = old(rotated x, z).
    // Corners outside the original take its edge heights.
    fun rotated(hf: Heightfield, ang: Float): Heightfield {
        val c = kotlin.math.cos(ang); val s = kotlin.math.sin(ang)
        val n = hf.n
        val out = FloatArray(n * n)
        var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
        for (j in 0 until n) for (i in 0 until n) {
            val x = (i.toFloat() / (n - 1) - 0.5f) * hf.size; val z = (j.toFloat() / (n - 1) - 0.5f) * hf.size
            val v = hf.sample(c * x - s * z, s * x + c * z)
            out[j * n + i] = v; lo = min(lo, v); hi = max(hi, v)
        }
        return Heightfield(n, hf.size, out, lo, hi, hf.maxSlope, hf.lat, hf.lon, hf.metersPerSample, hf.label)
    }

    // the grid moved and turned: new(x, z) = old(ox, oz + rotated(x, z))
    fun transformed(hf: Heightfield, ang: Float, ox: Float, oz: Float): Heightfield {
        val c = kotlin.math.cos(ang); val s = kotlin.math.sin(ang)
        val n = hf.n
        val out = FloatArray(n * n)
        var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
        for (j in 0 until n) for (i in 0 until n) {
            val x = (i.toFloat() / (n - 1) - 0.5f) * hf.size; val z = (j.toFloat() / (n - 1) - 0.5f) * hf.size
            val v = hf.sample(ox + c * x - s * z, oz + s * x + c * z)
            out[j * n + i] = v; lo = min(lo, v); hi = max(hi, v)
        }
        return Heightfield(n, hf.size, out, lo, hi, hf.maxSlope, hf.lat, hf.lon, hf.metersPerSample, hf.label)
    }

    // the valley floor near the centre: low, flat ground within r metres (coordinates of
    // a "valley" from memory can sit on its hillside - the camera then stood on a slope)
    fun findFloor(hf: Heightfield, r: Float): FloatArray {
        val cell = hf.size / (hf.n - 1)
        val step = max(1, (40f / cell).toInt())
        var bx = 0f; var bz = 0f; var best = Float.MAX_VALUE
        val lo = hf.minH
        var z = -r
        while (z <= r) {
            var x = -r
            while (x <= r) {
                if (x * x + z * z <= r * r) {
                    val h = hf.sample(x, z)
                    // slope over ~60 m around the point
                    var sl = 0f
                    for ((dx, dz) in listOf(30f to 0f, -30f to 0f, 0f to 30f, 0f to -30f)) sl = max(sl, kotlin.math.abs(hf.sample(x + dx, z + dz) - h) / 30f)
                    val score = (h - lo) + sl * 120f + sqrt(x * x + z * z) * 0.02f
                    if (score < best) { best = score; bx = x; bz = z }
                }
                x += cell * step
            }
            z += cell * step
        }
        return floatArrayOf(bx, bz)
    }

    // the most open direction from (x, z): where the land rises least steeply out to 3 km
    // (down the valley). Returns its angle (atan2(z, x)).
    fun openDirection(hf: Heightfield, x: Float, z: Float): Float {
        val h0 = hf.sample(x, z)
        var best = 0f; var bestScore = Float.MAX_VALUE
        for (k in 0 until 24) {
            val a = k * (2f * PI.toFloat() / 24f)
            val dx = kotlin.math.cos(a); val dz = kotlin.math.sin(a)
            var worst = -1e9f; var sum = 0f
            var d = 120f
            while (d <= min(3000f, hf.size * 0.48f)) {
                val e = (hf.sample(x + dx * d, z + dz * d) - h0) / d
                worst = max(worst, e); sum += max(e, 0f)
                d += 120f
            }
            val score = worst + sum * 0.02f
            if (score < bestScore) { bestScore = score; best = a }
        }
        return best
    }

    // re-centre heights (centre ground at y = 0) and exaggerate
    fun relative(hf: Heightfield, exaggerate: Float, absolute: Boolean): Heightfield {
        val c = if (absolute) 0f else hf.sample(0f, 0f)
        val out = FloatArray(hf.h.size) { (hf.h[it] - c) * exaggerate }
        return Heightfield(hf.n, hf.size, out, (hf.minH - c) * exaggerate, (hf.maxH - c) * exaggerate, hf.maxSlope * exaggerate, hf.lat, hf.lon, hf.metersPerSample, hf.label)
    }
}
