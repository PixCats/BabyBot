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
 * SPRING SCENE (main-screen scenery)
 *
 *   SpringBackdrop  → behind the bot
 *     - Soft pink-blue dawn sky gradient
 *     - Gentle morning sun upper-right
 *     - 3 puffy drifting clouds
 *     - Cherry-blossom branch from upper-left corner
 *     - Falling pink petals continuously
 *     - Two bird silhouettes gliding past
 *
 *   SpringForeground → in front of bot's feet
 *     - Fresh green grass strip with subtle gradient
 *     - Scattered tulips + daisies (yellow, pink, white)
 *     - A few bright green grass tufts
 *     - One ladybug crawling slowly along the ground
 *
 * Sun stays warm yellow regardless of user's bot theme. Mood is
 * "early bright morning after rain" — fresh, optimistic, gentle.
 * ============================================================ */

private val SpringSkyTop      = Color(0xFFFFDDE9)   // soft pink top
private val SpringSkyMid      = Color(0xFFFFE9D5)   // peach blush
private val SpringSkyHorizon  = Color(0xFFC9E4F0)   // pale powder blue
private val SpringSunCore     = Color(0xFFFFE9A0)
private val SpringSunHalo     = Color(0xFFFFF1C8)
private val SpringCloudFill   = Color(0xFFFFFAF2)
private val GrassTop          = Color(0xFF8FD46E)
private val GrassBottom       = Color(0xFF4FA53C)
private val GrassDeep         = Color(0xFF2F7E22)
private val BlossomPink       = Color(0xFFFF9FBE)
private val BlossomLight      = Color(0xFFFFC9DC)
private val BlossomCenter     = Color(0xFFFFE066)
private val BranchBrown       = Color(0xFF6E4A2C)
private val BranchDark        = Color(0xFF503520)
private val TulipPink         = Color(0xFFFF6B9D)
private val TulipYellow       = Color(0xFFFFD93D)
private val DaisyWhite        = Color(0xFFFAFFF2)
private val LadybugRed        = Color(0xFFE73838)
private val BirdSilhouette    = Color(0xFF2F3640)

@Composable
internal fun SpringBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "springBackdrop")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(28_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )
    // Petals get their own faster loop — they fall, they don't drift slowly.
    val petalPhase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(12_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "petalPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SKY (extends to bottom so backdrop is self-coherent) ----
        // The lower band uses GrassTop so that when the foreground is hidden
        // (keyboard open, or master toggle off), the bottom of the canvas
        // still reads as "ground/horizon" rather than the underlying black.
        val horizonY = h * 0.78f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(SpringSkyTop, SpringSkyMid, SpringSkyHorizon, GrassTop),
                startY = 0f,
                endY = h
            ),
            size = Size(w, h)
        )

        // ---- SUN ----
        // Gentler morning sun — fewer rays, softer halo.
        val sunC = Offset(w * 0.82f, h * 0.17f)
        val sunR = h * 0.05f
        drawCircle(SpringSunHalo.copy(alpha = 0.45f), sunR * 2.2f, sunC)
        drawCircle(SpringSunHalo.copy(alpha = 0.7f), sunR * 1.5f, sunC)
        drawCircle(SpringSunCore, sunR, sunC)

        // ---- CLOUDS ----
        val pad = w * 0.25f
        cloudAt(((phase * 0.5f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.12f, scale = h * 0.045f)
        cloudAt(((phase * 0.7f + 0.4f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.22f, scale = h * 0.055f)
        cloudAt(((phase * 0.3f + 0.7f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.06f, scale = h * 0.038f)

        // ---- CHERRY-BLOSSOM BRANCH (upper-left, peeks into frame) ----
        drawCherryBranch(
            base = Offset(-w * 0.05f, -h * 0.02f),
            scale = h * 0.30f
        )

        // Birds removed — at small sizes the V-wing silhouette read as
            // floating chevrons instead of birds. If we add them back later
            // they need to be proper full-body bird sprites, not 2-line "V"s.

        // ---- FALLING PETALS ----
        // 12 petals on staggered phases. Each starts from a random-ish x near
        // the top, falls + drifts horizontally on a sine sway.
        val petalSeeds = floatArrayOf(
            0.08f, 0.17f, 0.26f, 0.35f, 0.43f, 0.51f,
            0.60f, 0.68f, 0.76f, 0.83f, 0.91f, 0.96f
        )
        for ((i, seedX) in petalSeeds.withIndex()) {
            val t = (petalPhase + i * 0.08f) % 1f
            val sway = sin((t + i * 0.15f) * 2 * PI).toFloat() * w * 0.04f
            val y = -h * 0.05f + t * (horizonY + h * 0.05f)
            val x = w * seedX + sway
            val rot = (t * 360f + i * 30f) % 360f
            drawPetal(Offset(x, y), h * 0.012f, rot)
        }
    }
}

@Composable
internal fun SpringForeground(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "springForeground")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(18_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "fgPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- GRASS STRIP ----
        val grassTopY = h * 0.78f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(GrassTop, GrassBottom),
                startY = grassTopY,
                endY = h
            ),
            topLeft = Offset(0f, grassTopY),
            size = Size(w, h - grassTopY)
        )

        // Subtle darker band at the grass-sky boundary to ground the strip.
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(GrassDeep.copy(alpha = 0.35f), Color.Transparent),
                startY = grassTopY,
                endY = grassTopY + h * 0.02f
            ),
            topLeft = Offset(0f, grassTopY),
            size = Size(w, h * 0.02f)
        )

        // ---- WAVY GRASS TIPS (top edge) ----
        // Spiky outline along the grass-sky line so the boundary doesn't
        // read as a hard line.
        for (i in 0..40) {
            val x = w * (i / 40f)
            val tipY = grassTopY - h * 0.008f * (1f + sin((x / w * 8f) + phase * 2 * PI).toFloat() * 0.5f)
            drawLine(
                color = GrassDeep,
                start = Offset(x, grassTopY),
                end = Offset(x, tipY),
                strokeWidth = w * 0.005f,
                cap = StrokeCap.Round
            )
        }

        // ---- TULIPS, DAISIES, GRASS TUFTS ----
        // Hand-placed positions so the layout reads as composed not random.
        // Each flower has a tiny sway from `phase`.
        val sway = sin(phase * 2 * PI).toFloat() * h * 0.005f

        // Left cluster
        drawTuft(Offset(w * 0.06f, h * 0.93f), h * 0.030f)
        drawTulip(Offset(w * 0.12f, h * 0.92f + sway * 0.5f), h * 0.040f, TulipPink)
        drawDaisy(Offset(w * 0.18f, h * 0.95f), h * 0.022f)

        // Center-left
        drawTulip(Offset(w * 0.30f, h * 0.94f + sway), h * 0.035f, TulipYellow)
        drawTuft(Offset(w * 0.36f, h * 0.96f), h * 0.022f)

        // Center-right
        drawDaisy(Offset(w * 0.66f, h * 0.93f + sway * 0.7f), h * 0.024f)
        drawTuft(Offset(w * 0.72f, h * 0.95f), h * 0.028f)

        // Right cluster
        drawTulip(Offset(w * 0.82f, h * 0.92f - sway * 0.6f), h * 0.038f, TulipPink)
        drawDaisy(Offset(w * 0.90f, h * 0.95f), h * 0.020f)
        drawTuft(Offset(w * 0.96f, h * 0.94f), h * 0.026f)

        // ---- LADYBUG ----
        // Slow crawl across the bottom-middle of the screen.
        val bugT = phase % 1f
        val bugX = w * (0.20f + bugT * 0.30f)
        val bugY = h * 0.97f - sin(bugT * 8 * PI).toFloat() * h * 0.002f
        drawLadybug(Offset(bugX, bugY), h * 0.010f)
    }
}

// ---------------------------------------------------------------------------
// Drawing helpers — pure DrawScope functions, no state.
// ---------------------------------------------------------------------------

private fun DrawScope.cloudAt(cx: Float, cy: Float, scale: Float) {
    drawOval(SpringCloudFill, Offset(cx - scale * 1.4f, cy - scale * 0.5f), Size(scale * 1.6f, scale * 1.0f))
    drawOval(SpringCloudFill, Offset(cx - scale * 0.6f, cy - scale * 0.9f), Size(scale * 2.0f, scale * 1.4f))
    drawOval(SpringCloudFill, Offset(cx + scale * 0.4f, cy - scale * 0.6f), Size(scale * 1.6f, scale * 1.1f))
    drawOval(SpringCloudFill, Offset(cx - scale * 1.0f, cy - scale * 0.1f), Size(scale * 3.0f, scale * 0.8f))
}

private fun DrawScope.drawCherryBranch(base: Offset, scale: Float) {
    // Main branch — tapered curve from base into the canvas.
    val mainEnd = Offset(base.x + scale * 0.85f, base.y + scale * 0.50f)
    val branchPath = Path().apply {
        moveTo(base.x, base.y)
        // Slight curve down-right
        quadraticBezierTo(
            base.x + scale * 0.40f, base.y + scale * 0.15f,
            mainEnd.x, mainEnd.y
        )
    }
    drawPath(branchPath, color = BranchDark, style = Stroke(width = scale * 0.06f, cap = StrokeCap.Round))
    drawPath(branchPath, color = BranchBrown, style = Stroke(width = scale * 0.035f, cap = StrokeCap.Round))

    // Two side twigs
    val twig1Start = Offset(base.x + scale * 0.30f, base.y + scale * 0.20f)
    val twig1End = Offset(base.x + scale * 0.55f, base.y + scale * 0.55f)
    drawLine(BranchBrown, twig1Start, twig1End, scale * 0.025f, StrokeCap.Round)

    val twig2Start = Offset(base.x + scale * 0.55f, base.y + scale * 0.32f)
    val twig2End = Offset(base.x + scale * 0.92f, base.y + scale * 0.30f)
    drawLine(BranchBrown, twig2Start, twig2End, scale * 0.022f, StrokeCap.Round)

    // Blossom clusters dotted along branch + twigs.
    drawBlossom(Offset(base.x + scale * 0.20f, base.y + scale * 0.10f), scale * 0.07f)
    drawBlossom(Offset(base.x + scale * 0.40f, base.y + scale * 0.25f), scale * 0.06f)
    drawBlossom(twig1End, scale * 0.07f)
    drawBlossom(Offset(base.x + scale * 0.75f, base.y + scale * 0.42f), scale * 0.065f)
    drawBlossom(mainEnd, scale * 0.075f)
    drawBlossom(twig2End, scale * 0.06f)
    drawBlossom(Offset(base.x + scale * 0.80f, base.y + scale * 0.28f), scale * 0.055f)
}

private fun DrawScope.drawBlossom(center: Offset, scale: Float) {
    // 5 pink petals around a yellow center.
    for (i in 0..4) {
        val ang = (i * 72.0) * PI / 180.0
        val px = center.x + cos(ang).toFloat() * scale * 0.6f
        val py = center.y + sin(ang).toFloat() * scale * 0.6f
        drawCircle(BlossomLight, scale * 0.50f, Offset(px, py))
        drawCircle(BlossomPink.copy(alpha = 0.7f), scale * 0.42f, Offset(px, py))
    }
    drawCircle(BlossomCenter, scale * 0.30f, center)
}

private fun DrawScope.drawPetal(center: Offset, scale: Float, rotDeg: Float) {
    val ang = rotDeg * PI.toFloat() / 180f
    val cosA = cos(ang)
    val sinA = sin(ang)
    // Tear-drop shape: one rounded oval, slightly tilted.
    val w = scale
    val h = scale * 0.55f
    // Offsets for ellipse approximation
    drawOval(
        color = BlossomPink.copy(alpha = 0.85f),
        topLeft = Offset(
            center.x - w * 0.5f * cosA - h * 0.5f * (-sinA),
            center.y - w * 0.5f * sinA - h * 0.5f * cosA
        ),
        size = Size(w, h)
    )
    drawOval(
        color = BlossomLight.copy(alpha = 0.8f),
        topLeft = Offset(
            center.x - w * 0.35f * cosA - h * 0.35f * (-sinA),
            center.y - w * 0.35f * sinA - h * 0.35f * cosA
        ),
        size = Size(w * 0.7f, h * 0.7f)
    )
}

private fun DrawScope.drawBird(center: Offset, scale: Float, wingPhase: Float) {
    // Classic "V" bird silhouette — two curved strokes meeting at a point.
    val flap = sin(wingPhase).toFloat() * 0.3f + 0.7f   // 0.4..1.0
    val span = scale * 4f * flap
    val rise = scale * 1.2f * flap
    drawLine(
        BirdSilhouette,
        start = Offset(center.x - span, center.y + rise),
        end = center,
        strokeWidth = scale * 0.35f,
        cap = StrokeCap.Round
    )
    drawLine(
        BirdSilhouette,
        start = Offset(center.x + span, center.y + rise),
        end = center,
        strokeWidth = scale * 0.35f,
        cap = StrokeCap.Round
    )
}

private fun DrawScope.drawTuft(base: Offset, scale: Float) {
    // 5 blades fanning upward from base.
    for (i in -2..2) {
        val off = i * scale * 0.18f
        val tipX = base.x + off + (i.toFloat() * scale * 0.08f)
        val tipY = base.y - scale * (1.0f - kotlin.math.abs(i) * 0.12f)
        drawLine(
            GrassDeep,
            start = base,
            end = Offset(tipX, tipY),
            strokeWidth = scale * 0.10f,
            cap = StrokeCap.Round
        )
    }
}

private fun DrawScope.drawTulip(base: Offset, scale: Float, petalColor: Color) {
    // Stem up from base
    val stemTopY = base.y - scale * 1.5f
    drawLine(
        GrassDeep,
        start = base,
        end = Offset(base.x, stemTopY),
        strokeWidth = scale * 0.10f,
        cap = StrokeCap.Round
    )
    // Two leaves
    drawOval(
        GrassDeep,
        topLeft = Offset(base.x - scale * 0.35f, base.y - scale * 0.9f),
        size = Size(scale * 0.35f, scale * 0.7f)
    )
    drawOval(
        GrassDeep,
        topLeft = Offset(base.x + scale * 0.05f, base.y - scale * 0.75f),
        size = Size(scale * 0.32f, scale * 0.65f)
    )
    // Cup-shape petals — three rounded rects bundled
    drawOval(petalColor, topLeft = Offset(base.x - scale * 0.40f, stemTopY - scale * 0.30f), size = Size(scale * 0.40f, scale * 0.55f))
    drawOval(petalColor.copy(alpha = 0.92f), topLeft = Offset(base.x - scale * 0.05f, stemTopY - scale * 0.35f), size = Size(scale * 0.45f, scale * 0.6f))
    drawOval(petalColor, topLeft = Offset(base.x - scale * 0.20f, stemTopY - scale * 0.42f), size = Size(scale * 0.40f, scale * 0.55f))
}

private fun DrawScope.drawDaisy(base: Offset, scale: Float) {
    val stemTopY = base.y - scale * 1.4f
    drawLine(
        GrassDeep,
        start = base,
        end = Offset(base.x, stemTopY),
        strokeWidth = scale * 0.10f,
        cap = StrokeCap.Round
    )
    // 6 white petals around yellow center
    for (i in 0..5) {
        val ang = (i * 60.0) * PI / 180.0
        val px = base.x + cos(ang).toFloat() * scale * 0.42f
        val py = stemTopY + sin(ang).toFloat() * scale * 0.42f
        drawOval(
            DaisyWhite,
            topLeft = Offset(px - scale * 0.22f, py - scale * 0.15f),
            size = Size(scale * 0.45f, scale * 0.30f)
        )
    }
    drawCircle(BlossomCenter, scale * 0.30f, Offset(base.x, stemTopY))
}

private fun DrawScope.drawLadybug(center: Offset, scale: Float) {
    // Black head + red dome body + spots
    drawCircle(BirdSilhouette, scale * 0.6f, Offset(center.x - scale * 0.4f, center.y))
    drawCircle(LadybugRed, scale * 0.9f, Offset(center.x + scale * 0.15f, center.y))
    drawLine(
        BirdSilhouette,
        start = Offset(center.x - scale * 0.05f, center.y - scale * 0.85f),
        end = Offset(center.x - scale * 0.05f, center.y + scale * 0.85f),
        strokeWidth = scale * 0.15f
    )
    // 4 spots
    drawCircle(BirdSilhouette, scale * 0.14f, Offset(center.x + scale * 0.05f, center.y - scale * 0.30f))
    drawCircle(BirdSilhouette, scale * 0.14f, Offset(center.x + scale * 0.40f, center.y - scale * 0.10f))
    drawCircle(BirdSilhouette, scale * 0.14f, Offset(center.x + scale * 0.10f, center.y + scale * 0.30f))
    drawCircle(BirdSilhouette, scale * 0.14f, Offset(center.x + scale * 0.50f, center.y + scale * 0.20f))
}
