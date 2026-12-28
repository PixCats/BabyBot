package baby.bot.app.ui.components.robot

import androidx.compose.animation.core.*
import androidx.compose.runtime.*
import baby.bot.app.model.BabyBotState
import baby.bot.app.model.Mood
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pose / animation values driving the whole robot at a given moment.
 * Composed from the current [BabyBotState] and [Mood].
 */
data class RobotPosture(
    val bodyYOffsetFrac: Float,    // -ve = lift, +ve = sink
    val leanRadians: Float,        // body rotation (head-tilt analogue)
    val shoulderSlumpFrac: Float,  // 0..1 — affects shadow + arm tuck
    val armSwingRad: Float,        // arms rotate outward
    val antennaWobbleRad: Float,   // antenna tip sway
    val antennaGlow: Float         // 0..1 brightness multiplier on tip halo
)

@Composable
fun rememberRobotPosture(state: BabyBotState, mood: Mood): State<RobotPosture> {
    // ---- Targets driven by state + mood ----
    val targetBodyY = when {
        mood == Mood.SAD -> 0.012f
        mood == Mood.SLEEPY -> 0.018f
        mood == Mood.PROUD -> -0.010f
        mood == Mood.EXCITED -> -0.006f
        else -> 0f
    }
    val targetLean = when {
        mood == Mood.CURIOUS -> 0.10f
        mood == Mood.CONFUSED -> -0.12f
        mood == Mood.EMBARRASSED -> 0.06f
        mood == Mood.SUSPICIOUS -> -0.06f
        else -> 0f
    }
    val targetSlump = when {
        mood == Mood.SAD -> 0.7f
        mood == Mood.SLEEPY -> 0.55f
        mood == Mood.EMBARRASSED -> 0.35f
        else -> 0f
    }
    val targetArm = when {
        mood == Mood.HAPPY || mood == Mood.EXCITED || mood == Mood.PROUD || mood == Mood.LOVE -> 0.45f
        mood == Mood.MISCHIEVOUS -> 0.20f
        mood == Mood.SAD || mood == Mood.SLEEPY -> -0.10f
        else -> 0.05f
    }

    val bodyY by animateFloatAsState(targetBodyY, tween(700, easing = EaseInOutCubic), label = "by")
    val lean by animateFloatAsState(targetLean, tween(600, easing = EaseInOutCubic), label = "ln")
    val slump by animateFloatAsState(targetSlump, tween(700), label = "sl")
    val armBase by animateFloatAsState(targetArm, tween(500), label = "arm")

    // ---- Continuous breathing / bob ----
    val infinite = rememberInfiniteTransition(label = "robotInf")
    val breath by infinite.animateFloat(
        initialValue = -0.004f, targetValue = 0.004f,
        animationSpec = infiniteRepeatable(tween(2400, easing = EaseInOutSine), RepeatMode.Reverse),
        label = "breath"
    )

    // Excited bounce / responding bob / sad gentle sway
    val bounce by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(if (mood == Mood.EXCITED) 380 else 600, easing = EaseInOutSine),
            RepeatMode.Reverse
        ), label = "bounce"
    )
    val talkBob by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(220, easing = EaseInOutSine), RepeatMode.Reverse),
        label = "talkBob"
    )

    // Antenna sway — speed depends on state/mood
    val antennaPeriod = when {
        state == BabyBotState.SEARCHING -> 380
        mood == Mood.EXCITED -> 500
        mood == Mood.SLEEPY -> 2400
        else -> 1400
    }
    val antennaPhase by infinite.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(antennaPeriod, easing = LinearEasing), RepeatMode.Restart),
        label = "antPh"
    )
    val antennaAmp = when {
        state == BabyBotState.SEARCHING -> 0.45f
        mood == Mood.EXCITED -> 0.25f
        mood == Mood.SLEEPY -> 0.05f
        else -> 0.10f
    }
    val antennaWobble = sin(antennaPhase * 2f * PI.toFloat()) * antennaAmp

    // Antenna glow — pulses while THINKING, steady-bright while RESPONDING
    val glowPulse by infinite.animateFloat(
        initialValue = 0.4f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700, easing = EaseInOutSine), RepeatMode.Reverse),
        label = "glow"
    )
    val antennaGlow = when (state) {
        BabyBotState.THINKING -> glowPulse
        BabyBotState.RESPONDING -> 0.85f
        BabyBotState.SEARCHING -> 0.7f
        BabyBotState.LISTENING -> 0.55f
        else -> 0.35f
    }

    // Compose extras into final posture
    val excitedExtra = if (mood == Mood.EXCITED) (bounce - 0.5f) * 0.025f else 0f
    val talkExtra = if (state == BabyBotState.RESPONDING) (talkBob - 0.5f) * 0.010f else 0f
    val swayExtra = if (mood == Mood.SAD) sin(antennaPhase * 2f * PI.toFloat()) * 0.012f else 0f

    return remember(bodyY, lean, slump, armBase, breath, antennaWobble, antennaGlow,
        excitedExtra, talkExtra, swayExtra) {
        derivedStateOf {
            RobotPosture(
                bodyYOffsetFrac = bodyY + breath + excitedExtra + talkExtra,
                leanRadians = lean + swayExtra,
                shoulderSlumpFrac = slump,
                armSwingRad = armBase,
                antennaWobbleRad = antennaWobble,
                antennaGlow = antennaGlow
            )
        }
    }
}
