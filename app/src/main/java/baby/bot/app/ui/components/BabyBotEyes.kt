package baby.bot.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import baby.bot.app.managers.StateManager
import baby.bot.app.model.BabyBotState
import baby.bot.app.model.EyeOverlay
import baby.bot.app.model.Mood
import baby.bot.app.model.ScreenEffect
import baby.bot.app.ui.components.eyes.*
import baby.bot.app.ui.components.robot.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

@Composable
fun BabyBotEyes(
    state: BabyBotState,
    eyeColor: Color,
    mood: Mood = Mood.NEUTRAL,
    modifier: Modifier = Modifier
) {
    // Subscribe to overlay drivers (screen effect, one-shot eye overlay)
    val screenEffect by StateManager.screenEffect.collectAsState()
    val eyeOverlay by StateManager.eyeOverlay.collectAsState()

    // Holiday costume: show the matching headgear while an event is active and
    // the costume switch is on. The master scenery switch still gates it (no
    // hat if scenery is off). null = no costume.
    val activeEvent by baby.bot.app.managers.EventResolver.activeEvent.collectAsState()
    val sceneryEnabled by baby.bot.app.managers.SeasonResolver.enabled.collectAsState()
    val costumeEnabled by baby.bot.app.managers.EventResolver.costumeEnabled.collectAsState()
    val headgear = if (sceneryEnabled && costumeEnabled) activeEvent else null


    // Idle screen — when active, the face plate becomes a mini retro display
    // and the eyes are hidden underneath. Cycles randomly between the 4 scenes
    // after 30-60s of true idle.
    val idleAnimationsEnabled by StateManager.idleAnimationsEnabled.collectAsState()
    val idleScene by rememberIdleScene(state, enabled = idleAnimationsEnabled)
    val wakePulse by rememberIdleWakePulse(idleScene)
    val idleActive = idleScene != null

    // Mirror to the global flow so MainScreen can hide the floating overlay
    // while the idle scene takes over the face.
    LaunchedEffect(idleActive) {
        StateManager.setIdleSceneActive(idleActive)
    }

    // While a scene is showing, push a matching MOOD onto the bot so the
    // BODY COLOR matches the vibe — sleep turns the chassis a sleepy
    // grey-blue, music turns it warm, etc. Uses the persistent variant so
    // the mood doesn't auto-decay after 5-10s; we explicitly clear it back
    // to NEUTRAL when the scene exits.
    LaunchedEffect(idleScene) {
        when (idleScene) {
            baby.bot.app.ui.components.robot.IdleSceneType.SLEEP ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.SLEEPY)
            baby.bot.app.ui.components.robot.IdleSceneType.MUSIC ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.EXCITED)
            baby.bot.app.ui.components.robot.IdleSceneType.RETRO_GAME ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.HAPPY)
            baby.bot.app.ui.components.robot.IdleSceneType.VECTOR_ARCADE ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.PROUD)
            baby.bot.app.ui.components.robot.IdleSceneType.RABBIT_CHASE ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.EXCITED)
            baby.bot.app.ui.components.robot.IdleSceneType.ICE_CREAM ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.HAPPY)
            baby.bot.app.ui.components.robot.IdleSceneType.BEACH ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.NEUTRAL)
            baby.bot.app.ui.components.robot.IdleSceneType.MOSQUITO_HUNT ->
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.ANGRY)
            null ->
                // Scene cleared — drop back to NEUTRAL. The next genuine
                // setMood() call from the LLM/tooling will replace this
                // freely (and re-arm its own decay timer).
                StateManager.setMoodPersistent(baby.bot.app.model.Mood.NEUTRAL)

            else -> {}
        }
    }

    // ---- Decide which content fills the eye slots ----
    // Priority: one-shot overlay (clock) > screen effect (weather/search) >
    // mood-based hearts (LOVE/HAPPY) > default eyes
    val eyeContent = pickEyeContent(state, mood, screenEffect, eyeOverlay)

    // ---- Eye-shape pipeline (only used when eyeContent == DEFAULT) ----
    val mannerism by rememberIdleMannerism(state)
    val baseShape = remember(state, mood) { shapeFor(state, mood) }
    val targetShape = mannerism ?: baseShape

    val targetEye = remember(mood, eyeColor) { colorForMood(mood, fallback = eyeColor) }
    val targetBody = remember(mood, eyeColor) { bodyColorForMood(mood, fallback = eyeColor) }
    val animatedEyeColor by animateColorAsState(targetEye, tween(500), label = "eyeColor")
    val animatedBodyColor by animateColorAsState(targetBody, tween(500), label = "bodyColor")

    val isBlinking by rememberBlinkState(state)
    val gazeX by rememberGazeX(state)
    val pulse by rememberThinkingPulse(state)
    val talkScale by rememberTalkScale(state)

    val anim: @Composable (Float) -> State<Float> = { t ->
        animateFloatAsState(
            targetValue = t,
            animationSpec = if (isBlinking) tween(80) else spring(
                dampingRatio = Spring.DampingRatioLowBouncy,
                stiffness = Spring.StiffnessMediumLow
            ),
            label = "shapeAnim"
        )
    }
    val eyeWidth by anim(targetShape.width)
    val eyeHeight by anim(if (isBlinking) 0.05f else targetShape.height)
    val eyeCorner by anim(targetShape.cornerRadius)
    val eyeTopSkew by anim(targetShape.topSkew)
    val eyeBottomCurve by anim(targetShape.bottomCurve)
    val eyeYOffset by anim(targetShape.yOffset)

    val posture by rememberRobotPosture(state, mood)

    // ---- Overlay phase: 0..1 looping for animated overlays ----
    val overlayTransition = rememberInfiniteTransition(label = "overlayPhase")
    val overlayPhase by overlayTransition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )

    // ---- Clock text: re-read every minute when overlay is active ----
    var clockHH by remember { mutableStateOf("") }
    var clockMM by remember { mutableStateOf("") }
    LaunchedEffect(eyeOverlay) {
        if (eyeOverlay == EyeOverlay.CLOCK) {
            while (true) {
                val now = Date()
                clockHH = SimpleDateFormat("HH", Locale.getDefault()).format(now)
                clockMM = SimpleDateFormat("mm", Locale.getDefault()).format(now)
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    // ---- Antenna mode: lightning while THINKING, smoothly back when done ----
    val antennaMode = if (state == BabyBotState.THINKING) AntennaMode.LIGHTNING else AntennaMode.STRAIGHT
    val antennaTransition by animateFloatAsState(
        targetValue = if (antennaMode == AntennaMode.LIGHTNING) 1f else 0f,
        animationSpec = tween(durationMillis = 600, easing = EaseInOutCubic),
        label = "antennaT"
    )

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        // Wake-up scale pop — 1.0 → 1.18 instantaneous on exit, decays to 1.0
        // over ~600ms via wakePulse going 1f → 0f. Gives the eyes a startled
        // "oh hi!" beat after the screen content disappears.
        val wakeScale = 1f + wakePulse * 0.18f

        // Idle body motion: while a scene is showing, the robot rocks gently
        // back and forth and bobs up/down on a different period so the head
        // never feels frozen. Both ease in/out so the start of idle and the
        // wake-up snap back smoothly. Numbers are intentionally subtle —
        // it should read as "alive" not "dancing".
        val idleAmount by animateFloatAsState(
            targetValue = if (idleActive) 1f else 0f,
            animationSpec = tween(durationMillis = 700, easing = EaseInOutCubic),
            label = "idleMotionAmount"
        )
        val idleMotion = rememberInfiniteTransition(label = "idleBodyMotion")
        val idleSwayPhase by idleMotion.animateFloat(
            initialValue = 0f,
            targetValue = (2f * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(3600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "idleSway"
        )
        val idleBobPhase by idleMotion.animateFloat(
            initialValue = 0f,
            targetValue = (2f * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(2400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "idleBob"
        )
        val idleSwayDeg = sin(idleSwayPhase) * 2.4f * idleAmount
        val idleBobPx = sin(idleBobPhase) * 8f * idleAmount

        Box(
            modifier = Modifier.graphicsLayer {
                scaleX = wakeScale
                scaleY = wakeScale
                rotationZ = idleSwayDeg
                translationY = idleBobPx
            },
            contentAlignment = Alignment.Center
        ) {
            RobotBody(
                posture = posture,
                accentColor = animatedBodyColor,
                eyeColor = animatedEyeColor,
                eyeWidth = eyeWidth * pulse,
                eyeHeight = eyeHeight * talkScale,
                eyeCorner = eyeCorner,
                eyeTopSkew = eyeTopSkew,
                eyeBottomCurve = eyeBottomCurve,
                eyeYOffset = eyeYOffset,
                gazeX = gazeX,
                eyeContent = eyeContent,
                overlayPhase = overlayPhase,
                overlayBrightness = 1f,
                clockHH = clockHH,
                clockMM = clockMM,
                antennaMode = antennaMode,
                antennaTransition = antennaTransition,
                hideEyes = idleActive,
                event = headgear
            )

            // The screen content lives INSIDE the head's frame of reference,
            // so when the head tilts/bobs the screen tilts/bobs with it. If
            // we left this as a sibling of the head Box, the screen would
            // stay world-locked and you'd see the face plate slide past it
            // on every sway tick — looks like a sticker peeling off.
            //
            // CRITICAL: RobotBody applies an INTERNAL rotation (posture.lean)
            // and translation (posture.bodyYOffsetFrac) on its Canvas matrix —
            // that's separate from the outer idleSway/idleBob graphicsLayer on
            // this parent Box. We must mirror that internal transform on the
            // overlay so it follows the head exactly. Pivot matches RobotBody:
            // bottom of body (BODY_CY + BODY_H/2 = 0.87 of height, 0.5 of width).
            //
            // Fades in ~280ms when the scene appears, snaps off in ~120ms
            // on wake so the eye-pop reads cleanly underneath.
            val sceneAlpha by animateFloatAsState(
                targetValue = if (idleActive) 1f else 0f,
                animationSpec = tween(durationMillis = if (idleActive) 280 else 120),
                label = "idleSceneAlpha"
            )
            if (sceneAlpha > 0.02f && idleScene != null) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            alpha = sceneAlpha
                            // Match RobotBody's internal rotate(leanDeg, pivot=bottom-of-body)
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0.87f)
                            rotationZ = Math.toDegrees(posture.leanRadians.toDouble()).toFloat()
                            // Match RobotBody's internal vertical body offset
                            translationY = size.height * posture.bodyYOffsetFrac
                        }
                ) {
                    IdleSceneOverlay(scene = idleScene!!)
                }
            }
        }
    }
}

private fun pickEyeContent(
    state: BabyBotState,
    mood: Mood,
    effect: ScreenEffect,
    overlay: EyeOverlay
): EyeContent {
    // 1. One-shot tool overlays win — clock from the time tool, etc.
    when (overlay) {
        EyeOverlay.CLOCK -> return EyeContent.CLOCK
        EyeOverlay.SEARCH -> return EyeContent.WEB_SEARCH
        EyeOverlay.NONE -> {}
    }
    // 2. Web-search state takes over the eyes with the globe overlay
    if (state == BabyBotState.SEARCHING) return EyeContent.WEB_SEARCH
    // 3. Active weather effects mirror inside the eyes
    when (effect) {
        ScreenEffect.RAIN -> return EyeContent.RAIN
        ScreenEffect.SUN -> return EyeContent.SUN
        ScreenEffect.SNOW -> return EyeContent.SNOW
        ScreenEffect.THUNDER -> return EyeContent.THUNDER
        ScreenEffect.CLOUDY -> return EyeContent.CLOUD
        ScreenEffect.SPARKLES, ScreenEffect.NONE -> {}
    }
    // 4. Mood-driven content — hearts for LOVE/HAPPY
    if (mood == Mood.LOVE || mood == Mood.HAPPY) return EyeContent.HEARTS
    return EyeContent.DEFAULT
}

private fun colorForMood(mood: Mood, fallback: Color): Color = when (mood) {
    Mood.NEUTRAL -> fallback
    Mood.ANGRY -> Color(0xFFFF5252)
    Mood.SAD -> Color(0xFF7EA6E0)
    Mood.HAPPY -> Color(0xFF4EFFA3)
    Mood.EXCITED -> Color(0xFFFFE066)
    Mood.CURIOUS -> Color(0xFFCBA6FF)
    Mood.SLEEPY -> Color(0xFF6E8CA0)
    Mood.SUSPICIOUS -> Color(0xFFFFA94D)
    Mood.LOVE -> Color(0xFFFF6B9D)
    Mood.EMBARRASSED -> Color(0xFFFFB3C6)
    Mood.CONFUSED -> Color(0xFFB7B7FF)
    Mood.MISCHIEVOUS -> Color(0xFFB066FF)
    Mood.PROUD -> Color(0xFFFFD93D)
    Mood.FOCUSED -> Color(0xFF66E0FF)
}

private fun bodyColorForMood(mood: Mood, fallback: Color): Color = when (mood) {
    Mood.NEUTRAL -> fallback
    Mood.ANGRY -> Color(0xFFE04545)
    Mood.SAD -> Color(0xFF6E94CC)
    Mood.HAPPY -> Color(0xFF35D88C)
    Mood.EXCITED -> Color(0xFFFFC93D)
    Mood.CURIOUS -> Color(0xFFB48FE8)
    Mood.SLEEPY -> Color(0xFF5F7B8E)
    Mood.SUSPICIOUS -> Color(0xFFE8923D)
    Mood.LOVE -> Color(0xFFE85A89)
    Mood.EMBARRASSED -> Color(0xFFE899B0)
    Mood.CONFUSED -> Color(0xFF9999E0)
    Mood.MISCHIEVOUS -> Color(0xFF9755E0)
    Mood.PROUD -> Color(0xFFE8C026)
    Mood.FOCUSED -> Color(0xFF55C8E0)
}
