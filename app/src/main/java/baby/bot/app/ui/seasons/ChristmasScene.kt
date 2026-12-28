package baby.bot.app.ui.seasons

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/* ============================================================
 * CHRISTMAS EVENT SCENE  (replaces the season scene Dec 22–28)
 *
 * Vibe: cozy snowy night — warm and twinkly, not cold.
 *
 *   ChristmasBackdrop → behind the bot
 *     - Deep night-blue sky with a warm full moon + stars
 *     - A swag of glowing string-lights draped across the top
 *       (bulbs cycle red/gold/green/blue, gently pulsing)
 *     - A decorated evergreen on the LEFT: baubles, wrapped
 *       lights, a twinkling gold star on top (kept off-centre so
 *       the bot stays clear)
 *     - Gentle falling snow (3 parallax layers)
 *
 *   ChristmasForeground → in front of the bot's feet
 *     - Snow ground with a soft warm glow pooled under the tree
 *     - A little stack of wrapped gifts bottom-left
 *     - A candy cane poked in the snow bottom-right
 *
 * Holiday colours are fixed — independent of the user's bot theme.
 * ============================================================ */

private val XmasSkyTop      = Color(0xFF0D1530)
private val XmasSkyMid      = Color(0xFF1E2C50)
private val XmasSkyLow      = Color(0xFF35406A)
private val XmasGroundTop   = Color(0xFFEDF2FA)
private val XmasGroundBot   = Color(0xFFBCCBE2)
private val XmasSnowShade   = Color(0xFF8FA6C2)
private val XmasMoonCore    = Color(0xFFFFF1D0)
private val XmasMoonHalo    = Color(0xFFFFE6B0)
private val XmasStar        = Color(0xFFFFF6E0)
private val XmasFlakeColor  = Color(0xFFFCFEFF)
private val TreeDark        = Color(0xFF1F4A33)
private val TreeLight       = Color(0xFF2E6B49)
private val TreeSnow        = Color(0xFFF1F6FF)
private val TreeTrunkBrown  = Color(0xFF3B2A18)
private val StarTopper      = Color(0xFFFFD23F)
private val StarTopperGlow  = Color(0xFFFFE893)
private val GiftRed         = Color(0xFFD23B3B)
private val GiftGreen       = Color(0xFF2E8B57)
private val GiftBlue        = Color(0xFF3E7CC2)
private val RibbonGold      = Color(0xFFFFD23F)
private val RibbonWhite     = Color(0xFFF5F8FF)
private val CandyRed        = Color(0xFFE3413E)
private val CandyWhite      = Color(0xFFF8FBFF)

// Warm bulb colours the string-lights + tree lights cycle through.
private val BulbColors = listOf(
    Color(0xFFFF5A5A), // red
    Color(0xFFFFC94D), // gold
    Color(0xFF5FD27A), // green
    Color(0xFF5AB6FF), // blue
    Color(0xFFFF8AD0), // pink
)

@Composable
internal fun ChristmasBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "xmasBackdrop")
    val snowPhase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(15_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "snowPhase"
    )
    // Slow loop that drives the twinkle of lights + stars.
    val twinkle by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2_600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "twinkle"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val horizonY = h * 0.78f

        // ---- SKY (extends to bottom so the backdrop is self-coherent) ----
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(XmasSkyTop, XmasSkyMid, XmasSkyLow, XmasGroundTop),
                startY = 0f, endY = h
            ),
            size = Size(w, h)
        )

        // ---- STARS ----
        val starSeeds = listOf(
            Triple(0.08f, 0.10f, 0.6f), Triple(0.17f, 0.20f, 0.4f),
            Triple(0.30f, 0.06f, 0.7f), Triple(0.45f, 0.16f, 0.5f),
            Triple(0.58f, 0.09f, 0.7f), Triple(0.69f, 0.22f, 0.5f),
            Triple(0.90f, 0.12f, 0.6f), Triple(0.95f, 0.26f, 0.4f),
        )
        for ((i, s) in starSeeds.withIndex()) {
            val (sx, sy, sz) = s
            val t = (twinkle + i * 0.17f) % 1f
            val a = 0.3f + 0.6f * (0.5f + 0.5f * sin(t * 2 * PI).toFloat()) * sz
            drawCircle(XmasStar.copy(alpha = a), h * (0.0026f + sz * 0.002f), Offset(w * sx, h * sy))
        }

        // ---- MOON (upper-right, warm) ----
        val moonC = Offset(w * 0.83f, h * 0.15f)
        val moonR = h * 0.052f
        drawCircle(XmasMoonHalo.copy(alpha = 0.28f), moonR * 2.6f, moonC)
        drawCircle(XmasMoonHalo.copy(alpha = 0.5f), moonR * 1.7f, moonC)
        drawCircle(XmasMoonCore, moonR, moonC)

        // ---- STRING-LIGHT SWAG (draped across the top) ----
        // Three sagging garlands; bulbs hang off the curve, each cycling
        // through the warm bulb palette and gently pulsing.
        drawLightSwag(Offset(-w * 0.02f, h * 0.05f), Offset(w * 0.52f, h * 0.05f), h * 0.10f, twinkle, seed = 0)
        drawLightSwag(Offset(w * 0.48f, h * 0.05f), Offset(w * 1.02f, h * 0.05f), h * 0.10f, twinkle, seed = 3)

        // ---- DECORATED EVERGREEN (left, off-centre) ----
        drawChristmasTree(Offset(w * 0.17f, horizonY + h * 0.02f), h * 0.46f, twinkle)

        // ---- FALLING SNOW (3 parallax layers) ----
        for (i in 0 until 14) {
            val t = (snowPhase + i * 0.071f) % 1f
            val sway = sin((t + i * 0.2f) * 2 * PI).toFloat() * w * 0.02f
            drawCircle(XmasFlakeColor.copy(alpha = 0.4f), h * 0.003f,
                Offset(w * (0.05f + i * 0.067f) + sway, -h * 0.02f + t * (h * 0.85f)))
        }
        for (i in 0 until 9) {
            val t = (snowPhase * 1.4f + i * 0.11f) % 1f
            val sway = sin((t + i * 0.3f) * 2 * PI).toFloat() * w * 0.035f
            drawCircle(XmasFlakeColor.copy(alpha = 0.7f), h * 0.005f,
                Offset(w * (0.09f + i * 0.1f) + sway, -h * 0.03f + t * (h * 0.85f)))
        }
        for (i in 0 until 6) {
            val t = (snowPhase * 1.9f + i * 0.16f) % 1f
            val sway = sin((t + i * 0.5f) * 2 * PI).toFloat() * w * 0.05f
            drawXmasFlake(Offset(w * (0.12f + i * 0.15f) + sway, -h * 0.04f + t * (h * 0.9f)), h * 0.011f)
        }
    }
}

@Composable
internal fun ChristmasForeground(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "xmasForeground")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(6_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "fgGlow"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val groundTopY = h * 0.78f

        // ---- SNOW GROUND ----
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(XmasGroundTop, XmasGroundBot),
                startY = groundTopY, endY = h
            ),
            topLeft = Offset(0f, groundTopY), size = Size(w, h - groundTopY)
        )

        // Soft pillowy snowdrift edge.
        val driftPath = Path().apply {
            moveTo(0f, groundTopY)
            var x = 0f
            while (x <= w) {
                val y = groundTopY + sin((x / w * 4f) + 0.5f).toFloat() * h * 0.012f
                lineTo(x, y); x += w * 0.02f
            }
            lineTo(w, h); lineTo(0f, h); close()
        }
        drawPath(driftPath, XmasGroundTop)

        // Warm glow pooled in the snow under the tree (left) — pulses softly.
        val glow = 0.18f + 0.10f * phase
        drawCircle(
            Color(0xFFFFD27A).copy(alpha = glow),
            radius = w * 0.22f,
            center = Offset(w * 0.17f, h * 0.90f)
        )

        // ---- WRAPPED GIFTS (bottom-left) ----
        drawGift(Offset(w * 0.10f, h * 0.965f), w * 0.15f, GiftRed, RibbonGold)
        drawGift(Offset(w * 0.235f, h * 0.975f), w * 0.11f, GiftGreen, RibbonWhite)
        drawGift(Offset(w * 0.05f, h * 0.985f), w * 0.10f, GiftBlue, RibbonGold)

        // ---- CANDY CANE (bottom-right, poked into the snow) ----
        drawCandyCane(Offset(w * 0.90f, h * 0.97f), h * 0.16f)
    }
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

private fun DrawScope.drawLightSwag(
    a: Offset, b: Offset, sag: Float, twinkle: Float, seed: Int
) {
    // Sagging wire (quadratic) between a and b with the control point pulled
    // down by `sag`. Bulbs hang at intervals along the curve.
    val ctrl = Offset((a.x + b.x) / 2f, ((a.y + b.y) / 2f) + sag)
    val wire = Path().apply {
        moveTo(a.x, a.y)
        quadraticBezierTo(ctrl.x, ctrl.y, b.x, b.y)
    }
    drawPath(wire, color = Color(0xFF2A3550), style = Stroke(width = sag * 0.05f, cap = StrokeCap.Round))

    val bulbs = 8
    for (i in 1 until bulbs) {
        val t = i / bulbs.toFloat()
        // Quadratic bezier point
        val mt = 1f - t
        val x = mt * mt * a.x + 2 * mt * t * ctrl.x + t * t * b.x
        val y = mt * mt * a.y + 2 * mt * t * ctrl.y + t * t * b.y
        val color = BulbColors[(i + seed) % BulbColors.size]
        val pulse = 0.55f + 0.45f * (0.5f + 0.5f * sin((twinkle + (i + seed) * 0.18f) * 2 * PI).toFloat())
        // Glow
        drawCircle(color.copy(alpha = 0.35f * pulse), sag * 0.22f, Offset(x, y + sag * 0.12f))
        // Bulb
        drawCircle(color.copy(alpha = 0.55f + 0.45f * pulse), sag * 0.11f, Offset(x, y + sag * 0.12f))
    }
}

private fun DrawScope.drawChristmasTree(base: Offset, scale: Float, twinkle: Float) {
    val trunkW = scale * 0.10f
    val trunkH = scale * 0.14f
    drawRect(TreeTrunkBrown, topLeft = Offset(base.x - trunkW / 2f, base.y - trunkH), size = Size(trunkW, trunkH))

    // 4 tiers (y-offset, half-width, height) as fractions of scale.
    val tiers = listOf(
        Triple(0.00f, 0.40f, 0.46f),
        Triple(0.26f, 0.33f, 0.40f),
        Triple(0.50f, 0.25f, 0.33f),
        Triple(0.72f, 0.17f, 0.26f),
    )
    for ((yOff, halfW, hh) in tiers) {
        val cy = base.y - trunkH - yOff * scale
        val apexY = cy - hh * scale
        val tri = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x - halfW * scale, cy)
            lineTo(base.x + halfW * scale, cy)
            close()
        }
        drawPath(tri, TreeDark)
        val right = Path().apply {
            moveTo(base.x, apexY); lineTo(base.x + halfW * scale, cy); lineTo(base.x, cy); close()
        }
        drawPath(right, TreeLight.copy(alpha = 0.7f))
        // little snow cap on each tier
        val cap = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x - halfW * scale * 0.55f, cy - hh * scale * 0.42f)
            quadraticBezierTo(base.x, cy - hh * scale * 0.30f, base.x + halfW * scale * 0.55f, cy - hh * scale * 0.42f)
            close()
        }
        drawPath(cap, TreeSnow.copy(alpha = 0.85f))
    }

    // Baubles scattered on the tiers (hand-placed, fixed colours).
    val baubles = listOf(
        Triple(-0.22f, 0.30f, GiftRed), Triple(0.20f, 0.42f, RibbonGold),
        Triple(-0.10f, 0.58f, GiftBlue), Triple(0.14f, 0.66f, Color(0xFFFF7FB0)),
        Triple(-0.16f, 0.84f, RibbonGold), Triple(0.06f, 0.90f, GiftRed),
        Triple(-0.05f, 0.16f, GiftBlue),
    )
    for ((fx, fy, c) in baubles) {
        drawCircle(c, scale * 0.035f, Offset(base.x + fx * scale, base.y - trunkH - fy * scale))
        drawCircle(Color.White.copy(alpha = 0.5f), scale * 0.012f,
            Offset(base.x + fx * scale - scale * 0.012f, base.y - trunkH - fy * scale - scale * 0.012f))
    }

    // Twinkling tree-lights — small dots that pulse with the twinkle phase.
    val lights = listOf(
        -0.30f to 0.24f, 0.10f to 0.34f, -0.02f to 0.48f, 0.18f to 0.56f,
        -0.20f to 0.70f, 0.04f to 0.78f, -0.10f to 0.96f, 0.12f to 1.00f,
    )
    for ((idx, p) in lights.withIndex()) {
        val (fx, fy) = p
        val color = BulbColors[idx % BulbColors.size]
        val pulse = 0.5f + 0.5f * (0.5f + 0.5f * sin((twinkle + idx * 0.21f) * 2 * PI).toFloat())
        val c = Offset(base.x + fx * scale, base.y - trunkH - fy * scale)
        drawCircle(color.copy(alpha = 0.3f * pulse), scale * 0.05f, c)
        drawCircle(color.copy(alpha = 0.6f + 0.4f * pulse), scale * 0.018f, c)
    }

    // Star topper — twinkles. Sits at the apex of the TOP (last/smallest) tier.
    val topTier = tiers.last()
    val topY = base.y - trunkH - (topTier.first + topTier.third) * scale
    val starPulse = 0.7f + 0.3f * (0.5f + 0.5f * sin(twinkle * 2 * PI).toFloat())
    drawCircle(StarTopperGlow.copy(alpha = 0.4f * starPulse), scale * 0.10f, Offset(base.x, topY))
    drawStar(Offset(base.x, topY), scale * 0.07f, StarTopper)
}

private fun DrawScope.drawStar(c: Offset, r: Float, color: Color) {
    val path = Path()
    for (i in 0 until 10) {
        val ang = (-90.0 + i * 36.0) * PI / 180.0
        val rad = if (i % 2 == 0) r else r * 0.45f
        val x = c.x + cos(ang).toFloat() * rad
        val y = c.y + sin(ang).toFloat() * rad
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    drawPath(path, color)
}

private fun DrawScope.drawXmasFlake(center: Offset, scale: Float) {
    for (i in 0..2) {
        val ang = (i * 60.0) * PI / 180.0
        val dx = cos(ang).toFloat() * scale
        val dy = sin(ang).toFloat() * scale
        drawLine(XmasFlakeColor, Offset(center.x - dx, center.y - dy), Offset(center.x + dx, center.y + dy),
            strokeWidth = scale * 0.15f, cap = StrokeCap.Round)
    }
    drawCircle(XmasFlakeColor, scale * 0.2f, center)
}

private fun DrawScope.drawGift(base: Offset, sizePx: Float, box: Color, ribbon: Color) {
    // base = bottom-centre of the box.
    val s = sizePx
    val left = base.x - s / 2f
    val top = base.y - s
    drawRect(box, topLeft = Offset(left, top), size = Size(s, s))
    // subtle top shading
    drawRect(Color.White.copy(alpha = 0.12f), topLeft = Offset(left, top), size = Size(s, s * 0.32f))
    // ribbon cross
    drawRect(ribbon, topLeft = Offset(base.x - s * 0.09f, top), size = Size(s * 0.18f, s))
    drawRect(ribbon, topLeft = Offset(left, base.y - s * 0.59f), size = Size(s, s * 0.18f))
    // bow
    drawCircle(ribbon, s * 0.14f, Offset(base.x - s * 0.12f, top))
    drawCircle(ribbon, s * 0.14f, Offset(base.x + s * 0.12f, top))
    drawCircle(box, s * 0.05f, Offset(base.x, top))
}

private fun DrawScope.drawCandyCane(base: Offset, lengthPx: Float) {
    // A "J" cane: a vertical shaft + a hooked top, drawn as a thick striped
    // stroke. base = bottom in the snow.
    val w = lengthPx * 0.16f
    val shaftTop = Offset(base.x, base.y - lengthPx * 0.78f)
    // White underlay
    drawLine(CandyWhite, base, shaftTop, strokeWidth = w, cap = StrokeCap.Round)
    val hook = Path().apply {
        moveTo(shaftTop.x, shaftTop.y)
        quadraticBezierTo(base.x, base.y - lengthPx * 1.05f, base.x - lengthPx * 0.22f, base.y - lengthPx * 0.86f)
    }
    drawPath(hook, CandyWhite, style = Stroke(width = w, cap = StrokeCap.Round))
    // Red diagonal stripes along the shaft
    val stripes = 6
    for (i in 0 until stripes) {
        val t0 = i / stripes.toFloat()
        val t1 = t0 + 0.5f / stripes
        val y0 = base.y - lengthPx * 0.78f * t0
        val y1 = base.y - lengthPx * 0.78f * t1
        drawLine(CandyRed, Offset(base.x, y0), Offset(base.x, y1), strokeWidth = w * 0.95f, cap = StrokeCap.Butt)
    }
}
