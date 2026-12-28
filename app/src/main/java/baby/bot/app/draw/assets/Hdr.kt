package baby.bot.draw.assets

import baby.bot.draw.math.Vec3
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// ============================================================
// HDRI environments.
//   Hdr.decode      Radiance .hdr (RGBE, flat or new-style RLE) -> float RGB
//   EnvPrep.build   equirect float map -> EnvMap ready for the GPU:
//       - the sun is found (brightest compact region), measured as an
//         irradiance + direction, and removed from the map, so the engine
//         lights it with its own analytic sun and soft shadows
//       - SH9 diffuse irradiance coefficients (ambient light)
//       - a mip pyramid as half floats (glossy reflections by roughness)
//       - average zenith / horizon / ground colours for the fallbacks
// Equirect convention (shared with the shader):
//   u = 0.5 + atan2(d.x, -d.z) / 2pi + rotation, v = acos(d.y) / pi
// ============================================================

class HdrImage(val w: Int, val h: Int, val rgb: FloatArray)

object Hdr {

    fun decode(b: ByteArray): HdrImage {
        var i = 0
        fun line(): String {
            val sb = StringBuilder()
            while (i < b.size && b[i] != '\n'.code.toByte()) { sb.append((b[i].toInt() and 0xFF).toChar()); i++ }
            i++
            return sb.toString()
        }
        val first = line()
        if (!first.startsWith("#?")) throw AssetException("not a Radiance HDR file")
        var fmtOk = true
        while (i < b.size) {
            val l = line()
            if (l.isEmpty()) break
            if (l.startsWith("FORMAT=") && !l.contains("32-bit_rle_rgbe")) fmtOk = false
        }
        if (!fmtOk) throw AssetException("HDR format is not RGBE")
        val res = line().trim().split(Regex("\\s+"))
        if (res.size < 4) throw AssetException("bad HDR size line")
        // "-Y H +X W" is the standard orientation (top row first)
        val h = res[1].toIntOrNull() ?: throw AssetException("bad HDR height")
        val w = res[3].toIntOrNull() ?: throw AssetException("bad HDR width")
        if (w <= 0 || h <= 0 || w.toLong() * h > 64L * 1024 * 1024) throw AssetException("HDR too large")
        val flipY = res[0] == "+Y"
        val out = FloatArray(w * h * 3)
        val scan = ByteArray(w * 4)
        for (y in 0 until h) {
            if (i + 4 <= b.size && w in 8..0x7fff && b[i].toInt() == 2 && b[i + 1].toInt() == 2 && (b[i + 2].toInt() and 0x80) == 0) {
                val sw = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
                if (sw != w) throw AssetException("HDR scanline width mismatch")
                i += 4
                // four channel planes, each run-length encoded
                for (c in 0 until 4) {
                    var x = 0
                    while (x < w) {
                        if (i >= b.size) throw AssetException("HDR truncated")
                        var n = b[i++].toInt() and 0xFF
                        if (n > 128) {
                            n -= 128
                            val v = b[i++]
                            repeat(n) { if (x < w) scan[(x++) * 4 + c] = v }
                        } else {
                            repeat(n) { if (x < w && i < b.size) scan[(x++) * 4 + c] = b[i++] }
                        }
                    }
                }
            } else {
                // flat (or old RLE, read as flat)
                for (x in 0 until w) {
                    if (i + 4 > b.size) throw AssetException("HDR truncated")
                    scan[x * 4] = b[i]; scan[x * 4 + 1] = b[i + 1]; scan[x * 4 + 2] = b[i + 2]; scan[x * 4 + 3] = b[i + 3]
                    i += 4
                }
            }
            val row = if (flipY) h - 1 - y else y
            for (x in 0 until w) {
                val e = scan[x * 4 + 3].toInt() and 0xFF
                val o = (row * w + x) * 3
                if (e == 0) { out[o] = 0f; out[o + 1] = 0f; out[o + 2] = 0f; continue }
                val f = java.lang.Math.scalb(1.0f, e - 136)
                out[o] = ((scan[x * 4].toInt() and 0xFF) + 0.5f) * f
                out[o + 1] = ((scan[x * 4 + 1].toInt() and 0xFF) + 0.5f) * f
                out[o + 2] = ((scan[x * 4 + 2].toInt() and 0xFF) + 0.5f) * f
            }
        }
        return HdrImage(w, h, out)
    }

    // test helper: write a flat RGBE file
    fun encode(img: HdrImage): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        bos.write("#?RADIANCE\nFORMAT=32-bit_rle_rgbe\n\n-Y ${img.h} +X ${img.w}\n".toByteArray())
        for (p in 0 until img.w * img.h) {
            val r = img.rgb[p * 3]; val g = img.rgb[p * 3 + 1]; val bl = img.rgb[p * 3 + 2]
            val m = max(r, max(g, bl))
            if (m < 1e-32f) { bos.write(0); bos.write(0); bos.write(0); bos.write(0); continue }
            val e = java.lang.Math.getExponent(m) + 1
            val sc = java.lang.Math.scalb(1f, 8 - e)
            bos.write((r * sc).toInt().coerceIn(0, 255)); bos.write((g * sc).toInt().coerceIn(0, 255)); bos.write((bl * sc).toInt().coerceIn(0, 255)); bos.write(e + 128)
        }
        return bos.toByteArray()
    }
}

class EnvMap(
    val levels: List<HdrImage>,     // mip 0 = full resolution (sun removed)
    val sh: FloatArray,             // 9 x RGB irradiance SH (already convolved, divide by pi for radiance)
    val sunDir: Vec3?,              // null = no distinct sun (overcast, indoor, night)
    val sunColor: Vec3,             // normalised colour
    val sunIrradiance: Float,       // luminance-weighted, same units as the map
    val zenith: Vec3, val horizon: Vec3, val ground: Vec3,
    val meanLum: Float,
    val rotationDeg: Float
)

object EnvPrep {

    fun dirToUv(d: Vec3, rotDeg: Float): FloatArray {
        var u = 0.5f + (atan2(d.x.toDouble(), (-d.z).toDouble()) / (2 * PI)).toFloat() + rotDeg / 360f
        u -= kotlin.math.floor(u)
        val v = (acos(d.y.coerceIn(-1f, 1f).toDouble()) / PI).toFloat()
        return floatArrayOf(u, v)
    }

    fun uvToDir(u: Float, v: Float, rotDeg: Float): Vec3 {
        val phi = (u - 0.5f - rotDeg / 360f) * 2f * PI.toFloat()
        val th = v * PI.toFloat()
        return Vec3(sin(th) * sin(phi), cos(th), -sin(th) * cos(phi))
    }

    private fun lum(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b

    fun build(src0: HdrImage, rotationDeg: Float, maxWidth: Int = 2048, extractSun: Boolean = true): EnvMap {
        var src = src0
        while (src.w > maxWidth) src = down(src)
        val w = src.w; val h = src.h
        val img = src.rgb.copyOf()
        val dOmegaRow = FloatArray(h) { y -> val th = (y + 0.5f) / h * PI.toFloat(); (2f * PI.toFloat() / w) * (PI.toFloat() / h) * sin(th) }

        // ---- 1. sun ------------------------------------------------------
        var sunDir: Vec3? = null; var sunCol = Vec3(1f, 0.95f, 0.88f); var sunE = 0f
        if (extractSun) {
            // total irradiance from the upper hemisphere as a yardstick
            var total = 0.0
            var peak = 0f; var px = 0; var py = 0
            for (y in 0 until h) for (x in 0 until w) {
                val o = (y * w + x) * 3
                val l = lum(img[o], img[o + 1], img[o + 2])
                total += l * dOmegaRow[y]
                // the sun is above (or very near) the horizon
                if (y < h * 0.53f && l > peak) { peak = l; px = x; py = y }
            }
            val lums = FloatArray(w * h) { lum(img[it * 3], img[it * 3 + 1], img[it * 3 + 2]) }
            val sorted = lums.copyOf().also { it.sort() }
            val median = sorted[sorted.size / 2].coerceAtLeast(1e-6f)
            if (peak > median * 40f) {
                val pDir = uvToDir((px + 0.5f) / w, (py + 0.5f) / h, 0f)
                val thr = max(peak * 0.015f, median * 25f)
                val cosR = cos(Math.toRadians(5.0)).toFloat()
                var er = 0.0; var eg = 0.0; var eb = 0.0; var cx = 0.0; var cy = 0.0; var cz = 0.0; var el = 0.0
                val mask = BooleanArray(w * h)
                // pixels within 5 degrees of the peak that are far above the sky level
                val yr = (h * 6f / 180f).toInt() + 2
                for (y in max(0, py - yr)..min(h - 1, py + yr)) {
                    for (x in 0 until w) {
                        val i = y * w + x
                        if (lums[i] < thr) continue
                        val d = uvToDir((x + 0.5f) / w, (y + 0.5f) / h, 0f)
                        if ((d dot pDir) < cosR) continue
                        mask[i] = true
                        val dO = dOmegaRow[y]
                        // only the part above the sky level is "sun"
                        val k = ((lums[i] - thr) / lums[i]).coerceIn(0f, 1f)
                        er += img[i * 3] * k * dO; eg += img[i * 3 + 1] * k * dO; eb += img[i * 3 + 2] * k * dO
                        val wl = lums[i] * k * dO
                        el += wl; cx += d.x * wl; cy += d.y * wl; cz += d.z * wl
                    }
                }
                // a real sun carries a good share of the sky's light
                if (el > total * 0.08 && el > 0.0) {
                    sunDir = Vec3(cx.toFloat(), cy.toFloat(), cz.toFloat()).normalized()
                    val m = max(er, max(eg, eb)).toFloat().coerceAtLeast(1e-9f)
                    sunCol = Vec3(er.toFloat() / m, eg.toFloat() / m, eb.toFloat() / m)
                    sunE = el.toFloat()
                    // remove it: clamp the region to the threshold level
                    for (i in mask.indices) if (mask[i]) {
                        val s = thr / lums[i].coerceAtLeast(1e-9f)
                        img[i * 3] *= s; img[i * 3 + 1] *= s; img[i * 3 + 2] *= s
                    }
                }
            }
        }
        val base = HdrImage(w, h, img)

        // ---- 2. SH9 irradiance ------------------------------------------
        val sh = DoubleArray(27)
        val step = max(1, w / 256)
        for (y in 0 until h step step) for (x in 0 until w step step) {
            val d = uvToDir((x + 0.5f) / w, (y + 0.5f) / h, rotationDeg)
            val dO = dOmegaRow[y] * step * step
            val o = (y * w + x) * 3
            val b = shBasis(d)
            for (k in 0 until 9) {
                val bw = b[k] * dO
                sh[k * 3] += img[o] * bw; sh[k * 3 + 1] += img[o + 1] * bw; sh[k * 3 + 2] += img[o + 2] * bw
            }
        }
        // cosine-lobe convolution (Ramamoorthi & Hanrahan)
        val band = floatArrayOf(PI.toFloat(), 2.094395f, 2.094395f, 2.094395f, 0.785398f, 0.785398f, 0.785398f, 0.785398f, 0.785398f)
        val shF = FloatArray(27) { (sh[it] * band[it / 3]).toFloat() }

        // ---- 3. average colours -------------------------------------------
        fun avg(v0: Float, v1: Float): Vec3 {
            var r = 0.0; var g = 0.0; var b = 0.0; var n = 0.0
            val y0 = (v0 * h).toInt().coerceIn(0, h - 1); val y1 = (v1 * h).toInt().coerceIn(y0 + 1, h)
            for (y in y0 until y1) for (x in 0 until w step step) {
                val o = (y * w + x) * 3; val wt = dOmegaRow[y].toDouble()
                r += img[o] * wt; g += img[o + 1] * wt; b += img[o + 2] * wt; n += wt
            }
            return if (n > 0) Vec3((r / n).toFloat(), (g / n).toFloat(), (b / n).toFloat()) else Vec3.all(0.5f)
        }
        val zen = avg(0f, 0.2f); val hor = avg(0.42f, 0.5f); val gnd = avg(0.6f, 1f)
        var ml = 0.0; var mw = 0.0
        for (y in 0 until h step step) for (x in 0 until w step step) { val o = (y * w + x) * 3; ml += lum(img[o], img[o + 1], img[o + 2]) * dOmegaRow[y]; mw += dOmegaRow[y] }

        // ---- 4. mips -------------------------------------------------------
        val levels = ArrayList<HdrImage>()
        levels.add(base)
        while (levels.last().w > 8 && levels.last().h > 4) levels.add(down(levels.last()))

        // the sun direction is in map space; rotate it with the map
        val rs = sunDir?.let { sd -> val uv = dirToUv(sd, 0f); uvToDir(uv[0], uv[1], rotationDeg) }
        return EnvMap(levels, shF, rs, sunCol, sunE, zen, hor, gnd, (ml / max(mw, 1e-9)).toFloat(), rotationDeg)
    }

    // 2x box downsample, wraps horizontally
    fun down(s: HdrImage): HdrImage {
        val w = max(1, s.w / 2); val h = max(1, s.h / 2)
        val o = FloatArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            for (c in 0 until 3) {
                var a = 0f
                for (j in 0 until 2) for (i in 0 until 2) {
                    val sx = min(s.w - 1, x * 2 + i); val sy = min(s.h - 1, y * 2 + j)
                    a += s.rgb[(sy * s.w + sx) * 3 + c]
                }
                o[(y * w + x) * 3 + c] = a * 0.25f
            }
        }
        return HdrImage(w, h, o)
    }

    fun shBasis(d: Vec3): FloatArray = floatArrayOf(
        0.282095f,
        0.488603f * d.y, 0.488603f * d.z, 0.488603f * d.x,
        1.092548f * d.x * d.y, 1.092548f * d.y * d.z, 0.315392f * (3f * d.z * d.z - 1f),
        1.092548f * d.x * d.z, 0.546274f * (d.x * d.x - d.y * d.y)
    )

    // CPU mirror of the shader's irradiance lookup (tests)
    fun irradiance(e: EnvMap, n: Vec3): Vec3 {
        val b = shBasis(n)
        var r = 0f; var g = 0f; var bl = 0f
        for (k in 0 until 9) { r += e.sh[k * 3] * b[k]; g += e.sh[k * 3 + 1] * b[k]; bl += e.sh[k * 3 + 2] * b[k] }
        return Vec3(max(r, 0f), max(g, 0f), max(bl, 0f))
    }

    // float -> IEEE half (round to nearest)
    fun half(f: Float): Short {
        val bits = java.lang.Float.floatToIntBits(f)
        val sign = (bits ushr 16) and 0x8000
        var v = (bits and 0x7fffffff) + 0x1000
        if (v >= 0x47800000) {
            if ((bits and 0x7fffffff) >= 0x47800000) {
                if ((bits and 0x7fffffff) < 0x7f800000) return (sign or 0x7c00).toShort()
                return (sign or 0x7c00 or ((bits and 0x007fffff) ushr 13)).toShort()
            }
            return (sign or 0x7bff).toShort()
        }
        if (v >= 0x38800000) return (sign or ((v - 0x38000000) ushr 13)).toShort()
        if (v < 0x33000000) return sign.toShort()
        v = (bits and 0x7fffffff) ushr 23
        return (sign or ((((bits and 0x7fffff) or 0x800000) + (0x800000 ushr (v - 102))) ushr (126 - v))).toShort()
    }

    // RGBA16F bytes (little endian) for glTexImage2D
    fun toHalfRgba(img: HdrImage, scale: Float = 1f): java.nio.ByteBuffer {
        val bb = java.nio.ByteBuffer.allocateDirect(img.w * img.h * 8).order(java.nio.ByteOrder.nativeOrder())
        val sb = bb.asShortBuffer()
        for (p in 0 until img.w * img.h) {
            sb.put(half(min(img.rgb[p * 3] * scale, 60000f))); sb.put(half(min(img.rgb[p * 3 + 1] * scale, 60000f))); sb.put(half(min(img.rgb[p * 3 + 2] * scale, 60000f))); sb.put(half(1f))
        }
        bb.rewind()
        return bb
    }
}
