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
 * SUMMER SCENE (main-screen scenery)
 *
 * Two layers wrapping the centered BabyBot:
 *
 *   SummerBackdrop  → behind the bot
 *     - Soft warm sky gradient (peach → cyan)
 *     - Sun in upper-right with subtle ray rotation
 *     - 3 drifting clouds at parallaxed speeds
 *     - Ocean horizon strip with sliding wave glints
 *     - 2 butterflies on figure-8 paths
 *
 *   SummerForeground → in front of bot's feet
 *     - Sand strip with subtle gradient
 *     - Footprints, a scattered shell or two
 *     - Tiny palm-frond peek from the LEFT edge only
 *       (right edge is left clean — bot's right side reads as
 *        "open ocean" with the sandcastle to be added later)
 *     - Water lapping line where sand meets ocean
 *
 * Everything is driven by phase animators — no state, fully
 * deterministic, survives recompose. Sun stays yellow regardless
 * of the user's bot theme color; the user only colors the bot.
 * ============================================================ */

// ---- Palette ----
// All colors are intentional warm-summer; do NOT swap to theme.
private val SkyTop     = Color(0xFFFFD9A8)   // warm peach
private val SkyMid     = Color(0xFFFFC6BB)
private val SkyHorizon = Color(0xFFB8E6F2)   // pale cyan at horizon
private val SunCore    = Color(0xFFFFE07A)
private val SunHalo    = Color(0xFFFFE9A8)
private val CloudFill  = Color(0xFFFFFCEF)
private val OceanFar   = Color(0xFF4DA8C9)
private val OceanNear  = Color(0xFF2E7CA0)
private val WaveGlint  = Color(0xFFE0F1F8)
private val SandTop    = Color(0xFFF5DDA8)
private val SandBottom = Color(0xFFE0BD7A)
private val SandShade  = Color(0xFFB68845)
private val PalmFrond  = Color(0xFF3F8A2F)
private val PalmFrondLight = Color(0xFF6BC050)
private val ButterflyA = Color(0xFFFF9DC4)
private val ButterflyB = Color(0xFFFFE066)

@Composable
internal fun SummerBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "summerBackdrop")
    // One slow ~32s loop for cloud drift + butterflies. Sun rays use a
    // separate slower loop so the rotation reads as gentle, not frantic.
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(32_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )
    val rayPhase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(60_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "rayPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SKY (extends to bottom — see Spring backdrop comment) ----
        // Below the horizonY band, ocean colours take over so the canvas is
        // visually complete even with no foreground layer drawn.
        val horizonY = h * 0.62f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(SkyTop, SkyMid, SkyHorizon, OceanFar, OceanNear, SandBottom),
                startY = 0f,
                endY = h
            ),
            size = Size(w, h)
        )

        // ---- SUN (upper-right) ----
        val sunC = Offset(w * 0.80f, h * 0.18f)
        val sunR = h * 0.055f
        // Slow rotating rays (8 of them, fanned at 45°)
        repeat(8) { i ->
            val angBase = i * (PI / 4.0) + rayPhase * 2 * PI
            val ang = angBase.toFloat()
            val r1 = sunR * 1.5f
            val r2 = sunR * 2.4f
            drawLine(
                color = SunCore.copy(alpha = 0.6f),
                start = Offset(sunC.x + cos(ang) * r1, sunC.y + sin(ang) * r1),
                end = Offset(sunC.x + cos(ang) * r2, sunC.y + sin(ang) * r2),
                strokeWidth = h * 0.006f,
                cap = StrokeCap.Round
            )
        }
        // Halo + core
        drawCircle(SunHalo.copy(alpha = 0.5f), sunR * 1.9f, sunC)
        drawCircle(SunCore, sunR, sunC)

        // ---- CLOUDS ----
        // 3 clouds at different y, sizes, and parallax speeds.
        // Loop x positions over (w + 2*pad) so they slide off-screen cleanly.
        val pad = w * 0.25f
        cloudAt(
            ((phase * 0.6f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.10f,
            scale = h * 0.045f
        )
        cloudAt(
            ((phase * 0.4f + 0.33f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.20f,
            scale = h * 0.060f
        )
        cloudAt(
            ((phase * 0.9f + 0.66f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.05f,
            scale = h * 0.035f
        )

        // ---- OCEAN HORIZON STRIP ----
        // From horizonY down to the foreground's top (~h * 0.78). Sand will
        // overlap from below in the foreground layer.
        val oceanBottom = h * 0.82f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(SkyHorizon, OceanFar, OceanNear),
                startY = horizonY,
                endY = oceanBottom
            ),
            topLeft = Offset(0f, horizonY),
            size = Size(w, oceanBottom - horizonY)
        )
        // Sliding wave glints — 5 rows, each scrolling left at varying speeds.
        for (row in 0 until 5) {
            val rowY = horizonY + h * (0.025f + row * 0.030f)
            val speed = 0.4f + row * 0.15f
            val scroll = ((phase * speed) % 1f) * w
            for (dot in 0 until 6) {
                val gx = ((dot * w * 0.20f) - scroll + (row * w * 0.06f)) % w
                val gxWrapped = if (gx < 0) gx + w else gx
                val alpha = 0.55f - row * 0.08f
                drawLine(
                    color = WaveGlint.copy(alpha = alpha),
                    start = Offset(gxWrapped, rowY),
                    end = Offset(gxWrapped + w * 0.035f, rowY),
                    strokeWidth = h * 0.0035f,
                    cap = StrokeCap.Round
                )
            }
        }

        // ---- BUTTERFLIES ----
        // Two butterflies on different figure-8 paths, well above the bot's
        // head so they read as decorative not collision-y.
        butterflyAt(
            w * 0.30f + sin(phase * 2 * PI).toFloat() * w * 0.10f,
            h * 0.18f + sin(phase * 4 * PI).toFloat() * h * 0.04f,
            scale = h * 0.012f,
            color = ButterflyA,
            wingPhase = phase * 20f
        )
        butterflyAt(
            w * 0.55f + sin((phase + 0.4f) * 2 * PI).toFloat() * w * 0.08f,
            h * 0.30f + sin((phase + 0.4f) * 4 * PI).toFloat() * h * 0.03f,
            scale = h * 0.010f,
            color = ButterflyB,
            wingPhase = phase * 18f + 1f
        )
    }
}

@Composable
internal fun SummerForeground(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "summerForeground")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(8_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "fgPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SAND STRIP ----
        // Sits at the bottom ~18% of the eye area, just below where the bot's
        // base shadow lives. Top edge is the water lapping line.
        val sandTopY = h * 0.82f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(SandTop, SandBottom),
                startY = sandTopY,
                endY = h
            ),
            topLeft = Offset(0f, sandTopY),
            size = Size(w, h - sandTopY)
        )

        // ---- WATER LAPPING LINE ----
        // Where sand meets ocean: a wavy foam edge that gently shifts. Sine
        // wave + phase-shifted secondary makes the foam read as alive.
        val foamPath = Path().apply {
            moveTo(0f, sandTopY)
            var x = 0f
            while (x <= w) {
                val y = sandTopY + sin((x / w * 6f) + phase * 2 * PI.toFloat()).toFloat() * h * 0.010f
                lineTo(x, y)
                x += w * 0.02f
            }
            lineTo(w, sandTopY)
            close()
        }
        drawPath(
            path = foamPath,
            color = Color.White.copy(alpha = 0.55f),
            style = Stroke(width = h * 0.006f, cap = StrokeCap.Round)
        )

        // Subtle wet-sand shading just below the foam line. Reads as the
        // most recently lapped strip of sand.
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(SandShade.copy(alpha = 0.25f), Color.Transparent),
                startY = sandTopY,
                endY = sandTopY + h * 0.025f
            ),
            topLeft = Offset(0f, sandTopY),
            size = Size(w, h * 0.025f)
        )

        // ---- FOOTPRINTS ----
        // 4 pairs of small dimples leading from the right side toward the
        // bot. Static — they're already there, no animation needed.
        val footY = h * 0.93f
        for (i in 0 until 4) {
            val baseX = w * (0.78f - i * 0.06f)
            val sideJitter = (i % 2) * (h * 0.012f) - h * 0.006f
            // Left + right footprint per step
            drawCircle(SandShade.copy(alpha = 0.55f), h * 0.008f, Offset(baseX, footY + sideJitter))
            drawCircle(SandShade.copy(alpha = 0.55f), h * 0.008f, Offset(baseX - h * 0.014f, footY + sideJitter + h * 0.013f))
        }

        // ---- SHELL (single, low-key, left of bot's feet) ----
        val shellC = Offset(w * 0.22f, h * 0.94f)
        drawShell(shellC, h * 0.018f)

        // ---- PALM FROND PEEK (left edge) ----
        // Two large fronds emerging from the bottom-left corner, pointing
        // into the scene. Gives the impression of standing under a tree.
        // Right side stays clean per design.
        drawPalmFronds(Offset(-w * 0.05f, h * 1.05f), h * 0.32f, phase)
    }
}

// ---------------------------------------------------------------------------
// Drawing helpers — kept private to this file. Pure functions, no state.
// ---------------------------------------------------------------------------

private fun DrawScope.cloudAt(cx: Float, cy: Float, scale: Float) {
    // Three overlapping ovals + a flat bottom = a friendly cumulus.
    drawOval(CloudFill, Offset(cx - scale * 1.4f, cy - scale * 0.5f), Size(scale * 1.6f, scale * 1.0f))
    drawOval(CloudFill, Offset(cx - scale * 0.6f, cy - scale * 0.9f), Size(scale * 2.0f, scale * 1.4f))
    drawOval(CloudFill, Offset(cx + scale * 0.4f, cy - scale * 0.6f), Size(scale * 1.6f, scale * 1.1f))
    drawOval(CloudFill, Offset(cx - scale * 1.0f, cy - scale * 0.1f), Size(scale * 3.0f, scale * 0.8f))
}

private fun DrawScope.butterflyAt(
    cx: Float, cy: Float, scale: Float,
    color: Color, wingPhase: Float
) {
    // Wings flap by squashing on the X axis. wingPhase wraps freely; sin gives
    // the open/closed cycle.
    val flap = (sin(wingPhase) + 1f) * 0.5f      // 0..1
    val wingW = scale * (0.5f + flap * 1.0f)
    val wingH = scale * 1.4f

    // Body — thin dark vertical line
    drawLine(
        color = Color(0xFF2A1F1A),
        start = Offset(cx, cy - wingH * 0.4f),
        end = Offset(cx, cy + wingH * 0.4f),
        strokeWidth = scale * 0.30f,
        cap = StrokeCap.Round
    )
    // Wings — two top + two bottom ovals
    drawOval(color, Offset(cx - wingW, cy - wingH * 0.5f), Size(wingW, wingH * 0.7f))
    drawOval(color, Offset(cx, cy - wingH * 0.5f), Size(wingW, wingH * 0.7f))
    drawOval(color.copy(alpha = 0.85f), Offset(cx - wingW * 0.85f, cy), Size(wingW * 0.85f, wingH * 0.5f))
    drawOval(color.copy(alpha = 0.85f), Offset(cx, cy), Size(wingW * 0.85f, wingH * 0.5f))
}

private fun DrawScope.drawShell(center: Offset, scale: Float) {
    // Simple fan-shaped scallop: a half-circle + 4 thin radiating lines.
    val r = scale
    drawArc(
        color = SandShade,
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = true,
        topLeft = Offset(center.x - r, center.y - r),
        size = Size(r * 2f, r * 2f)
    )
    drawArc(
        color = SandTop,
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = true,
        topLeft = Offset(center.x - r * 0.7f, center.y - r * 0.7f),
        size = Size(r * 1.4f, r * 1.4f)
    )
    for (i in 0..4) {
        val ang = (180.0 + i * (180.0 / 4.0)) * (PI / 180.0)
        drawLine(
            color = SandShade,
            start = center,
            end = Offset(center.x + cos(ang).toFloat() * r * 0.95f, center.y + sin(ang).toFloat() * r * 0.95f),
            strokeWidth = scale * 0.08f,
            cap = StrokeCap.Round
        )
    }
}

private fun DrawScope.drawPalmFronds(base: Offset, scale: Float, phase: Float) {
    // 5 fronds radiating from `base`, each a tapered curve. `phase` adds a
    // gentle sway so the fronds look wind-touched.
    val sway = sin(phase * 2 * PI).toFloat() * 0.06f
    val fronds = listOf(
        // pairs: (angle in radians from +X axis, length factor)
        -0.30 to 1.00,
        -0.55 to 0.95,
        -0.85 to 0.90,
        -1.15 to 0.85,
        -1.45 to 0.75
    )
    for ((angBase, lenF) in fronds) {
        val ang = (angBase + sway).toFloat()
        val tipX = base.x + cos(ang) * scale * lenF.toFloat()
        val tipY = base.y + sin(ang) * scale * lenF.toFloat()
        // Frond: thick at base, tapers to tip. Two layers: dark behind, lighter on top
        drawLine(
            color = PalmFrond,
            start = base,
            end = Offset(tipX, tipY),
            strokeWidth = scale * 0.14f,
            cap = StrokeCap.Round
        )
        // Center vein lighter
        drawLine(
            color = PalmFrondLight,
            start = base,
            end = Offset(tipX, tipY),
            strokeWidth = scale * 0.05f,
            cap = StrokeCap.Round
        )
        // Leaflets — a few perpendicular stubs along the frond.
        for (s in 1..4) {
            val t = s / 5f
            val px = base.x + cos(ang) * scale * lenF.toFloat() * t
            val py = base.y + sin(ang) * scale * lenF.toFloat() * t
            val perpAng = ang - (PI / 2).toFloat()
            val leafLen = scale * (0.22f - s * 0.025f)
            drawLine(
                color = PalmFrond,
                start = Offset(px, py),
                end = Offset(px + cos(perpAng) * leafLen, py + sin(perpAng) * leafLen),
                strokeWidth = scale * 0.04f,
                cap = StrokeCap.Round
            )
        }
    }
}
