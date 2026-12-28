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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/* ============================================================
 * NEW YEAR EVENT SCENE  (replaces the season scene Dec 29 – Jan 4)
 *
 * Vibe: midnight celebration — FIREWORKS! 🎆
 *
 *   NewYearBackdrop → behind the bot
 *     - Deep midnight gradient sky + faint stars
 *     - 5 fireworks bursting on staggered timers: a rising streak,
 *       a bright flash, then an expanding ring of fading sparks
 *       (each its own colour + position so the sky never repeats)
 *     - Drifting confetti specks
 *
 *   NewYearForeground → in front of the bot's feet
 *     - A city-skyline silhouette with warm lit windows
 *     - Confetti settled / streamers along the ground
 *
 * Colours are fixed festive colours — independent of the bot theme.
 * ============================================================ */

private val NySkyTop   = Color(0xFF090C28)
private val NySkyMid   = Color(0xFF1A1340)
private val NySkyLow   = Color(0xFF341A50)
private val NyStar     = Color(0xFFFFF0C8)
private val NySkyline  = Color(0xFF0A0814)
private val NyWindow   = Color(0xFFFFD46B)
private val NyWindowDim= Color(0xFFB98A2E)

// Firework + confetti palette.
private val Fireworks = listOf(
    Color(0xFFFFD23F), // gold
    Color(0xFFFF6FA3), // pink
    Color(0xFF5AD2FF), // cyan
    Color(0xFF8Cff9E), // green
    Color(0xFFC79BFF), // violet
    Color(0xFFFF7A45), // orange
)

// Each firework: launch x-fraction, burst y-fraction, colour index, period(ms
// as a fraction offset), max-radius factor.
private data class Burst(val x: Float, val y: Float, val color: Int, val offset: Float, val rFac: Float)

private val BURSTS = listOf(
    Burst(0.22f, 0.20f, 0, 0.00f, 0.16f),
    Burst(0.50f, 0.13f, 1, 0.22f, 0.20f),
    Burst(0.78f, 0.24f, 2, 0.45f, 0.15f),
    Burst(0.36f, 0.30f, 3, 0.65f, 0.13f),
    Burst(0.66f, 0.34f, 4, 0.83f, 0.14f),
)

@Composable
internal fun NewYearBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "nyBackdrop")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(4_200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )
    val confetti by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(9_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "confetti"
    )
    val twinkle by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2_600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "twinkle"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SKY ----
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(NySkyTop, NySkyMid, NySkyLow, NySkyTop),
                startY = 0f, endY = h
            ),
            size = Size(w, h)
        )

        // ---- STARS ----
        val stars = listOf(
            0.07f to 0.10f, 0.16f to 0.22f, 0.30f to 0.07f, 0.43f to 0.18f,
            0.58f to 0.27f, 0.71f to 0.11f, 0.86f to 0.20f, 0.93f to 0.33f,
            0.12f to 0.34f, 0.50f to 0.40f,
        )
        for ((i, s) in stars.withIndex()) {
            val (sx, sy) = s
            val a = 0.25f + 0.5f * ((twinkle + i * 0.2f) % 1f)
            drawCircle(NyStar.copy(alpha = a), h * 0.0022f, Offset(w * sx, h * sy))
        }

        // ---- FIREWORKS ----
        for (b in BURSTS) {
            // local 0..1 progress for this burst, offset so they don't sync
            val t = (phase + b.offset) % 1f
            drawFirework(
                center = Offset(w * b.x, h * b.y),
                t = t,
                maxR = h * b.rFac,
                color = Fireworks[b.color % Fireworks.size]
            )
        }

        // ---- CONFETTI (drifting specks) ----
        for (i in 0 until 18) {
            val ct = (confetti + i * 0.055f) % 1f
            val sway = sin((ct + i * 0.3f) * 2 * PI).toFloat() * w * 0.04f
            val x = w * ((i * 0.057f) % 1f) + sway
            val y = -h * 0.05f + ct * (h * 1.0f)
            val c = Fireworks[i % Fireworks.size].copy(alpha = 0.85f)
            // little rotating rectangle confetti
            val s = h * 0.006f
            val wob = sin(ct * 8 * PI + i).toFloat()
            drawRect(c, topLeft = Offset(x, y), size = Size(s * (0.6f + 0.4f * wob), s * 1.6f))
        }
    }
}

@Composable
internal fun NewYearForeground(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val baseY = h

        // ---- CITY SKYLINE (silhouette with lit windows) ----
        // Hand-placed buildings of varying width/height along the bottom.
        // (left x-frac, width-frac, height-frac)
        val buildings = listOf(
            Triple(-0.02f, 0.12f, 0.16f),
            Triple(0.09f, 0.09f, 0.24f),
            Triple(0.17f, 0.11f, 0.13f),
            Triple(0.27f, 0.08f, 0.20f),
            Triple(0.34f, 0.10f, 0.11f),
            Triple(0.62f, 0.09f, 0.12f),
            Triple(0.70f, 0.11f, 0.22f),
            Triple(0.80f, 0.08f, 0.15f),
            Triple(0.88f, 0.13f, 0.19f),
        )
        for ((lx, bw, bh) in buildings) {
            val left = w * lx
            val top = baseY - h * bh
            val bWidth = w * bw
            drawRect(NySkyline, topLeft = Offset(left, top), size = Size(bWidth, h * bh))
            // lit windows — a small grid, some lit some dim
            val cols = 3
            val rows = (bh / 0.04f).toInt().coerceIn(2, 6)
            for (r in 0 until rows) {
                for (cIdx in 0 until cols) {
                    val wx = left + bWidth * (0.2f + cIdx * 0.3f)
                    val wy = top + h * bh * (0.12f + r * (0.8f / rows))
                    val lit = ((r * 7 + cIdx * 3 + (lx * 100).toInt()) % 5) != 0
                    drawRect(
                        if (lit) NyWindow else NyWindowDim.copy(alpha = 0.5f),
                        topLeft = Offset(wx, wy),
                        size = Size(bWidth * 0.14f, h * 0.012f)
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/**
 * One firework cycle driven by `t` in 0..1:
 *   0.00–0.30  rising streak climbs toward `center`
 *   0.30–0.40  bright flash at the burst point
 *   0.40–1.00  ring of sparks expands out + fades, trailing tails
 */
private fun DrawScope.drawFirework(center: Offset, t: Float, maxR: Float, color: Color) {
    if (t < 0.30f) {
        // Rising streak from below up to the burst point.
        val rise = t / 0.30f
        val startY = center.y + maxR * 2.6f
        val y = startY + (center.y - startY) * rise
        drawLine(
            color.copy(alpha = 0.8f),
            start = Offset(center.x, y + maxR * 0.18f),
            end = Offset(center.x, y),
            strokeWidth = maxR * 0.05f,
            cap = StrokeCap.Round
        )
        drawCircle(color, maxR * 0.04f, Offset(center.x, y))
        return
    }

    if (t < 0.40f) {
        // White-hot flash.
        val f = (t - 0.30f) / 0.10f
        drawCircle(Color.White.copy(alpha = 1f - f * 0.4f), maxR * (0.12f + f * 0.18f), center)
        drawCircle(color.copy(alpha = 0.7f), maxR * (0.20f + f * 0.3f), center)
        return
    }

    // Expanding spark ring.
    val e = (t - 0.40f) / 0.60f          // 0..1
    val r = maxR * (0.2f + e * 0.85f)
    val alpha = (1f - e).coerceIn(0f, 1f)
    val sparks = 16
    for (i in 0 until sparks) {
        val ang = (i * (360f / sparks)) * PI.toFloat() / 180f
        val dx = cos(ang)
        val dy = sin(ang)
        val px = center.x + dx * r
        val py = center.y + dy * r
        // trailing tail toward the centre
        drawLine(
            color.copy(alpha = alpha * 0.5f),
            start = Offset(center.x + dx * r * 0.78f, center.y + dy * r * 0.78f),
            end = Offset(px, py),
            strokeWidth = maxR * 0.035f,
            cap = StrokeCap.Round
        )
        drawCircle(color.copy(alpha = alpha), maxR * 0.03f, Offset(px, py))
    }
    // soft core glow lingers a moment
    if (e < 0.4f) {
        drawCircle(color.copy(alpha = alpha * 0.3f), maxR * 0.4f, center)
    }
}
