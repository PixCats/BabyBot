package baby.bot.app.ui.components.robot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import baby.bot.app.ui.components.eyes.darkenColor
import baby.bot.app.ui.components.eyes.lightenColor
import kotlin.math.cos
import kotlin.math.sin

/** Which decorative content fills the eye slots. */
enum class EyeContent { DEFAULT, HEARTS, RAIN, SUN, SNOW, THUNDER, CLOUD, WEB_SEARCH, CLOCK }

/** Antenna rendering mode. STRAIGHT = normal stalk; LIGHTNING = jagged bolt. */
enum class AntennaMode { STRAIGHT, LIGHTNING }

private object RobotLayout {
    const val HEAD_W = 0.78f
    const val HEAD_H = 0.50f
    const val HEAD_CY = 0.30f
    const val HEAD_CORNER = 0.42f
    const val FACE_W = 0.62f
    const val FACE_H = 0.30f
    const val FACE_CY_OFFSET = 0.02f
    const val BODY_W = 0.62f
    const val BODY_H = 0.30f
    const val BODY_CY = 0.72f
    const val BODY_CORNER = 0.30f
    const val BELLY_R = 0.10f
    const val ARM_W = 0.08f
    const val ARM_H = 0.20f
    const val ARM_OFFSET_X = 0.36f
    const val ARM_CY = 0.72f
    const val ANTENNA_LENGTH = 0.16f
    const val ANTENNA_TIP_R = 0.035f
    const val ANTENNA_BASE_R = 0.025f
    const val SHADOW_W = 0.70f
    const val SHADOW_H = 0.05f
    const val SHADOW_CY = 0.96f
    const val EYE_W = 0.18f
    const val EYE_H = 0.20f
    const val EYE_GAP = 0.10f
}

@Composable
fun RobotBody(
    posture: RobotPosture,
    accentColor: Color,
    eyeColor: Color,
    eyeWidth: Float,
    eyeHeight: Float,
    eyeCorner: Float,
    eyeTopSkew: Float,
    eyeBottomCurve: Float,
    eyeYOffset: Float,
    gazeX: Float,
    eyeContent: EyeContent,
    overlayPhase: Float,
    overlayBrightness: Float,
    clockHH: String,
    clockMM: String,
    antennaMode: AntennaMode,
    antennaTransition: Float,    // 0 = straight, 1 = lightning (smooth blend)
    hideEyes: Boolean = false,   // when true, skip the eye drawing entirely (idle screen takes over the face)
    event: baby.bot.app.model.SeasonEvent? = null,  // non-null = wear the matching holiday headgear
    modifier: Modifier = Modifier
) {
    // The canvas is sized adaptively so the robot scales down gracefully
    // when the eye area shrinks (chat history open + keyboard up).
    // 320:380 is the natural design ratio of the figure (~0.842 aspect).
    // BoxWithConstraints picks the largest size that fits within both the
    // available width and height, capped at the natural design size so we
    // never blow it up larger than intended.
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = modifier,
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        val designW = 320f
        val designH = 380f
        val maxWPx = with(androidx.compose.ui.platform.LocalDensity.current) { maxWidth.toPx() }
        val maxHPx = with(androidx.compose.ui.platform.LocalDensity.current) { maxHeight.toPx() }
        // Convert design size to px once so we can clamp.
        val density = androidx.compose.ui.platform.LocalDensity.current
        val designWPx = with(density) { designW.dp.toPx() }
        val designHPx = with(density) { designH.dp.toPx() }
        val scale = kotlin.math.min(
            kotlin.math.min(maxWPx / designWPx, maxHPx / designHPx),
            1f
        ).coerceAtLeast(0.05f)
        val canvasW = designW * scale
        val canvasH = designH * scale
        Canvas(modifier = Modifier.size(canvasW.dp, canvasH.dp)) {
        val w = size.width
        val h = size.height

        drawGroundShadow(
            centerX = w / 2f,
            centerY = h * RobotLayout.SHADOW_CY,
            width = w * RobotLayout.SHADOW_W * (1f - posture.shoulderSlumpFrac * 0.3f),
            height = h * RobotLayout.SHADOW_H,
            alpha = 0.32f
        )

        val pivotX = w / 2f
        val pivotY = h * (RobotLayout.BODY_CY + RobotLayout.BODY_H / 2f)
        val bodyDy = h * posture.bodyYOffsetFrac
        val leanDeg = Math.toDegrees(posture.leanRadians.toDouble()).toFloat()

        rotate(degrees = leanDeg, pivot = Offset(pivotX, pivotY)) {
            translate(top = bodyDy) {
                drawRobotFigure(
                    canvasW = w, canvasH = h,
                    accentColor = accentColor, eyeColor = eyeColor,
                    eyeWidth = eyeWidth, eyeHeight = eyeHeight,
                    eyeCorner = eyeCorner, eyeTopSkew = eyeTopSkew,
                    eyeBottomCurve = eyeBottomCurve, eyeYOffset = eyeYOffset,
                    gazeX = gazeX, posture = posture,
                    eyeContent = eyeContent, overlayPhase = overlayPhase,
                    overlayBrightness = overlayBrightness,
                    clockHH = clockHH, clockMM = clockMM,
                    antennaMode = antennaMode,
                    antennaTransition = antennaTransition,
                    hideEyes = hideEyes,
                    event = event
                )
            }
        }
    }
    }
}
// ---- Holiday headgear ------------------------------------------------------
// Drawn in the robot's OWN canvas space, so it scales / leans / bobs with the
// head automatically. Colours are FIXED holiday colours — the bot colour-picker
// only touches accent + eye colours, so the costume can never be recoloured by
// accident. Anchored to the head crown: head top ≈ 0.05h, centre x = 0.5w.
private fun DrawScope.drawEventHeadgear(w: Float, h: Float, event: baby.bot.app.model.SeasonEvent) {
    when (event) {
        baby.bot.app.model.SeasonEvent.CHRISTMAS -> drawSantaHat(w, h)
        baby.bot.app.model.SeasonEvent.EASTER    -> drawBunnyEars(w, h)
        baby.bot.app.model.SeasonEvent.HALLOWEEN -> drawWitchHat(w, h)
        baby.bot.app.model.SeasonEvent.NEW_YEAR  -> drawPartyHat(w, h)
    }
}

private fun DrawScope.drawSantaHat(w: Float, h: Float) {
    val red = Color(0xFFE0312E)
    val redLt = Color(0xFFFF5A4F)
    val redDk = Color(0xFFA8120F)
    val white = Color(0xFFF7FAFF)
    val whiteSh = Color(0xFFD9E2EC)
    val brimY = h * 0.072f
    val brimLeft = w * 0.275f
    val brimRight = w * 0.660f
    val brimTop = brimY - h * 0.010f
    val tip = Offset(w * 0.745f, -h * 0.034f)   // drooped tip, up-right

    // ---- CONE: full + drooping, with a soft vertical sheen ----
    val cone = Path().apply {
        moveTo(brimLeft + w * 0.015f, brimTop)
        quadraticBezierTo(w * 0.40f, -h * 0.060f, tip.x, tip.y)
        quadraticBezierTo(w * 0.605f, h * 0.024f, brimRight - w * 0.015f, brimTop)
        close()
    }
    drawPath(
        cone,
        brush = Brush.linearGradient(
            colors = listOf(redLt, red, redDk),
            start = Offset(w * 0.34f, -h * 0.05f),
            end = Offset(w * 0.66f, h * 0.05f)
        )
    )

    // ---- FUR BRIM: a fluffy band of overlapping puffs (not a flat bar) ----
    drawOval(
        Color.Black.copy(alpha = 0.12f),
        topLeft = Offset(brimLeft, brimY + h * 0.004f),
        size = Size(brimRight - brimLeft, h * 0.018f)
    )
    val brimH = h * 0.030f
    drawRect(white, topLeft = Offset(brimLeft, brimY - brimH * 0.5f), size = Size(brimRight - brimLeft, brimH))
    drawCircle(white, brimH * 0.6f, Offset(brimLeft, brimY))
    drawCircle(white, brimH * 0.6f, Offset(brimRight, brimY))
    val puffs = 7
    for (i in 0..puffs) {
        val x = brimLeft + (brimRight - brimLeft) * (i / puffs.toFloat())
        drawCircle(whiteSh.copy(alpha = 0.7f), brimH * 0.46f, Offset(x, brimY + brimH * 0.36f))
    }
    for (i in 0..puffs) {
        val x = brimLeft + (brimRight - brimLeft) * (i / puffs.toFloat())
        drawCircle(white, brimH * 0.42f, Offset(x, brimY + brimH * 0.22f))
    }

    // ---- POM-POM ----
    drawCircle(whiteSh.copy(alpha = 0.8f), h * 0.030f, Offset(tip.x + w * 0.004f, tip.y + h * 0.004f))
    drawCircle(white, h * 0.028f, tip)
}

private fun DrawScope.drawBunnyEars(w: Float, h: Float) {
    val white = Color(0xFFF7F2EA)
    val pink = Color(0xFFFFC0D6)
    // Tall, wide, rounded ears, near-vertical (slight outward splay) so they
    // read as bunny ears, not pointy devil horns.
    drawOneEar(w, h, baseX = w * 0.435f, tipX = w * 0.400f, white = white, pink = pink)
    drawOneEar(w, h, baseX = w * 0.565f, tipX = w * 0.600f, white = white, pink = pink)
}

private fun DrawScope.drawOneEar(
    w: Float, h: Float, baseX: Float, tipX: Float, white: Color, pink: Color
) {
    val baseY = h * 0.062f
    val tipY = -h * 0.165f                 // tall
    val earW = w * 0.078f                  // wide
    val midY = (baseY + tipY) / 2f
    // Outer ear with a ROUNDED top (two curves over the tip, not a single point).
    val outer = Path().apply {
        moveTo(baseX - earW, baseY)
        quadraticBezierTo(tipX - earW * 1.15f, midY, tipX - earW * 0.5f, tipY)
        quadraticBezierTo(tipX, tipY - earW * 0.75f, tipX + earW * 0.5f, tipY)
        quadraticBezierTo(tipX + earW * 1.15f, midY, baseX + earW, baseY)
        close()
    }
    drawPath(outer, white)
    // Pink inner.
    val inner = Path().apply {
        moveTo(baseX - earW * 0.5f, baseY - h * 0.006f)
        quadraticBezierTo(tipX - earW * 0.62f, midY, tipX - earW * 0.26f, tipY + h * 0.020f)
        quadraticBezierTo(tipX, tipY - earW * 0.22f, tipX + earW * 0.26f, tipY + h * 0.020f)
        quadraticBezierTo(tipX + earW * 0.62f, midY, baseX + earW * 0.5f, baseY - h * 0.006f)
        close()
    }
    drawPath(inner, pink)
}

private fun DrawScope.drawWitchHat(w: Float, h: Float) {
    val black = Color(0xFF1E1726)
    val band = Color(0xFF7A3FB0)
    val buckle = Color(0xFFFFD23F)
    val brimCx = w * 0.50f
    val brimY = h * 0.079f
    val brimW = w * 0.54f
    val brimH = h * 0.045f
    val tip = Offset(w * 0.405f, -h * 0.080f)   // tall, slight left flop
    // Brim ellipse.
    drawOval(black, Offset(brimCx - brimW / 2f, brimY - brimH / 2f), Size(brimW, brimH))
    // Cone with a slightly curved tip.
    val cone = Path().apply {
        moveTo(brimCx - brimW * 0.33f, brimY)
        lineTo(brimCx + brimW * 0.33f, brimY)
        quadraticBezierTo(w * 0.50f, -h * 0.020f, tip.x, tip.y)
        close()
    }
    drawPath(cone, black)
    // Purple band + gold buckle near the base.
    drawRect(band, topLeft = Offset(brimCx - brimW * 0.31f, brimY - h * 0.022f), size = Size(brimW * 0.62f, h * 0.020f))
    drawRect(buckle, topLeft = Offset(brimCx - w * 0.018f, brimY - h * 0.022f), size = Size(w * 0.036f, h * 0.020f))
}

private fun DrawScope.drawPartyHat(w: Float, h: Float) {
    val main = Color(0xFF2EC3C7)    // teal
    val dotC = Color(0xFFFF6FA3)    // pink dots
    val pom = Color(0xFFFFD23F)     // gold pom
    val baseL = w * 0.355f
    val baseR = w * 0.645f
    val baseY = h * 0.065f
    val tip = Offset(w * 0.520f, -h * 0.090f)
    // Cone.
    val cone = Path().apply {
        moveTo(baseL, baseY)
        lineTo(baseR, baseY)
        lineTo(tip.x, tip.y)
        close()
    }
    drawPath(cone, main)
    // Soft shaded right edge.
    val shade = Path().apply {
        moveTo((baseL + baseR) / 2f, baseY)
        lineTo(baseR, baseY)
        lineTo(tip.x, tip.y)
        close()
    }
    drawPath(shade, Color(0xFF1F9DA0).copy(alpha = 0.55f))
    // Polka dots climbing the centre line.
    val baseCx = (baseL + baseR) / 2f
    for (fy in listOf(0.28f, 0.50f, 0.72f)) {
        val yy = baseY + (tip.y - baseY) * fy
        val cx = baseCx + (tip.x - baseCx) * fy
        drawCircle(dotC, h * 0.012f, Offset(cx, yy))
    }
    // Pom-pom on top.
    drawCircle(pom, h * 0.024f, tip)
}

private fun DrawScope.drawRobotFigure(
    canvasW: Float, canvasH: Float,
    accentColor: Color, eyeColor: Color,
    eyeWidth: Float, eyeHeight: Float, eyeCorner: Float,
    eyeTopSkew: Float, eyeBottomCurve: Float, eyeYOffset: Float,
    gazeX: Float, posture: RobotPosture,
    eyeContent: EyeContent, overlayPhase: Float, overlayBrightness: Float,
    clockHH: String, clockMM: String,
    antennaMode: AntennaMode, antennaTransition: Float,
    hideEyes: Boolean = false,
    event: baby.bot.app.model.SeasonEvent? = null
) {
    val w = canvasW
    val h = canvasH

    // Arms
    drawArm(w / 2f - w * RobotLayout.ARM_OFFSET_X, h * RobotLayout.ARM_CY,
        w * RobotLayout.ARM_W, h * RobotLayout.ARM_H, accentColor, -posture.armSwingRad)
    drawArm(w / 2f + w * RobotLayout.ARM_OFFSET_X, h * RobotLayout.ARM_CY,
        w * RobotLayout.ARM_W, h * RobotLayout.ARM_H, accentColor, posture.armSwingRad)

    // Body
    val bodyW = w * RobotLayout.BODY_W
    val bodyH = h * RobotLayout.BODY_H
    val bodyCx = w / 2f
    val bodyCy = h * RobotLayout.BODY_CY
    val bodyRect = Rect(bodyCx - bodyW / 2f, bodyCy - bodyH / 2f, bodyCx + bodyW / 2f, bodyCy + bodyH / 2f)
    drawShadedRoundRect(bodyRect, bodyH * RobotLayout.BODY_CORNER * 1.6f, accentColor)

    // Belly
    val bellyR = w * RobotLayout.BELLY_R
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color(0xFFFFFFFF), Color(0xFFE8ECF2), Color(0xFFCAD2DC)),
            center = Offset(bodyCx - bellyR * 0.25f, bodyCy - bellyR * 0.25f),
            radius = bellyR * 1.4f
        ),
        radius = bellyR, center = Offset(bodyCx, bodyCy + bellyR * 0.05f)
    )
    drawCircle(
        color = lightenColor(accentColor, 0.05f).copy(alpha = 0.85f),
        radius = bellyR * 0.18f, center = Offset(bodyCx, bodyCy + bellyR * 0.05f)
    )

    // Neck shadow
    val neckTop = h * (RobotLayout.HEAD_CY + RobotLayout.HEAD_H / 2f) - h * 0.015f
    drawOval(
        brush = Brush.radialGradient(
            colors = listOf(Color.Black.copy(alpha = 0.30f), Color.Black.copy(alpha = 0f)),
            center = Offset(bodyCx, neckTop + h * 0.02f),
            radius = bodyW * 0.32f
        ),
        topLeft = Offset(bodyCx - bodyW * 0.32f, neckTop),
        size = androidx.compose.ui.geometry.Size(bodyW * 0.64f, h * 0.04f)
    )

    // Head
    val headW = w * RobotLayout.HEAD_W
    val headH = h * RobotLayout.HEAD_H
    val headCx = w / 2f
    val headCy = h * RobotLayout.HEAD_CY
    val headRect = Rect(headCx - headW / 2f, headCy - headH / 2f, headCx + headW / 2f, headCy + headH / 2f)
    drawShadedRoundRect(headRect, headH * RobotLayout.HEAD_CORNER * 1.4f, accentColor)

    // Face recess
    val faceW = w * RobotLayout.FACE_W
    val faceH = h * RobotLayout.FACE_H
    val faceCx = headCx
    val faceCy = headCy + h * RobotLayout.FACE_CY_OFFSET
    val faceRect = Rect(faceCx - faceW / 2f, faceCy - faceH / 2f, faceCx + faceW / 2f, faceCy + faceH / 2f)
    drawFaceRecess(faceRect, faceH * 0.35f)

    // Eyes / overlays
    val eyeW = w * RobotLayout.EYE_W
    val eyeH = h * RobotLayout.EYE_H
    val eyeGap = w * RobotLayout.EYE_GAP
    val eyeCenterY = faceCy
    val leftCx = faceCx - eyeGap
    val rightCx = faceCx + eyeGap

    when (eyeContent) {
        EyeContent.DEFAULT -> {
            if (!hideEyes) {
                drawEyeAt(leftCx, eyeCenterY, eyeW, eyeH, eyeColor, eyeWidth, eyeHeight,
                    eyeCorner, -eyeTopSkew, eyeBottomCurve, eyeYOffset, gazeX)
                drawEyeAt(rightCx, eyeCenterY, eyeW, eyeH, eyeColor, eyeWidth, eyeHeight,
                    eyeCorner, eyeTopSkew, eyeBottomCurve, eyeYOffset, gazeX)
            }
        }
        EyeContent.HEARTS -> {
            val pulse = (sin(overlayPhase * 2 * Math.PI).toFloat() + 1f) / 2f
            drawHeartEye(leftCx, eyeCenterY, eyeW, eyeH, eyeColor, pulse)
            drawHeartEye(rightCx, eyeCenterY, eyeW, eyeH, eyeColor, pulse)
        }
        EyeContent.RAIN -> {
            drawRainEye(leftCx, eyeCenterY, eyeW, eyeH, accentColor, overlayPhase)
            drawRainEye(rightCx, eyeCenterY, eyeW, eyeH, accentColor, (overlayPhase + 0.5f) % 1f)
        }
        EyeContent.SNOW -> {
            drawSnowEye(leftCx, eyeCenterY, eyeW, eyeH, accentColor, overlayPhase)
            drawSnowEye(rightCx, eyeCenterY, eyeW, eyeH, accentColor, (overlayPhase + 0.4f) % 1f)
        }
        EyeContent.SUN -> {
            drawSunEye(leftCx, eyeCenterY, eyeW, eyeH, accentColor, overlayPhase)
            drawSunEye(rightCx, eyeCenterY, eyeW, eyeH, accentColor, overlayPhase)
        }
        EyeContent.THUNDER -> {
            drawThunderEye(leftCx, eyeCenterY, eyeW, eyeH, accentColor, overlayPhase)
            drawThunderEye(rightCx, eyeCenterY, eyeW, eyeH, accentColor, (overlayPhase + 0.5f) % 1f)
        }
        EyeContent.CLOUD -> {
            drawCloudEye(leftCx, eyeCenterY, eyeW, eyeH, accentColor, overlayPhase)
            drawCloudEye(rightCx, eyeCenterY, eyeW, eyeH, accentColor, (overlayPhase + 0.3f) % 1f)
        }
        EyeContent.WEB_SEARCH -> {
            drawWebSearchEye(leftCx, eyeCenterY, eyeW, eyeH, accentColor, overlayPhase)
            drawWebSearchEye(rightCx, eyeCenterY, eyeW, eyeH, accentColor, (overlayPhase + 0.5f) % 1f)
        }
        EyeContent.CLOCK -> {
            drawClockEye(leftCx, eyeCenterY, eyeW, eyeH, eyeColor, clockHH)
            drawClockEye(rightCx, eyeCenterY, eyeW, eyeH, eyeColor, clockMM)
        }
    }

    // Antenna
    val antennaBaseX = headCx
    val antBaseY = headRect.top + h * 0.005f
    val antLength = h * RobotLayout.ANTENNA_LENGTH
    val tipDx = sin(posture.antennaWobbleRad) * antLength
    val tipDy = -cos(posture.antennaWobbleRad) * antLength
    val tipX = antennaBaseX + tipDx
    val tipY = antBaseY + tipDy

    // Smooth blend between straight stalk and lightning bolt
    drawAntennaStalk(
        baseX = antennaBaseX, baseY = antBaseY,
        tipX = tipX, tipY = tipY,
        strokeW = w * 0.012f,
        baseColor = accentColor,
        lightningBlend = antennaTransition,
        phase = overlayPhase
    )

    drawShadedCircle(Offset(antennaBaseX, antBaseY),
        w * RobotLayout.ANTENNA_BASE_R, darkenColor(accentColor, 0.18f))

    drawAntennaTip(
        center = Offset(tipX, tipY),
        radius = w * RobotLayout.ANTENNA_TIP_R * (1f + antennaTransition * 0.3f),
        color = if (antennaTransition > 0.5f) Color(0xFFFFE066) else eyeColor,
        glowIntensity = (posture.antennaGlow + antennaTransition * 0.3f).coerceIn(0f, 1.5f)
    )

    // Holiday headgear sits on the crown, perched to one side so the antenna
    // (centre) still pokes out. Drawn after everything so it overlaps the head.
    event?.let { drawEventHeadgear(w, h, it) }
}

/**
 * Antenna stalk that morphs between a straight tapered line (lightningBlend=0)
 * and a jagged lightning bolt (lightningBlend=1). The blend is smooth so it
 * animates back to straight gracefully when thinking ends.
 */
private fun DrawScope.drawAntennaStalk(
    baseX: Float, baseY: Float,
    tipX: Float, tipY: Float,
    strokeW: Float,
    baseColor: Color,
    lightningBlend: Float,
    phase: Float
) {
    if (lightningBlend < 0.02f) {
        // Pure straight
        drawLine(
            brush = Brush.linearGradient(
                colors = listOf(darkenColor(baseColor, 0.20f), darkenColor(baseColor, 0.05f)),
                start = Offset(baseX, baseY), end = Offset(tipX, tipY)
            ),
            start = Offset(baseX, baseY), end = Offset(tipX, tipY),
            strokeWidth = strokeW, cap = StrokeCap.Round
        )
        return
    }

    // Build a jagged path with 4 zig-zag segments
    val segments = 4
    val dx = tipX - baseX
    val dy = tipY - baseY
    // Perpendicular unit vector
    val len = kotlin.math.sqrt(dx * dx + dy * dy)
    val pxN = if (len > 0f) -dy / len else 0f
    val pyN = if (len > 0f) dx / len else 0f

    // Phase gives the bolt a subtle "live" jitter
    val jitterSeed = (phase * 6f) % 1f

    val path = Path().apply {
        moveTo(baseX, baseY)
        for (i in 1..segments) {
            val t = i.toFloat() / segments
            // Alternate sides; amplitude scales with blend
            val side = if (i % 2 == 0) 1f else -1f
            val baseAmp = strokeW * 1.8f
            val amp = baseAmp * lightningBlend * (0.7f + ((i * 13 + (jitterSeed * 100).toInt()) % 7) / 10f)
            val nx = baseX + dx * t + pxN * amp * side
            val ny = baseY + dy * t + pyN * amp * side
            lineTo(nx, ny)
        }
        lineTo(tipX, tipY)
    }

    // Outer glow stroke (only visible during lightning)
    if (lightningBlend > 0.1f) {
        drawPath(
            path = path,
            color = Color(0xFFFFE066).copy(alpha = 0.4f * lightningBlend),
            style = Stroke(width = strokeW * 3f, cap = StrokeCap.Round)
        )
        drawPath(
            path = path,
            color = Color(0xFFFFE066).copy(alpha = 0.7f * lightningBlend),
            style = Stroke(width = strokeW * 1.6f, cap = StrokeCap.Round)
        )
    }

    // Core line — blends from accent (straight) to bright white-yellow (lightning)
    val coreColor = lerp(darkenColor(baseColor, 0.05f), Color.White, lightningBlend * 0.85f)
    drawPath(
        path = path,
        color = coreColor,
        style = Stroke(width = strokeW, cap = StrokeCap.Round)
    )
}

private fun lerp(a: Color, b: Color, t: Float): Color = Color(
    red = a.red + (b.red - a.red) * t,
    green = a.green + (b.green - a.green) * t,
    blue = a.blue + (b.blue - a.blue) * t,
    alpha = a.alpha + (b.alpha - a.alpha) * t
)

private fun DrawScope.drawEyeAt(
    centerX: Float, centerY: Float, slotW: Float, slotH: Float,
    eyeColor: Color, widthScale: Float, heightScale: Float,
    cornerRadiusFrac: Float, topSkew: Float, bottomCurve: Float,
    yOffsetFrac: Float, gazeXFrac: Float
) {
    val cx = centerX + gazeXFrac * slotW * 0.18f
    val cy = centerY + yOffsetFrac * slotH
    val eyeW = slotW * 0.95f * widthScale
    val eyeH = slotH * 0.85f * heightScale.coerceAtLeast(0.04f)
    val cr = (kotlin.math.min(eyeW, eyeH) * cornerRadiusFrac).coerceAtLeast(2f)
    val left = cx - eyeW / 2f
    val right = cx + eyeW / 2f
    val top = cy - eyeH / 2f
    val bottom = cy + eyeH / 2f
    val skewPx = topSkew * eyeH * 0.4f
    val curvePx = bottomCurve * eyeH * 0.5f
    val topY1 = top + if (skewPx >= 0) skewPx else 0f
    val topY2 = top + if (skewPx <= 0) -skewPx else 0f
    val path = Path().apply {
        moveTo(left + cr, topY1)
        lineTo(right - cr, topY2)
        quadraticBezierTo(right, topY2, right, topY2 + cr)
        lineTo(right, bottom - cr)
        quadraticBezierTo(right, bottom, right - cr, bottom)
        if (kotlin.math.abs(curvePx) > 0.5f) {
            quadraticBezierTo(cx, bottom + curvePx, left + cr, bottom)
        } else lineTo(left + cr, bottom)
        quadraticBezierTo(left, bottom, left, bottom - cr)
        lineTo(left, topY1 + cr)
        quadraticBezierTo(left, topY1, left + cr, topY1)
        close()
    }
    for (i in 4 downTo 1) {
        drawPath(path, color = eyeColor.copy(alpha = 0.06f * i / 4f),
            style = Stroke(width = i * 6f))
    }
    drawPath(path, brush = Brush.verticalGradient(
        colors = listOf(lightenColor(eyeColor, 0.10f), eyeColor, darkenColor(eyeColor, 0.20f)),
        startY = top, endY = bottom))
    val hcx = cx - eyeW * 0.22f
    val hcy = cy - eyeH * 0.22f
    drawCircle(brush = Brush.radialGradient(
        colors = listOf(Color.White.copy(alpha = 0.40f), Color.Transparent),
        center = Offset(hcx, hcy), radius = eyeW * 0.22f),
        radius = eyeW * 0.22f, center = Offset(hcx, hcy))
}

private fun DrawScope.drawArm(cx: Float, cy: Float, armW: Float, armH: Float,
                               base: Color, rotationRad: Float) {
    val pivot = Offset(cx, cy - armH / 2f)
    rotate(degrees = Math.toDegrees(rotationRad.toDouble()).toFloat(), pivot = pivot) {
        drawShadedRoundRect(
            rect = Rect(cx - armW / 2f, cy - armH / 2f, cx + armW / 2f, cy + armH / 2f),
            cornerRadius = armW * 0.55f,
            base = darkenColor(base, 0.05f),
            highlightInset = 0.12f, rim = false
        )
    }
}

private fun DrawScope.drawShadedCircle(center: Offset, radius: Float, base: Color) {
    val top = center.y - radius
    val bottom = center.y + radius
    drawCircle(brush = bodyGradient(base, top, bottom), radius = radius, center = center)
    drawCircle(brush = Brush.radialGradient(
        colors = listOf(Color.White.copy(alpha = 0.40f), Color.White.copy(alpha = 0f)),
        center = Offset(center.x - radius * 0.3f, center.y - radius * 0.4f),
        radius = radius * 0.7f),
        radius = radius * 0.7f, center = Offset(center.x - radius * 0.3f, center.y - radius * 0.4f))
    drawCircle(brush = Brush.radialGradient(
        colors = listOf(Color.Black.copy(alpha = 0f), Color.Black.copy(alpha = 0.22f)),
        center = Offset(center.x, center.y + radius * 0.3f), radius = radius),
        radius = radius, center = center)
}
