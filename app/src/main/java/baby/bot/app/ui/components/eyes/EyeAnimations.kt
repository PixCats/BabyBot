package baby.bot.app.ui.components.eyes

import androidx.compose.animation.core.*
import androidx.compose.runtime.*
import baby.bot.app.model.BabyBotState
import kotlinx.coroutines.delay

/**
 * State object bundling all animation values BabyBotEyes needs for a given
 * BabyBotState. Keeps the main Composable clean.
 */
data class EyeAnimState(
    val width: Float,
    val height: Float,
    val corner: Float,
    val topSkew: Float,
    val bottomCurve: Float,
    val yOffset: Float,
    val gazeX: Float,
    val pulse: Float,
    val talkScale: Float
)

/**
 * Drives the periodic blink loop. Returns a state that's true for ~110ms each
 * blink, toggled at random intervals in IDLE/LISTENING states.
 *
 * Also periodically triggers a DOUBLE-BLINK mannerism - two quick blinks in
 * succession - to make him feel alive.
 *
 * # The blink-stuck-shut bug (fixed)
 *
 * When the state changes (e.g. user sends a prompt -> THINKING), this
 * LaunchedEffect cancels the running coroutine. If cancellation happens
 * DURING the eyes-closed half of a blink cycle (between
 * `isBlinking.value = true` and `isBlinking.value = false`), the closing
 * `false` write never runs and `isBlinking` stays at true. Downstream,
 * `eyeHeight = if (isBlinking) 0.05f else ...` collapses the eyes to a
 * flat line which sticks through the entire next state (THINKING,
 * SEARCHING, RESPONDING) until IDLE returns and a fresh blink cycle
 * runs `isBlinking.value = false` again.
 *
 * The try/finally guarantees `isBlinking` is reset on any exit path -
 * normal loop completion, cancellation mid-delay, exception, anything.
 * Compose's cancellation throws a CancellationException which propagates
 * through `delay`, but `finally` blocks still execute (CE is just a
 * regular Throwable as far as try/finally is concerned). This is the
 * idiomatic Kotlin coroutines pattern for cleanup-on-cancel.
 */
@Composable
fun rememberBlinkState(state: BabyBotState): State<Boolean> {
    val isBlinking = remember { mutableStateOf(false) }
    LaunchedEffect(state) {
        try {
            while (state == BabyBotState.IDLE || state == BabyBotState.LISTENING) {
                delay((2500L..5500L).randomLong())

                // 15% chance of double-blink (two quick blinks in a row)
                val doubleBlink = kotlin.random.Random.nextFloat() < 0.15f

                isBlinking.value = true
                delay(110)
                isBlinking.value = false
                delay(40)

                if (doubleBlink) {
                    delay(120)
                    isBlinking.value = true
                    delay(90)
                    isBlinking.value = false
                    delay(30)
                }
            }
        } finally {
            // Always reset on any exit path - normal loop end, state-change
            // cancellation, or exception. Without this, mid-blink
            // cancellation leaves the eyes stuck as a closed line through
            // the entire next state. Cheap insurance: a one-line write
            // that runs at most once per state transition.
            isBlinking.value = false
        }
    }
    return isBlinking
}

/**
 * Horizontal gaze. During IDLE, picks from a richer set of movements
 * periodically - gentle drifts, look-arounds, occasional "glance at you" beats.
 */
@Composable
fun rememberGazeX(state: BabyBotState): State<Float> {
    val gazeX = remember { Animatable(0f) }
    LaunchedEffect(state) {
        when (state) {
            BabyBotState.IDLE -> {
                while (true) {
                    // Weighted toward center so he doesn't look constantly distracted
                    val options = listOf(
                        -0.18f, -0.12f, -0.05f,
                        0f, 0f, 0f,
                        0.05f, 0.12f, 0.18f
                    )
                    val tx = options.random()
                    val speed = (600..1500).randomInt()
                    gazeX.animateTo(tx, tween(speed, easing = EaseInOutSine))
                    delay((900L..2400L).randomLong())
                }
            }
            BabyBotState.SEARCHING -> {
                while (true) {
                    gazeX.animateTo(-0.18f, tween(500, easing = EaseInOutSine))
                    gazeX.animateTo(0.18f, tween(500, easing = EaseInOutSine))
                }
            }
            else -> gazeX.animateTo(0f, tween(300))
        }
    }
    return gazeX.asState()
}

/**
 * Idle mannerisms - occasional behaviors that temporarily override the default
 * shape. Returns null when nothing special is happening (caller uses its own
 * shape); returns a shape when a mannerism is active.
 *
 * Picks randomly from: yawn (slow squeeze + back), eye-roll (drift up then
 * center), shake-awake (small vertical wobble). Only runs during IDLE.
 */
@Composable
fun rememberIdleMannerism(state: BabyBotState): State<EyeShape?> {
    val shape = remember { mutableStateOf<EyeShape?>(null) }
    LaunchedEffect(state) {
        if (state != BabyBotState.IDLE) {
            shape.value = null
            return@LaunchedEffect
        }
        while (true) {
            // Wait 10-25s between mannerisms so they feel natural, not frantic
            delay((10_000L..25_000L).randomLong())
            if (state != BabyBotState.IDLE) return@LaunchedEffect

            when ((0..2).random()) {
                0 -> {
                    // Yawn: squeeze mostly closed, hold, back to normal
                    shape.value = EyeShape.SLEEPY
                    delay(800)
                    shape.value = null
                }
                1 -> {
                    // Eye-roll implied via squint briefly
                    shape.value = EyeShape.SQUINT
                    delay(400)
                    shape.value = null
                }
                2 -> {
                    // Curious head-tilt equivalent
                    shape.value = EyeShape.CURIOUS
                    delay(700)
                    shape.value = null
                }
            }
        }
    }
    return shape
}

/**
 * Gentle breathing pulse used during THINKING state.
 * 97%..103% scale on a 900ms cycle.
 */
@Composable
fun rememberThinkingPulse(state: BabyBotState): State<Float> {
    val transition = rememberInfiniteTransition(label = "thinkPulse")
    val pulse by transition.animateFloat(
        initialValue = 0.97f, targetValue = 1.03f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = EaseInOutSine),
            repeatMode = RepeatMode.Reverse
        ), label = "pulse"
    )
    return remember(state, pulse) {
        derivedStateOf { if (state == BabyBotState.THINKING) pulse else 1f }
    }
}

/**
 * Faster squish pulse used during RESPONDING state to suggest talking.
 * 88%..100% vertical scale on a 220ms cycle.
 */
@Composable
fun rememberTalkScale(state: BabyBotState): State<Float> {
    val transition = rememberInfiniteTransition(label = "talk")
    val talk by transition.animateFloat(
        initialValue = 0.88f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(220, easing = EaseInOutSine),
            repeatMode = RepeatMode.Reverse
        ), label = "talk"
    )
    return remember(state, talk) {
        derivedStateOf { if (state == BabyBotState.RESPONDING) talk else 1f }
    }
}

// ---- Small random helpers ----

internal fun LongRange.randomLong(): Long =
    first + kotlin.random.Random.nextLong(last - first + 1)

internal fun IntRange.randomInt(): Int =
    first + kotlin.random.Random.nextInt(last - first + 1)
