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
 * EASTER EVENT SCENE  (replaces the season scene around Easter)
 *
 * Vibe: bright spring meadow — soft, pastel, cheerful daytime.
 *
 *   EasterBackdrop → behind the bot
 *     - Pastel pink→peach→powder-blue morning sky
 *     - Soft sun upper-right + a couple of puffy clouds
 *     - A pastel triangle BUNTING garland strung across the top
 *     - Two butterflies wandering on figure-8 paths
 *
 *   EasterForeground → in front of the bot's feet
 *     - Fresh green grass strip with a wavy top edge
 *     - A row of decorated pastel eggs sitting in the grass
 *     - A sitting bunny on the right with pink inner ears
 *     - A couple of tulips for colour
 *
 * Pastels are fixed — independent of the user's bot theme.
 * ============================================================ */

private val EasterSkyTop   = Color(0xFFFFE0EE)
private val EasterSkyMid   = Color(0xFFFFF1DC)
private val EasterSkyHoriz = Color(0xFFCDEAF7)
private val EasterSunCore  = Color(0xFFFFEEA6)
private val EasterSunHalo  = Color(0xFFFFF4C8)
private val EasterCloud    = Color(0xFFFFFDF6)
private val EGrassTop      = Color(0xFF9BD96F)
private val EGrassBottom   = Color(0xFF57AE3C)
private val EGrassDeep     = Color(0xFF34861F)
private val BunnyBody      = Color(0xFFFBF6EE)
private val BunnyShade     = Color(0xFFE4DBCB)
private val BunnyInner     = Color(0xFFFFC2D6)
private val BunnyNose      = Color(0xFFE87FA3)
private val BunnyEye       = Color(0xFF3A2E28)
private val ETulipPink     = Color(0xFFFF6FA3)
private val ETulipYellow   = Color(0xFFFFD23F)
private val EButterflyA    = Color(0xFFB98CFF)
private val EButterflyB    = Color(0xFF6FD0FF)

// Pastel palette shared by bunting + eggs.
private val Pastels = listOf(
    Color(0xFFFF9EC4), // pink
    Color(0xFFFFE08A), // yellow
    Color(0xFF9BE3B4), // mint
    Color(0xFF9CC9FF), // blue
    Color(0xFFC9A8FF), // lavender
)

@Composable
internal fun EasterBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "easterBackdrop")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(26_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SKY (extends to bottom; lower band = grass for coherence) ----
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(EasterSkyTop, EasterSkyMid, EasterSkyHoriz, EGrassTop),
                startY = 0f, endY = h
            ),
            size = Size(w, h)
        )

        // ---- SUN (upper-right, soft) ----
        val sunC = Offset(w * 0.83f, h * 0.16f)
        val sunR = h * 0.05f
        drawCircle(EasterSunHalo.copy(alpha = 0.45f), sunR * 2.2f, sunC)
        drawCircle(EasterSunHalo.copy(alpha = 0.7f), sunR * 1.5f, sunC)
        drawCircle(EasterSunCore, sunR, sunC)

        // ---- CLOUDS ----
        val pad = w * 0.25f
        puffCloud(((phase * 0.5f) % 1f).let { -pad + (w + pad * 2f) * it }, h * 0.13f, h * 0.05f)
        puffCloud(((phase * 0.7f + 0.5f) % 1f).let { -pad + (w + pad * 2f) * it }, h * 0.24f, h * 0.04f)

        // ---- BUNTING GARLAND (sagging across the top) ----
        drawBunting(Offset(-w * 0.02f, h * 0.04f), Offset(w * 0.52f, h * 0.04f), h * 0.09f, seed = 0)
        drawBunting(Offset(w * 0.48f, h * 0.04f), Offset(w * 1.02f, h * 0.04f), h * 0.09f, seed = 2)

        // ---- BUTTERFLIES ----
        easterButterfly(
            w * 0.30f + sin(phase * 2 * PI).toFloat() * w * 0.10f,
            h * 0.30f + sin(phase * 4 * PI).toFloat() * h * 0.04f,
            h * 0.013f, EButterflyA, phase * 20f
        )
        easterButterfly(
            w * 0.60f + sin((phase + 0.4f) * 2 * PI).toFloat() * w * 0.08f,
            h * 0.40f + sin((phase + 0.4f) * 4 * PI).toFloat() * h * 0.03f,
            h * 0.011f, EButterflyB, phase * 18f + 1f
        )
    }
}

@Composable
internal fun EasterForeground(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "easterForeground")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(16_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "fgPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val grassTopY = h * 0.78f

        // ---- GRASS ----
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(EGrassTop, EGrassBottom),
                startY = grassTopY, endY = h
            ),
            topLeft = Offset(0f, grassTopY), size = Size(w, h - grassTopY)
        )
        // wavy grass tips along the top edge
        for (i in 0..44) {
            val x = w * (i / 44f)
            val tipY = grassTopY - h * 0.009f * (1f + sin((x / w * 8f) + phase * 2 * PI).toFloat() * 0.5f)
            drawLine(EGrassDeep, Offset(x, grassTopY), Offset(x, tipY), strokeWidth = w * 0.005f, cap = StrokeCap.Round)
        }

        val sway = sin(phase * 2 * PI).toFloat() * h * 0.004f

        // ---- TULIPS (a few, for colour) ----
        easterTulip(Offset(w * 0.06f, h * 0.93f + sway), h * 0.040f, ETulipPink)
        easterTulip(Offset(w * 0.40f, h * 0.94f - sway), h * 0.034f, ETulipYellow)

        // ---- DECORATED EGGS (a row sitting in the grass) ----
        drawEasterEgg(Offset(w * 0.16f, h * 0.95f), h * 0.05f, Pastels[0], EggPattern.STRIPES)
        drawEasterEgg(Offset(w * 0.28f, h * 0.97f), h * 0.045f, Pastels[3], EggPattern.DOTS)
        drawEasterEgg(Offset(w * 0.52f, h * 0.96f), h * 0.05f, Pastels[2], EggPattern.ZIGZAG)
        drawEasterEgg(Offset(w * 0.63f, h * 0.975f), h * 0.044f, Pastels[1], EggPattern.DOTS)

        // ---- BUNNY (right, sitting) ----
        drawBunny(Offset(w * 0.85f, h * 0.97f), h * 0.075f)
    }
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

private fun DrawScope.puffCloud(cx: Float, cy: Float, scale: Float) {
    drawOval(EasterCloud, Offset(cx - scale * 1.4f, cy - scale * 0.5f), Size(scale * 1.6f, scale * 1.0f))
    drawOval(EasterCloud, Offset(cx - scale * 0.6f, cy - scale * 0.9f), Size(scale * 2.0f, scale * 1.4f))
    drawOval(EasterCloud, Offset(cx + scale * 0.4f, cy - scale * 0.6f), Size(scale * 1.6f, scale * 1.1f))
    drawOval(EasterCloud, Offset(cx - scale * 1.0f, cy - scale * 0.1f), Size(scale * 3.0f, scale * 0.8f))
}

private fun DrawScope.drawBunting(a: Offset, b: Offset, sag: Float, seed: Int) {
    val ctrl = Offset((a.x + b.x) / 2f, ((a.y + b.y) / 2f) + sag)
    val wire = Path().apply { moveTo(a.x, a.y); quadraticBezierTo(ctrl.x, ctrl.y, b.x, b.y) }
    drawPath(wire, color = Color(0xFFBFA98C), style = Stroke(width = sag * 0.04f, cap = StrokeCap.Round))

    val flags = 9
    for (i in 0 until flags) {
        val t = (i + 0.5f) / flags
        val mt = 1f - t
        val x = mt * mt * a.x + 2 * mt * t * ctrl.x + t * t * b.x
        val y = mt * mt * a.y + 2 * mt * t * ctrl.y + t * t * b.y
        val flagW = sag * 0.34f
        val flagH = sag * 0.5f
        val tri = Path().apply {
            moveTo(x - flagW / 2f, y); lineTo(x + flagW / 2f, y); lineTo(x, y + flagH); close()
        }
        drawPath(tri, Pastels[(i + seed) % Pastels.size])
    }
}

private fun DrawScope.easterButterfly(cx: Float, cy: Float, scale: Float, color: Color, wingPhase: Float) {
    val flap = (sin(wingPhase) + 1f) * 0.5f
    val wingW = scale * (0.5f + flap * 1.0f)
    val wingH = scale * 1.4f
    drawLine(Color(0xFF4A3A55), Offset(cx, cy - wingH * 0.4f), Offset(cx, cy + wingH * 0.4f),
        strokeWidth = scale * 0.3f, cap = StrokeCap.Round)
    drawOval(color, Offset(cx - wingW, cy - wingH * 0.5f), Size(wingW, wingH * 0.7f))
    drawOval(color, Offset(cx, cy - wingH * 0.5f), Size(wingW, wingH * 0.7f))
    drawOval(color.copy(alpha = 0.85f), Offset(cx - wingW * 0.85f, cy), Size(wingW * 0.85f, wingH * 0.5f))
    drawOval(color.copy(alpha = 0.85f), Offset(cx, cy), Size(wingW * 0.85f, wingH * 0.5f))
}

private fun DrawScope.easterTulip(base: Offset, scale: Float, petalColor: Color) {
    val stemTopY = base.y - scale * 1.5f
    drawLine(EGrassDeep, base, Offset(base.x, stemTopY), strokeWidth = scale * 0.10f, cap = StrokeCap.Round)
    drawOval(EGrassDeep, Offset(base.x - scale * 0.35f, base.y - scale * 0.9f), Size(scale * 0.35f, scale * 0.7f))
    drawOval(EGrassDeep, Offset(base.x + scale * 0.05f, base.y - scale * 0.75f), Size(scale * 0.32f, scale * 0.65f))
    drawOval(petalColor, Offset(base.x - scale * 0.40f, stemTopY - scale * 0.30f), Size(scale * 0.40f, scale * 0.55f))
    drawOval(petalColor.copy(alpha = 0.92f), Offset(base.x - scale * 0.05f, stemTopY - scale * 0.35f), Size(scale * 0.45f, scale * 0.6f))
    drawOval(petalColor, Offset(base.x - scale * 0.20f, stemTopY - scale * 0.42f), Size(scale * 0.40f, scale * 0.55f))
}

private enum class EggPattern { STRIPES, DOTS, ZIGZAG }

private fun DrawScope.drawEasterEgg(base: Offset, scale: Float, color: Color, pattern: EggPattern) {
    // base = bottom of egg. Egg = slightly tapered oval (narrower at top).
    val w = scale * 1.5f
    val hgt = scale * 2.1f
    val cx = base.x
    val cy = base.y - hgt / 2f
    // shadow
    drawOval(EGrassDeep.copy(alpha = 0.25f), Offset(cx - w * 0.55f, base.y - hgt * 0.06f), Size(w * 1.1f, hgt * 0.12f))
    // body (two stacked ovals fake the egg taper)
    drawOval(color, Offset(cx - w / 2f, cy - hgt * 0.5f + hgt * 0.15f), Size(w, hgt * 0.85f))
    drawOval(color, Offset(cx - w * 0.42f, cy - hgt * 0.5f), Size(w * 0.84f, hgt * 0.5f))
    // highlight
    drawOval(Color.White.copy(alpha = 0.35f), Offset(cx - w * 0.30f, cy - hgt * 0.32f), Size(w * 0.28f, hgt * 0.30f))

    val deco = Color.White.copy(alpha = 0.85f)
    when (pattern) {
        EggPattern.STRIPES -> {
            for (i in -1..1) {
                val yy = cy + i * hgt * 0.22f
                drawLine(deco, Offset(cx - w * 0.46f, yy), Offset(cx + w * 0.46f, yy),
                    strokeWidth = scale * 0.10f, cap = StrokeCap.Round)
            }
        }
        EggPattern.DOTS -> {
            val pts = listOf(-0.2f to -0.3f, 0.2f to -0.1f, -0.15f to 0.15f, 0.18f to 0.3f, 0.0f to 0.0f)
            for ((fx, fy) in pts) drawCircle(deco, scale * 0.12f, Offset(cx + fx * w, cy + fy * hgt))
        }
        EggPattern.ZIGZAG -> {
            for (row in -1..1) {
                val yy = cy + row * hgt * 0.24f
                val zig = Path().apply {
                    moveTo(cx - w * 0.46f, yy)
                    var x = cx - w * 0.46f
                    var up = true
                    while (x < cx + w * 0.46f) {
                        val nx = x + w * 0.20f
                        lineTo(nx, if (up) yy - scale * 0.16f else yy + scale * 0.16f)
                        up = !up; x = nx
                    }
                }
                drawPath(zig, deco, style = Stroke(width = scale * 0.07f, cap = StrokeCap.Round))
            }
        }
    }
}

private fun DrawScope.drawBunny(base: Offset, scale: Float) {
    // base = ground point under the bunny. Sitting pose: round body, round
    // head, two long ears, little tail.
    val bodyR = scale
    val bodyC = Offset(base.x, base.y - bodyR)
    val headR = scale * 0.66f
    val headC = Offset(base.x - scale * 0.05f, bodyC.y - bodyR * 0.75f - headR * 0.4f)

    // tail
    drawCircle(BunnyBody, scale * 0.28f, Offset(base.x + bodyR * 0.85f, base.y - bodyR * 0.7f))
    // body
    drawCircle(BunnyBody, bodyR, bodyC)
    drawCircle(BunnyShade.copy(alpha = 0.5f), bodyR * 0.8f, Offset(bodyC.x, bodyC.y + bodyR * 0.18f))
    // feet
    drawOval(BunnyBody, Offset(base.x - bodyR * 0.75f, base.y - scale * 0.18f), Size(scale * 0.7f, scale * 0.34f))
    drawOval(BunnyBody, Offset(base.x + bodyR * 0.10f, base.y - scale * 0.18f), Size(scale * 0.7f, scale * 0.34f))
    // head
    drawCircle(BunnyBody, headR, headC)

    // ears (two, slightly splayed) — outer white + inner pink
    drawEar(headC, headR, scale, tilt = -0.20f)
    drawEar(headC, headR, scale, tilt = 0.16f)

    // face
    drawCircle(BunnyEye, headR * 0.13f, Offset(headC.x - headR * 0.32f, headC.y - headR * 0.05f))
    drawCircle(BunnyEye, headR * 0.13f, Offset(headC.x + headR * 0.28f, headC.y - headR * 0.05f))
    drawCircle(BunnyNose, headR * 0.11f, Offset(headC.x - headR * 0.02f, headC.y + headR * 0.22f))
    // whiskers
    drawLine(BunnyShade, Offset(headC.x - headR * 0.05f, headC.y + headR * 0.24f),
        Offset(headC.x - headR * 0.7f, headC.y + headR * 0.15f), strokeWidth = scale * 0.02f, cap = StrokeCap.Round)
    drawLine(BunnyShade, Offset(headC.x + headR * 0.02f, headC.y + headR * 0.24f),
        Offset(headC.x + headR * 0.65f, headC.y + headR * 0.15f), strokeWidth = scale * 0.02f, cap = StrokeCap.Round)
}

private fun DrawScope.drawEar(headC: Offset, headR: Float, scale: Float, tilt: Float) {
    val baseX = headC.x + tilt * headR * 2f
    val baseY = headC.y - headR * 0.7f
    val tipX = baseX + tilt * scale * 1.4f
    val tipY = baseY - scale * 1.5f
    val earW = scale * 0.34f
    // outer ear
    val outer = Path().apply {
        moveTo(baseX - earW / 2f, baseY)
        quadraticBezierTo(tipX - earW, (baseY + tipY) / 2f, tipX, tipY)
        quadraticBezierTo(tipX + earW, (baseY + tipY) / 2f, baseX + earW / 2f, baseY)
        close()
    }
    drawPath(outer, BunnyBody)
    // inner ear
    val inner = Path().apply {
        moveTo(baseX - earW * 0.28f, baseY - scale * 0.1f)
        quadraticBezierTo(tipX - earW * 0.5f, (baseY + tipY) / 2f, tipX, tipY + scale * 0.18f)
        quadraticBezierTo(tipX + earW * 0.5f, (baseY + tipY) / 2f, baseX + earW * 0.28f, baseY - scale * 0.1f)
        close()
    }
    drawPath(inner, BunnyInner)
}
