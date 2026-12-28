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
 * AUTUMN SCENE (main-screen scenery)
 *
 *   AutumnBackdrop  → behind the bot
 *     - Amber → soft purple golden-hour sky gradient
 *     - Low warm sun in upper-right
 *     - 2 wispy clouds drifting on the warm-light side
 *     - Bare tree silhouette in upper-left with a few clinging leaves
 *     - Falling leaves continuously across the scene (yellow/orange/red)
 *     - Distant rolling hill silhouettes at the horizon
 *
 *   AutumnForeground → in front of bot's feet
 *     - Russet-brown ground with subtle gradient
 *     - Scattered leaves on the ground (5-6, hand-placed)
 *     - One small pumpkin in the bottom-left corner
 *     - A tuft or two of dry grass
 *
 * Mood: golden hour in October — warm, nostalgic, a touch melancholy.
 * Sun stays warm-orange regardless of the user's bot theme.
 * ============================================================ */

private val AutumnSkyTop      = Color(0xFFFFB76B)   // warm amber top
private val AutumnSkyMid      = Color(0xFFFF9B7C)   // peachy salmon
private val AutumnSkyHorizon  = Color(0xFFCB94BD)   // dusty purple at horizon
private val AutumnSunCore     = Color(0xFFFFD06A)
private val AutumnSunHalo     = Color(0xFFFFB57A)
private val AutumnCloudFill   = Color(0xFFFFE3CC)
private val HillFar           = Color(0xFF7C4F4E)   // deep mauve hills
private val HillNear          = Color(0xFF5B3636)
private val GroundTop         = Color(0xFFA86B3D)   // russet
private val GroundBottom      = Color(0xFF6B3F1F)   // chocolate brown
private val GroundShade       = Color(0xFF4A2A12)
private val LeafRed           = Color(0xFFD64A2A)
private val LeafOrange        = Color(0xFFEB8923)
private val LeafYellow        = Color(0xFFFFC944)
private val LeafBrown         = Color(0xFF8B4A1A)
private val TreeTrunk         = Color(0xFF3D2614)
private val TreeBranch        = Color(0xFF583520)
private val PumpkinOrange     = Color(0xFFE07020)
private val PumpkinShade      = Color(0xFFA84C12)
private val PumpkinStem       = Color(0xFF3D5F2D)
private val DryGrass          = Color(0xFF8E7242)

@Composable
internal fun AutumnBackdrop(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "autumnBackdrop")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(30_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )
    // Faster loop for leaf fall — leaves drift to the ground in ~10s.
    val leafPhase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(10_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "leafPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SKY (extends to bottom — see Spring backdrop comment) ----
        val horizonY = h * 0.78f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(AutumnSkyTop, AutumnSkyMid, AutumnSkyHorizon, GroundTop),
                startY = 0f,
                endY = h
            ),
            size = Size(w, h)
        )

        // ---- DISTANT HILLS ----
        // Two rolling hill silhouettes layered: far darker-mauve, near deeper.
        // Hand-shaped via arcs so the silhouettes feel organic, not symmetrical.
        val farHillPath = Path().apply {
            moveTo(0f, h * 0.70f)
            quadraticBezierTo(w * 0.20f, h * 0.62f, w * 0.40f, h * 0.68f)
            quadraticBezierTo(w * 0.60f, h * 0.74f, w * 0.78f, h * 0.66f)
            quadraticBezierTo(w * 0.92f, h * 0.60f, w, h * 0.70f)
            lineTo(w, horizonY)
            lineTo(0f, horizonY)
            close()
        }
        drawPath(farHillPath, HillFar.copy(alpha = 0.7f))

        val nearHillPath = Path().apply {
            moveTo(0f, h * 0.75f)
            quadraticBezierTo(w * 0.30f, h * 0.70f, w * 0.55f, h * 0.74f)
            quadraticBezierTo(w * 0.75f, h * 0.78f, w, h * 0.73f)
            lineTo(w, horizonY)
            lineTo(0f, horizonY)
            close()
        }
        drawPath(nearHillPath, HillNear.copy(alpha = 0.85f))

        // ---- SUN (low, warm) ----
        val sunC = Offset(w * 0.78f, h * 0.30f)
        val sunR = h * 0.06f
        drawCircle(AutumnSunHalo.copy(alpha = 0.45f), sunR * 2.4f, sunC)
        drawCircle(AutumnSunHalo.copy(alpha = 0.7f), sunR * 1.6f, sunC)
        drawCircle(AutumnSunCore, sunR, sunC)

        // ---- WISPY CLOUDS ----
        val pad = w * 0.20f
        wispyCloud(
            ((phase * 0.4f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.14f,
            scale = h * 0.040f
        )
        wispyCloud(
            ((phase * 0.6f + 0.5f) % 1f).let { -pad + (w + pad * 2f) * it },
            h * 0.22f,
            scale = h * 0.048f
        )

        // ---- BARE TREE (upper-left, peeks into the sky) ----
        drawBareTree(Offset(-w * 0.06f, h * 0.78f), h * 0.55f)

        // ---- FALLING LEAVES ----
        // 14 leaves on staggered phases. Each leaf falls vertically with a
        // sideways sway, rotating as it goes.
        val seeds = floatArrayOf(
            0.04f, 0.10f, 0.16f, 0.23f, 0.30f, 0.37f, 0.44f,
            0.52f, 0.59f, 0.66f, 0.74f, 0.81f, 0.88f, 0.95f
        )
        for ((i, seedX) in seeds.withIndex()) {
            val t = (leafPhase + i * 0.07f) % 1f
            val sway = sin((t * 3f + i * 0.4f) * 2 * PI).toFloat() * w * 0.05f
            val y = -h * 0.08f + t * (horizonY + h * 0.10f)
            val x = w * seedX + sway
            val rot = (t * 540f + i * 30f) % 360f
            val color = when (i % 3) {
                0 -> LeafRed
                1 -> LeafOrange
                else -> LeafYellow
            }
            drawLeaf(Offset(x, y), h * 0.018f, rot, color)
        }
    }
}

@Composable
internal fun AutumnForeground(modifier: Modifier = Modifier) {
    val infinite = rememberInfiniteTransition(label = "autumnForeground")
    val phase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(20_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "fgPhase"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- GROUND ----
        val groundTopY = h * 0.78f
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(GroundTop, GroundBottom),
                startY = groundTopY,
                endY = h
            ),
            topLeft = Offset(0f, groundTopY),
            size = Size(w, h - groundTopY)
        )

        // Subtle shade at the top edge.
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(GroundShade.copy(alpha = 0.35f), Color.Transparent),
                startY = groundTopY,
                endY = groundTopY + h * 0.025f
            ),
            topLeft = Offset(0f, groundTopY),
            size = Size(w, h * 0.025f)
        )

        // ---- DRY GRASS TUFTS (sparse) ----
        for (i in 0..6) {
            val x = w * (0.08f + i * 0.13f)
            drawDryTuft(Offset(x, h * 0.96f), h * 0.018f)
        }

        // ---- SCATTERED LEAVES ON GROUND ----
        // Hand-placed positions, mixed colors. A few near the pumpkin, a few
        // around the bot's feet.
        drawGroundLeaf(Offset(w * 0.18f, h * 0.94f), h * 0.022f, LeafRed, 25f)
        drawGroundLeaf(Offset(w * 0.30f, h * 0.96f), h * 0.020f, LeafOrange, -15f)
        drawGroundLeaf(Offset(w * 0.42f, h * 0.93f), h * 0.024f, LeafYellow, 50f)
        drawGroundLeaf(Offset(w * 0.55f, h * 0.97f), h * 0.018f, LeafBrown, -40f)
        drawGroundLeaf(Offset(w * 0.65f, h * 0.94f), h * 0.022f, LeafRed, 10f)
        drawGroundLeaf(Offset(w * 0.78f, h * 0.96f), h * 0.020f, LeafOrange, -60f)
        drawGroundLeaf(Offset(w * 0.88f, h * 0.93f), h * 0.024f, LeafYellow, 30f)

        // ---- PUMPKIN (bottom-left, gentle bob sells "alive") ----
        val bob = sin(phase * 2 * PI).toFloat() * h * 0.004f
        drawPumpkin(Offset(w * 0.09f, h * 0.94f + bob), h * 0.045f)
    }
}

// ---------------------------------------------------------------------------
// Drawing helpers
// ---------------------------------------------------------------------------

private fun DrawScope.wispyCloud(cx: Float, cy: Float, scale: Float) {
    // Stretched horizontal cloud — wispy not puffy. Two overlapping ellipses.
    drawOval(
        AutumnCloudFill.copy(alpha = 0.85f),
        topLeft = Offset(cx - scale * 2.5f, cy - scale * 0.4f),
        size = Size(scale * 5f, scale * 0.8f)
    )
    drawOval(
        AutumnCloudFill.copy(alpha = 0.6f),
        topLeft = Offset(cx - scale * 1.5f, cy - scale * 0.7f),
        size = Size(scale * 3f, scale * 0.9f)
    )
}

private fun DrawScope.drawBareTree(base: Offset, scale: Float) {
    // Trunk + branches drawn as tapered lines fanning upward. A few clinging
    // leaves dot the branches.
    val trunkTop = Offset(base.x + scale * 0.18f, base.y - scale * 0.45f)
    drawLine(
        TreeTrunk,
        start = base,
        end = trunkTop,
        strokeWidth = scale * 0.08f,
        cap = StrokeCap.Round
    )
    // Main branches
    val br1 = Offset(base.x + scale * 0.50f, base.y - scale * 0.85f)
    val br2 = Offset(base.x - scale * 0.15f, base.y - scale * 0.90f)
    val br3 = Offset(base.x + scale * 0.30f, base.y - scale * 1.05f)
    drawLine(TreeBranch, start = trunkTop, end = br1, strokeWidth = scale * 0.05f, cap = StrokeCap.Round)
    drawLine(TreeBranch, start = trunkTop, end = br2, strokeWidth = scale * 0.05f, cap = StrokeCap.Round)
    drawLine(TreeBranch, start = trunkTop, end = br3, strokeWidth = scale * 0.05f, cap = StrokeCap.Round)
    // Sub-branches
    drawLine(TreeBranch, start = br1, end = Offset(br1.x + scale * 0.20f, br1.y - scale * 0.15f),
        strokeWidth = scale * 0.03f, cap = StrokeCap.Round)
    drawLine(TreeBranch, start = br2, end = Offset(br2.x - scale * 0.12f, br2.y - scale * 0.20f),
        strokeWidth = scale * 0.03f, cap = StrokeCap.Round)
    drawLine(TreeBranch, start = br3, end = Offset(br3.x + scale * 0.10f, br3.y - scale * 0.25f),
        strokeWidth = scale * 0.03f, cap = StrokeCap.Round)

    // A handful of leaves clinging to the branches
    drawLeaf(Offset(br1.x + scale * 0.15f, br1.y - scale * 0.05f), scale * 0.07f, 30f, LeafOrange)
    drawLeaf(Offset(br2.x - scale * 0.08f, br2.y - scale * 0.12f), scale * 0.06f, -20f, LeafRed)
    drawLeaf(Offset(br3.x + scale * 0.05f, br3.y - scale * 0.18f), scale * 0.07f, 10f, LeafYellow)
    drawLeaf(Offset(trunkTop.x + scale * 0.05f, trunkTop.y - scale * 0.10f), scale * 0.05f, -45f, LeafRed)
}

/**
 * Maple-shaped leaf approximation: 3 overlapping rounded triangles forming
 * a tri-lobed silhouette. Rotated by `rotDeg`. Kept simple — readable at
 * tiny sizes (h * 0.018).
 */
private fun DrawScope.drawLeaf(center: Offset, scale: Float, rotDeg: Float, color: Color) {
    val angBase = rotDeg * PI.toFloat() / 180f
    // Three lobes at 0, ±120 from upright
    for (i in -1..1) {
        val ang = angBase + i * (2 * PI / 3).toFloat()
        val cosA = cos(ang)
        val sinA = sin(ang)
        val w = scale * 1.4f
        val h = scale * 0.6f
        drawOval(
            color = color,
            topLeft = Offset(
                center.x + sinA * scale * 0.4f - w * 0.5f,
                center.y - cosA * scale * 0.4f - h * 0.5f
            ),
            size = Size(w, h)
        )
    }
    // Tiny stem dot
    drawCircle(LeafBrown, scale * 0.2f, center)
}

private fun DrawScope.drawGroundLeaf(center: Offset, scale: Float, color: Color, rotDeg: Float) {
    // Same maple shape but slightly translucent (so they read as "lying on
    // ground" not floating).
    val angBase = rotDeg * PI.toFloat() / 180f
    for (i in -1..1) {
        val ang = angBase + i * (2 * PI / 3).toFloat()
        val cosA = cos(ang)
        val sinA = sin(ang)
        val w = scale * 1.4f
        val h = scale * 0.55f
        drawOval(
            color = color.copy(alpha = 0.92f),
            topLeft = Offset(
                center.x + sinA * scale * 0.4f - w * 0.5f,
                center.y - cosA * scale * 0.4f - h * 0.5f
            ),
            size = Size(w, h)
        )
    }
    drawCircle(LeafBrown.copy(alpha = 0.7f), scale * 0.18f, center)
}

private fun DrawScope.drawDryTuft(base: Offset, scale: Float) {
    for (i in -1..1) {
        val tipX = base.x + i * scale * 0.25f
        val tipY = base.y - scale * (0.95f - kotlin.math.abs(i) * 0.10f)
        drawLine(
            DryGrass,
            start = base,
            end = Offset(tipX, tipY),
            strokeWidth = scale * 0.10f,
            cap = StrokeCap.Round
        )
    }
}

private fun DrawScope.drawPumpkin(center: Offset, scale: Float) {
    // Pumpkin body: 3 overlapping rounded vertical ovals (slices)
    val w = scale * 2.5f
    val h = scale * 1.9f
    // Outer slices
    drawOval(
        PumpkinShade,
        topLeft = Offset(center.x - w * 0.55f, center.y - h * 0.5f),
        size = Size(w * 0.55f, h)
    )
    drawOval(
        PumpkinShade,
        topLeft = Offset(center.x, center.y - h * 0.5f),
        size = Size(w * 0.55f, h)
    )
    // Middle slice (brightest)
    drawOval(
        PumpkinOrange,
        topLeft = Offset(center.x - w * 0.35f, center.y - h * 0.5f),
        size = Size(w * 0.7f, h)
    )
    // Stem
    drawLine(
        PumpkinStem,
        start = Offset(center.x, center.y - h * 0.5f),
        end = Offset(center.x - scale * 0.15f, center.y - h * 0.5f - scale * 0.5f),
        strokeWidth = scale * 0.30f,
        cap = StrokeCap.Round
    )
    // Tiny leaf on the stem
    drawOval(
        PumpkinStem,
        topLeft = Offset(center.x + scale * 0.05f, center.y - h * 0.5f - scale * 0.40f),
        size = Size(scale * 0.45f, scale * 0.20f)
    )
}
