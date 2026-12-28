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
 * WINTER SCENE (main-screen scenery)
 *
 *   WinterBackdrop  → behind the bot
 *     - Cool dusk-blue gradient sky with pale horizon
 *     - Full moon in upper-right (replaces summer's sun)
 *     - Twinkling stars scattered across the sky
 *     - 2 stretched winter clouds drifting slowly
 *     - Snowy hill silhouettes at the horizon
 *     - Falling snowflakes continuously (3 sizes, parallax depth)
 *     - A snow-covered pine tree in the upper-left
 *
 *   WinterForeground → in front of bot's feet
 *     - Snow ground with subtle blue gradient
 *     - Soft snowdrifts (rolling curve at the top edge)
 *     - A small snowman in the bottom-left corner
 *     - A pine sapling on the right with snow caps
 *     - Tiny footprint trail in the snow
 *
 * Mood: quiet snowy evening — calm, hushed, twilight.
 * Moon stays pale-white regardless of the user's bot theme.
 *
 * REWORK (this pass): the upper-left pine was both too BIG (it filled a
 * third of the sky) and too DARK (near-black evergreen on a dark dusk sky
 * read as a vague blob). It is now:
 *   - smaller (≈0.34h instead of 0.50h) and pulled in a touch so it reads
 *     as a tree in the mid-distance, not a wall;
 *   - lighter (a two-tone frosted evergreen) with a cool moon-lit RIM down
 *     its left edge so it separates cleanly from the sky;
 *   - crisper snow caps (fully opaque, a bit chunkier) so the eye locks
 *     onto it immediately.
 * ============================================================ */

private val WinterSkyTop      = Color(0xFF1B2540)   // deep dusk blue
private val WinterSkyMid      = Color(0xFF3A4D72)   // dusty indigo
private val WinterSkyHorizon  = Color(0xFFB6C8DC)   // pale ice-blue
private val MoonCore          = Color(0xFFFFF6E0)
private val MoonHalo          = Color(0xFFE0E8FF)
private val MoonShade         = Color(0xFFE8DBB8)   // for soft crater spots
private val StarColor         = Color(0xFFFFF6E0)
private val WinterCloudFill   = Color(0xFFB8C5DB)
private val HillFar           = Color(0xFFC8D5E5)
private val HillNear          = Color(0xFFA8B8CC)
private val PineFill          = Color(0xFF3C5E48)   // frosted evergreen (was 0xFF2C4A38 — too dark)
private val PineFillLight     = Color(0xFF4E7459)   // sunlit/right-side tone for two-tone depth
private val PineRim           = Color(0xFFAFC6D8)   // cool moon-lit rim down the left edge
private val PineSnow          = Color(0xFFF4F8FF)
private val PineTrunk         = Color(0xFF2A1F14)
private val SnowGroundTop     = Color(0xFFEDF2FA)
private val SnowGroundBottom  = Color(0xFFB6C9DE)
private val SnowShade         = Color(0xFF8BA4C0)
private val SnowFlake         = Color(0xFFFCFEFF)
private val SnowmanBody       = Color(0xFFFAFCFF)
private val SnowmanShade      = Color(0xFFBCCBE0)
private val SnowmanCoal       = Color(0xFF1A1A1A)
private val SnowmanCarrot     = Color(0xFFFF8C3D)
private val SnowmanScarf      = Color(0xFFE73838)

@Composable
internal fun WinterBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "winterBackdrop")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(36_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )
    val snowPhase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(14_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "snowPhase"
    )
    val starPhase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(8_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "starPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SKY (extends to bottom — see Spring backdrop comment) ----
        val horizonY = h * 0.78f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(WinterSkyTop, WinterSkyMid, WinterSkyHorizon, SnowGroundTop),
                startY = 0f,
                endY = h
            ),
            size = Size(w, h)
        )

        // ---- STARS (twinkling) ----
        // Hand-placed positions across upper 60% of the sky, each on its own
        // brightness phase derived from index.
        val starSeeds = listOf(
            Triple(0.05f, 0.08f, 0.6f),
            Triple(0.12f, 0.15f, 0.4f),
            Triple(0.20f, 0.04f, 0.7f),
            Triple(0.28f, 0.20f, 0.5f),
            Triple(0.35f, 0.10f, 0.8f),
            Triple(0.45f, 0.18f, 0.5f),
            Triple(0.55f, 0.05f, 0.7f),
            Triple(0.62f, 0.12f, 0.4f),
            Triple(0.70f, 0.22f, 0.6f),
            Triple(0.88f, 0.08f, 0.5f),
            Triple(0.94f, 0.18f, 0.7f),
            Triple(0.50f, 0.28f, 0.4f),
        )
        for ((i, s) in starSeeds.withIndex()) {
            val (sx, sy, sz) = s
            val twinkle = (starPhase + i * 0.13f) % 1f
            val alpha = 0.30f + 0.60f * twinkle * sz
            drawCircle(
                StarColor.copy(alpha = alpha),
                radius = h * (0.0025f + sz * 0.0020f),
                center = Offset(w * sx, h * sy)
            )
        }

        // ---- MOON (upper-right) ----
        val moonC = Offset(w * 0.82f, h * 0.16f)
        val moonR = h * 0.055f
        drawCircle(MoonHalo.copy(alpha = 0.30f), moonR * 2.6f, moonC)
        drawCircle(MoonHalo.copy(alpha = 0.55f), moonR * 1.7f, moonC)
        drawCircle(MoonCore, moonR, moonC)
        // Soft crater spots — slight shading on the moon's surface.
        drawCircle(MoonShade.copy(alpha = 0.5f), moonR * 0.20f, Offset(moonC.x - moonR * 0.3f, moonC.y + moonR * 0.1f))
        drawCircle(MoonShade.copy(alpha = 0.4f), moonR * 0.15f, Offset(moonC.x + moonR * 0.2f, moonC.y - moonR * 0.25f))
        drawCircle(MoonShade.copy(alpha = 0.35f), moonR * 0.12f, Offset(moonC.x + moonR * 0.15f, moonC.y + moonR * 0.35f))

        // ---- DISTANT SNOWY HILLS ----
        val farHillPath = Path().apply {
            moveTo(0f, h * 0.72f)
            quadraticBezierTo(w * 0.25f, h * 0.66f, w * 0.50f, h * 0.71f)
            quadraticBezierTo(w * 0.75f, h * 0.76f, w, h * 0.69f)
            lineTo(w, horizonY)
            lineTo(0f, horizonY)
            close()
        }
        drawPath(farHillPath, HillFar.copy(alpha = 0.85f))

        val nearHillPath = Path().apply {
            moveTo(0f, h * 0.76f)
            quadraticBezierTo(w * 0.35f, h * 0.72f, w * 0.65f, h * 0.74f)
            quadraticBezierTo(w * 0.85f, h * 0.76f, w, h * 0.73f)
            lineTo(w, horizonY)
            lineTo(0f, horizonY)
            close()
        }
        drawPath(nearHillPath, HillNear)

        // ---- WINTER CLOUDS ----
        // Wispy, stretched, paler than the warm-season clouds.
        val pad = w * 0.20f
        wispyCloud(
            ((phase * 0.35f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.30f,
            scale = h * 0.045f
        )
        wispyCloud(
            ((phase * 0.5f + 0.5f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.40f,
            scale = h * 0.055f
        )

        // ---- SNOWY PINE TREE (upper-left) ----
        // Smaller + lighter + rim-lit than before so it reads clearly against
        // the dusk sky instead of blending into a dark blob. Sits with its
        // base around the near-hill line so it feels planted in the snow.
        drawSnowyPine(Offset(w * 0.13f, h * 0.70f), h * 0.34f)

        // ---- FALLING SNOW (3 layers for parallax depth) ----
        // Far layer: tiny, faint, slowest
        for (i in 0 until 15) {
            val t = (snowPhase + i * 0.067f) % 1f
            val sway = sin((t + i * 0.20f) * 2 * PI).toFloat() * w * 0.02f
            val x = w * (0.04f + (i * 0.067f)) + sway
            val y = -h * 0.02f + t * (horizonY + h * 0.05f)
            drawCircle(SnowFlake.copy(alpha = 0.4f), h * 0.003f, Offset(x, y))
        }
        // Mid layer: medium, slightly faster
        for (i in 0 until 10) {
            val t = (snowPhase * 1.4f + i * 0.10f) % 1f
            val sway = sin((t + i * 0.30f) * 2 * PI).toFloat() * w * 0.035f
            val x = w * (0.08f + (i * 0.09f)) + sway
            val y = -h * 0.03f + t * (horizonY + h * 0.05f)
            drawCircle(SnowFlake.copy(alpha = 0.7f), h * 0.005f, Offset(x, y))
        }
        // Near layer: chunky, fastest, fully opaque
        for (i in 0 until 6) {
            val t = (snowPhase * 1.8f + i * 0.16f) % 1f
            val sway = sin((t + i * 0.50f) * 2 * PI).toFloat() * w * 0.05f
            val x = w * (0.12f + (i * 0.15f)) + sway
            val y = -h * 0.04f + t * (horizonY + h * 0.10f)
            drawFlake(Offset(x, y), h * 0.012f)
        }
    }
}

@Composable
internal fun WinterForeground(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "winterForeground")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(22_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "fgPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SNOW GROUND ----
        val groundTopY = h * 0.78f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(SnowGroundTop, SnowGroundBottom),
                startY = groundTopY,
                endY = h
            ),
            topLeft = Offset(0f, groundTopY),
            size = Size(w, h - groundTopY)
        )

        // ---- SNOWDRIFT TOP EDGE ----
        // Wavy line where snow meets the sky — gives the ground a soft pillowy
        // outline rather than a flat horizon.
        val driftPath = Path().apply {
            moveTo(0f, groundTopY)
            var x = 0f
            while (x <= w) {
                val y = groundTopY + sin((x / w * 4f) + 0.5f).toFloat() * h * 0.012f -
                        sin((x / w * 2f) * 2f).toFloat() * h * 0.008f
                lineTo(x, y)
                x += w * 0.02f
            }
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        drawPath(driftPath, SnowGroundTop)

        // Subtle blue shade just below the snowdrift edge.
        drawPath(
            driftPath,
            color = SnowShade.copy(alpha = 0.20f),
            style = Stroke(width = h * 0.005f)
        )

        // ---- FOOTPRINT TRAIL ----
        // 4 pairs of small dimples in the snow leading toward the bot.
        val footY = h * 0.94f
        for (i in 0 until 4) {
            val baseX = w * (0.72f - i * 0.07f)
            val sideJitter = (i % 2) * (h * 0.010f) - h * 0.005f
            drawOval(
                SnowShade.copy(alpha = 0.55f),
                topLeft = Offset(baseX - h * 0.010f, footY + sideJitter),
                size = Size(h * 0.020f, h * 0.012f)
            )
            drawOval(
                SnowShade.copy(alpha = 0.55f),
                topLeft = Offset(baseX - h * 0.022f, footY + sideJitter + h * 0.018f),
                size = Size(h * 0.020f, h * 0.012f)
            )
        }

        // ---- SNOWMAN (bottom-left, gentle bob) ----
        val bob = sin(phase * 2 * PI).toFloat() * h * 0.003f
        drawSnowman(Offset(w * 0.10f, h * 0.97f + bob), h * 0.045f)

        // ---- PINE SAPLING (right edge, snow-capped) ----
        drawSmallPine(Offset(w * 0.92f, h * 0.95f), h * 0.080f)
    }
}

// ---------------------------------------------------------------------------
// Drawing helpers
// ---------------------------------------------------------------------------

private fun DrawScope.wispyCloud(cx: Float, cy: Float, scale: Float) {
    drawOval(
        WinterCloudFill.copy(alpha = 0.55f),
        topLeft = Offset(cx - scale * 2.5f, cy - scale * 0.4f),
        size = Size(scale * 5f, scale * 0.8f)
    )
    drawOval(
        WinterCloudFill.copy(alpha = 0.35f),
        topLeft = Offset(cx - scale * 1.5f, cy - scale * 0.7f),
        size = Size(scale * 3f, scale * 0.9f)
    )
}

/**
 * Snow-covered conifer: stacked triangle tiers, frosted two-tone fill, a cool
 * moon-lit rim down the left edge of each tier, and a crisp snow cap on top of
 * every tier. `base` is the trunk's ground point; `scale` is the overall tree
 * height factor.
 */
private fun DrawScope.drawSnowyPine(base: Offset, scale: Float) {
    val trunkW = scale * 0.08f
    val trunkH = scale * 0.18f
    // Trunk
    drawRect(
        PineTrunk,
        topLeft = Offset(base.x - trunkW / 2f, base.y - trunkH),
        size = Size(trunkW, trunkH)
    )

    // 4 stacked triangle "tiers" — each smaller than the one below.
    // Triple = (y-offset, half-width, height) as fractions of scale.
    val tiers = listOf(
        Triple(0.00f, 0.42f, 0.52f),
        Triple(0.28f, 0.34f, 0.42f),
        Triple(0.52f, 0.26f, 0.33f),
        Triple(0.74f, 0.17f, 0.24f),
    )
    for ((yOff, halfW, hh) in tiers) {
        val cy = base.y - trunkH - yOff * scale
        val apexY = cy - hh * scale
        // Base evergreen triangle
        val triPath = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x - halfW * scale, cy)
            lineTo(base.x + halfW * scale, cy)
            close()
        }
        drawPath(triPath, PineFill)
        // Right-half lighter tone — fakes a soft directional light so the
        // form reads as a cone, not a flat triangle.
        val rightHalf = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x + halfW * scale, cy)
            lineTo(base.x, cy)
            close()
        }
        drawPath(rightHalf, PineFillLight.copy(alpha = 0.65f))
        // Cool moon-lit RIM down the left slope — this is what lifts the tree
        // off the dark sky.
        drawLine(
            PineRim.copy(alpha = 0.85f),
            start = Offset(base.x, apexY),
            end = Offset(base.x - halfW * scale, cy),
            strokeWidth = scale * 0.035f,
            cap = StrokeCap.Round
        )
        // Crisp snow cap on the upper portion of each tier.
        val snowCap = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x - halfW * scale * 0.62f, cy - hh * scale * 0.40f)
            quadraticBezierTo(
                base.x, cy - hh * scale * 0.28f,
                base.x + halfW * scale * 0.62f, cy - hh * scale * 0.40f
            )
            close()
        }
        drawPath(snowCap, PineSnow)
        // Tiny snow dollops sitting on the tier's outer tips.
        drawCircle(PineSnow, scale * 0.030f, Offset(base.x - halfW * scale * 0.92f, cy - scale * 0.005f))
        drawCircle(PineSnow, scale * 0.030f, Offset(base.x + halfW * scale * 0.92f, cy - scale * 0.005f))
    }
}

private fun DrawScope.drawFlake(center: Offset, scale: Float) {
    // 6-armed flake — three thin crossing lines + a center dot.
    for (i in 0..2) {
        val ang = (i * 60.0) * PI / 180.0
        val dx = cos(ang).toFloat() * scale
        val dy = sin(ang).toFloat() * scale
        drawLine(
            SnowFlake,
            start = Offset(center.x - dx, center.y - dy),
            end = Offset(center.x + dx, center.y + dy),
            strokeWidth = scale * 0.15f,
            cap = StrokeCap.Round
        )
    }
    drawCircle(SnowFlake, scale * 0.20f, center)
}

private fun DrawScope.drawSnowman(base: Offset, scale: Float) {
    // Three stacked snowballs (base, mid, head). Coal eyes, carrot nose,
    // red scarf. Base is the floor anchor (bottom of bottom ball).
    val baseR = scale
    val midR = scale * 0.78f
    val headR = scale * 0.58f

    val baseC = Offset(base.x, base.y - baseR)
    val midC = Offset(base.x, baseC.y - baseR * 0.7f - midR * 0.7f)
    val headC = Offset(base.x, midC.y - midR * 0.6f - headR * 0.6f)

    // Bodies (slight shade on the bottom of each ball for depth)
    drawCircle(SnowmanBody, baseR, baseC)
    drawCircle(SnowmanShade.copy(alpha = 0.5f), baseR * 0.85f, Offset(baseC.x, baseC.y + baseR * 0.15f))
    drawCircle(SnowmanBody, midR, midC)
    drawCircle(SnowmanShade.copy(alpha = 0.5f), midR * 0.85f, Offset(midC.x, midC.y + midR * 0.15f))
    drawCircle(SnowmanBody, headR, headC)

    // Scarf — a band across the neck (between head and middle ball)
    val scarfY = (headC.y + midC.y) / 2f
    drawRect(
        SnowmanScarf,
        topLeft = Offset(headC.x - headR, scarfY),
        size = Size(headR * 2f, scale * 0.22f)
    )
    // Scarf tail trailing left
    drawRect(
        SnowmanScarf,
        topLeft = Offset(headC.x - headR - scale * 0.08f, scarfY + scale * 0.15f),
        size = Size(scale * 0.20f, scale * 0.35f)
    )

    // Coal eyes
    drawCircle(SnowmanCoal, headR * 0.14f, Offset(headC.x - headR * 0.30f, headC.y - headR * 0.15f))
    drawCircle(SnowmanCoal, headR * 0.14f, Offset(headC.x + headR * 0.30f, headC.y - headR * 0.15f))

    // Carrot nose — pointy triangle to the right
    val noseTri = Path().apply {
        moveTo(headC.x, headC.y - headR * 0.05f)
        lineTo(headC.x + headR * 0.55f, headC.y + headR * 0.05f)
        lineTo(headC.x, headC.y + headR * 0.10f)
        close()
    }
    drawPath(noseTri, SnowmanCarrot)

    // Smile — small arc of three dots
    drawCircle(SnowmanCoal, headR * 0.06f, Offset(headC.x - headR * 0.15f, headC.y + headR * 0.30f))
    drawCircle(SnowmanCoal, headR * 0.06f, Offset(headC.x, headC.y + headR * 0.35f))
    drawCircle(SnowmanCoal, headR * 0.06f, Offset(headC.x + headR * 0.15f, headC.y + headR * 0.30f))

    // Buttons on the middle ball
    drawCircle(SnowmanCoal, midR * 0.10f, Offset(midC.x, midC.y - midR * 0.30f))
    drawCircle(SnowmanCoal, midR * 0.10f, Offset(midC.x, midC.y))
    drawCircle(SnowmanCoal, midR * 0.10f, Offset(midC.x, midC.y + midR * 0.30f))

    // Twig arms — two angled lines from the middle ball
    drawLine(
        PineTrunk,
        start = Offset(midC.x - midR * 0.85f, midC.y - midR * 0.10f),
        end = Offset(midC.x - midR * 1.55f, midC.y - midR * 0.50f),
        strokeWidth = scale * 0.10f,
        cap = StrokeCap.Round
    )
    drawLine(
        PineTrunk,
        start = Offset(midC.x + midR * 0.85f, midC.y - midR * 0.10f),
        end = Offset(midC.x + midR * 1.55f, midC.y - midR * 0.50f),
        strokeWidth = scale * 0.10f,
        cap = StrokeCap.Round
    )
    // Tiny twig branches
    drawLine(
        PineTrunk,
        start = Offset(midC.x - midR * 1.30f, midC.y - midR * 0.36f),
        end = Offset(midC.x - midR * 1.45f, midC.y - midR * 0.60f),
        strokeWidth = scale * 0.06f,
        cap = StrokeCap.Round
    )
    drawLine(
        PineTrunk,
        start = Offset(midC.x + midR * 1.30f, midC.y - midR * 0.36f),
        end = Offset(midC.x + midR * 1.45f, midC.y - midR * 0.60f),
        strokeWidth = scale * 0.06f,
        cap = StrokeCap.Round
    )
}

private fun DrawScope.drawSmallPine(base: Offset, scale: Float) {
    // Small pine sapling at ground level. Trunk + 3 small triangle tiers
    // with snow caps. Matches the backdrop pine's frosted look at small size.
    val trunkW = scale * 0.10f
    val trunkH = scale * 0.18f
    drawRect(
        PineTrunk,
        topLeft = Offset(base.x - trunkW / 2f, base.y - trunkH),
        size = Size(trunkW, trunkH)
    )
    val tiers = listOf(
        Triple(0.0f, 0.50f, 0.50f),
        Triple(0.30f, 0.38f, 0.40f),
        Triple(0.58f, 0.25f, 0.32f),
    )
    for ((yOff, halfW, hh) in tiers) {
        val cy = base.y - trunkH - yOff * scale
        val apexY = cy - hh * scale
        val triPath = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x - halfW * scale, cy)
            lineTo(base.x + halfW * scale, cy)
            close()
        }
        drawPath(triPath, PineFill)
        val rightHalf = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x + halfW * scale, cy)
            lineTo(base.x, cy)
            close()
        }
        drawPath(rightHalf, PineFillLight.copy(alpha = 0.6f))
        val snowCap = Path().apply {
            moveTo(base.x, apexY)
            lineTo(base.x - halfW * scale * 0.6f, cy - hh * scale * 0.4f)
            quadraticBezierTo(
                base.x, cy - hh * scale * 0.28f,
                base.x + halfW * scale * 0.6f, cy - hh * scale * 0.4f
            )
            close()
        }
        drawPath(snowCap, PineSnow)
    }
}
