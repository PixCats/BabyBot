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
 * HALLOWEEN EVENT SCENE  (replaces the season scene Oct 28 – Nov 3)
 *
 * Vibe: spooky-but-friendly night — combines all three moods:
 *   • spooky night  → harvest moon, stars, flitting bats, low fog
 *   • haunted graveyard → gnarled bare tree, leaning tombstones
 *   • friendly       → smiling jack-o'-lanterns + a cute little ghost
 *
 *   HalloweenBackdrop → behind the bot
 *     - Deep purple night sky, big harvest moon, faint stars
 *     - A gnarled bare tree silhouette on the left
 *     - 3 bats flapping across on looping paths
 *     - Two drifting fog bands low on the horizon
 *
 *   HalloweenForeground → in front of the bot's feet
 *     - Dark ground
 *     - Two leaning tombstones
 *     - A row of glowing jack-o'-lanterns (flickering carved faces)
 *     - A cute floating ghost that bobs + fades
 *     - A couple of wrapped candies in the grass
 *
 * Colours are fixed — independent of the user's bot theme.
 * ============================================================ */

private val HwSkyTop     = Color(0xFF180C28)
private val HwSkyMid     = Color(0xFF2C1644)
private val HwSkyLow     = Color(0xFF4A2550)
private val HwGroundTop  = Color(0xFF241A33)
private val HwGroundBot  = Color(0xFF120C1C)
private val HwMoonCore   = Color(0xFFFFC869)
private val HwMoonHalo   = Color(0xFFFF9E3D)
private val HwStar       = Color(0xFFFFE6B8)
private val HwBat        = Color(0xFF120B18)
private val HwTree       = Color(0xFF0E0916)
private val HwTreeRim    = Color(0xFF3A2A4A)
private val HwFog        = Color(0xFF7C6A8C)
private val PumpkinBody  = Color(0xFFFF891C)
private val PumpkinShade = Color(0xFFD6640E)
private val PumpkinStem  = Color(0xFF4F6B2D)
private val PumpkinGlow  = Color(0xFFFFE08A)
private val PumpkinFace  = Color(0xFF20140A)
private val TombStone    = Color(0xFF8C8798)
private val TombShade    = Color(0xFF5E5A6B)
private val GhostBody    = Color(0xFFF4F2FA)
private val GhostEye     = Color(0xFF2A2336)
private val CandyOrange  = Color(0xFFFF8A1E)
private val CandyPurple  = Color(0xFF9A55D8)

@Composable
internal fun HalloweenBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "hwBackdrop")
    val drift by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(30_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "drift"
    )
    val flap by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "flap"
    )
    val twinkle by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(3_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "twinkle"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val horizonY = h * 0.78f

        // ---- SKY ----
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(HwSkyTop, HwSkyMid, HwSkyLow, HwGroundTop),
                startY = 0f, endY = h
            ),
            size = Size(w, h)
        )

        // ---- HARVEST MOON (upper-right, large) ----
        val moonC = Offset(w * 0.80f, h * 0.18f)
        val moonR = h * 0.075f
        drawCircle(HwMoonHalo.copy(alpha = 0.25f), moonR * 2.4f, moonC)
        drawCircle(HwMoonHalo.copy(alpha = 0.45f), moonR * 1.6f, moonC)
        drawCircle(HwMoonCore, moonR, moonC)
        // a couple of soft craters
        drawCircle(PumpkinShade.copy(alpha = 0.22f), moonR * 0.22f, Offset(moonC.x - moonR * 0.3f, moonC.y))
        drawCircle(PumpkinShade.copy(alpha = 0.18f), moonR * 0.16f, Offset(moonC.x + moonR * 0.25f, moonC.y + moonR * 0.3f))

        // ---- STARS ----
        val starSeeds = listOf(
            0.10f to 0.12f, 0.22f to 0.24f, 0.34f to 0.08f, 0.46f to 0.20f,
            0.58f to 0.30f, 0.66f to 0.10f, 0.92f to 0.30f, 0.96f to 0.14f,
        )
        for ((i, s) in starSeeds.withIndex()) {
            val (sx, sy) = s
            val a = 0.25f + 0.55f * ((twinkle + i * 0.2f) % 1f)
            drawCircle(HwStar.copy(alpha = a), h * 0.0025f, Offset(w * sx, h * sy))
        }

        // ---- GNARLED BARE TREE (left) ----
        drawGnarledTree(Offset(w * 0.10f, horizonY + h * 0.02f), h * 0.5f)

        // ---- BATS (flit across on looping paths) ----
        for (i in 0 until 3) {
            val t = (drift * (1.0f + i * 0.3f) + i * 0.33f) % 1f
            val bx = w * (1.1f - t * 1.2f)
            val by = h * (0.16f + 0.12f * sin((t * 2 + i) * 2 * PI).toFloat()) + h * i * 0.04f
            drawBat(Offset(bx, by), h * (0.018f - i * 0.003f), flap + i * 0.3f)
        }

        // ---- FOG BANDS (low, drifting) ----
        drawFogBand(((drift * 0.6f) % 1f), h * 0.70f, w, h, alpha = 0.18f)
        drawFogBand(((drift * 0.9f + 0.5f) % 1f), h * 0.74f, w, h, alpha = 0.14f)
    }
}

@Composable
internal fun HalloweenForeground(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "hwForeground")
    val bob by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(4_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "bob"
    )
    val flicker by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1_400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "flicker"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val groundTopY = h * 0.80f

        // ---- GROUND ----
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(HwGroundTop, HwGroundBot),
                startY = groundTopY, endY = h
            ),
            topLeft = Offset(0f, groundTopY), size = Size(w, h - groundTopY)
        )
        // soft mound top edge
        val edge = Path().apply {
            moveTo(0f, groundTopY)
            var x = 0f
            while (x <= w) {
                lineTo(x, groundTopY + sin((x / w * 3f)).toFloat() * h * 0.01f); x += w * 0.02f
            }
            lineTo(w, h); lineTo(0f, h); close()
        }
        drawPath(edge, HwGroundTop)

        // ---- TOMBSTONES (leaning, in the back-left + right) ----
        drawTombstone(Offset(w * 0.30f, h * 0.90f), h * 0.10f, lean = -5f)
        drawTombstone(Offset(w * 0.70f, h * 0.905f), h * 0.085f, lean = 4f)

        // ---- CUTE GHOST (floats + bobs, gentle fade) ----
        // Off to the LEFT so it never sits in front of BabyBot's body.
        val gy = h * 0.60f - sin(bob * 2 * PI).toFloat() * h * 0.02f
        val gAlpha = 0.78f + 0.18f * sin(bob * 2 * PI).toFloat()
        drawGhost(Offset(w * 0.16f, gy), h * 0.050f, gAlpha)

        // ---- JACK-O'-LANTERNS (row, flickering glow) ----
        drawPumpkin(Offset(w * 0.12f, h * 0.975f), h * 0.058f, flicker)
        drawPumpkin(Offset(w * 0.255f, h * 0.985f), h * 0.046f, 1f - flicker)
        drawPumpkin(Offset(w * 0.88f, h * 0.975f), h * 0.056f, 1f - flicker * 0.7f)

        // ---- WRAPPED CANDIES ----
        drawCandy(Offset(w * 0.42f, h * 0.975f), h * 0.018f, CandyOrange)
        drawCandy(Offset(w * 0.61f, h * 0.985f), h * 0.016f, CandyPurple)
    }
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

private fun DrawScope.drawGnarledTree(base: Offset, scale: Float) {
    val trunkTop = Offset(base.x + scale * 0.10f, base.y - scale * 0.55f)
    // trunk (tapered)
    val trunk = Path().apply {
        moveTo(base.x - scale * 0.07f, base.y)
        lineTo(trunkTop.x - scale * 0.03f, trunkTop.y)
        lineTo(trunkTop.x + scale * 0.03f, trunkTop.y)
        lineTo(base.x + scale * 0.07f, base.y)
        close()
    }
    drawPath(trunk, HwTree)
    drawLine(HwTreeRim, base, trunkTop, strokeWidth = scale * 0.012f, cap = StrokeCap.Round)

    // gnarled branches
    fun branch(from: Offset, to: Offset, wdt: Float) {
        drawLine(HwTree, from, to, strokeWidth = wdt, cap = StrokeCap.Round)
        drawLine(HwTreeRim.copy(alpha = 0.6f), from, to, strokeWidth = wdt * 0.3f, cap = StrokeCap.Round)
    }
    val b1 = Offset(base.x + scale * 0.42f, base.y - scale * 0.86f)
    val b2 = Offset(base.x - scale * 0.22f, base.y - scale * 0.92f)
    val b3 = Offset(base.x + scale * 0.18f, base.y - scale * 1.08f)
    branch(trunkTop, b1, scale * 0.05f)
    branch(trunkTop, b2, scale * 0.05f)
    branch(trunkTop, b3, scale * 0.045f)
    branch(b1, Offset(b1.x + scale * 0.22f, b1.y - scale * 0.12f), scale * 0.03f)
    branch(b1, Offset(b1.x + scale * 0.08f, b1.y - scale * 0.26f), scale * 0.028f)
    branch(b2, Offset(b2.x - scale * 0.18f, b2.y - scale * 0.16f), scale * 0.03f)
    branch(b3, Offset(b3.x + scale * 0.10f, b3.y - scale * 0.24f), scale * 0.026f)
    branch(b3, Offset(b3.x - scale * 0.12f, b3.y - scale * 0.20f), scale * 0.026f)
}

private fun DrawScope.drawBat(c: Offset, scale: Float, flapPhase: Float) {
    // Two wings whose tips rise/fall with the flap, plus a round body.
    val up = sin(flapPhase * 2 * PI).toFloat()
    val wing = scale * 2.2f
    val lift = scale * (0.8f + up * 0.9f)
    drawCircle(HwBat, scale * 0.5f, c)
    // ears
    drawCircle(HwBat, scale * 0.18f, Offset(c.x - scale * 0.25f, c.y - scale * 0.5f))
    drawCircle(HwBat, scale * 0.18f, Offset(c.x + scale * 0.25f, c.y - scale * 0.5f))
    val leftWing = Path().apply {
        moveTo(c.x, c.y)
        quadraticBezierTo(c.x - wing * 0.5f, c.y - lift, c.x - wing, c.y - lift * 0.3f)
        quadraticBezierTo(c.x - wing * 0.6f, c.y + scale * 0.2f, c.x - wing * 0.35f, c.y + scale * 0.1f)
        quadraticBezierTo(c.x - wing * 0.25f, c.y + scale * 0.3f, c.x, c.y + scale * 0.2f)
        close()
    }
    val rightWing = Path().apply {
        moveTo(c.x, c.y)
        quadraticBezierTo(c.x + wing * 0.5f, c.y - lift, c.x + wing, c.y - lift * 0.3f)
        quadraticBezierTo(c.x + wing * 0.6f, c.y + scale * 0.2f, c.x + wing * 0.35f, c.y + scale * 0.1f)
        quadraticBezierTo(c.x + wing * 0.25f, c.y + scale * 0.3f, c.x, c.y + scale * 0.2f)
        close()
    }
    drawPath(leftWing, HwBat)
    drawPath(rightWing, HwBat)
}

private fun DrawScope.drawFogBand(t: Float, y: Float, w: Float, h: Float, alpha: Float) {
    // A long row of overlapping translucent ovals scrolling sideways.
    val scroll = (t * 2f - 1f) * w * 0.3f
    for (i in -1..6) {
        val x = i * w * 0.22f + scroll
        drawOval(HwFog.copy(alpha = alpha), Offset(x, y), Size(w * 0.32f, h * 0.05f))
    }
}

private fun DrawScope.drawTombstone(base: Offset, scale: Float, lean: Float) {
    // base = bottom-centre. Rounded-top slab, slight lean, "RIP" bar.
    val wdt = scale * 1.2f
    val hgt = scale * 1.8f
    val leanRad = lean * PI.toFloat() / 180f
    val dx = sin(leanRad) * hgt
    val topC = Offset(base.x + dx, base.y - hgt)
    val path = Path().apply {
        moveTo(base.x - wdt / 2f, base.y)
        lineTo(topC.x - wdt / 2f, topC.y + wdt / 2f)
        quadraticBezierTo(topC.x - wdt / 2f, topC.y, topC.x, topC.y)
        quadraticBezierTo(topC.x + wdt / 2f, topC.y, topC.x + wdt / 2f, topC.y + wdt / 2f)
        lineTo(base.x + wdt / 2f, base.y)
        close()
    }
    drawPath(path, TombStone)
    // shade on the right
    drawLine(TombShade, Offset(base.x + wdt * 0.4f, base.y), Offset(topC.x + wdt * 0.4f, topC.y + wdt * 0.4f),
        strokeWidth = wdt * 0.12f)
    // engraved "RIP" — three little bars
    val cx = (base.x + topC.x) / 2f
    val cy = base.y - hgt * 0.55f
    for (i in 0..2) {
        drawLine(TombShade, Offset(cx - wdt * 0.18f, cy + i * scale * 0.18f),
            Offset(cx + wdt * 0.18f, cy + i * scale * 0.18f), strokeWidth = scale * 0.05f, cap = StrokeCap.Round)
    }
}

private fun DrawScope.drawGhost(c: Offset, scale: Float, alpha: Float) {
    val body = GhostBody.copy(alpha = alpha)
    // head + body dome
    drawCircle(body, scale, c)
    drawRect(body, topLeft = Offset(c.x - scale, c.y), size = Size(scale * 2f, scale * 1.1f))
    // wavy bottom (3 bumps)
    val baseY = c.y + scale * 1.1f
    val bumps = Path().apply {
        moveTo(c.x - scale, baseY)
        val n = 3
        for (i in 0 until n) {
            val x0 = c.x - scale + (2f * scale) * (i / n.toFloat())
            val x1 = c.x - scale + (2f * scale) * ((i + 1) / n.toFloat())
            quadraticBezierTo((x0 + x1) / 2f, baseY + scale * 0.5f, x1, baseY)
        }
        lineTo(c.x + scale, c.y)
        lineTo(c.x - scale, c.y)
        close()
    }
    drawPath(bumps, body)
    // arms (little nubs)
    drawCircle(body, scale * 0.4f, Offset(c.x - scale * 1.05f, c.y + scale * 0.5f))
    drawCircle(body, scale * 0.4f, Offset(c.x + scale * 1.05f, c.y + scale * 0.5f))
    // cute face
    drawCircle(GhostEye.copy(alpha = alpha), scale * 0.16f, Offset(c.x - scale * 0.34f, c.y - scale * 0.05f))
    drawCircle(GhostEye.copy(alpha = alpha), scale * 0.16f, Offset(c.x + scale * 0.34f, c.y - scale * 0.05f))
    drawOval(GhostEye.copy(alpha = alpha), Offset(c.x - scale * 0.16f, c.y + scale * 0.28f), Size(scale * 0.32f, scale * 0.4f))
    // rosy cheeks
    drawCircle(Color(0xFFFFB3C6).copy(alpha = alpha * 0.6f), scale * 0.13f, Offset(c.x - scale * 0.6f, c.y + scale * 0.25f))
    drawCircle(Color(0xFFFFB3C6).copy(alpha = alpha * 0.6f), scale * 0.13f, Offset(c.x + scale * 0.6f, c.y + scale * 0.25f))
}

private fun DrawScope.drawPumpkin(base: Offset, scale: Float, glow: Float) {
    // base = bottom-centre. Body = 3 stacked ovals (slices). Carved face glows.
    val wdt = scale * 2.6f
    val hgt = scale * 2.0f
    val cy = base.y - hgt / 2f
    // glow pool on the ground
    drawCircle(PumpkinGlow.copy(alpha = 0.12f + 0.10f * glow), scale * 2.0f, Offset(base.x, base.y - scale * 0.2f))
    // outer slices
    drawOval(PumpkinShade, Offset(base.x - wdt * 0.55f, cy - hgt * 0.5f), Size(wdt * 0.55f, hgt))
    drawOval(PumpkinShade, Offset(base.x, cy - hgt * 0.5f), Size(wdt * 0.55f, hgt))
    // middle slice (brightest)
    drawOval(PumpkinBody, Offset(base.x - wdt * 0.35f, cy - hgt * 0.5f), Size(wdt * 0.7f, hgt))
    // stem
    drawLine(PumpkinStem, Offset(base.x, cy - hgt * 0.5f), Offset(base.x - scale * 0.12f, cy - hgt * 0.5f - scale * 0.5f),
        strokeWidth = scale * 0.28f, cap = StrokeCap.Round)
    // carved face (glowing) — triangle eyes + zigzag smile
    val gc = PumpkinGlow.copy(alpha = 0.7f + 0.3f * glow)
    val eyeL = Path().apply {
        moveTo(base.x - wdt * 0.20f, cy - hgt * 0.02f)
        lineTo(base.x - wdt * 0.05f, cy - hgt * 0.02f)
        lineTo(base.x - wdt * 0.13f, cy - hgt * 0.18f); close()
    }
    val eyeR = Path().apply {
        moveTo(base.x + wdt * 0.20f, cy - hgt * 0.02f)
        lineTo(base.x + wdt * 0.05f, cy - hgt * 0.02f)
        lineTo(base.x + wdt * 0.13f, cy - hgt * 0.18f); close()
    }
    drawPath(eyeL, gc); drawPath(eyeR, gc)
    // nose
    val nose = Path().apply {
        moveTo(base.x, cy + hgt * 0.02f)
        lineTo(base.x - scale * 0.12f, cy + hgt * 0.14f)
        lineTo(base.x + scale * 0.12f, cy + hgt * 0.14f); close()
    }
    drawPath(nose, gc)
    // friendly grin (zigzag)
    val grin = Path().apply {
        moveTo(base.x - wdt * 0.26f, cy + hgt * 0.20f)
        lineTo(base.x - wdt * 0.13f, cy + hgt * 0.30f)
        lineTo(base.x - wdt * 0.02f, cy + hgt * 0.22f)
        lineTo(base.x + wdt * 0.10f, cy + hgt * 0.30f)
        lineTo(base.x + wdt * 0.24f, cy + hgt * 0.20f)
        lineTo(base.x + wdt * 0.14f, cy + hgt * 0.34f)
        lineTo(base.x - wdt * 0.14f, cy + hgt * 0.34f)
        close()
    }
    drawPath(grin, gc)
}

private fun DrawScope.drawCandy(c: Offset, scale: Float, color: Color) {
    // little wrapped sweet: oval body + two triangle wrapper ends.
    drawOval(color, Offset(c.x - scale, c.y - scale * 0.6f), Size(scale * 2f, scale * 1.2f))
    drawOval(Color.White.copy(alpha = 0.3f), Offset(c.x - scale * 0.6f, c.y - scale * 0.4f), Size(scale * 0.7f, scale * 0.5f))
    val left = Path().apply {
        moveTo(c.x - scale, c.y); lineTo(c.x - scale * 1.7f, c.y - scale * 0.6f)
        lineTo(c.x - scale * 1.7f, c.y + scale * 0.6f); close()
    }
    val right = Path().apply {
        moveTo(c.x + scale, c.y); lineTo(c.x + scale * 1.7f, c.y - scale * 0.6f)
        lineTo(c.x + scale * 1.7f, c.y + scale * 0.6f); close()
    }
    drawPath(left, color); drawPath(right, color)
}
