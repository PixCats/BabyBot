package baby.bot.app.ui.components.robot

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import baby.bot.app.ui.components.eyes.lightenColor
import baby.bot.app.ui.components.eyes.darkenColor
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// =============================================================================
// Shaded rect / shading helpers (used by RobotBody)
// =============================================================================

/** Brush approximating top-lit volume — lighter top, darker bottom. */
internal fun bodyGradient(base: Color, top: Float, bottom: Float): Brush =
    Brush.verticalGradient(
        colors = listOf(
            lightenColor(base, 0.18f),
            base,
            darkenColor(base, 0.18f)
        ),
        startY = top, endY = bottom
    )

internal fun DrawScope.drawShadedRoundRect(
    rect: Rect,
    cornerRadius: Float,
    base: Color,
    highlightInset: Float = 0.18f,
    rim: Boolean = true
) {
    drawRoundRect(
        brush = bodyGradient(base, rect.top, rect.bottom),
        topLeft = Offset(rect.left, rect.top),
        size = androidx.compose.ui.geometry.Size(rect.width, rect.height),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius, cornerRadius)
    )
    // Top-lit highlight
    val hlW = rect.width * (1f - highlightInset * 2f)
    val hlH = rect.height * 0.18f
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(Color.White.copy(alpha = 0.25f), Color.White.copy(alpha = 0f)),
            startY = rect.top, endY = rect.top + hlH * 2f
        ),
        topLeft = Offset(rect.left + rect.width * highlightInset, rect.top + rect.height * 0.06f),
        size = androidx.compose.ui.geometry.Size(hlW, hlH),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius * 0.8f, cornerRadius * 0.8f)
    )
    if (rim) {
        drawRoundRect(
            color = darkenColor(base, 0.30f).copy(alpha = 0.4f),
            topLeft = Offset(rect.left, rect.top),
            size = androidx.compose.ui.geometry.Size(rect.width, rect.height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius, cornerRadius),
            style = Stroke(width = 1.4f)
        )
    }
}

internal fun DrawScope.drawGroundShadow(
    centerX: Float, centerY: Float,
    width: Float, height: Float, alpha: Float
) {
    drawOval(
        brush = Brush.radialGradient(
            colors = listOf(
                Color.Black.copy(alpha = alpha),
                Color.Black.copy(alpha = 0f)
            ),
            center = Offset(centerX, centerY),
            radius = width / 2f
        ),
        topLeft = Offset(centerX - width / 2f, centerY - height / 2f),
        size = androidx.compose.ui.geometry.Size(width, height)
    )
}

internal fun DrawScope.drawFaceRecess(rect: Rect, cornerRadius: Float) {
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(Color(0xFF0B0F14), Color(0xFF1A2330)),
            startY = rect.top, endY = rect.bottom
        ),
        topLeft = Offset(rect.left, rect.top),
        size = androidx.compose.ui.geometry.Size(rect.width, rect.height),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius, cornerRadius)
    )
    drawRoundRect(
        color = Color.Black.copy(alpha = 0.5f),
        topLeft = Offset(rect.left, rect.top),
        size = androidx.compose.ui.geometry.Size(rect.width, rect.height),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius, cornerRadius),
        style = Stroke(width = 1.5f)
    )
}

internal fun DrawScope.drawAntennaTip(center: Offset, radius: Float, color: Color, glowIntensity: Float) {
    // Outer glow halo
    val haloR = radius * (3f + glowIntensity * 1.5f)
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                color.copy(alpha = 0.35f * glowIntensity.coerceIn(0f, 1.5f)),
                color.copy(alpha = 0f)
            ),
            center = center, radius = haloR
        ),
        radius = haloR, center = center
    )
    // Solid ball with highlight
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color.White, color, darkenColor(color, 0.2f)),
            center = Offset(center.x - radius * 0.3f, center.y - radius * 0.3f),
            radius = radius * 1.4f
        ),
        radius = radius, center = center
    )
}

// =============================================================================
// EYE OVERLAYS — drawn into a single eye slot (rect-ish area centered on cx,cy)
// =============================================================================

// Love-mood heart palette — kept INSIDE drawHeartEye so the caller can keep
// passing whatever the active eye color is (cyan, green, …) and we still
// always render a real pink/red heart. Hearts that match the eye-color
// theme look like geometric V's, not hearts.
private val HEART_LIGHT = Color(0xFFFF8FB1)   // soft pink top highlight
private val HEART_MID   = Color(0xFFFF4D7E)   // candy pink body
private val HEART_DEEP  = Color(0xFFD9275A)   // deep rose shadow

internal fun DrawScope.drawHeartEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    color: Color,           // ignored — hearts use the fixed love palette above
    pulse01: Float
) {
    val scale = 0.95f + pulse01 * 0.15f
    // Hearts read best slightly WIDER than tall — taller-than-wide is what
    // made the old shape look like a V.
    val w = slotW * 1.05f * scale
    val h = slotH * 0.95f * scale
    drawHeartShape(cx, cy, w, h)
}

/**
 * Plump cute heart — two real lobes + a clean point. The trick versus the
 * old version: control points pull OUTWARD past the silhouette (±0.55 w)
 * AND the side cubics drop down to ~65 % of the height before sweeping
 * inward, giving the heart a full belly instead of collapsing into a V.
 */
private fun DrawScope.drawHeartShape(
    cx: Float, cy: Float, w: Float, h: Float
) {
    val topY = cy - h / 2f
    val botY = cy + h / 2f
    val lobeR = w * 0.28f
    val lobeY = topY + lobeR
    val cleftY = lobeY - lobeR * 0.05f

    val path = Path().apply {
        // Top-center cleft between the two lobes
        moveTo(cx, cleftY)
        // LEFT lobe: arc up & over
        cubicTo(
            cx - w * 0.10f, topY,
            cx - w * 0.55f, topY,
            cx - w * 0.50f, lobeY + lobeR * 0.15f
        )
        // LEFT side: belly down to the point
        cubicTo(
            cx - w * 0.50f, topY + h * 0.65f,
            cx - w * 0.18f, botY - h * 0.05f,
            cx, botY
        )
        // RIGHT side: mirror up to the right-lobe widest point
        cubicTo(
            cx + w * 0.18f, botY - h * 0.05f,
            cx + w * 0.50f, topY + h * 0.65f,
            cx + w * 0.50f, lobeY + lobeR * 0.15f
        )
        // RIGHT lobe: arc up & back to the cleft
        cubicTo(
            cx + w * 0.55f, topY,
            cx + w * 0.10f, topY,
            cx, cleftY
        )
        close()
    }

    // Soft outer glow
    for (i in 4 downTo 1) {
        drawPath(
            path = path,
            color = HEART_MID.copy(alpha = 0.07f * i / 4f),
            style = Stroke(width = i * 7f)
        )
    }

    // Main pink fill
    drawPath(
        path = path,
        brush = Brush.verticalGradient(
            colors = listOf(HEART_LIGHT, HEART_MID, HEART_DEEP),
            startY = topY, endY = botY
        )
    )

    // Specular highlight on the upper-left lobe
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color.White.copy(alpha = 0.65f), Color.Transparent),
            center = Offset(cx - w * 0.22f, lobeY - lobeR * 0.15f),
            radius = w * 0.16f
        ),
        radius = w * 0.16f,
        center = Offset(cx - w * 0.22f, lobeY - lobeR * 0.15f)
    )
    // Smaller secondary highlight on the right lobe
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color.White.copy(alpha = 0.30f), Color.Transparent),
            center = Offset(cx + w * 0.18f, lobeY - lobeR * 0.05f),
            radius = w * 0.08f
        ),
        radius = w * 0.08f,
        center = Offset(cx + w * 0.18f, lobeY - lobeR * 0.05f)
    )
}

internal fun DrawScope.drawRainEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    accent: Color, phase: Float
) {
    drawCloudShape(cx, cy - slotH * 0.18f, slotW * 0.85f, slotH * 0.45f, Color(0xFFE6ECF3))
    val dropColor = Color(0xFF6BB8FF)
    repeat(3) { i ->
        val t = ((phase + i * 0.33f) % 1f)
        val dropX = cx + (i - 1) * slotW * 0.20f
        val startY = cy - slotH * 0.05f
        val endY = cy + slotH * 0.45f
        val dropY = startY + (endY - startY) * t
        val alpha = (1f - kotlin.math.abs(t - 0.5f) * 1.5f).coerceIn(0f, 1f)
        drawLine(
            color = dropColor.copy(alpha = alpha),
            start = Offset(dropX, dropY - slotH * 0.04f),
            end = Offset(dropX, dropY + slotH * 0.04f),
            strokeWidth = slotW * 0.05f, cap = StrokeCap.Round
        )
    }
}

internal fun DrawScope.drawSnowEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    accent: Color, phase: Float
) {
    drawCloudShape(cx, cy - slotH * 0.18f, slotW * 0.85f, slotH * 0.45f, Color(0xFFE6ECF3))
    repeat(4) { i ->
        val t = ((phase + i * 0.25f) % 1f)
        val baseX = cx + (i - 1.5f) * slotW * 0.16f
        val swayX = baseX + sin(t * 2 * PI.toFloat() + i) * slotW * 0.04f
        val startY = cy - slotH * 0.05f
        val endY = cy + slotH * 0.45f
        val flakeY = startY + (endY - startY) * t
        val r = slotW * 0.04f
        val alpha = (1f - kotlin.math.abs(t - 0.5f) * 1.4f).coerceIn(0f, 1f)
        drawCircle(
            color = Color.White.copy(alpha = alpha),
            radius = r, center = Offset(swayX, flakeY)
        )
    }
}

internal fun DrawScope.drawSunEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    accent: Color, phase: Float
) {
    val sunR = slotW * 0.32f
    // Rays
    val rayLen = slotW * 0.18f
    val rotation = phase * 360f * 0.2f
    rotate(degrees = rotation, pivot = Offset(cx, cy)) {
        for (i in 0 until 8) {
            val angle = (i * 45f) * (PI / 180f).toFloat()
            val x1 = cx + cos(angle) * (sunR + slotW * 0.04f)
            val y1 = cy + sin(angle) * (sunR + slotW * 0.04f)
            val x2 = cx + cos(angle) * (sunR + slotW * 0.04f + rayLen)
            val y2 = cy + sin(angle) * (sunR + slotW * 0.04f + rayLen)
            drawLine(
                color = Color(0xFFFFD43B),
                start = Offset(x1, y1), end = Offset(x2, y2),
                strokeWidth = slotW * 0.04f, cap = StrokeCap.Round
            )
        }
    }
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color(0xFFFFE066), Color(0xFFFFAA00)),
            center = Offset(cx - sunR * 0.2f, cy - sunR * 0.2f),
            radius = sunR * 1.2f
        ),
        radius = sunR, center = Offset(cx, cy)
    )
}

internal fun DrawScope.drawThunderEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    accent: Color, phase: Float
) {
    drawCloudShape(cx, cy - slotH * 0.18f, slotW * 0.85f, slotH * 0.45f, Color(0xFFB5C0CC))
    // Bolt flickers — visible only on certain phase ranges
    val flicker = phase < 0.3f || (phase in 0.4f..0.55f)
    if (flicker) {
        val boltColor = Color(0xFFFFE066)
        val path = Path().apply {
            val topY = cy + slotH * 0.0f
            val botY = cy + slotH * 0.42f
            moveTo(cx + slotW * 0.05f, topY)
            lineTo(cx - slotW * 0.10f, cy + slotH * 0.18f)
            lineTo(cx, cy + slotH * 0.18f)
            lineTo(cx - slotW * 0.05f, botY)
            lineTo(cx + slotW * 0.15f, cy + slotH * 0.16f)
            lineTo(cx + slotW * 0.02f, cy + slotH * 0.16f)
            close()
        }
        // Glow
        for (i in 3 downTo 1) {
            drawPath(path, color = boltColor.copy(alpha = 0.18f * i / 3f),
                style = Stroke(width = i * 5f))
        }
        drawPath(path, color = boltColor)
    }
}

internal fun DrawScope.drawCloudEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    accent: Color, phase: Float
) {
    val drift = sin(phase * 2 * PI.toFloat()) * slotW * 0.05f
    drawCloudShape(cx + drift, cy + slotH * 0.05f,
        slotW * 0.95f, slotH * 0.55f, Color(0xFFD9E0EA))
    drawCloudShape(cx - drift * 0.6f - slotW * 0.18f, cy - slotH * 0.10f,
        slotW * 0.55f, slotH * 0.35f, Color(0xFFEEF2F7))
}

private fun DrawScope.drawCloudShape(cx: Float, cy: Float, w: Float, h: Float, color: Color) {
    val r1 = h * 0.55f
    drawCircle(color = color, radius = r1, center = Offset(cx - w * 0.22f, cy + h * 0.05f))
    drawCircle(color = color, radius = r1 * 1.15f, center = Offset(cx, cy - h * 0.10f))
    drawCircle(color = color, radius = r1, center = Offset(cx + w * 0.24f, cy + h * 0.05f))
    drawRoundRect(
        color = color,
        topLeft = Offset(cx - w * 0.32f, cy + h * 0.0f),
        size = androidx.compose.ui.geometry.Size(w * 0.64f, h * 0.40f),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(h * 0.20f, h * 0.20f)
    )
}

internal fun DrawScope.drawWebSearchEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    accent: Color, phase: Float
) {
    val r = kotlin.math.min(slotW, slotH) * 0.42f
    // Globe body
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(lightenColor(accent, 0.25f), accent, darkenColor(accent, 0.20f)),
            center = Offset(cx - r * 0.3f, cy - r * 0.3f),
            radius = r * 1.4f
        ),
        radius = r, center = Offset(cx, cy)
    )
    // Latitude lines
    val gridColor = Color.White.copy(alpha = 0.55f)
    val stroke = Stroke(width = slotW * 0.012f)
    for (i in -1..1) {
        val yOff = i * r * 0.45f
        val ovalH = r * 2f * kotlin.math.sqrt((1f - (yOff / r).let { it * it }).coerceAtLeast(0.05f))
        drawLine(
            color = gridColor,
            start = Offset(cx - ovalH / 2f, cy + yOff),
            end = Offset(cx + ovalH / 2f, cy + yOff),
            strokeWidth = stroke.width
        )
    }
    // Longitude lines (drawn as ellipses)
    for (i in 0..2) {
        val ellipseW = r * 2f * (1f - i * 0.35f).coerceAtLeast(0.15f)
        drawOval(
            color = gridColor,
            topLeft = Offset(cx - ellipseW / 2f, cy - r),
            size = androidx.compose.ui.geometry.Size(ellipseW, r * 2f),
            style = stroke
        )
    }
    // Outline
    drawCircle(color = Color.White.copy(alpha = 0.6f), radius = r,
        center = Offset(cx, cy), style = Stroke(width = slotW * 0.015f))

    // Scanning ring sweeping around the globe
    val sweepAngle = phase * 360f
    rotate(degrees = sweepAngle, pivot = Offset(cx, cy)) {
        drawArc(
            color = Color(0xFFFFFFFF),
            startAngle = -20f, sweepAngle = 40f,
            useCenter = false,
            topLeft = Offset(cx - r - slotW * 0.04f, cy - r - slotW * 0.04f),
            size = androidx.compose.ui.geometry.Size(
                (r + slotW * 0.04f) * 2f,
                (r + slotW * 0.04f) * 2f
            ),
            style = Stroke(width = slotW * 0.025f, cap = StrokeCap.Round)
        )
    }
}

internal fun DrawScope.drawClockEye(
    cx: Float, cy: Float, slotW: Float, slotH: Float,
    accent: Color, digits: String
) {
    // 7-segment digital number rendered with two characters.
    // Uses the eye accent color (not yellow) and adds breathing space between
    // digits so HH and MM are easy to read at small sizes.
    val text = digits.padStart(2, '0').take(2)
    val charW = slotW * 0.36f
    val charH = slotH * 0.72f
    val gap = slotW * 0.18f                 // wider gap so digits don't touch
    val totalW = charW * 2 + gap
    val startX = cx - totalW / 2f
    val topY = cy - charH / 2f
    val color = accent                       // match the rest of the eyes

    for ((i, ch) in text.withIndex()) {
        val left = startX + i * (charW + gap)
        drawSevenSegment(
            digit = ch.digitToIntOrNull() ?: 0,
            left = left, top = topY,
            width = charW, height = charH,
            color = color
        )
    }
}

/**
 * Bare-bones 7-segment digit. Segments are simple capsules.
 *
 *   aaa
 *  f   b
 *  f   b
 *   ggg
 *  e   c
 *  e   c
 *   ddd
 */
private fun DrawScope.drawSevenSegment(
    digit: Int,
    left: Float, top: Float, width: Float, height: Float,
    color: Color
) {
    val segMap = mapOf(
        0 to setOf("a", "b", "c", "d", "e", "f"),
        1 to setOf("b", "c"),
        2 to setOf("a", "b", "g", "e", "d"),
        3 to setOf("a", "b", "g", "c", "d"),
        4 to setOf("f", "g", "b", "c"),
        5 to setOf("a", "f", "g", "c", "d"),
        6 to setOf("a", "f", "g", "e", "c", "d"),
        7 to setOf("a", "b", "c"),
        8 to setOf("a", "b", "c", "d", "e", "f", "g"),
        9 to setOf("a", "b", "c", "d", "f", "g"),
    )
    val on = segMap[digit] ?: emptySet()
    // Bolder strokes — was 0.18; bumped to 0.26 so the digits read as bold.
    val thickness = width * 0.26f
    val midY = top + height / 2f
    val rightX = left + width
    val bottomY = top + height

    val onColor = color
    val offColor = color.copy(alpha = 0.08f)

    fun seg(name: String, x1: Float, y1: Float, x2: Float, y2: Float) {
        // Glow for the active segments to match the rest of the eye treatment.
        if (name in on) {
            for (i in 3 downTo 1) {
                drawLine(
                    color = color.copy(alpha = 0.10f * i / 3f),
                    start = Offset(x1, y1), end = Offset(x2, y2),
                    strokeWidth = thickness + i * 4f, cap = StrokeCap.Round
                )
            }
        }
        drawLine(
            color = if (name in on) onColor else offColor,
            start = Offset(x1, y1), end = Offset(x2, y2),
            strokeWidth = thickness, cap = StrokeCap.Round
        )
    }
    val pad = thickness * 0.6f
    seg("a", left + pad, top, rightX - pad, top)                       // top
    seg("g", left + pad, midY, rightX - pad, midY)                     // middle
    seg("d", left + pad, bottomY, rightX - pad, bottomY)               // bottom
    seg("f", left, top + pad, left, midY - pad)                        // top-left
    seg("e", left, midY + pad, left, bottomY - pad)                    // bottom-left
    seg("b", rightX, top + pad, rightX, midY - pad)                    // top-right
    seg("c", rightX, midY + pad, rightX, bottomY - pad)                // bottom-right
}
