package baby.bot.draw.render

import androidx.annotation.RequiresApi
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.util.Log
import baby.bot.draw.core.Colors
import baby.bot.draw.core.EffectSpec
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

// ============================================================
// EffectSpec list -> one RenderEffect chain (GPU). Built from the
// platform primitives (blur, offset, colour filter, blend) plus our
// AGSL shaders. Each effect's input is the result of the previous
// one, in the order the model listed them.
//
// All params arrive in CANVAS units and are multiplied by 'unit'
// (px per canvas unit) so a 24-unit blur looks the same at 4K.
// ============================================================

@RequiresApi(33)
class Effects(private val unit: Float, private val seed: Long) {

    private fun identity(): RenderEffect = RenderEffect.createOffsetEffect(0f, 0f)

    private fun rs(src: String): RuntimeShader? = try { RuntimeShader(src) } catch (e: Exception) {
        Log.e("BabyDraw", "effect shader failed: ${e.message}"); null
    }

    private fun RuntimeShader.f(name: String, vararg v: Float) {
        try {
            when (v.size) {
                1 -> setFloatUniform(name, v[0])
                2 -> setFloatUniform(name, v[0], v[1])
                3 -> setFloatUniform(name, v[0], v[1], v[2])
                else -> setFloatUniform(name, v[0], v[1], v[2], v[3])
            }
        } catch (_: Exception) {}
    }

    private fun RuntimeShader.col(name: String, c: Int) =
        f(name, Colors.red(c) / 255f, Colors.green(c) / 255f, Colors.blue(c) / 255f, Colors.alpha(c) / 255f)

    private fun blurR(r: Float) = (r * unit).coerceIn(0.01f, 1500f)

    private fun blur(r: Float, edge: Shader.TileMode = Shader.TileMode.DECAL): RenderEffect =
        RenderEffect.createBlurEffect(blurR(r), blurR(r), edge)

    private fun silhouette(color: Int): RenderEffect =
        RenderEffect.createColorFilterEffect(BlendModeColorFilter(color, BlendMode.SRC_IN))

    private fun dilate(radius: Float, color: Int): RenderEffect? {
        val s = rs(Shaders.DILATE) ?: return null
        s.f("uRadius", radius * unit)
        s.col("uColor", color)
        return RenderEffect.createRuntimeShaderEffect(s, "content")
    }

    private fun chain(outer: RenderEffect, inner: RenderEffect?): RenderEffect =
        if (inner == null) outer else RenderEffect.createChainEffect(outer, inner)

    // Content drawn over an effect built from the same content.
    private fun under(fx: RenderEffect): RenderEffect = RenderEffect.createBlendModeEffect(fx, identity(), BlendMode.SRC_OVER)

    fun build(list: List<EffectSpec>, layerW: Float, layerH: Float, post: Boolean): RenderEffect? {
        var acc: RenderEffect? = null
        for (e in list) {
            val fx = one(e, layerW, layerH, post) ?: continue
            acc = chain(fx, acc)
        }
        return acc
    }

    private fun one(e: EffectSpec, w: Float, h: Float, post: Boolean): RenderEffect? = try {
        when (e.type) {
            "shadow" -> {
                val color = e.c("color", 0x66000000)
                val spread = e.n("spread", 0f)
                val base = if (spread > 0f) dilate(spread, color) else silhouette(color)
                val off = RenderEffect.createOffsetEffect(e.n("dx", 0f) * unit, e.n("dy", 6f) * unit)
                val sh = chain(blur(e.n("blur", 16f)), chain(off, base))
                under(sh)
            }
            "glow" -> {
                val color = e.c("color", 0xFFFFFFFF.toInt())
                val strength = e.n("strength", 1f).coerceIn(0f, 4f)
                val m = ColorMatrix().apply { setScale(1f, 1f, 1f, strength) }
                val boosted = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(m))
                val spread = e.n("spread", 0f)
                val base = if (spread > 0f) dilate(spread, color) else silhouette(color)
                val g = chain(boosted, chain(blur(e.n("blur", e.n("radius", 20f))), base))
                if (e.s("mode", "under") == "add") RenderEffect.createBlendModeEffect(identity(), g, BlendMode.PLUS) else under(g)
            }
            "innerShadow" -> {
                val s = rs(Shaders.INVERT_ALPHA)
                if (s == null) null else {
                    s.col("uColor", e.c("color", 0x80000000.toInt()))
                    val inv = RenderEffect.createRuntimeShaderEffect(s, "content")
                    val off = RenderEffect.createOffsetEffect(e.n("dx", 0f) * unit, e.n("dy", 4f) * unit)
                    val sh = chain(blur(e.n("blur", 10f)), chain(off, inv))
                    RenderEffect.createBlendModeEffect(identity(), sh, BlendMode.SRC_ATOP)
                }
            }
            "outline" -> dilate(e.n("width", 4f), e.c("color", Colors.WHITE))?.let { under(it) }
            "blur" -> blur(e.n("radius", e.n("blur", 8f)), if (post) Shader.TileMode.CLAMP else Shader.TileMode.DECAL)
            "adjust" -> RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(adjustMatrix(e)))
            "tint" -> rs(Shaders.TINT)?.let { s ->
                s.col("uColor", e.c("color", 0xFFFF8800.toInt())); s.f("uAmount", e.n("amount", 0.6f))
                RenderEffect.createRuntimeShaderEffect(s, "content")
            }
            "duotone", "gradientMap" -> rs(Shaders.GRADIENT_MAP)?.let { s ->
                val cols = e.colorList.ifEmpty {
                    if (e.type == "duotone") listOf(e.c("dark", 0xFF1B1464.toInt()), e.c("light", 0xFFFFD166.toInt()))
                    else listOf(0xFF000000.toInt(), 0xFF7B2CBF.toInt(), 0xFFFF6D00.toInt(), 0xFFFFFFFF.toInt())
                }
                for (i in 0 until 5) s.col("c$i", cols.getOrElse(i) { cols.last() })
                s.f("uCount", cols.size.coerceIn(2, 5).toFloat())
                s.f("uAmount", e.n("amount", 1f))
                RenderEffect.createRuntimeShaderEffect(s, "content")
            }
            "pixelate" -> rs(Shaders.PIXELATE)?.let { s -> s.f("uSize", max(1f, e.n("size", 12f) * unit)); RenderEffect.createRuntimeShaderEffect(s, "content") }
            "noise", "grain" -> rs(Shaders.NOISE_FX)?.let { s ->
                s.f("uAmount", e.n("amount", if (e.type == "grain") 0.06f else 0.12f).coerceIn(0f, 1f))
                s.f("uSeed", (e.n("seed", 0f) + seed % 997).toFloat())
                s.f("uSize", max(1f, e.n("size", 1f) * unit))
                s.f("uMono", if (e.type == "grain" || e.s("mono", "true") == "true") 1f else 0f)
                RenderEffect.createRuntimeShaderEffect(s, "content")
            }
            "vignette" -> rs(Shaders.VIGNETTE)?.let { s ->
                s.f("uSize", w, h); s.f("uAmount", e.n("amount", 0.4f)); s.f("uSoft", e.n("softness", 0.6f))
                s.col("uColor", e.c("color", Colors.BLACK))
                RenderEffect.createRuntimeShaderEffect(s, "content")
            }
            "chromatic" -> rs(Shaders.CHROMATIC)?.let { s ->
                s.f("uSize", w, h); s.f("uOffset", e.n("offset", e.n("amount", 4f)) * unit)
                RenderEffect.createRuntimeShaderEffect(s, "content")
            }
            "bloom" -> rs(Shaders.BRIGHTPASS)?.let { s ->
                s.f("uThreshold", e.n("threshold", 0.7f).coerceIn(0f, 1f))
                val bright = RenderEffect.createRuntimeShaderEffect(s, "content")
                val strength = e.n("strength", 1f).coerceIn(0f, 4f)
                val boost = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(ColorMatrix().apply { setScale(strength, strength, strength, strength) }))
                val glow = chain(boost, chain(blur(e.n("radius", 24f), Shader.TileMode.DECAL), bright))
                RenderEffect.createBlendModeEffect(identity(), glow, BlendMode.PLUS)
            }
            "halftone" -> rs(Shaders.HALFTONE)?.let { s ->
                s.f("uSize", max(2f, e.n("size", 8f) * unit)); s.f("uAngle", Math.toRadians(e.n("angle", 45f).toDouble()).toFloat())
                s.col("uPaper", e.c("paper", e.c("color", Colors.WHITE)))
                RenderEffect.createRuntimeShaderEffect(s, "content")
            }
            "scanlines" -> rs(Shaders.SCANLINES)?.let { s ->
                s.f("uSpacing", max(1f, e.n("spacing", 4f) * unit)); s.f("uAmount", e.n("amount", 0.25f))
                RenderEffect.createRuntimeShaderEffect(s, "content")
            }
            "sharpen" -> rs(Shaders.SHARPEN)?.let { s -> s.f("uAmount", e.n("amount", 0.5f)); RenderEffect.createRuntimeShaderEffect(s, "content") }
            else -> null   // backdrop is handled by the recorder
        }
    } catch (ex: Exception) {
        Log.e("BabyDraw", "effect ${e.type} failed: ${ex.message}")
        null
    }

    private fun adjustMatrix(e: EffectSpec): ColorMatrix {
        val m = ColorMatrix()
        val exposure = e.n("exposure", 0f)
        if (exposure != 0f) {
            val k = Math.pow(2.0, exposure.toDouble()).toFloat()
            m.postConcat(ColorMatrix().apply { setScale(k, k, k, 1f) })
        }
        val b = e.n("brightness", 0f).coerceIn(-1f, 1f) * 255f
        if (b != 0f) m.postConcat(ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, b, 0f, 1f, 0f, 0f, b, 0f, 0f, 1f, 0f, b, 0f, 0f, 0f, 1f, 0f)))
        val c = e.n("contrast", 0f).coerceIn(-1f, 3f)
        if (c != 0f) {
            val s = 1f + c; val o = 128f * (1f - s)
            m.postConcat(ColorMatrix(floatArrayOf(s, 0f, 0f, 0f, o, 0f, s, 0f, 0f, o, 0f, 0f, s, 0f, o, 0f, 0f, 0f, 1f, 0f)))
        }
        val sat = e.n("saturation", 0f).coerceIn(-1f, 3f)
        if (sat != 0f) m.postConcat(ColorMatrix().apply { setSaturation(1f + sat) })
        val hue = e.n("hue", 0f)
        if (hue != 0f) m.postConcat(hueMatrix(hue))
        return m
    }

    private fun hueMatrix(deg: Float): ColorMatrix {
        val a = Math.toRadians(deg.toDouble())
        val cs = cos(a).toFloat(); val sn = sin(a).toFloat()
        val lr = 0.213f; val lg = 0.715f; val lb = 0.072f
        return ColorMatrix(floatArrayOf(
            lr + cs * (1 - lr) + sn * (-lr), lg + cs * (-lg) + sn * (-lg), lb + cs * (-lb) + sn * (1 - lb), 0f, 0f,
            lr + cs * (-lr) + sn * 0.143f, lg + cs * (1 - lg) + sn * 0.140f, lb + cs * (-lb) + sn * (-0.283f), 0f, 0f,
            lr + cs * (-lr) + sn * (-(1 - lr)), lg + cs * (-lg) + sn * lg, lb + cs * (1 - lb) + sn * lb, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ))
    }

    // How far (canvas units) a node's effects can paint beyond its box.
    fun outset(list: List<EffectSpec>): Float {
        var o = 0f
        for (e in list) {
            o = max(o, when (e.type) {
                "shadow" -> e.n("blur", 16f) * 2f + max(abs(e.n("dx", 0f)), abs(e.n("dy", 6f))) + e.n("spread", 0f)
                "glow" -> e.n("blur", e.n("radius", 20f)) * 2f + e.n("spread", 0f)
                "outline" -> e.n("width", 4f) + 2f
                "blur" -> e.n("radius", e.n("blur", 8f)) * 2f
                else -> 0f
            })
        }
        return o
    }

    fun backdrop(list: List<EffectSpec>): EffectSpec? = list.firstOrNull { it.type == "backdrop" }

    fun blurEffect(radius: Float): RenderEffect = blur(radius, Shader.TileMode.CLAMP)
}
