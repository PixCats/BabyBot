package baby.bot.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import baby.bot.app.model.ScreenEffect

/**
 * Fullscreen ambient particle overlay. Renders behind the UI (alpha controlled
 * so text stays readable).
 *
 * Current effects:
 *   RAIN      - falling light-blue drops at varying speeds
 *   SUN       - golden rays emanating from top-center, pulsing gently
 *   SNOW      - slow white flakes drifting down
 *   THUNDER   - rain + occasional bright flash across the screen
 *   SPARKLES  - warm glowing dots fading in/out randomly
 *   NONE      - renders nothing (no CPU cost)
 */
@Composable
fun ScreenEffects(
    effect: ScreenEffect,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = effect != ScreenEffect.NONE,
        enter = fadeIn(tween(800)),
        exit = fadeOut(tween(1200)),
        modifier = modifier
    ) {
        when (effect) {
            ScreenEffect.RAIN -> {
                CloudLayer(dark = true)
                RainLayer(heavy = false)
            }
            ScreenEffect.THUNDER -> {
                CloudLayer(dark = true)
                ThunderLayer()
            }
            ScreenEffect.SUN -> SunLayer()
            ScreenEffect.SNOW -> {
                CloudLayer(dark = false)
                SnowLayer()
            }
            ScreenEffect.CLOUDY -> CloudLayer(dark = false)
            ScreenEffect.SPARKLES -> SparklesLayer()
            ScreenEffect.NONE -> {}
        }
    }
}

// ---- Clouds ----
//
// Each cloud is built from a sequence of overlapping circles, but rendered
// as a SINGLE filled Path so the silhouette is one solid shape - no visible
// circle outlines from overlapping alpha. The result looks like a proper
// fluffy cumulus shape: bumpy round top, flat-ish bottom.
//
// Drift slowly across the top portion of the screen, wrapping seamlessly.

private data class CloudPuff(
    val xOff: Float,    // horizontal offset relative to anchor (in puff-radius units)
    val yOff: Float,    // vertical offset (in puff-radius units, negative = up)
    val rScale: Float   // size scale (1.0 = standard puff)
)

private data class Cloud(
    val yFrac: Float,            // vertical position (0-1, biased toward top)
    val widthFrac: Float,        // base width as fraction of screen
    val speed: Float,            // drift rate
    val phase: Float,            // initial x offset
    val alpha: Float,            // overall opacity
    val puffs: List<CloudPuff>
)

@Composable
private fun CloudLayer(dark: Boolean) {
    val clouds = remember {
        List(5) { idx ->
            // Build a cumulus silhouette: a row of bumps along the top with
            // a couple of bigger central bumps. Bottom is implicitly flat
            // because all puffs sit on roughly the same baseline.
            val puffCount = (5..7).random()
            val puffs = mutableListOf<CloudPuff>()
            for (i in 0 until puffCount) {
                val t = i.toFloat() / (puffCount - 1).coerceAtLeast(1)
                // X spread: -1 to +1 across the puff count
                val xOff = (t - 0.5f) * (puffCount - 1) * 0.7f
                // Y: humps higher in middle, flatter at edges (sine bump)
                val bump = kotlin.math.sin(t * Math.PI).toFloat()
                val yOff = -bump * 0.6f - kotlin.random.Random.nextFloat() * 0.15f
                // Size: middle puffs bigger
                val rScale = 0.8f + bump * 0.5f + kotlin.random.Random.nextFloat() * 0.15f
                puffs.add(CloudPuff(xOff, yOff, rScale))
            }
            Cloud(
                yFrac = 0.04f + kotlin.random.Random.nextFloat() * 0.22f,
                widthFrac = 0.35f + kotlin.random.Random.nextFloat() * 0.20f,
                speed = 0.012f + kotlin.random.Random.nextFloat() * 0.020f,
                phase = idx / 5f + kotlin.random.Random.nextFloat() * 0.15f,
                alpha = 0.55f + kotlin.random.Random.nextFloat() * 0.25f,
                puffs = puffs
            )
        }
    }
    val t by rememberInfiniteTransition(label = "clouds").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(60_000, easing = LinearEasing)
        ), label = "t"
    )

    val cloudColor = if (dark) Color(0xFF3D4A5A) else Color(0xFFB8C5D4)
    val cloudHighlight = if (dark) Color(0xFF55667A) else Color(0xFFE0E8F0)

    Canvas(modifier = Modifier.fillMaxSize()) {
        clouds.forEach { c ->
            val baseX = ((c.phase + t * c.speed * 50f) % 1.4f - 0.2f) * size.width
            val baseY = c.yFrac * size.height
            val cloudW = c.widthFrac * size.width
            val puffR = cloudW * 0.18f

            // Draw at three wrap positions for seamless infinite scroll
            for (wrapOffset in listOf(-1f, 0f, 1f)) {
                val anchorX = baseX + wrapOffset * size.width

                // Build ONE path containing all puffs of this cloud, then fill
                // it once. Overlapping circles in a single path merge into one
                // silhouette, no visible inner outlines.
                val cloudPath = androidx.compose.ui.graphics.Path()
                c.puffs.forEach { p ->
                    val cx = anchorX + p.xOff * puffR * 1.4f
                    val cy = baseY + p.yOff * puffR
                    val r = puffR * p.rScale
                    cloudPath.addOval(
                        androidx.compose.ui.geometry.Rect(
                            left = cx - r,
                            top = cy - r,
                            right = cx + r,
                            bottom = cy + r
                        )
                    )
                }
                // Add a flat-bottom rectangle joining the puff bases so the
                // bottom of the cloud reads as one continuous edge.
                val leftmost = c.puffs.minOf { it.xOff } * puffR * 1.4f - puffR * 0.5f
                val rightmost = c.puffs.maxOf { it.xOff } * puffR * 1.4f + puffR * 0.5f
                cloudPath.addRect(
                    androidx.compose.ui.geometry.Rect(
                        left = anchorX + leftmost,
                        top = baseY - puffR * 0.1f,
                        right = anchorX + rightmost,
                        bottom = baseY + puffR * 0.5f
                    )
                )

                // Fill the merged silhouette once - clean cloud shape
                drawPath(
                    path = cloudPath,
                    color = cloudColor.copy(alpha = c.alpha)
                )

                // Subtle highlight along the top edge to give the cloud a
                // sense of light from above. Drawn slightly smaller and
                // higher than the main shape.
                val highlightPath = androidx.compose.ui.graphics.Path()
                c.puffs.forEach { p ->
                    val cx = anchorX + p.xOff * puffR * 1.4f
                    val cy = baseY + p.yOff * puffR - puffR * 0.18f
                    val r = puffR * p.rScale * 0.7f
                    highlightPath.addOval(
                        androidx.compose.ui.geometry.Rect(
                            left = cx - r,
                            top = cy - r,
                            right = cx + r,
                            bottom = cy + r
                        )
                    )
                }
                drawPath(
                    path = highlightPath,
                    color = cloudHighlight.copy(alpha = c.alpha * 0.5f)
                )
            }
        }
    }
}

// ---- Rain ----

private data class Raindrop(
    val xFrac: Float,
    val speed: Float,     // full traversals per second
    val phase: Float,     // offset so drops don't fall in sync
    val length: Float,    // drop length as fraction of screen height
    val alpha: Float
)

@Composable
private fun RainLayer(heavy: Boolean) {
    val count = if (heavy) 80 else 45
    val drops = remember {
        List(count) {
            Raindrop(
                xFrac = kotlin.random.Random.nextFloat(),
                speed = 0.7f + kotlin.random.Random.nextFloat() * 1.3f,
                phase = kotlin.random.Random.nextFloat(),
                length = 0.05f + kotlin.random.Random.nextFloat() * 0.06f,
                alpha = 0.3f + kotlin.random.Random.nextFloat() * 0.4f
            )
        }
    }
    val t by rememberInfiniteTransition(label = "rain").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing)
        ),
        label = "t"
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
        drops.forEach { d ->
            // phase + t*speed, wrapping 0..1
            val y = ((d.phase + t * d.speed) % 1f) * (1f + d.length) - d.length
            val x = d.xFrac * size.width
            val yTop = y * size.height
            val yBot = yTop + d.length * size.height
            drawLine(
                color = Color(0xFF6BA8FF).copy(alpha = d.alpha),
                start = Offset(x, yTop),
                end = Offset(x, yBot),
                strokeWidth = 2.2f
            )
        }
    }
}

// ---- Thunder: rain + occasional full-screen flash ----

@Composable
private fun ThunderLayer() {
    RainLayer(heavy = true)

    // Flash alpha that briefly jumps near 1 and fades
    val flashAlpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay((3500L..9000L).random())
            flashAlpha.snapTo(0.7f)
            flashAlpha.animateTo(0f, tween(500, easing = EaseOutCubic))
        }
    }
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(Color.White.copy(alpha = flashAlpha.value * 0.25f))
    }
}

// ---- Sun ----

@Composable
private fun SunLayer() {
    val pulse by rememberInfiniteTransition(label = "sun").animateFloat(
        initialValue = 0.6f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2400, easing = EaseInOutSine),
            repeatMode = RepeatMode.Reverse
        ), label = "pulse"
    )
    val rayRotation by rememberInfiniteTransition(label = "sunRotate").animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(30_000, easing = LinearEasing)
        ), label = "rotate"
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
        val cx = size.width / 2f
        val cy = size.height * 0.15f
        val coreR = size.minDimension * 0.08f * pulse

        // Soft glow halo
        drawCircle(
            color = Color(0xFFFFE066).copy(alpha = 0.18f),
            radius = coreR * 2.5f,
            center = Offset(cx, cy)
        )
        // Core
        drawCircle(
            color = Color(0xFFFFE066).copy(alpha = 0.5f),
            radius = coreR,
            center = Offset(cx, cy)
        )

        // Slowly-rotating rays
        val rayCount = 12
        val rayLen = size.minDimension * 0.22f
        for (i in 0 until rayCount) {
            val angleDeg = (360f / rayCount) * i + rayRotation
            val rad = Math.toRadians(angleDeg.toDouble())
            val sx = cx + (coreR * 1.4f * Math.cos(rad)).toFloat()
            val sy = cy + (coreR * 1.4f * Math.sin(rad)).toFloat()
            val ex = cx + (rayLen * pulse * Math.cos(rad)).toFloat()
            val ey = cy + (rayLen * pulse * Math.sin(rad)).toFloat()
            drawLine(
                color = Color(0xFFFFE066).copy(alpha = 0.35f),
                start = Offset(sx, sy),
                end = Offset(ex, ey),
                strokeWidth = 3f,
                cap = androidx.compose.ui.graphics.StrokeCap.Round
            )
        }
    }
}

// ---- Snow ----

private data class Snowflake(
    val xFracStart: Float,
    val xDrift: Float,     // amplitude of horizontal wobble
    val speed: Float,
    val phase: Float,
    val size: Float,       // dp-ish
    val alpha: Float
)

@Composable
private fun SnowLayer() {
    val flakes = remember {
        List(60) {
            Snowflake(
                xFracStart = kotlin.random.Random.nextFloat(),
                xDrift = 0.03f + kotlin.random.Random.nextFloat() * 0.05f,
                speed = 0.12f + kotlin.random.Random.nextFloat() * 0.18f,
                phase = kotlin.random.Random.nextFloat(),
                size = 2.5f + kotlin.random.Random.nextFloat() * 3f,
                alpha = 0.4f + kotlin.random.Random.nextFloat() * 0.4f
            )
        }
    }
    val t by rememberInfiniteTransition(label = "snow").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(6000, easing = LinearEasing)
        ), label = "t"
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
        flakes.forEach { f ->
            val yNorm = (f.phase + t * f.speed) % 1f
            val wobbleT = (t + f.phase) * Math.PI * 2
            val xNorm = f.xFracStart + f.xDrift * Math.sin(wobbleT).toFloat()
            drawCircle(
                color = Color.White.copy(alpha = f.alpha),
                radius = f.size,
                center = Offset(xNorm * size.width, yNorm * size.height)
            )
        }
    }
}

// ---- Sparkles ----

private data class Sparkle(
    val xFrac: Float,
    val yFrac: Float,
    val phase: Float,
    val size: Float
)

@Composable
private fun SparklesLayer() {
    val sparkles = remember {
        List(30) {
            Sparkle(
                xFrac = kotlin.random.Random.nextFloat(),
                yFrac = kotlin.random.Random.nextFloat(),
                phase = kotlin.random.Random.nextFloat(),
                size = 1.5f + kotlin.random.Random.nextFloat() * 3.5f
            )
        }
    }
    val t by rememberInfiniteTransition(label = "sparkle").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(3000, easing = LinearEasing)
        ), label = "t"
    )
    Canvas(modifier = Modifier.fillMaxSize()) {
        sparkles.forEach { s ->
            // Pulse each sparkle with a sine wave offset by its phase
            val brightness = (Math.sin((t + s.phase) * Math.PI * 2).toFloat() + 1f) / 2f
            val alpha = brightness * 0.8f
            drawCircle(
                color = Color(0xFF00E5FF).copy(alpha = alpha),
                radius = s.size,
                center = Offset(s.xFrac * size.width, s.yFrac * size.height)
            )
        }
    }
}

private fun LongRange.random(): Long =
    first + kotlin.random.Random.nextLong(last - first + 1)
