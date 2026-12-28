package baby.bot.app.ui.components.eyes

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope

/**
 * Core Canvas draw routine for a single eye. Everything about the visual
 * presentation of an eye lives here - path construction, glow, gradient fill,
 * highlight reflection.
 */
fun DrawScope.drawEye(
    eyeColor: Color,
    widthScale: Float,
    heightScale: Float,
    cornerRadiusFrac: Float,
    topSkew: Float,
    bottomCurve: Float,
    yOffsetFrac: Float,
    gazeXFrac: Float
) {
    val w = size.width
    val h = size.height
    val cx = w / 2f + gazeXFrac * w * 0.15f
    val cy = h / 2f + yOffsetFrac * h

    val eyeW = w * 0.9f * widthScale
    val eyeH = h * 0.86f * heightScale.coerceAtLeast(0.04f)
    val cr = (minOf(eyeW, eyeH) * cornerRadiusFrac).coerceAtLeast(2f)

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
        } else {
            lineTo(left + cr, bottom)
        }

        quadraticBezierTo(left, bottom, left, bottom - cr)
        lineTo(left, topY1 + cr)
        quadraticBezierTo(left, topY1, left + cr, topY1)
        close()
    }

    // Soft outer glow (4 layered strokes of increasing width)
    for (i in 4 downTo 1) {
        drawPath(
            path = path,
            color = eyeColor.copy(alpha = 0.06f * i / 4f),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = i * 10f)
        )
    }

    // Main fill with vertical gradient for depth
    drawPath(
        path = path,
        brush = Brush.verticalGradient(
            colors = listOf(
                lightenColor(eyeColor, 0.08f),
                eyeColor,
                darkenColor(eyeColor, 0.18f)
            ),
            startY = top,
            endY = bottom
        )
    )

    // Soft highlight top-left to add life
    val highlightCx = cx - eyeW * 0.22f
    val highlightCy = cy - eyeH * 0.22f
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color.White.copy(alpha = 0.35f), Color.Transparent),
            center = Offset(highlightCx, highlightCy),
            radius = eyeW * 0.2f
        ),
        radius = eyeW * 0.2f,
        center = Offset(highlightCx, highlightCy)
    )
}

internal fun lightenColor(c: Color, amount: Float): Color = Color(
    red = (c.red + amount).coerceAtMost(1f),
    green = (c.green + amount).coerceAtMost(1f),
    blue = (c.blue + amount).coerceAtMost(1f),
    alpha = c.alpha
)

internal fun darkenColor(c: Color, amount: Float): Color = Color(
    red = (c.red - amount).coerceAtLeast(0f),
    green = (c.green - amount).coerceAtLeast(0f),
    blue = (c.blue - amount).coerceAtLeast(0f),
    alpha = c.alpha
)
