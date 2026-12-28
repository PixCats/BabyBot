package baby.bot.app.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.model.BabyBotState
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.ui.theme.BabyBotSurface

/**
 * Animated activity indicator shown above the eyes.
 *
 * Uses Canvas-drawn dots/gear/magnifier instead of emoji so rendering is
 * consistent across fonts (some Android fonts don't have U+2699 gear, etc).
 *
 * Variants:
 *   THINKING   -> three dots bouncing in sequence (like iOS typing indicator)
 *   SEARCHING  -> spinning magnifier circle
 *   EXECUTING  -> rotating gear
 *   ERROR      -> static exclamation
 *   IDLE/etc   -> nothing
 */
@Composable
fun StateIndicator(
    state: BabyBotState,
    modifier: Modifier = Modifier
) {
    // Early-out when there's nothing to show
    if (state == BabyBotState.IDLE ||
        state == BabyBotState.LISTENING ||
        state == BabyBotState.RESPONDING ||
        state == BabyBotState.TYPING) {
        return
    }

    // Wrap in a pill-shaped halo so it's always visible against any background
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(BabyBotSurface.copy(alpha = 0.7f))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        when (state) {
            BabyBotState.THINKING -> ThreeDotsAnim()
            BabyBotState.SEARCHING -> SpinningMagnifier()
            BabyBotState.EXECUTING -> SpinningGear()
            BabyBotState.ERROR -> ExclamationMark()
            else -> {}
        }
    }
}

/** Three dots that wave in and out in sequence - classic "thinking" feel. */
@Composable
private fun ThreeDotsAnim() {
    val transition = rememberInfiniteTransition(label = "dots")
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(3) { index ->
            val delayMs = index * 160
            val alpha by transition.animateFloat(
                initialValue = 0.3f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(500, delayMillis = delayMs, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "dotAlpha$index"
            )
            val scale by transition.animateFloat(
                initialValue = 0.6f,
                targetValue = 1.1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(500, delayMillis = delayMs, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "dotScale$index"
            )
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .scale(scale)
                    .alpha(alpha)
                    .clip(CircleShape)
                    .background(BabyBotAccent)
            )
        }
    }
}

/** Rotating gear drawn via Canvas. */
@Composable
private fun SpinningGear() {
    val rotation by rememberInfiniteTransition(label = "gearSpin")
        .animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(2000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "rotation"
        )
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .rotate(rotation)
    ) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val outerRadius = size.minDimension / 2f * 0.95f
        val innerRadius = outerRadius * 0.55f
        val toothCount = 8

        // Build gear path: alternate between outer and inner radius around circle
        val path = Path()
        for (i in 0 until toothCount * 2) {
            val angle = i * (Math.PI / toothCount)
            val r = if (i % 2 == 0) outerRadius else innerRadius
            val x = cx + (r * kotlin.math.cos(angle)).toFloat()
            val y = cy + (r * kotlin.math.sin(angle)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        drawPath(path = path, color = BabyBotAccent)

        // Hollow center
        drawCircle(
            color = BabyBotSurface,
            radius = outerRadius * 0.25f,
            center = Offset(cx, cy)
        )
    }
}

/** Spinning magnifier - circle + handle rotating around. */
@Composable
private fun SpinningMagnifier() {
    val rotation by rememberInfiniteTransition(label = "magSpin")
        .animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(2500, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "rotation"
        )
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .rotate(rotation)
    ) {
        val cx = size.width * 0.4f
        val cy = size.height * 0.4f
        val ringR = size.minDimension / 2f * 0.55f
        val strokeW = size.minDimension * 0.12f

        drawCircle(
            color = BabyBotAccent,
            radius = ringR,
            center = Offset(cx, cy),
            style = Stroke(width = strokeW)
        )
        // Handle - diagonal line from bottom-right of circle out to corner
        val handleStart = Offset(
            cx + (ringR * 0.7f),
            cy + (ringR * 0.7f)
        )
        val handleEnd = Offset(
            cx + (ringR * 1.6f),
            cy + (ringR * 1.6f)
        )
        drawLine(
            color = BabyBotAccent,
            start = handleStart,
            end = handleEnd,
            strokeWidth = strokeW
        )
    }
}

/** Solid exclamation mark for error state. */
@Composable
private fun ExclamationMark() {
    Text(
        text = "!",
        color = Color(0xFFFF6B6B),
        fontSize = 22.sp,
        fontWeight = FontWeight.Black
    )
}