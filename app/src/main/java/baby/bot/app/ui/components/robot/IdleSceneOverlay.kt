package baby.bot.app.ui.components.robot

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.managers.StateManager
import baby.bot.app.model.BabyBotState
import baby.bot.app.ui.theme.BabyBotAccent
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

enum class IdleSceneType(val caption: String) {
    RETRO_GAME("Eat, Sleep, Game, Repeat"),
    VECTOR_ARCADE("Waiting but i'll make it fun."),
    MUSIC("Just vibing while I'm wait"),
    SLEEP("Power-saving mode"),
    RABBIT_CHASE("Almost got 'em!"),
    ICE_CREAM("Brain freeze incoming"),
    BEACH("Sand. Sun. Circuits."),
    MOSQUITO_HUNT("Hold still, you little..."),
    FISHING("Patience.exe"),
    SUNSET_CHILL("Just watching the world wind down"),
    WATERMELON("Juicy lil' guy")
}

/**
 * Maps the loose String key used in [StateManager.requestedScene] back to
 * an enum. Keeps StateManager decoupled from UI packages.
 */
private fun sceneFromKey(key: String?): IdleSceneType? = when (key) {
    "RETRO_GAME" -> IdleSceneType.RETRO_GAME
    "VECTOR_ARCADE" -> IdleSceneType.VECTOR_ARCADE
    "MUSIC" -> IdleSceneType.MUSIC
    "SLEEP" -> IdleSceneType.SLEEP
    "RABBIT_CHASE" -> IdleSceneType.RABBIT_CHASE
    "ICE_CREAM" -> IdleSceneType.ICE_CREAM
    "BEACH" -> IdleSceneType.BEACH
    "MOSQUITO_HUNT" -> IdleSceneType.MOSQUITO_HUNT
    "FISHING" -> IdleSceneType.FISHING
    "SUNSET_CHILL" -> IdleSceneType.SUNSET_CHILL
    "WATERMELON" -> IdleSceneType.WATERMELON
    else -> null
}

/**
 * Pool of scenes the auto-cycler picks from. RABBIT_CHASE is now the sole
 * auto idle — feels like a real "alive" pet messing around in the background.
 * RETRO_GAME / VECTOR_ARCADE / MUSIC / SLEEP are kept alive but only surface
 * when the user explicitly types a matching keyword.
 */
private val AUTO_CYCLE_SCENES = listOf(
    IdleSceneType.RABBIT_CHASE,
    IdleSceneType.ICE_CREAM,
    IdleSceneType.BEACH,
    IdleSceneType.MOSQUITO_HUNT,
    IdleSceneType.FISHING,
    IdleSceneType.SUNSET_CHILL,
    IdleSceneType.WATERMELON
)

@Composable
fun rememberIdleScene(
    state: BabyBotState,
    enabled: Boolean = true
): State<IdleSceneType?> {
    val current: MutableState<IdleSceneType?> = remember { mutableStateOf(null) }
    val lastInteraction by StateManager.lastInteractionAt.collectAsState()
    val (requestStamp, requestKey) = StateManager.requestedScene.collectAsState().value

    // ---- Manual trigger path -----------------------------------------------
    // Whenever requestedScene changes (timestamp differs), pop the requested
    // scene immediately, bypassing the idle cooldown. After ~10min on the
    // manual scene with no interaction, auto-rotate into the game/arcade
    // pool so the bot doesn't loop "good night" forever. Setting it to null
    // clears the manual scene and lets the auto-cycle take over again.
    LaunchedEffect(requestStamp) {
        // requestStamp == 0 is the initial empty state; ignore it.
        if (requestStamp == 0L) return@LaunchedEffect
        val requested = sceneFromKey(requestKey)
        current.value = requested  // null clears it
        if (requested == null) return@LaunchedEffect

        // Hold the manual scene for ~10min, then drop it so the auto path
        // (whose LaunchedEffect re-runs because of the requestStamp key)
        // can roll in a game/arcade scene next.
        delay(((3L * 60_000L)..(5L * 60_000L)).random())
        // Only clear if we're still on the same scene the user requested —
        // if they typed a new keyword in the meantime this effect was
        // cancelled and a new one is already running with fresh state.
        if (current.value == requested) {
            current.value = null
            // Tell StateManager too so requestedScene is back to null and
            // the auto LaunchedEffect picks up cleanly.
            StateManager.requestScene(null)
        }
    }

    // ---- Auto-cycle path ---------------------------------------------------
    // Runs only when there's NO manual scene active. After 30-60s of true idle,
    // pop a random auto-cycle scene; rotate to a different one every ~10min.
    // Any interaction (lastInteraction key change) restarts the whole thing.
    LaunchedEffect(state, enabled, lastInteraction, requestStamp) {
        // If a manual scene is currently up, the manual path owns the value;
        // don't auto-cycle on top of it. The user's tap-to-dismiss path will
        // call requestScene(null), which re-runs this effect cleanly.
        // IMPORTANT: this also means we must NOT clear current.value when
        // state != IDLE, because the bot will go through THINKING/SPEAKING
        // while responding to the same user message that triggered the
        // manual scene — clearing here would yank the scene mid-response.
        if (sceneFromKey(requestKey) != null) return@LaunchedEffect

        // Anything but plain IDLE kicks us out instantly.
        if (!enabled || state != BabyBotState.IDLE) {
            current.value = null
            return@LaunchedEffect
        }

        // Wait a randomized 30-60s of pure IDLE before the scene starts.
        val cooldownMs = (30_000L..60_000L).random()
        val elapsed = System.currentTimeMillis() - lastInteraction
        val remaining = cooldownMs - elapsed
        if (remaining > 0) delay(remaining)

        // Pick a random first scene from the auto-cycle pool (game/arcade).
        // Cycle to a *different* random scene every ~10min — chosen length
        // makes idle feel like a slow background loop, not a slideshow.
        var picked = AUTO_CYCLE_SCENES.random()
        current.value = picked
        while (true) {
            // 9 - 11 minutes; small jitter so two devices in a room don't
            // sync up if they happen to start the loop at the same time.
            delay(((3L * 60_000L)..(5L * 60_000L)).random())
            val next = AUTO_CYCLE_SCENES.filter { it != picked }.random()
            picked = next
            current.value = next
        }
    }

    return current
}

/**
 * 0..1 "wake up" pulse that ramps from 1f → 0f over ~600ms whenever the
 * idle scene transitions away. Drives the surprise/blink scale-pop on
 * [BabyBotEyes] when the user comes back.
 */
@Composable
fun rememberIdleWakePulse(scene: IdleSceneType?): State<Float> {
    val pulse: MutableState<Float> = remember { mutableFloatStateOf(0f) }
    var prev by remember { mutableStateOf<IdleSceneType?>(null) }

    LaunchedEffect(scene) {
        // Trigger only on the EXIT transition (was non-null, now null).
        if (prev != null && scene == null) {
            pulse.value = 1f
            // Quick decay to 0 over ~600ms so the eyes "snap back" with a pop.
            val steps = 12
            repeat(steps) {
                delay(50)
                pulse.value = 1f - (it + 1f) / steps
            }
            pulse.value = 0f
        }
        prev = scene
    }

    return pulse
}

@Composable
fun IdleSceneOverlay(
    scene: IdleSceneType,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "idleScene")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "idlePhase"
    )

    val bob = sin(phase * 2f * PI).toFloat()
    val density = LocalDensity.current

    BoxWithConstraints(modifier = modifier) {
        /*
         * The face-screen content MUST match the robot's actual face recess
         * exactly — same canvas size, same scale, same corner curve. RobotBody
         * uses a uniform-scale fit (cap at 320×380dp, scale down to fit the
         * smaller of the two available dims). We mirror that scaling here so
         * the screen overlay sits perfectly inside the recess at any layout.
         */
        val designW = 320.dp
        val designH = 380.dp

        // Uniform scale: pick the smaller of the two ratios so both dims fit,
        // capped at 1f so we never blow up beyond the natural design size.
        val widthRatio = (maxWidth / designW).coerceAtMost(1f)
        val heightRatio = (maxHeight / designH).coerceAtMost(1f)
        val scale = if (widthRatio < heightRatio) widthRatio else heightRatio

        val canvasW = designW * scale
        val canvasH = designH * scale

        val robotW = canvasW
        val robotH = canvasH

        // Ratios copied from RobotBody.RobotLayout.
        val faceW = robotW * 0.62f
        val faceH = robotH * 0.30f
        val faceCenterY = robotH * (0.30f + 0.02f)

        val controllerW = robotW * 0.34f
        val controllerH = robotH * 0.085f
        val controllerCenterY = robotH * 0.74f

        val propSize = robotW * 0.19f
        val propCenterX = robotW * 0.78f
        val propCenterY = robotH * 0.78f

        val captionCenterY = robotH * 1.17f

        // Match RobotBody's face recess corner radius (faceH * 0.35) so the
        // screen content's clip shape lines up perfectly with the recess curve.
        val faceCornerDp = faceH * 0.35f

        Box(
            modifier = Modifier
                .size(robotW, robotH)
                .align(Alignment.Center)
        ) {
            // Face-screen mini animation. Now clipped to exactly the robot face.
            Box(
                modifier = Modifier
                    .size(faceW, faceH)
                    .align(Alignment.TopCenter)
                    .offset(y = faceCenterY - faceH / 2f)
                    .clip(RoundedCornerShape(faceCornerDp))
            ) {
                when (scene) {
                    IdleSceneType.RETRO_GAME -> RetroGameScene(phase)
                    IdleSceneType.VECTOR_ARCADE -> VectorArcadeScene(phase)
                    IdleSceneType.MUSIC -> MusicScene(phase)
                    IdleSceneType.SLEEP -> SleepScene(phase)
                    IdleSceneType.RABBIT_CHASE -> RabbitChaseScene(phase)
                    IdleSceneType.ICE_CREAM -> IceCreamScene(phase)
                    IdleSceneType.BEACH -> BeachScene(phase)
                    IdleSceneType.MOSQUITO_HUNT -> MosquitoHuntScene(phase)
                    IdleSceneType.FISHING -> FishingScene(phase)
                    IdleSceneType.SUNSET_CHILL -> SunsetChillScene(phase)
                    IdleSceneType.WATERMELON -> WatermelonScene(phase)
                }
            }

            // Small controller in front of body, not over the head.
            // Full-bleed scenes hide it.
            val noProp = scene == IdleSceneType.SLEEP ||
                scene == IdleSceneType.RABBIT_CHASE ||
                scene == IdleSceneType.ICE_CREAM ||
                scene == IdleSceneType.BEACH ||
                scene == IdleSceneType.MOSQUITO_HUNT ||
                scene == IdleSceneType.FISHING ||
                scene == IdleSceneType.SUNSET_CHILL ||
                scene == IdleSceneType.WATERMELON
            if (!noProp) {
                ControllerProp(
                    modifier = Modifier
                        .size(controllerW, controllerH)
                        .align(Alignment.TopCenter)
                        .offset(y = controllerCenterY - controllerH / 2f)
                        .graphicsLayer { translationY = bob * 3f }
                )
            }

            // Small side prop.
            when (scene) {
                IdleSceneType.RETRO_GAME, IdleSceneType.SLEEP -> MiniArcadeProp(
                    modifier = Modifier
                        .size(propSize)
                        .align(Alignment.TopStart)
                        .offset(
                            x = propCenterX - propSize / 2f,
                            y = propCenterY - propSize / 2f
                        )
                        .graphicsLayer { translationY = -bob * 3f },
                    sleeping = scene == IdleSceneType.SLEEP
                )

                IdleSceneType.VECTOR_ARCADE -> MiniArcadeProp(
                    modifier = Modifier
                        .size(propSize)
                        .align(Alignment.TopStart)
                        .offset(
                            x = propCenterX - propSize / 2f,
                            y = propCenterY - propSize / 2f
                        )
                        .graphicsLayer { translationY = -bob * 3f },
                    sleeping = false,
                    text = "DVD"
                )

                IdleSceneType.MUSIC -> BoomboxProp(
                    modifier = Modifier
                        .size(propSize)
                        .align(Alignment.TopStart)
                        .offset(
                            x = propCenterX - propSize / 2f,
                            y = propCenterY - propSize / 2f
                        )
                        .graphicsLayer { translationY = -bob * 3f }
                )

                IdleSceneType.RABBIT_CHASE,
                IdleSceneType.ICE_CREAM,
                IdleSceneType.BEACH,
                IdleSceneType.MOSQUITO_HUNT,
                IdleSceneType.FISHING,
                IdleSceneType.SUNSET_CHILL,
                IdleSceneType.WATERMELON -> Unit // full-bleed face — no side prop
            }

            // Caption sits lower, close to where your floating text usually
            // lives. Same cyan accent as FloatingResponse so the typography
            // feels consistent with the rest of the chat surface.
            Text(
                text = scene.caption,
                color = BabyBotAccent.copy(alpha = 0.85f),
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = captionCenterY)
            )
        }
    }
}

@Composable
private fun RetroGameScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFF071018), Color(0xFF0B111A))))

        // Twinkling starfield — each star pulses on its own phase so the
        // background never freezes.
        repeat(12) { idx ->
            val starPhase = (phase + idx * 0.13f) % 1f
            val twinkle = 0.45f + 0.55f * sin(starPhase * 2f * PI).toFloat().let { (it + 1f) * 0.5f }
            drawCircle(
                Color.White.copy(alpha = 0.35f + 0.55f * twinkle),
                radius = size.minDimension * (0.006f + 0.005f * twinkle),
                center = Offset(
                    size.width * (0.06f + idx * 0.075f),
                    size.height * (0.10f + (idx % 4) * 0.08f)
                )
            )
        }

        // Scrolling ground — bricks slide left, wrapping around. Reads as
        // "side-scroller in motion" instead of a static screen.
        val scroll = (phase * size.width * 0.6f) % (size.width * 0.18f)
        val blockW = size.width * 0.13f
        val blockH = size.height * 0.14f
        repeat(7) { idx ->
            val x = size.width * (-0.05f + idx * 0.18f) - scroll
            val groundY = size.height * (0.74f + sin((phase * 2f + idx) * PI).toFloat() * 0.005f)
            drawRect(Color(0xFF6B422A), Offset(x, groundY), Size(blockW, blockH))
            drawRect(Color(0xFF69C05C), Offset(x, groundY), Size(blockW, blockH * 0.22f))
        }

        // Cloud drifts slowly across the sky.
        val cloudX = size.width * (0.10f + ((phase * 0.4f) % 1f) * 0.4f)
        drawCloud(Offset(cloudX, size.height * 0.30f), size.minDimension * 0.09f)

        // Hearts that pulse independently — life counter "breathing".
        repeat(3) { i ->
            val hp = (phase + i * 0.18f) % 1f
            val s = 1f + 0.18f * sin(hp * 2f * PI).toFloat()
            drawHeart(
                center = Offset(size.width * (0.10f + i * 0.07f), size.height * 0.12f),
                size = size.minDimension * 0.045f * s,
                color = Color(0xFFFF6B84)
            )
        }

        // Two coins, opposite phases, so one is always pulsing big.
        val coin1 = 1f + 0.18f * sin(phase * 2f * PI).toFloat()
        val coin2 = 1f + 0.18f * sin((phase + 0.5f) * 2f * PI).toFloat()
        drawCircle(
            Color(0xFFFFD54F),
            radius = size.minDimension * 0.045f * coin1,
            center = Offset(size.width * 0.82f, size.height * 0.55f)
        )
        drawCircle(
            Color(0xFFFFD54F),
            radius = size.minDimension * 0.038f * coin2,
            center = Offset(size.width * 0.16f, size.height * 0.50f)
        )

        // Mini-bot HOPS — y arc with quick bounce, plus a "running" left/right
        // wiggle so it looks like he's chasing the alien.
        val hopPhase = (phase * 2f) % 1f
        val hopY = -kotlin.math.abs(sin(hopPhase * PI).toFloat()) * size.height * 0.06f
        val runWiggle = sin(phase * 4f * PI).toFloat() * size.width * 0.08f
        drawMiniBotSprite(
            topLeft = Offset(
                size.width * 0.40f + runWiggle,
                size.height * 0.50f + hopY
            ),
            cell = size.minDimension * 0.023f
        )

        // Alien hovers + sidewinds, opposite phase so they appear to interact.
        drawAlienSprite(
            topLeft = Offset(
                size.width * 0.65f - sin(phase * 2f * PI).toFloat() * size.width * 0.06f,
                size.height * 0.33f + sin((phase + 0.25f) * 4f * PI).toFloat() * size.height * 0.02f
            ),
            cell = size.minDimension * 0.021f
        )

        // Score that keeps ticking up — feels like a real game running.
        val score = 1280 + ((phase * 100f).toInt() * 10)
        drawPixelText(Offset(size.width * 0.74f, size.height * 0.09f), "0$score".takeLast(5))
    }
}

@Composable
private fun VectorArcadeScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(Brush.radialGradient(listOf(Color(0xFF08252B), Color(0xFF061018)), radius = size.maxDimension))

        val vanish = Offset(size.width * 0.50f, size.height * 0.95f)

        // Horizontal "racing into the distance" grid — lines slide toward the
        // vanishing point so the floor reads as scrolling.
        val gridScroll = (phase % 1f)
        for (i in 0..8) {
            val t = ((i / 8f) + gridScroll) % 1f
            val y = size.height * (0.22f + t * 0.73f)
            val alpha = 0.20f + t * 0.45f
            drawLine(Color(0xFF0FA6A8).copy(alpha = alpha), Offset(0f, y), Offset(size.width, y), 2f)
        }

        for (i in 0..10) {
            val x = size.width * (i / 10f)
            drawLine(Color(0xFF0FA6A8).copy(alpha = 0.26f), Offset(x, size.height * 0.20f), vanish, 2f)
        }

        // Spinning neon cube — rotation read via shimmering edges.
        drawNeonCube(
            center = Offset(
                size.width * 0.22f + sin(phase * 2f * PI).toFloat() * size.width * 0.02f,
                size.height * 0.32f + sin(phase * 2f * PI).toFloat() * 8f
            ),
            size = size.minDimension * (0.085f + 0.012f * sin(phase * 2f * PI).toFloat()),
            color = Color(0xFFFF4DDB)
        )

        // Ring expands & contracts — like a pulsing target.
        val ringScale = 1f + 0.25f * sin(phase * 4f * PI).toFloat()
        drawNeonRing(
            center = Offset(size.width * 0.50f, size.height * 0.48f),
            radius = size.minDimension * 0.045f * ringScale,
            color = Color(0xFFFFD34D)
        )
        drawNeonRing(
            center = Offset(size.width * 0.50f, size.height * 0.48f),
            radius = size.minDimension * 0.07f * (2f - ringScale),
            color = Color(0xFFFFD34D).copy(alpha = 0.5f)
        )

        // Triangle drifts side-to-side, opposite of the cube.
        drawNeonTriangle(
            center = Offset(
                size.width * 0.72f - sin(phase * 2f * PI).toFloat() * size.width * 0.04f,
                size.height * 0.37f + sin((phase + 0.5f) * 2f * PI).toFloat() * 8f
            ),
            size = size.minDimension * 0.085f,
            color = Color(0xFF53FF87)
        )

        drawNeonCube(
            center = Offset(
                size.width * 0.88f,
                size.height * 0.28f + sin((phase + 0.7f) * 2f * PI).toFloat() * 6f
            ),
            size = size.minDimension * 0.075f,
            color = Color(0xFFFF71F3)
        )

        // 3 streaking projectiles at different speeds — the "shoot" effect.
        repeat(3) { idx ->
            val t = ((phase * (1.2f + idx * 0.4f)) + idx * 0.33f) % 1f
            drawCircle(
                Color.White.copy(alpha = 0.55f + 0.35f * (1f - t)),
                radius = 3f + idx * 0.5f,
                center = Offset(t * size.width, size.height * (0.55f + idx * 0.07f))
            )
        }

        // Score readout in the corner, ticking.
        val score = ((phase * 999f).toInt() + 4200)
        drawPixelText(Offset(size.width * 0.74f, size.height * 0.09f), "0$score".takeLast(5))
    }
}

@Composable
private fun MusicScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFF0E1120), Color(0xFF081018))))

        // EQ bars — each bar dances on its own phase + frequency so the mix
        // never freezes. Two-color stack for a stereo-vu feel.
        repeat(10) { i ->
            val x = size.width * (0.06f + i * 0.092f)
            val base = size.height * 0.88f
            val barPhase = (phase * (2f + i * 0.3f) + i * 0.21f)
            val raw = (sin(barPhase * 2f * PI).toFloat() + 1f) * 0.5f
            val secondary = (sin((barPhase + 0.4f) * 2f * PI).toFloat() + 1f) * 0.5f
            val h = size.height * (0.04f + raw * 0.42f)
            val h2 = size.height * (0.04f + secondary * 0.32f)
            drawRect(Color(0xFF5BE1F3), Offset(x, base - h), Size(size.width * 0.025f, h))
            drawRect(Color(0xFFB374FF), Offset(x + size.width * 0.030f, base - h2), Size(size.width * 0.020f, h2))
        }

        // DJ-bot bobs to the beat.
        val bobY = sin(phase * 4f * PI).toFloat() * size.height * 0.012f
        drawMiniDjBot(
            Offset(size.width * 0.50f, size.height * 0.52f + bobY),
            size.minDimension * 0.055f,
            phase
        )

        // Notes rise + fade upward — looks like real notes leaving the speaker.
        repeat(6) { idx ->
            val noteT = ((phase * 0.8f) + idx * 0.18f) % 1f
            val rise = -noteT * size.height * 0.45f
            val drift = sin((noteT + idx * 0.3f) * 2f * PI).toFloat() * size.width * 0.04f
            val alpha = 1f - noteT
            drawMusicNote(
                Offset(
                    size.width * (0.16f + idx * 0.12f) + drift,
                    size.height * 0.62f + rise
                ),
                size.minDimension * 0.040f * (0.6f + 0.4f * (1f - noteT)),
                when (idx % 3) {
                    0 -> Color(0xFF46D9FF).copy(alpha = alpha)
                    1 -> Color(0xFFFF6BCE).copy(alpha = alpha)
                    else -> Color(0xFFA86BFF).copy(alpha = alpha)
                }
            )
        }

        // Pulsing hearts — beat-matched to bar tempo.
        repeat(3) { i ->
            val s = 1f + 0.25f * sin((phase * 4f + i * 0.3f) * PI).toFloat()
            drawHeart(
                center = Offset(size.width * (0.10f + i * 0.07f), size.height * 0.12f),
                size = size.minDimension * 0.045f * s,
                color = Color(0xFFFF6B84)
            )
        }

        // Track timer ticks.
        val secs = (phase * 60f).toInt()
        drawPixelText(Offset(size.width * 0.74f, size.height * 0.09f), "00${secs}".takeLast(4))
    }
}

@Composable
private fun SleepScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFF08111A), Color(0xFF050A10))))

        // Moon drifts very slowly across the sky, with a soft halo.
        val moonX = size.width * (0.15f + sin(phase * PI * 0.5f).toFloat() * 0.04f + 0.03f)
        val moonY = size.height * (0.18f + sin((phase + 0.2f) * PI * 0.5f).toFloat() * 0.015f)
        drawCircle(Color(0xFFFFE694).copy(alpha = 0.18f), size.minDimension * 0.13f, Offset(moonX, moonY))
        drawCircle(Color(0xFFFFE694), size.minDimension * 0.075f, Offset(moonX, moonY))
        drawCircle(Color(0xFF08111A), size.minDimension * 0.065f, Offset(moonX + size.minDimension * 0.018f, moonY - size.minDimension * 0.005f))

        // Clouds drift slowly.
        val cdrift = ((phase * 0.3f) % 1f)
        drawCloud(Offset(size.width * (0.30f + cdrift * 0.15f), size.height * 0.24f), size.minDimension * 0.075f)
        drawCloud(Offset(size.width * (0.62f + cdrift * 0.10f), size.height * 0.19f), size.minDimension * 0.065f)

        // Twinkling stars — independent phases.
        repeat(14) { idx ->
            val starPhase = (phase * 1.5f + idx * 0.11f) % 1f
            val twinkle = (sin(starPhase * 2f * PI).toFloat() + 1f) * 0.5f
            drawCircle(
                Color.White.copy(alpha = 0.30f + 0.55f * twinkle),
                radius = size.minDimension * (0.005f + 0.005f * twinkle),
                center = Offset(
                    size.width * (0.06f + idx * 0.065f),
                    size.height * (0.08f + (idx % 4) * 0.10f)
                )
            )
        }

        // Sleeping eyes — the closed-eye arcs gently rise/fall as if breathing.
        val breath = sin(phase * 2f * PI).toFloat() * 0.008f
        val eyeY = size.height * (0.58f + breath)
        drawArc(
            color = Color(0xFF44ECFF),
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(size.width * 0.32f, eyeY),
            size = Size(size.width * 0.10f, size.height * 0.06f),
            style = Stroke(width = 5f, cap = StrokeCap.Round)
        )
        drawArc(
            color = Color(0xFF44ECFF),
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(size.width * 0.54f, eyeY),
            size = Size(size.width * 0.10f, size.height * 0.06f),
            style = Stroke(width = 5f, cap = StrokeCap.Round)
        )

        // Mouth: tiny in/out wobble.
        drawArc(
            color = Color(0xFF291015),
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(
                size.width * 0.47f,
                size.height * (0.69f + sin(phase * 2f * PI).toFloat() * 0.012f)
            ),
            size = Size(size.width * 0.05f, size.height * 0.04f),
            style = Stroke(width = 4f, cap = StrokeCap.Round)
        )

        // Three "z"s float up at different rates, fading as they rise.
        repeat(3) { idx ->
            val zT = ((phase * 0.6f) + idx * 0.33f) % 1f
            val rise = -zT * size.height * 0.30f
            val alpha = 1f - zT
            // crude alpha trick: only draw if fully visible enough
            if (alpha > 0.25f) {
                drawPixelText(
                    Offset(size.width * (0.74f - idx * 0.04f), size.height * (0.42f) + rise),
                    "z"
                )
            }
        }
    }
}

/* ============================================================
 * RABBIT CHASE SCENE
 *
 * Side-scrolling endless chase. Bot runs left↔right after a hopping
 * rabbit, parallax grass streams past underneath, sky has a low sun
 * and a couple drifting clouds (summer vibes). Every ~6 phase-loops
 * (~17s) we run a "catch beat": rabbit pauses, bot pounces, both
 * pop a "!" then resume. Direction flips at each screen edge with
 * a small dust puff.
 *
 * Coordinate model: everything is keyed off `phase` (0..1, repeats
 * every 2.8s) and a derived `bigPhase` (0..1 over ~17s) for the
 * catch beat. No state, no random — pure function of phase, so it
 * survives recompose perfectly.
 * ============================================================ */
@Composable
private fun RabbitChaseScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // ---- SKY (summer afternoon) ---------------------------------------
        drawRect(Brush.verticalGradient(listOf(Color(0xFFFFCB6B), Color(0xFFFF9CB1), Color(0xFFFFD9C2))))

        // Low sun, slight bob.
        val sunY = h * (0.32f + sin(phase * 2f * PI).toFloat() * 0.006f)
        drawCircle(Color(0xFFFFF1A8).copy(alpha = 0.55f), w * 0.18f, Offset(w * 0.78f, sunY))
        drawCircle(Color(0xFFFFE07A), w * 0.10f, Offset(w * 0.78f, sunY))

        // Drifting clouds (slow, parallax slower than ground).
        val cloudT = (phase * 0.25f) % 1f
        drawCloud(Offset(w * (1.1f - cloudT * 1.2f), h * 0.20f), size.minDimension * 0.085f)
        drawCloud(Offset(w * (0.50f - cloudT * 0.9f) + w * 0.4f, h * 0.30f), size.minDimension * 0.065f)

        // ---- GROUND ------------------------------------------------------
        // Distant hills (slow parallax)
        val hillScroll = (phase * w * 0.3f) % (w * 0.5f)
        repeat(3) { i ->
            val cx = w * (-0.2f + i * 0.5f) - hillScroll
            drawCircle(
                Color(0xFF8FCB6E),
                radius = w * 0.32f,
                center = Offset(cx, h * 1.05f)
            )
        }

        // Grass strip along the bottom.
        val groundY = h * 0.78f
        drawRect(
            Brush.verticalGradient(
                listOf(Color(0xFF66B14C), Color(0xFF3F8A2F)),
                startY = groundY,
                endY = h
            ),
            topLeft = Offset(0f, groundY),
            size = Size(w, h - groundY)
        )

        // ---- DIRECTION + CATCH STATE -------------------------------------
        // State machine driven entirely by `phase` (0..1, repeats every 2.8s):
        //   0.00..0.46  → run right
        //   0.46..0.54  → turn at right edge (dust puff)
        //   0.50..0.92  → run left
        //   0.92..1.00  → CATCH beat (rabbit pauses, bot tackles, "!")
        // Stateless: same value of `phase` always renders the same frame, so
        // recompose can never desync.
        val p = phase
        val isCatching = p > 0.92f
        val faceRight = p < 0.50f

        // Bot horizontal position: bounces between 0.18..0.78 of width.
        val botX = if (faceRight) {
            w * (0.18f + ((p - 0.0f) / 0.50f).coerceIn(0f, 1f) * 0.60f)
        } else {
            w * (0.78f - ((p - 0.50f) / 0.50f).coerceIn(0f, 1f) * 0.60f)
        }

        // Rabbit stays a few body-lengths ahead, except during catch beat.
        val rabbitLead = w * 0.18f
        val rabbitX = if (isCatching) {
            // Frozen — bot catches up.
            if (faceRight) w * 0.78f else w * 0.20f
        } else if (faceRight) {
            (botX + rabbitLead).coerceAtMost(w * 0.92f)
        } else {
            (botX - rabbitLead).coerceAtLeast(w * 0.08f)
        }

        // Hop arcs — rabbit hops twice per phase, bot's run cycle 4 strides.
        val rabbitHopT = (p * 4f) % 1f
        val rabbitHopY = -abs(sin(rabbitHopT * PI).toFloat()) * h * 0.18f
        val rabbitStretch = sin(rabbitHopT * PI).toFloat() // 0 grounded, 1 mid-air

        val botStrideT = (p * 6f) % 1f
        val botBobY = -abs(sin(botStrideT * PI).toFloat()) * h * 0.04f

        // ---- DUST PUFFS (turn moments) -----------------------------------
        if (p in 0.46f..0.54f) {
            val t = (p - 0.46f) / 0.08f
            val px = w * 0.80f
            drawDustPuff(Offset(px, groundY + h * 0.02f), w * 0.05f * (0.4f + t * 1.2f), 1f - t)
        }
        if (p < 0.04f || p > 0.96f) {
            val t = if (p < 0.04f) p / 0.04f else (p - 0.96f) / 0.04f
            val px = w * 0.18f
            drawDustPuff(Offset(px, groundY + h * 0.02f), w * 0.05f * (0.4f + (1f - t) * 1.2f), t)
        }

        // ---- PARALLAX GRASS TUFTS / FLOWERS ------------------------------
        // Scrolls in the opposite direction of bot's facing. Two layers for depth.
        val grassDir = if (faceRight) -1f else 1f
        val nearScroll = (p * w * 0.9f * grassDir).let { (it % (w * 0.22f) + w * 0.22f) % (w * 0.22f) }
        val farScroll = (p * w * 0.4f * grassDir).let { (it % (w * 0.30f) + w * 0.30f) % (w * 0.30f) }

        // Far layer (smaller, lighter)
        repeat(6) { i ->
            val x = (i * w * 0.30f - farScroll) % (w * 1.8f)
            drawGrassTuft(Offset(x, h * 0.79f), w * 0.020f, Color(0xFF74B85A))
        }
        // Flowers on far layer
        repeat(3) { i ->
            val x = (w * 0.15f + i * w * 0.38f - farScroll) % (w * 1.6f)
            drawFlower(Offset(x, h * 0.795f), w * 0.014f, if (i % 2 == 0) Color(0xFFFFE066) else Color(0xFFFF9DC4))
        }

        // ---- DRAW ORDER: rabbit, bot (so bot is in front when catching) --
        drawRabbitSilhouette(
            center = Offset(rabbitX, groundY + rabbitHopY - h * 0.04f),
            unit = size.minDimension * 0.052f,
            facingRight = faceRight,
            stretch = rabbitStretch,
            startled = isCatching
        )

        drawBabyBotRunner(
            center = Offset(botX, groundY + botBobY - h * 0.06f),
            unit = size.minDimension * 0.062f,
            facingRight = faceRight,
            strideT = botStrideT,
            tackling = isCatching
        )

        // Near grass (drawn on top so foreground reads in front of feet).
        repeat(5) { i ->
            val x = (i * w * 0.22f - nearScroll) % (w * 1.4f)
            drawGrassTuft(Offset(x, h * 0.86f), w * 0.030f, Color(0xFF3F8A2F))
        }

        // ---- CATCH "!" emote ---------------------------------------------
        if (isCatching) {
            val popT = ((p - 0.92f) / 0.08f).coerceIn(0f, 1f)
            val pop = sin(popT * PI).toFloat() // 0..1..0
            val emoteY = groundY + rabbitHopY - h * 0.22f - pop * h * 0.06f
            drawExclamation(
                center = Offset(rabbitX, emoteY),
                size = size.minDimension * (0.06f + pop * 0.02f),
                color = Color(0xFFFFEB3B)
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDustPuff(center: Offset, radius: Float, alpha: Float) {
    val a = alpha.coerceIn(0f, 1f)
    drawCircle(Color(0xFFEFE4C9).copy(alpha = 0.55f * a), radius, center)
    drawCircle(Color(0xFFFFFBEA).copy(alpha = 0.45f * a), radius * 0.65f, Offset(center.x - radius * 0.4f, center.y - radius * 0.2f))
    drawCircle(Color(0xFFFFFBEA).copy(alpha = 0.40f * a), radius * 0.55f, Offset(center.x + radius * 0.4f, center.y - radius * 0.1f))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGrassTuft(base: Offset, scale: Float, color: Color) {
    drawLine(color, base, Offset(base.x - scale * 0.3f, base.y - scale * 1.1f), scale * 0.18f, StrokeCap.Round)
    drawLine(color, base, Offset(base.x, base.y - scale * 1.4f), scale * 0.20f, StrokeCap.Round)
    drawLine(color, base, Offset(base.x + scale * 0.3f, base.y - scale * 1.0f), scale * 0.18f, StrokeCap.Round)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFlower(base: Offset, scale: Float, color: Color) {
    drawLine(Color(0xFF3F8A2F), base, Offset(base.x, base.y - scale * 1.6f), scale * 0.20f, StrokeCap.Round)
    val cx = base.x
    val cy = base.y - scale * 1.6f
    repeat(5) { i ->
        val ang = i * (2.0 * PI / 5.0)
        drawCircle(color, scale * 0.45f, Offset(cx + (kotlin.math.cos(ang).toFloat()) * scale * 0.5f, cy + (kotlin.math.sin(ang).toFloat()) * scale * 0.5f))
    }
    drawCircle(Color(0xFFFFE066), scale * 0.35f, Offset(cx, cy))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRabbitSilhouette(
    center: Offset,
    unit: Float,
    facingRight: Boolean,
    stretch: Float,
    startled: Boolean
) {
    // Direction multiplier: -1 means rabbit faces left.
    val d = if (facingRight) 1f else -1f
    val white = Color(0xFFF6F2EA)
    val pink = Color(0xFFF5B7C0)
    val dark = Color(0xFF2A1F1A)

    // Body — slight stretch when mid-hop.
    val bodyW = unit * (1.6f + stretch * 0.4f)
    val bodyH = unit * (1.0f - stretch * 0.15f)
    drawOval(white, Offset(center.x - bodyW * 0.5f, center.y - bodyH * 0.5f), Size(bodyW, bodyH))

    // Tail (always at rear)
    drawCircle(white, unit * 0.28f, Offset(center.x - d * bodyW * 0.55f, center.y + bodyH * 0.05f))

    // Head — at the leading end.
    val headCx = center.x + d * unit * 0.7f
    val headCy = center.y - unit * 0.35f - stretch * unit * 0.1f
    drawCircle(white, unit * 0.42f, Offset(headCx, headCy))

    // Ears — flop back when stretched (running fast).
    val earBackAng = -stretch * 0.8f * d
    repeat(2) { i ->
        val xOff = (i - 0.5f) * unit * 0.18f
        // Flopping back: ear tilts opposite to facing direction when running.
        val earTipX = headCx + xOff - d * stretch * unit * 0.5f
        val earTipY = headCy - unit * (0.95f - stretch * 0.25f)
        drawLine(
            white,
            Offset(headCx + xOff + d * unit * 0.05f, headCy - unit * 0.25f),
            Offset(earTipX, earTipY),
            unit * 0.22f,
            StrokeCap.Round
        )
        // Inner pink lining
        drawLine(
            pink,
            Offset(headCx + xOff + d * unit * 0.05f, headCy - unit * 0.25f),
            Offset(earTipX, earTipY),
            unit * 0.10f,
            StrokeCap.Round
        )
    }

    // Eye — wide when startled.
    val eyeR = if (startled) unit * 0.12f else unit * 0.07f
    drawCircle(dark, eyeR, Offset(headCx + d * unit * 0.15f, headCy - unit * 0.05f))
    if (startled) {
        drawCircle(Color.White, eyeR * 0.45f, Offset(headCx + d * unit * 0.18f, headCy - unit * 0.10f))
    }

    // Tiny nose
    drawCircle(pink, unit * 0.06f, Offset(headCx + d * unit * 0.32f, headCy + unit * 0.05f))

    // Legs — bent up mid-hop, extended on landing.
    if (stretch > 0.5f) {
        // Mid-air: tucked
        drawCircle(white, unit * 0.22f, Offset(center.x + d * unit * 0.3f, center.y + bodyH * 0.45f))
        drawCircle(white, unit * 0.22f, Offset(center.x - d * unit * 0.3f, center.y + bodyH * 0.45f))
    } else {
        // Grounded: extended
        drawLine(white, Offset(center.x + d * unit * 0.4f, center.y + bodyH * 0.3f), Offset(center.x + d * unit * 0.6f, center.y + bodyH * 0.7f), unit * 0.32f, StrokeCap.Round)
        drawLine(white, Offset(center.x - d * unit * 0.4f, center.y + bodyH * 0.3f), Offset(center.x - d * unit * 0.6f, center.y + bodyH * 0.7f), unit * 0.32f, StrokeCap.Round)
    }
}

/**
 * Now a thin wrapper around the canonical [drawBabyBotChar] — the chase
 * scene's "running bot" expresses motion through arm swing + body lean
 * + antenna sway, since the canonical character has no legs.
 *
 * Direction (`facingRight`) is conveyed by the antenna trailing back and
 * the leading arm pumping forward; the head silhouette stays symmetric.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBabyBotRunner(
    center: Offset,
    unit: Float,
    facingRight: Boolean,
    strideT: Float,
    tackling: Boolean
) {
    val d = if (facingRight) 1f else -1f
    // Stride drives a pumping arm cycle.
    val swing = sin(strideT * 2f * PI).toFloat()    // -1..1
    val swingB = sin((strideT + 0.5f) * 2f * PI).toFloat()

    // Body bobs slightly with each stride; tackling pose dips lower.
    val runBob = abs(swing) * unit * 0.15f
    val tackleDip = if (tackling) unit * 0.4f else 0f

    // Antenna trails behind direction of motion. Tackling = harder back-tilt.
    val antennaSway = -d * (0.35f + (if (tackling) 0.5f else 0f) + swing * 0.1f)

    // Hand offsets relative to body center. Leading arm pumps forward & up;
    // trailing arm swings back & down. When tackling, BOTH arms reach
    // forward to grab.
    val bodyCx = center.x
    val bodyCy = center.y
    val leadHand: Offset
    val backHand: Offset
    if (tackling) {
        leadHand = Offset(bodyCx + d * unit * 2.4f, bodyCy + unit * 0.3f)
        backHand = Offset(bodyCx + d * unit * 1.9f, bodyCy + unit * 0.6f)
    } else {
        leadHand = Offset(
            bodyCx + d * unit * (1.4f + swing * 0.5f),
            bodyCy + unit * (0.4f - abs(swing) * 0.5f)
        )
        backHand = Offset(
            bodyCx - d * unit * (0.6f + swingB * 0.4f),
            bodyCy + unit * (0.9f - abs(swingB) * 0.3f)
        )
    }
    // Map lead/back to left/right based on facing.
    val leftHand = if (facingRight) backHand else leadHand
    val rightHand = if (facingRight) leadHand else backHand

    drawBabyBotChar(
        center = Offset(center.x, center.y + tackleDip),
        unit = unit,
        eyeMood = if (tackling) BabyBotEyeMood.WIDE else BabyBotEyeMood.NORMAL,
        antennaSway = antennaSway,
        bobY = -runBob,
        leftHand = leftHand,
        rightHand = rightHand
    )

    // Tackling: motion lines streaming behind.
    if (tackling) {
        repeat(3) { i ->
            val mx = center.x - d * unit * (1.6f + i * 0.5f)
            val my = center.y - unit * 0.2f + i * unit * 0.25f
            drawLine(
                Color(0xFFFFFFFF).copy(alpha = 0.5f),
                Offset(mx, my),
                Offset(mx - d * unit * 0.6f, my),
                unit * 0.10f,
                StrokeCap.Round
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawExclamation(center: Offset, size: Float, color: Color) {
    // Bubble background
    drawCircle(Color(0xFFFFFFFF).copy(alpha = 0.95f), size * 0.95f, center)
    drawCircle(color, size * 0.95f, center, style = Stroke(width = size * 0.12f))
    // The "!"
    drawRoundRect(
        Color(0xFF2A1F1A),
        topLeft = Offset(center.x - size * 0.10f, center.y - size * 0.45f),
        size = Size(size * 0.20f, size * 0.65f),
        cornerRadius = CornerRadius(size * 0.05f, size * 0.05f)
    )
    drawCircle(Color(0xFF2A1F1A), size * 0.10f, Offset(center.x, center.y + size * 0.40f))
}

@Composable
private fun ControllerProp(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val rect = Rect(0f, size.height * 0.12f, size.width, size.height * 0.88f)
        drawRoundRect(
            brush = Brush.verticalGradient(listOf(Color(0xFF2A2E35), Color(0xFF111317))),
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = CornerRadius(size.height * 0.35f, size.height * 0.35f)
        )

        drawCircle(Color(0xFF1EEBFF), size.height * 0.12f, Offset(size.width * 0.72f, size.height * 0.50f))
        drawCircle(Color(0xFF55E6FF), size.height * 0.10f, Offset(size.width * 0.84f, size.height * 0.50f))

        drawLine(
            Color(0xFF1EEBFF),
            Offset(size.width * 0.18f, size.height * 0.50f),
            Offset(size.width * 0.32f, size.height * 0.50f),
            strokeWidth = size.height * 0.10f,
            cap = StrokeCap.Round
        )
        drawLine(
            Color(0xFF1EEBFF),
            Offset(size.width * 0.25f, size.height * 0.36f),
            Offset(size.width * 0.25f, size.height * 0.64f),
            strokeWidth = size.height * 0.10f,
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun MiniArcadeProp(
    modifier: Modifier = Modifier,
    sleeping: Boolean,
    text: String = "1UP"
) {
    Canvas(modifier = modifier) {
        val body = Rect(size.width * 0.06f, size.height * 0.08f, size.width * 0.94f, size.height * 0.94f)

        drawRoundRect(
            brush = Brush.verticalGradient(listOf(Color(0xFF38E7F6), Color(0xFF1298B4))),
            topLeft = body.topLeft,
            size = body.size,
            cornerRadius = CornerRadius(size.width * 0.12f, size.width * 0.12f)
        )

        drawRoundRect(
            color = Color(0xFF111317),
            topLeft = Offset(size.width * 0.20f, size.height * 0.20f),
            size = Size(size.width * 0.60f, size.height * 0.42f),
            cornerRadius = CornerRadius(size.width * 0.06f, size.width * 0.06f)
        )

        if (sleeping) {
            drawPixelText(Offset(size.width * 0.47f, size.height * 0.34f), "zzz")
        } else {
            drawPixelText(Offset(size.width * 0.28f, size.height * 0.27f), text)
            drawAlienSprite(Offset(size.width * 0.40f, size.height * 0.35f), size.minDimension * 0.040f)
        }

        drawCircle(Color(0xFFFFD54F), size.minDimension * 0.035f, Offset(size.width * 0.78f, size.height * 0.74f))
        drawCircle(Color(0xFFFF7043), size.minDimension * 0.035f, Offset(size.width * 0.62f, size.height * 0.74f))
    }
}

@Composable
private fun BoomboxProp(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val body = Rect(size.width * 0.04f, size.height * 0.22f, size.width * 0.96f, size.height * 0.92f)

        drawRoundRect(
            brush = Brush.verticalGradient(listOf(Color(0xFF36E7F7), Color(0xFF169AB4))),
            topLeft = body.topLeft,
            size = body.size,
            cornerRadius = CornerRadius(size.width * 0.10f, size.width * 0.10f)
        )

        drawCircle(Color(0xFF111317), size.minDimension * 0.12f, Offset(size.width * 0.34f, size.height * 0.58f))
        drawCircle(Color(0xFF111317), size.minDimension * 0.12f, Offset(size.width * 0.66f, size.height * 0.58f))

        drawRoundRect(
            color = Color(0xFF0E1418),
            topLeft = Offset(size.width * 0.36f, size.height * 0.48f),
            size = Size(size.width * 0.28f, size.height * 0.12f),
            cornerRadius = CornerRadius(size.width * 0.04f, size.width * 0.04f)
        )

        drawLine(
            Color(0xFF189FB4),
            Offset(size.width * 0.20f, size.height * 0.16f),
            Offset(size.width * 0.80f, size.height * 0.16f),
            strokeWidth = size.height * 0.08f,
            cap = StrokeCap.Round
        )

        drawCircle(Color(0xFFFFD54F), size.minDimension * 0.035f, Offset(size.width * 0.82f, size.height * 0.74f))
        drawCircle(Color(0xFFFF7043), size.minDimension * 0.035f, Offset(size.width * 0.70f, size.height * 0.74f))

        drawMusicNote(Offset(size.width * 0.08f, size.height * 0.10f), size.minDimension * 0.09f, Color(0xFF46D9FF))
        drawMusicNote(Offset(size.width * 0.92f, size.height * 0.02f), size.minDimension * 0.09f, Color(0xFFFF6BCE))
        drawMusicNote(Offset(size.width * 0.82f, size.height * 0.18f), size.minDimension * 0.08f, Color(0xFFA86BFF))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCloud(center: Offset, scale: Float) {
    drawCircle(Color(0xFFD7DEE7), radius = scale * 0.34f, center = Offset(center.x - scale * 0.26f, center.y))
    drawCircle(Color(0xFFD7DEE7), radius = scale * 0.42f, center = Offset(center.x, center.y - scale * 0.08f))
    drawCircle(Color(0xFFD7DEE7), radius = scale * 0.30f, center = Offset(center.x + scale * 0.28f, center.y))
    drawRoundRect(
        Color(0xFFD7DEE7),
        topLeft = Offset(center.x - scale * 0.48f, center.y),
        size = Size(scale * 0.96f, scale * 0.28f),
        cornerRadius = CornerRadius(scale * 0.10f, scale * 0.10f)
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHeart(center: Offset, size: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x, center.y + size * 0.46f)
        cubicTo(center.x - size, center.y - size * 0.08f, center.x - size * 0.82f, center.y - size, center.x, center.y - size * 0.36f)
        cubicTo(center.x + size * 0.82f, center.y - size, center.x + size, center.y - size * 0.08f, center.x, center.y + size * 0.46f)
        close()
    }
    drawPath(path, color)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMiniBotSprite(topLeft: Offset, cell: Float) {
    val c = Color(0xFFBBF4FF)
    val dark = Color(0xFF52D8FF)

    drawRect(c, Offset(topLeft.x + cell, topLeft.y), Size(cell * 2f, cell * 2f))
    drawRect(Color(0xFF0B1A21), Offset(topLeft.x + cell * 1.2f, topLeft.y + cell * 0.5f), Size(cell * 1.6f, cell * 0.8f))
    drawRect(dark, Offset(topLeft.x, topLeft.y + cell * 2f), Size(cell * 4f, cell * 2f))
    drawRect(Color(0xFF091117), Offset(topLeft.x + cell * 1.45f, topLeft.y + cell * 0.8f), Size(cell * 0.35f, cell * 0.35f))
    drawRect(Color(0xFF091117), Offset(topLeft.x + cell * 2.2f, topLeft.y + cell * 0.8f), Size(cell * 0.35f, cell * 0.35f))
    drawRect(c, Offset(topLeft.x + cell * 0.2f, topLeft.y + cell * 1.8f), Size(cell * 0.4f, cell * 1.2f))
    drawRect(c, Offset(topLeft.x + cell * 3.4f, topLeft.y + cell * 1.8f), Size(cell * 0.4f, cell * 1.2f))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAlienSprite(topLeft: Offset, cell: Float) {
    val purple = Color(0xFFC779FF)

    repeat(3) { row ->
        repeat(5) { col ->
            val draw = when (row) {
                0 -> col in 1..3
                1 -> true
                else -> col != 0 && col != 4
            }
            if (draw) {
                drawRect(purple, Offset(topLeft.x + col * cell, topLeft.y + row * cell), Size(cell * 0.9f, cell * 0.9f))
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPixelText(topLeft: Offset, text: String) {
    val px = 4f
    text.forEachIndexed { index, ch ->
        drawGlyph(ch, Offset(topLeft.x + index * px * 5f, topLeft.y), px)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGlyph(ch: Char, topLeft: Offset, px: Float) {
    val on = Color(0xFFC5F3FF)
    val rows: List<String> = when (ch) {
        '0' -> listOf("111", "101", "101", "101", "111")
        '1' -> listOf("010", "110", "010", "010", "111")
        '2' -> listOf("111", "001", "111", "100", "111")
        '3' -> listOf("111", "001", "111", "001", "111")
        '4' -> listOf("101", "101", "111", "001", "001")
        '5' -> listOf("111", "100", "111", "001", "111")
        '6' -> listOf("111", "100", "111", "101", "111")
        '7' -> listOf("111", "001", "010", "010", "010")
        '8' -> listOf("111", "101", "111", "101", "111")
        '9' -> listOf("111", "101", "111", "001", "111")
        'D' -> listOf("110", "101", "101", "101", "110")
        'V' -> listOf("101", "101", "101", "101", "010")
        'P' -> listOf("110", "101", "110", "100", "100")
        'U' -> listOf("101", "101", "101", "101", "111")
        'z', 'Z' -> listOf("111", "001", "010", "100", "111")
        else -> listOf("000", "000", "000", "000", "000")
    }

    rows.forEachIndexed { r, row ->
        row.forEachIndexed { c, bit ->
            if (bit == '1') {
                drawRect(on, Offset(topLeft.x + c * px, topLeft.y + r * px), Size(px * 0.9f, px * 0.9f))
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawNeonCube(center: Offset, size: Float, color: Color) {
    val half = size / 2f
    drawRect(color.copy(alpha = 0.18f), Offset(center.x - half, center.y - half), Size(size, size))
    drawRect(color, Offset(center.x - half, center.y - half), Size(size, size), style = Stroke(width = 3f))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawNeonTriangle(center: Offset, size: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x, center.y - size / 2f)
        lineTo(center.x - size / 2f, center.y + size / 2f)
        lineTo(center.x + size / 2f, center.y + size / 2f)
        close()
    }
    drawPath(path, color, style = Stroke(width = 3f))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawNeonRing(center: Offset, radius: Float, color: Color) {
    drawCircle(color, radius, center, style = Stroke(width = 3f))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMiniDjBot(center: Offset, unit: Float, phase: Float) {
    val head = Rect(center.x - unit * 1.2f, center.y - unit * 1.8f, center.x + unit * 1.2f, center.y + unit * 0.2f)

    drawRoundRect(Color(0xFFB8F3FF), head.topLeft, head.size, CornerRadius(unit * 0.5f, unit * 0.5f))
    drawRoundRect(Color(0xFF0B141A), Offset(center.x - unit * 0.9f, center.y - unit * 1.45f), Size(unit * 1.8f, unit * 0.9f), CornerRadius(unit * 0.2f, unit * 0.2f))
    drawCircle(Color(0xFF1EEBFF), unit * 0.12f, Offset(center.x - unit * 0.35f, center.y - unit))
    drawCircle(Color(0xFF1EEBFF), unit * 0.12f, Offset(center.x + unit * 0.25f, center.y - unit))
    drawCircle(Color(0xFFBAC6D4), unit * 0.45f, Offset(center.x - unit * 1.25f, center.y - unit * 1.15f))
    drawCircle(Color(0xFFBAC6D4), unit * 0.45f, Offset(center.x + unit * 1.25f, center.y - unit * 1.15f))
    drawLine(Color(0xFFBAC6D4), Offset(center.x - unit * 1.25f, center.y - unit * 1.65f), Offset(center.x + unit * 1.25f, center.y - unit * 1.65f), unit * 0.18f, StrokeCap.Round)
    drawLine(Color(0xFFB8F3FF), Offset(center.x - unit * 0.8f, center.y + unit * 0.3f), Offset(center.x - unit * 1.1f, center.y + unit * 0.9f + sin(phase * 2f * PI).toFloat() * unit * 0.1f), unit * 0.16f, StrokeCap.Round)
    drawLine(Color(0xFFB8F3FF), Offset(center.x + unit * 0.8f, center.y + unit * 0.3f), Offset(center.x + unit * 1.1f, center.y + unit * 0.9f - sin(phase * 2f * PI).toFloat() * unit * 0.1f), unit * 0.16f, StrokeCap.Round)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMusicNote(center: Offset, size: Float, color: Color) {
    drawLine(color, Offset(center.x, center.y - size * 0.6f), Offset(center.x, center.y + size * 0.2f), size * 0.14f, StrokeCap.Round)
    drawLine(color, Offset(center.x, center.y - size * 0.6f), Offset(center.x + size * 0.45f, center.y - size * 0.8f), size * 0.12f, StrokeCap.Round)
    drawCircle(color, size * 0.20f, Offset(center.x - size * 0.1f, center.y + size * 0.22f))
    drawCircle(color, size * 0.20f, Offset(center.x + size * 0.35f, center.y + size * 0.02f))
}

/* ============================================================
 * ICE CREAM MELTDOWN
 *   Bot holds a 3-scoop cone. Sun beats down. Scoops slowly melt and
 *   shrink. Bot panics, licks faster as scoops get smaller. When the
 *   last scoop disappears, bot looks at the empty cone and goes "..."
 *   Then a fresh 3-scoop cone respawns and it loops.
 *
 *   phase 0..1 ≈ 8s real time:
 *     0.00..0.85 → eating (scoops shrink linearly, lick cycle 4Hz)
 *     0.85..0.95 → empty cone, sad bonk
 *     0.95..1.00 → magic refill sparkle, new cone
 * ============================================================ */
@Composable
private fun IceCreamScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val unit = size.minDimension * 0.07f

        // Sky — bright midday
        drawRect(Brush.verticalGradient(listOf(Color(0xFFFFE9A8), Color(0xFFFFC58F), Color(0xFFFFB1A6))))

        // Big hot sun, top-right, with rays
        val sunC = Offset(w * 0.82f, h * 0.22f)
        val rayPulse = 0.5f + 0.5f * sin(phase * 2f * PI).toFloat()
        repeat(8) { i ->
            val ang = i * (PI / 4.0) + phase * 0.6f
            val r1 = w * 0.13f
            val r2 = w * (0.18f + rayPulse * 0.02f)
            drawLine(
                Color(0xFFFFE066).copy(alpha = 0.55f),
                Offset(sunC.x + (kotlin.math.cos(ang).toFloat()) * r1, sunC.y + (kotlin.math.sin(ang).toFloat()) * r1),
                Offset(sunC.x + (kotlin.math.cos(ang).toFloat()) * r2, sunC.y + (kotlin.math.sin(ang).toFloat()) * r2),
                w * 0.012f,
                StrokeCap.Round
            )
        }
        drawCircle(Color(0xFFFFF1A8).copy(alpha = 0.55f), w * 0.12f, sunC)
        drawCircle(Color(0xFFFFE07A), w * 0.075f, sunC)

        // Heat shimmer lines (just decorative wavy strokes)
        repeat(3) { i ->
            val sy = h * (0.42f + i * 0.04f)
            val path = Path().apply {
                moveTo(0f, sy)
                var x = 0f
                while (x < w) {
                    x += w * 0.08f
                    quadraticTo(
                        x - w * 0.04f,
                        sy + sin((x / w * 8f) + phase * 4f * PI.toFloat() + i).toFloat() * h * 0.008f,
                        x,
                        sy
                    )
                }
            }
            drawPath(path, Color(0xFFFFFFFF).copy(alpha = 0.18f), style = Stroke(width = w * 0.005f))
        }

        // Ground — sandy/dusty
        val groundY = h * 0.78f
        drawRect(
            Brush.verticalGradient(listOf(Color(0xFFE8C988), Color(0xFFC9A368)), startY = groundY, endY = h),
            topLeft = Offset(0f, groundY),
            size = Size(w, h - groundY)
        )

        // ---- STATE -------------------------------------------------------
        val p = phase
        val isEmpty = p in 0.85f..0.95f
        val isRefill = p > 0.95f
        val eatT = (p / 0.85f).coerceIn(0f, 1f) // 0..1 over the eating window

        // Lick cycle — 4 licks across the eating window
        val lickT = (p * 6f) % 1f
        val licking = lickT < 0.35f && !isEmpty && !isRefill

        // Bot stands center-ish — pulled slightly left so the cone reads
        // clearly held out from the body, not floating in front of it.
        val botCx = w * 0.36f
        val botCy = groundY - unit * 1.6f

        // Cone is held by the bot's right hand. The HAND grips the cone at
        // its top (the wide rim where scoops sit); the cone tapers downward
        // past the hand. Scoops stack UP from the rim. This makes the cone
        // visibly attached to the bot rather than floating.
        val coneRimX = botCx + unit * 2.2f         // grip point (where hand goes)
        val coneRimY = botCy + unit * 0.2f         // grip point Y (slightly below shoulder)
        val coneTipY = coneRimY + unit * 1.4f      // pointy bottom of the cone
        val coneTipX = coneRimX                    // cone is straight (no tilt)

        // Scoops shrink with eatT.
        // 3 scoops stacked. Each disappears in sequence as eatT progresses.
        val scoopFlavors = listOf(
            Color(0xFFFAD9C0), // peach
            Color(0xFFB89A7A), // chocolate-ish (light)
            Color(0xFFFFE6F0)  // strawberry cream
        )

        // Cone (waffle triangle) — wide rim at top (where the hand grips),
        // tapering DOWN to a point. Scoops will stack up from the rim.
        val coneRimW = unit * 1.1f      // width of cone at the rim
        val coneHeight = unit * 1.4f
        val cone = Path().apply {
            moveTo(coneRimX - coneRimW * 0.5f, coneRimY)
            lineTo(coneRimX + coneRimW * 0.5f, coneRimY)
            lineTo(coneTipX, coneRimY + coneHeight)
            close()
        }
        drawPath(cone, Color(0xFFD9A465))
        // Waffle cross-hatch
        repeat(3) { i ->
            val y = coneRimY + (i + 1) * (coneHeight / 4f)
            val widthAtY = coneRimW * (1f - (y - coneRimY) / coneHeight)
            drawLine(
                Color(0xFFB07A3F).copy(alpha = 0.6f),
                Offset(coneRimX - widthAtY * 0.5f, y),
                Offset(coneRimX + widthAtY * 0.5f, y),
                unit * 0.04f
            )
        }

        if (!isEmpty && !isRefill) {
            // Scoops stack UPWARD from the rim — bottom-most sits ON the rim.
            val baseY = coneRimY - unit * 0.05f
            scoopFlavors.forEachIndexed { i, color ->
                val start = i * 0.28f
                val end = start + 0.32f
                val localT = ((eatT - start) / (end - start)).coerceIn(0f, 1f)
                if (localT < 1f) {
                    val sy = baseY - i * unit * 0.85f
                    val r = unit * (0.65f - localT * 0.55f)
                    if (r > unit * 0.05f) {
                        drawCircle(color, r, Offset(coneRimX, sy))
                        drawCircle(Color.White.copy(alpha = 0.4f), r * 0.35f, Offset(coneRimX - r * 0.3f, sy - r * 0.3f))
                        // Drip from the bottom-most visible scoop, only when not licking
                        if (i == 0 && !licking) {
                            val dripLen = unit * (0.15f + localT * 0.4f)
                            drawLine(
                                color.copy(alpha = 0.85f),
                                Offset(coneRimX - r * 0.7f, sy + r * 0.3f),
                                Offset(coneRimX - r * 0.7f, sy + r * 0.3f + dripLen),
                                unit * 0.12f,
                                StrokeCap.Round
                            )
                            drawCircle(color.copy(alpha = 0.7f), unit * (0.06f + localT * 0.06f), Offset(coneRimX - r * 0.7f, sy + r * 0.3f + dripLen))
                        }
                    }
                }
            }
        }

        // ---- BOT (front view, holding cone) ------------------------------
        // Right hand grips the cone AT THE RIM, not floating above it.
        drawIceCreamBot(
            center = Offset(botCx, botCy),
            unit = unit,
            licking = licking,
            sad = isEmpty,
            sparkle = isRefill,
            handX = coneRimX,
            handY = coneRimY
        )

        // Sad sweat-drop emote when empty
        if (isEmpty) {
            val popT = ((p - 0.85f) / 0.10f).coerceIn(0f, 1f)
            val pop = sin(popT * PI).toFloat()
            drawCircle(
                Color(0xFF7FD8F0),
                unit * (0.18f + pop * 0.04f),
                Offset(botCx - unit * 1.0f, botCy - unit * 1.6f - pop * unit * 0.3f)
            )
        }

        // Refill sparkle
        if (isRefill) {
            val sparkT = ((p - 0.95f) / 0.05f).coerceIn(0f, 1f)
            repeat(6) { i ->
                val ang = i * (PI / 3.0) + sparkT * PI
                val r = unit * (0.4f + sparkT * 0.8f)
                drawCircle(
                    Color(0xFFFFEB3B).copy(alpha = 1f - sparkT),
                    unit * 0.10f,
                    Offset(coneTipX + (kotlin.math.cos(ang).toFloat()) * r, coneTipY - unit * 0.6f + (kotlin.math.sin(ang).toFloat()) * r)
                )
            }
        }
    }
}

/**
 * Wraps [drawBabyBotChar] with ice-cream-scene specifics: the right hand
 * is locked to the cone, the left hand swings up in a "noooo!" gesture
 * when the cone runs empty, and eye mood reflects licking / sad / refill.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawIceCreamBot(
    center: Offset,
    unit: Float,
    licking: Boolean,
    sad: Boolean,
    sparkle: Boolean,
    handX: Float,
    handY: Float
) {
    val mood = when {
        sad -> BabyBotEyeMood.SAD
        sparkle -> BabyBotEyeMood.HEART
        licking -> BabyBotEyeMood.SQUINT
        else -> BabyBotEyeMood.NORMAL
    }
    // Antenna wobbles slightly during sparkle for celebratory feel.
    val antennaSway = if (sparkle) sin(System.nanoTime() / 1.2e8).toFloat() * 0.25f else 0f

    // Left arm: hangs naturally, except sad → arm raised "noooo".
    val leftHand = if (sad) {
        Offset(center.x - unit * 2.0f, center.y - unit * 0.6f)
    } else {
        Offset(center.x - unit * 1.7f, center.y + unit * 0.6f)
    }

    drawBabyBotChar(
        center = center,
        unit = unit,
        eyeMood = mood,
        antennaSway = antennaSway,
        bobY = if (licking) -unit * 0.05f else 0f,
        leftHand = leftHand,
        rightHand = Offset(handX, handY)
    )

    // Pink tongue peeks below the visor mid-lick.
    if (licking) {
        drawCircle(Color(0xFFFF8AAA), unit * 0.20f, Offset(center.x + unit * 0.1f, center.y - unit * 1.0f))
    }
}

/* ============================================================
 * BEACH DAY
 *   Wide static scene. Bot lounges under a striped umbrella, fanning
 *   itself. Palm tree sways. Seagull glides past. Wave laps the shore.
 *   Mostly chill, no beat — meant to evoke a quiet afternoon.
 * ============================================================ */
@Composable
private fun BeachScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val unit = size.minDimension * 0.06f

        // Sky — clear cyan to soft peach at horizon
        drawRect(Brush.verticalGradient(listOf(Color(0xFF7FD0F0), Color(0xFFB8E6F2), Color(0xFFFFE3C8))))

        // Sun
        drawCircle(Color(0xFFFFF1A8).copy(alpha = 0.6f), w * 0.10f, Offset(w * 0.18f, h * 0.20f))
        drawCircle(Color(0xFFFFE07A), w * 0.060f, Offset(w * 0.18f, h * 0.20f))

        // Distant cloud
        drawCloud(Offset(w * (0.35f + (phase * 0.3f) % 0.5f), h * 0.18f), size.minDimension * 0.07f)

        // Sea horizon
        val horizonY = h * 0.50f
        drawRect(
            Brush.verticalGradient(listOf(Color(0xFF2A8FBF), Color(0xFF4FB3D9)), startY = horizonY, endY = h * 0.78f),
            topLeft = Offset(0f, horizonY),
            size = Size(w, h * 0.78f - horizonY)
        )

        // Wave glints — scrolling
        repeat(8) { i ->
            val baseY = horizonY + (i * h * 0.035f)
            val xOff = (phase * w * (0.4f + i * 0.05f)) % (w * 0.4f)
            repeat(4) { j ->
                val cx = j * w * 0.3f - xOff + (i % 2) * w * 0.15f
                drawLine(
                    Color.White.copy(alpha = 0.4f - i * 0.04f),
                    Offset(cx, baseY),
                    Offset(cx + w * 0.04f, baseY),
                    h * 0.005f,
                    StrokeCap.Round
                )
            }
        }

        // Wave lapping the shore — sine-modulated edge
        val shoreY = h * 0.78f
        val wavePath = Path().apply {
            moveTo(0f, shoreY)
            var x = 0f
            while (x <= w) {
                val y = shoreY + sin((x / w * 6f) + phase * 2f * PI.toFloat()).toFloat() * h * 0.012f
                lineTo(x, y)
                x += w * 0.02f
            }
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        drawPath(wavePath, Color(0xFF4FB3D9))
        // Foam line
        val foamPath = Path().apply {
            moveTo(0f, shoreY + h * 0.005f)
            var x = 0f
            while (x <= w) {
                val y = shoreY + sin((x / w * 6f) + phase * 2f * PI.toFloat()).toFloat() * h * 0.012f + h * 0.005f
                lineTo(x, y)
                x += w * 0.02f
            }
        }
        drawPath(foamPath, Color.White.copy(alpha = 0.7f), style = Stroke(width = h * 0.008f))

        // Sand
        val sandY = h * 0.82f
        drawRect(
            Brush.verticalGradient(listOf(Color(0xFFF5DDA8), Color(0xFFE0BD7A)), startY = sandY, endY = h),
            topLeft = Offset(0f, sandY),
            size = Size(w, h - sandY)
        )

        // Distant palm tree — sways
        val palmX = w * 0.85f
        val palmBaseY = sandY + unit * 0.2f
        val sway = sin(phase * 2f * PI).toFloat() * 0.04f
        drawPalmTree(Offset(palmX, palmBaseY), unit * 1.5f, sway)

        // Seagull glides across
        val gullT = (phase * 1.0f) % 1f
        val gullX = w * (-0.05f + gullT * 1.10f)
        val gullY = h * (0.25f + sin(gullT * 3f * PI).toFloat() * 0.025f)
        drawSeagull(Offset(gullX, gullY), unit * 0.5f, phase)

        // Umbrella + bot — bot shifted left, BIG umbrella tilted right behind
        // the bot so its canopy clearly fans out above and to the right
        // (otherwise the canonical bot's chunky head covers everything).
        val botCx = w * 0.24f
        val botCy = sandY - unit * 0.2f
        // Umbrella anchor: pole sits ~just behind bot's right shoulder, with
        // the canopy way up so it reads as "BIG umbrella behind little bot".
        drawUmbrella(Offset(botCx + unit * 0.9f, botCy - unit * 3.4f), unit * 3.4f)
        drawBeachBot(Offset(botCx, botCy), unit, phase)

        // Sandcastle on the right (small, decorative)
        drawSandcastle(Offset(w * 0.78f, sandY + unit * 0.6f), unit * 0.9f)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPalmTree(base: Offset, scale: Float, sway: Float) {
    // Trunk — slight curve
    val trunkPath = Path().apply {
        moveTo(base.x, base.y)
        quadraticTo(
            base.x + sway * scale * 2f,
            base.y - scale * 1.5f,
            base.x + sway * scale * 4f,
            base.y - scale * 2.8f
        )
    }
    drawPath(trunkPath, Color(0xFF8B5A2B), style = Stroke(width = scale * 0.18f, cap = StrokeCap.Round))

    // Crown — fronds radiating
    val crownX = base.x + sway * scale * 4f
    val crownY = base.y - scale * 2.8f
    repeat(7) { i ->
        val ang = -PI / 2 + (i - 3) * (PI / 7) + sway
        val tipX = crownX + (kotlin.math.cos(ang).toFloat()) * scale * 1.2f
        val tipY = crownY + (kotlin.math.sin(ang).toFloat()) * scale * 1.0f
        // Frond as a thick curved line
        val frondPath = Path().apply {
            moveTo(crownX, crownY)
            quadraticTo(
                (crownX + tipX) / 2f,
                (crownY + tipY) / 2f - scale * 0.15f,
                tipX,
                tipY
            )
        }
        drawPath(frondPath, Color(0xFF3F8A2F), style = Stroke(width = scale * 0.10f, cap = StrokeCap.Round))
    }
    // Coconuts
    drawCircle(Color(0xFF5A3A20), scale * 0.10f, Offset(crownX - scale * 0.15f, crownY + scale * 0.05f))
    drawCircle(Color(0xFF5A3A20), scale * 0.10f, Offset(crownX + scale * 0.10f, crownY + scale * 0.10f))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSeagull(center: Offset, scale: Float, phase: Float) {
    // M-shape wings — flap with phase
    val flap = sin(phase * 8f * PI).toFloat() * 0.4f
    val left = Path().apply {
        moveTo(center.x - scale, center.y + flap * scale * 0.3f)
        quadraticTo(
            center.x - scale * 0.5f,
            center.y - scale * (0.5f + flap * 0.2f),
            center.x,
            center.y
        )
    }
    val right = Path().apply {
        moveTo(center.x, center.y)
        quadraticTo(
            center.x + scale * 0.5f,
            center.y - scale * (0.5f + flap * 0.2f),
            center.x + scale,
            center.y + flap * scale * 0.3f
        )
    }
    drawPath(left, Color(0xFF2A2A2A).copy(alpha = 0.7f), style = Stroke(width = scale * 0.12f, cap = StrokeCap.Round))
    drawPath(right, Color(0xFF2A2A2A).copy(alpha = 0.7f), style = Stroke(width = scale * 0.12f, cap = StrokeCap.Round))
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawUmbrella(top: Offset, scale: Float) {
    // Pole
    drawLine(Color(0xFF6B4A2A), top, Offset(top.x, top.y + scale * 1.8f), scale * 0.06f, StrokeCap.Round)

    // Canopy — alternating red/white triangles
    val segs = 6
    val radius = scale
    val canopyY = top.y
    repeat(segs) { i ->
        val a1 = PI + i * (PI / segs)
        val a2 = PI + (i + 1) * (PI / segs)
        val tip1 = Offset(top.x + (kotlin.math.cos(a1).toFloat()) * radius, canopyY + (kotlin.math.sin(a1).toFloat()) * radius * 0.45f)
        val tip2 = Offset(top.x + (kotlin.math.cos(a2).toFloat()) * radius, canopyY + (kotlin.math.sin(a2).toFloat()) * radius * 0.45f)
        val color = if (i % 2 == 0) Color(0xFFE15454) else Color(0xFFF8F4EC)
        val tri = Path().apply {
            moveTo(top.x, canopyY)
            lineTo(tip1.x, tip1.y)
            lineTo(tip2.x, tip2.y)
            close()
        }
        drawPath(tri, color)
    }
    // Top knob
    drawCircle(Color(0xFFB04040), scale * 0.06f, top)
}

/**
 * Beach scene wrapper around [drawBabyBotChar]. Adds a striped towel
 * under the bot, then layers in the canonical character with shades on,
 * and animates the right hand fanning itself with a palm-leaf fan.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBeachBot(center: Offset, unit: Float, phase: Float) {
    // Beach towel under bot — drawn first so the bot sits on top.
    drawRoundRect(
        Color(0xFFFFE066),
        Offset(center.x - unit * 1.8f, center.y + unit * 1.7f),
        Size(unit * 3.6f, unit * 0.45f),
        CornerRadius(unit * 0.12f, unit * 0.12f)
    )
    repeat(4) { i ->
        drawLine(
            Color(0xFFE15454),
            Offset(center.x - unit * 1.55f + i * unit * 0.9f, center.y + unit * 1.74f),
            Offset(center.x - unit * 1.55f + i * unit * 0.9f, center.y + unit * 2.10f),
            unit * 0.13f
        )
    }

    // Right hand fans by the side of the head.
    val fanSwing = sin(phase * 4f * PI).toFloat() * 0.4f
    val fanX = center.x + unit * (1.9f + fanSwing * 0.2f)
    val fanY = center.y - unit * (1.0f + fanSwing * 0.3f)

    // Left hand: relaxed at side.
    val leftHand = Offset(center.x - unit * 1.7f, center.y + unit * 0.7f)

    drawBabyBotChar(
        center = center,
        unit = unit,
        eyeMood = BabyBotEyeMood.SHADES,
        antennaSway = sin(phase * 1.3f * PI).toFloat() * 0.10f,
        bobY = sin(phase * 2f * PI).toFloat() * unit * 0.04f,
        leftHand = leftHand,
        rightHand = Offset(fanX, fanY)
    )

    // Tiny palm-leaf fan at the right hand.
    repeat(5) { i ->
        val ang = -PI / 2 + (i - 2) * 0.25 + fanSwing
        drawLine(
            Color(0xFF3F8A2F),
            Offset(fanX, fanY),
            Offset(fanX + (kotlin.math.cos(ang).toFloat()) * unit * 0.65f, fanY + (kotlin.math.sin(ang).toFloat()) * unit * 0.65f),
            unit * 0.10f,
            StrokeCap.Round
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSandcastle(base: Offset, scale: Float) {
    val sand = Color(0xFFD4A85E)
    val sandShade = Color(0xFFB68845)
    // Three towers
    repeat(3) { i ->
        val cx = base.x + (i - 1) * scale * 0.7f
        val height = if (i == 1) scale * 1.4f else scale * 1.0f
        val width = scale * 0.5f
        drawRect(sand, Offset(cx - width / 2f, base.y - height), Size(width, height))
        // Battlements
        repeat(3) { j ->
            drawRect(sand, Offset(cx - width / 2f + j * width / 3f, base.y - height - scale * 0.12f), Size(width / 4f, scale * 0.12f))
        }
        // Shadow side
        drawRect(sandShade.copy(alpha = 0.5f), Offset(cx + width / 4f, base.y - height), Size(width / 4f, height))
    }
    // Flag on center tower
    drawLine(Color(0xFF6B4A2A), Offset(base.x, base.y - scale * 1.4f), Offset(base.x, base.y - scale * 1.9f), scale * 0.04f)
    val flag = Path().apply {
        moveTo(base.x, base.y - scale * 1.85f)
        lineTo(base.x + scale * 0.35f, base.y - scale * 1.75f)
        lineTo(base.x, base.y - scale * 1.65f)
        close()
    }
    drawPath(flag, Color(0xFFE15454))
}

/* ============================================================
 * MOSQUITO HUNT
 *   A tiny mosquito drifts around the screen on a Lissajous-ish path.
 *   Bot tracks it with head/eye motion (no body movement). Every cycle
 *   the bot SLAPS — face flashes, mosquito disappears, sometimes bot
 *   misses (mosquito dodges, "ZZZ" trail), sometimes hits (small splat
 *   particles). Then mosquito respawns and loop continues.
 *
 *   phase 0..1 ≈ 6s real time:
 *     0.00..0.85  → tracking
 *     0.85..0.92  → SLAP (flash)
 *     0.92..1.00  → resolve (hit or miss based on phase parity)
 * ============================================================ */
@Composable
private fun MosquitoHuntScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val unit = size.minDimension * 0.07f

        // Dim evening room — purplish dusk
        drawRect(Brush.verticalGradient(listOf(Color(0xFF1B1F3A), Color(0xFF2D2348), Color(0xFF3B2A40))))

        // Window square top-right with moonlight
        val winX = w * 0.65f
        val winY = h * 0.10f
        val winW = w * 0.30f
        val winH = h * 0.32f
        drawRect(Color(0xFF2C3F58), Offset(winX, winY), Size(winW, winH))
        drawRect(Color(0xFF6A86B8).copy(alpha = 0.7f), Offset(winX + winW * 0.05f, winY + winH * 0.05f), Size(winW * 0.9f, winH * 0.9f))
        // Cross frame
        drawLine(Color(0xFF2C3F58), Offset(winX + winW / 2f, winY), Offset(winX + winW / 2f, winY + winH), w * 0.012f)
        drawLine(Color(0xFF2C3F58), Offset(winX, winY + winH / 2f), Offset(winX + winW, winY + winH / 2f), w * 0.012f)
        // Moon
        drawCircle(Color(0xFFE8E3B5), w * 0.04f, Offset(winX + winW * 0.7f, winY + winH * 0.3f))
        drawCircle(Color(0xFFC8BD7B).copy(alpha = 0.4f), w * 0.012f, Offset(winX + winW * 0.66f, winY + winH * 0.28f))

        // Floor
        val floorY = h * 0.78f
        drawRect(
            Brush.verticalGradient(listOf(Color(0xFF3A2F4A), Color(0xFF1C1428)), startY = floorY, endY = h),
            topLeft = Offset(0f, floorY),
            size = Size(w, h - floorY)
        )

        // ---- STATE -------------------------------------------------------
        val p = phase
        val isSlap = p in 0.85f..0.92f
        val isResolve = p > 0.92f
        val isTracking = !isSlap && !isResolve
        // Hit-or-miss alternates every other cycle. Use a deterministic
        // proxy from phase — same loop position always renders the same
        // outcome. Use cycleParity from a slow animation we can derive:
        // here we use a hash of integer-floor of (some accumulator), but
        // since phase repeats, we'll just say hit on even-counting cycles.
        // We don't have access to cycle index — instead, use a varying
        // pattern based on phase shape: hit when p is in resolve and the
        // mosquito's last tracking position was over the bot (deterministic).
        val mozT = if (isTracking) p / 0.85f else 1f
        val mozX = w * (0.5f + (kotlin.math.cos(mozT * 4f * PI).toFloat()) * 0.30f)
        val mozY = h * (0.45f + (kotlin.math.sin(mozT * 6f * PI).toFloat()) * 0.18f)
        // Was the mosquito near bot's hand area at slap moment?
        val botHandX = w * 0.32f
        val botHandY = h * 0.45f
        val dist = kotlin.math.hypot((mozX - botHandX).toDouble(), (mozY - botHandY).toDouble()).toFloat()
        val hit = dist < w * 0.18f

        // Bot in lower-left, standing
        val botCx = w * 0.30f
        val botCy = floorY - unit * 1.3f

        // Bot head tracks mosquito (eye direction)
        val gazeDx = ((mozX - botCx) / w).coerceIn(-0.3f, 0.3f)
        val gazeDy = ((mozY - botCy) / h).coerceIn(-0.3f, 0.3f)

        drawHuntBot(
            center = Offset(botCx, botCy),
            unit = unit,
            gazeDx = gazeDx,
            gazeDy = gazeDy,
            slapping = isSlap,
            angry = !isResolve,
            phase = p
        )

        // Mosquito + trail
        if (isTracking) {
            // Trail of past positions
            repeat(6) { i ->
                val tt = (mozT - i * 0.012f).coerceAtLeast(0f)
                val tx = w * (0.5f + (kotlin.math.cos(tt * 4f * PI).toFloat()) * 0.30f)
                val ty = h * (0.45f + (kotlin.math.sin(tt * 6f * PI).toFloat()) * 0.18f)
                drawCircle(Color(0xFFFFFFFF).copy(alpha = 0.15f - i * 0.02f), unit * 0.05f, Offset(tx, ty))
            }
            drawMosquito(Offset(mozX, mozY), unit * 0.5f, p)
        } else if (isResolve && !hit) {
            // Miss — mosquito escapes upward with a "z z z" trail
            val escT = (p - 0.92f) / 0.08f
            val escX = mozX + escT * w * 0.15f
            val escY = mozY - escT * h * 0.20f
            drawMosquito(Offset(escX, escY), unit * 0.5f, p)
            repeat(3) { i ->
                drawZ(
                    Offset(escX + i * unit * 0.3f, escY - unit * 0.4f - i * unit * 0.3f),
                    unit * 0.18f,
                    Color.White.copy(alpha = (1f - escT) * 0.7f)
                )
            }
        } else if (isResolve && hit) {
            // Hit — splat particles where the mosquito was
            val hitT = (p - 0.92f) / 0.08f
            val splatR = unit * (0.3f + hitT * 0.4f)
            drawCircle(Color(0xFFAA2244).copy(alpha = (1f - hitT) * 0.7f), splatR, Offset(mozX, mozY))
            repeat(8) { i ->
                val ang = i * (PI / 4.0)
                val r = unit * (0.4f + hitT * 0.5f)
                drawCircle(
                    Color(0xFFFF6688).copy(alpha = 1f - hitT),
                    unit * 0.05f,
                    Offset(mozX + (kotlin.math.cos(ang).toFloat()) * r, mozY + (kotlin.math.sin(ang).toFloat()) * r)
                )
            }
        }

        // Slap flash (whole-screen subtle flash)
        if (isSlap) {
            val flashT = (p - 0.85f) / 0.07f
            drawRect(Color.White.copy(alpha = (1f - flashT) * 0.4f))
            // Action lines radiating from bot's hand
            repeat(8) { i ->
                val ang = i * (PI / 4.0)
                val r1 = unit * 0.8f
                val r2 = unit * (1.6f + flashT * 0.4f)
                drawLine(
                    Color(0xFFFFEB3B).copy(alpha = 1f - flashT),
                    Offset(botHandX + (kotlin.math.cos(ang).toFloat()) * r1, botHandY + (kotlin.math.sin(ang).toFloat()) * r1),
                    Offset(botHandX + (kotlin.math.cos(ang).toFloat()) * r2, botHandY + (kotlin.math.sin(ang).toFloat()) * r2),
                    unit * 0.08f,
                    StrokeCap.Round
                )
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMosquito(center: Offset, scale: Float, phase: Float) {
    val flap = sin(phase * 40f * PI).toFloat() * 0.3f
    // Body (tiny dark oval)
    drawOval(Color(0xFF221820), Offset(center.x - scale * 0.3f, center.y - scale * 0.10f), Size(scale * 0.6f, scale * 0.20f))
    // Wings (translucent ovals, flapping)
    drawOval(
        Color(0xFFFFFFFF).copy(alpha = 0.45f),
        Offset(center.x - scale * 0.35f, center.y - scale * (0.40f + flap * 0.2f)),
        Size(scale * 0.5f, scale * 0.30f)
    )
    drawOval(
        Color(0xFFFFFFFF).copy(alpha = 0.45f),
        Offset(center.x - scale * 0.05f, center.y - scale * (0.40f + flap * 0.2f)),
        Size(scale * 0.5f, scale * 0.30f)
    )
    // Long proboscis
    drawLine(Color(0xFF221820), Offset(center.x + scale * 0.30f, center.y), Offset(center.x + scale * 0.55f, center.y - scale * 0.05f), scale * 0.04f)
    // Tiny legs
    repeat(3) { i ->
        drawLine(
            Color(0xFF221820),
            Offset(center.x - scale * 0.15f + i * scale * 0.15f, center.y + scale * 0.08f),
            Offset(center.x - scale * 0.20f + i * scale * 0.15f, center.y + scale * 0.30f),
            scale * 0.025f
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawZ(center: Offset, size: Float, color: Color) {
    drawLine(color, Offset(center.x - size, center.y - size), Offset(center.x + size, center.y - size), size * 0.3f, StrokeCap.Round)
    drawLine(color, Offset(center.x + size, center.y - size), Offset(center.x - size, center.y + size), size * 0.3f, StrokeCap.Round)
    drawLine(color, Offset(center.x - size, center.y + size), Offset(center.x + size, center.y + size), size * 0.3f, StrokeCap.Round)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHuntBot(
    center: Offset,
    unit: Float,
    gazeDx: Float,
    gazeDy: Float,
    slapping: Boolean,
    angry: Boolean,
    phase: Float
) {
    // Right hand: raised slap-ready or snapped forward.
    val rightHand: Offset = if (slapping) {
        Offset(center.x + unit * 2.4f, center.y - unit * 1.6f)
    } else {
        val wig = sin(phase * 8f * PI).toFloat() * unit * 0.05f
        Offset(center.x + unit * (1.5f) + wig, center.y - unit * 1.4f)
    }
    // Left hand: hangs.
    val leftHand = Offset(center.x - unit * 1.7f, center.y + unit * 0.6f)

    drawBabyBotChar(
        center = Offset(center.x + gazeDx * unit * 0.2f, center.y + gazeDy * unit * 0.1f),
        unit = unit,
        eyeMood = if (angry) BabyBotEyeMood.ANGRY else BabyBotEyeMood.NORMAL,
        antennaSway = sin(phase * 6f * PI).toFloat() * 0.10f,
        bobY = if (slapping) unit * 0.1f else 0f,
        leftHand = leftHand,
        rightHand = rightHand
    )
}

/* ============================================================
 * CANONICAL BABYBOT CHARACTER
 *   Renders the in-app BabyBot silhouette: chunky rounded-rect head with
 *   dark visor + 2 cyan eye-pills, glossy top highlight, thin antenna
 *   with glowing tip, smaller rounded-rect body with white circular
 *   core, two pill-shaped arms hanging at the sides. No legs.
 *
 *   Designed to be reusable across all idle scenes. Pass `unit` for
 *   overall size, plus optional accessory hooks:
 *     leftHand / rightHand   - override default arm tip positions
 *                              (e.g. holding a cone, fishing rod)
 *     eyeMood                - "normal" | "squint" | "angry" | "sad" |
 *                              "shades" | "closed" | "wink" | "wide"
 *     antennaSway            - radians, tilts antenna left/right
 *     bobY                   - vertical body bob offset
 *     glow                   - 0..1, brighter accent color
 * ============================================================ */
private enum class BabyBotEyeMood { NORMAL, SQUINT, ANGRY, SAD, SHADES, CLOSED, WINK, WIDE, HEART }

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBabyBotChar(
    center: Offset,
    unit: Float,
    eyeMood: BabyBotEyeMood = BabyBotEyeMood.NORMAL,
    antennaSway: Float = 0f,
    bobY: Float = 0f,
    leftHand: Offset? = null,
    rightHand: Offset? = null,
    glow: Float = 1f
) {
    val skin = Color(0xFF52E6FF)
    val skinShade = Color(0xFF2BBEE0)
    val skinHighlight = Color(0xFF8FF1FF)
    val dark = Color(0xFF101A24)
    val accent = Color(0xFF1EEBFF)
    val antennaTip = Color(0xFF52E6FF)

    val cx = center.x
    val cy = center.y + bobY

    // ===== HEAD (top, big rounded-rect) =====
    val headW = unit * 3.6f
    val headH = unit * 3.0f
    val headTop = cy - unit * 2.6f
    val headRect = Rect(cx - headW / 2f, headTop, cx + headW / 2f, headTop + headH)
    val headRadius = unit * 1.0f

    // Soft outer glow
    drawRoundRect(
        skin.copy(alpha = 0.18f * glow),
        Offset(headRect.left - unit * 0.2f, headRect.top - unit * 0.2f),
        Size(headRect.width + unit * 0.4f, headRect.height + unit * 0.4f),
        CornerRadius(headRadius * 1.1f, headRadius * 1.1f)
    )
    // Main head
    drawRoundRect(
        Brush.verticalGradient(
            colors = listOf(skinHighlight, skin, skinShade),
            startY = headRect.top,
            endY = headRect.bottom
        ),
        topLeft = Offset(headRect.left, headRect.top),
        size = Size(headRect.width, headRect.height),
        cornerRadius = CornerRadius(headRadius, headRadius)
    )
    // Glossy top highlight
    drawRoundRect(
        Color.White.copy(alpha = 0.35f),
        topLeft = Offset(headRect.left + unit * 0.5f, headRect.top + unit * 0.25f),
        size = Size(headW - unit * 1.0f, unit * 0.5f),
        cornerRadius = CornerRadius(unit * 0.25f, unit * 0.25f)
    )

    // ===== VISOR (dark inner screen) =====
    val visorMargin = unit * 0.4f
    val visorRect = Rect(
        headRect.left + visorMargin,
        headRect.top + headH * 0.30f,
        headRect.right - visorMargin,
        headRect.bottom - visorMargin * 0.8f
    )
    drawRoundRect(
        dark,
        Offset(visorRect.left, visorRect.top),
        Size(visorRect.width, visorRect.height),
        CornerRadius(unit * 0.5f, unit * 0.5f)
    )
    // Subtle inner stroke (cyan rim)
    drawRoundRect(
        accent.copy(alpha = 0.4f * glow),
        Offset(visorRect.left, visorRect.top),
        Size(visorRect.width, visorRect.height),
        CornerRadius(unit * 0.5f, unit * 0.5f),
        style = Stroke(width = unit * 0.06f)
    )

    // ===== EYES =====
    val eyeW = unit * 0.65f
    val eyeH = unit * 0.95f
    val eyeY = visorRect.center.y
    val eyeLcx = visorRect.center.x - unit * 0.65f
    val eyeRcx = visorRect.center.x + unit * 0.65f

    fun pillEye(cx: Float, cy: Float, w: Float, h: Float) {
        drawRoundRect(
            Brush.verticalGradient(listOf(accent, Color(0xFF6FF3FF), accent)),
            Offset(cx - w / 2f, cy - h / 2f),
            Size(w, h),
            CornerRadius(w * 0.4f, w * 0.4f)
        )
        // Inner white reflection
        drawRoundRect(
            Color.White.copy(alpha = 0.55f),
            Offset(cx - w * 0.20f, cy - h * 0.30f),
            Size(w * 0.30f, h * 0.20f),
            CornerRadius(w * 0.15f, w * 0.15f)
        )
    }

    when (eyeMood) {
        BabyBotEyeMood.NORMAL -> {
            pillEye(eyeLcx, eyeY, eyeW, eyeH)
            pillEye(eyeRcx, eyeY, eyeW, eyeH)
        }
        BabyBotEyeMood.WIDE -> {
            pillEye(eyeLcx, eyeY, eyeW * 1.1f, eyeH * 1.1f)
            pillEye(eyeRcx, eyeY, eyeW * 1.1f, eyeH * 1.1f)
        }
        BabyBotEyeMood.SQUINT -> {
            pillEye(eyeLcx, eyeY, eyeW, eyeH * 0.35f)
            pillEye(eyeRcx, eyeY, eyeW, eyeH * 0.35f)
        }
        BabyBotEyeMood.CLOSED -> {
            // Curved-down lashes
            repeat(2) { i ->
                val c = if (i == 0) eyeLcx else eyeRcx
                val path = Path().apply {
                    moveTo(c - eyeW * 0.6f, eyeY)
                    quadraticTo(c, eyeY + eyeH * 0.30f, c + eyeW * 0.6f, eyeY)
                }
                drawPath(path, accent, style = Stroke(width = unit * 0.10f, cap = StrokeCap.Round))
            }
        }
        BabyBotEyeMood.WINK -> {
            pillEye(eyeLcx, eyeY, eyeW, eyeH)
            val path = Path().apply {
                moveTo(eyeRcx - eyeW * 0.6f, eyeY)
                quadraticTo(eyeRcx, eyeY + eyeH * 0.30f, eyeRcx + eyeW * 0.6f, eyeY)
            }
            drawPath(path, accent, style = Stroke(width = unit * 0.10f, cap = StrokeCap.Round))
        }
        BabyBotEyeMood.ANGRY -> {
            // V-shaped: outer edge tilted down. Use rotated eye pills via path.
            val angryC = Color(0xFFFF6B6B)
            // Left eye: outer-up, inner-down (\)
            val leftPath = Path().apply {
                moveTo(eyeLcx - eyeW * 0.5f, eyeY - eyeH * 0.30f)
                lineTo(eyeLcx + eyeW * 0.5f, eyeY + eyeH * 0.20f)
                lineTo(eyeLcx + eyeW * 0.5f, eyeY + eyeH * 0.50f)
                lineTo(eyeLcx - eyeW * 0.5f, eyeY + eyeH * 0.0f)
                close()
            }
            drawPath(leftPath, angryC)
            val rightPath = Path().apply {
                moveTo(eyeRcx + eyeW * 0.5f, eyeY - eyeH * 0.30f)
                lineTo(eyeRcx - eyeW * 0.5f, eyeY + eyeH * 0.20f)
                lineTo(eyeRcx - eyeW * 0.5f, eyeY + eyeH * 0.50f)
                lineTo(eyeRcx + eyeW * 0.5f, eyeY + eyeH * 0.0f)
                close()
            }
            drawPath(rightPath, angryC)
        }
        BabyBotEyeMood.SAD -> {
            // Inner-up, outer-down (opposite of angry)
            val leftPath = Path().apply {
                moveTo(eyeLcx - eyeW * 0.5f, eyeY + eyeH * 0.30f)
                lineTo(eyeLcx + eyeW * 0.5f, eyeY - eyeH * 0.20f)
                lineTo(eyeLcx + eyeW * 0.5f, eyeY + eyeH * 0.10f)
                lineTo(eyeLcx - eyeW * 0.5f, eyeY + eyeH * 0.50f)
                close()
            }
            drawPath(leftPath, accent)
            val rightPath = Path().apply {
                moveTo(eyeRcx + eyeW * 0.5f, eyeY + eyeH * 0.30f)
                lineTo(eyeRcx - eyeW * 0.5f, eyeY - eyeH * 0.20f)
                lineTo(eyeRcx - eyeW * 0.5f, eyeY + eyeH * 0.10f)
                lineTo(eyeRcx + eyeW * 0.5f, eyeY + eyeH * 0.50f)
                close()
            }
            drawPath(rightPath, accent)
        }
        BabyBotEyeMood.HEART -> {
            // Two heart shapes
            val heartC = Color(0xFFFF66CC)
            for (cxE in listOf(eyeLcx, eyeRcx)) {
                val s = unit * 0.55f
                val path = Path().apply {
                    moveTo(cxE, eyeY + s * 0.4f)
                    cubicTo(cxE - s, eyeY - s * 0.2f, cxE - s * 0.5f, eyeY - s * 0.7f, cxE, eyeY - s * 0.2f)
                    cubicTo(cxE + s * 0.5f, eyeY - s * 0.7f, cxE + s, eyeY - s * 0.2f, cxE, eyeY + s * 0.4f)
                    close()
                }
                drawPath(path, heartC)
            }
        }
        BabyBotEyeMood.SHADES -> {
            // Black sunglasses with cyan reflection
            for (cxE in listOf(eyeLcx, eyeRcx)) {
                drawRoundRect(
                    Color(0xFF06090E),
                    Offset(cxE - eyeW * 0.85f, eyeY - eyeH * 0.55f),
                    Size(eyeW * 1.7f, eyeH * 1.0f),
                    CornerRadius(eyeW * 0.3f, eyeW * 0.3f)
                )
                // Reflective cyan stripe
                drawRoundRect(
                    accent.copy(alpha = 0.7f),
                    Offset(cxE - eyeW * 0.7f, eyeY - eyeH * 0.40f),
                    Size(eyeW * 0.5f, eyeH * 0.20f),
                    CornerRadius(eyeW * 0.1f, eyeW * 0.1f)
                )
            }
            // Bridge
            drawLine(
                Color(0xFF06090E),
                Offset(eyeLcx + eyeW * 0.85f, eyeY),
                Offset(eyeRcx - eyeW * 0.85f, eyeY),
                unit * 0.10f
            )
        }
    }

    // ===== ANTENNA =====
    val antennaBaseX = cx + sin(antennaSway) * unit * 0.3f
    val antennaBaseY = headRect.top
    val antennaTipY = headRect.top - unit * 1.6f
    val antennaTipX = cx + sin(antennaSway) * unit * 0.9f
    // Base nub
    drawCircle(skinShade, unit * 0.18f, Offset(cx, antennaBaseY + unit * 0.05f))
    drawLine(
        skinShade,
        Offset(antennaBaseX, antennaBaseY),
        Offset(antennaTipX, antennaTipY),
        unit * 0.14f,
        StrokeCap.Round
    )
    // Tip glow halo
    drawCircle(antennaTip.copy(alpha = 0.35f * glow), unit * 0.55f, Offset(antennaTipX, antennaTipY))
    drawCircle(antennaTip, unit * 0.30f, Offset(antennaTipX, antennaTipY))
    drawCircle(Color.White.copy(alpha = 0.7f), unit * 0.10f, Offset(antennaTipX - unit * 0.07f, antennaTipY - unit * 0.07f))

    // ===== BODY (smaller rounded rect below head) =====
    val bodyW = unit * 3.0f
    val bodyH = unit * 1.8f
    val bodyTop = headRect.bottom + unit * 0.15f
    val bodyRect = Rect(cx - bodyW / 2f, bodyTop, cx + bodyW / 2f, bodyTop + bodyH)

    drawRoundRect(
        Brush.verticalGradient(listOf(skinHighlight, skin, skinShade), startY = bodyRect.top, endY = bodyRect.bottom),
        Offset(bodyRect.left, bodyRect.top),
        Size(bodyRect.width, bodyRect.height),
        CornerRadius(unit * 0.6f, unit * 0.6f)
    )
    // Top highlight
    drawRoundRect(
        Color.White.copy(alpha = 0.35f),
        Offset(bodyRect.left + unit * 0.4f, bodyRect.top + unit * 0.18f),
        Size(bodyW - unit * 0.8f, unit * 0.32f),
        CornerRadius(unit * 0.16f, unit * 0.16f)
    )
    // Core (white circle with cyan dot)
    val coreC = Offset(cx, bodyRect.center.y)
    val coreR = unit * 0.55f
    drawCircle(
        Brush.radialGradient(listOf(Color.White, Color(0xFFE0F8FF)), center = coreC, radius = coreR),
        coreR, coreC
    )
    drawCircle(accent, unit * 0.12f, coreC)

    // ===== ARMS (pill-shaped, hanging at sides) =====
    val armW = unit * 0.42f
    val armH = unit * 1.0f
    // Default: hanging straight down at sides
    val defaultLeft = Offset(bodyRect.left - unit * 0.05f, bodyRect.center.y + unit * 0.05f)
    val defaultRight = Offset(bodyRect.right + unit * 0.05f, bodyRect.center.y + unit * 0.05f)
    val lh = leftHand ?: defaultLeft
    val rh = rightHand ?: defaultRight

    fun drawArm(shoulder: Offset, hand: Offset) {
        // Upper arm pill from shoulder to hand. Use a thick rounded line.
        drawLine(skin, shoulder, hand, armW, StrokeCap.Round)
        // Hand cap
        drawCircle(skinShade, armW * 0.55f, hand)
        // Highlight along outer edge
        val dx = hand.x - shoulder.x
        val dy = hand.y - shoulder.y
        val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(0.001f)
        val nx = -dy / len * armW * 0.3f
        val ny = dx / len * armW * 0.3f
        drawLine(
            skinHighlight.copy(alpha = 0.65f),
            Offset(shoulder.x + nx, shoulder.y + ny),
            Offset(hand.x + nx, hand.y + ny),
            armW * 0.25f,
            StrokeCap.Round
        )
    }
    val leftShoulder = Offset(bodyRect.left + unit * 0.15f, bodyRect.center.y - unit * 0.2f)
    val rightShoulder = Offset(bodyRect.right - unit * 0.15f, bodyRect.center.y - unit * 0.2f)
    drawArm(leftShoulder, lh)
    drawArm(rightShoulder, rh)
}

/* ============================================================
 * FISHING — Patience.exe
 *   Bot sits on a tiny pier, fishing rod cast into the water. Sky
 *   shows soft afternoon. Float bobs gently. Every cycle a fish bites
 *   and the bot reels it in (sometimes a fish, sometimes a boot).
 * ============================================================ */
@Composable
private fun FishingScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val unit = size.minDimension * 0.05f

        // Sky — soft afternoon
        drawRect(Brush.verticalGradient(listOf(Color(0xFFB6E2F0), Color(0xFFE3D6F0), Color(0xFFFFD9C2))))

        // Distant cloud
        drawCloud(Offset(w * (0.20f + (phase * 0.15f) % 0.3f), h * 0.16f), size.minDimension * 0.06f)
        drawCloud(Offset(w * (0.65f + (phase * 0.10f) % 0.25f), h * 0.22f), size.minDimension * 0.045f)

        // Distant hill on horizon
        drawCircle(Color(0xFF7CA9C4), w * 0.30f, Offset(w * 0.85f, h * 0.62f))
        drawCircle(Color(0xFF6F9AB5), w * 0.25f, Offset(w * 0.15f, h * 0.62f))

        // Water
        val waterY = h * 0.55f
        drawRect(
            Brush.verticalGradient(listOf(Color(0xFF4A8FB6), Color(0xFF1F4F73)), startY = waterY, endY = h),
            topLeft = Offset(0f, waterY),
            size = Size(w, h - waterY)
        )

        // Ripple lines
        repeat(8) { i ->
            val rY = waterY + (i + 1) * h * 0.04f
            val phaseOff = (phase * 1f + i * 0.12f) * 2f * PI.toFloat()
            val path = Path().apply {
                moveTo(0f, rY)
                var x = 0f
                while (x <= w) {
                    val y = rY + sin((x / w * (4f + i * 0.3f)) + phaseOff).toFloat() * h * 0.006f
                    lineTo(x, y)
                    x += w * 0.02f
                }
            }
            drawPath(path, Color.White.copy(alpha = 0.18f - i * 0.015f), style = Stroke(width = h * 0.004f))
        }

        // ---- Pier ----
        val pierTop = waterY - unit * 0.1f
        val pierLeft = w * 0.06f
        val pierRight = w * 0.50f
        drawRect(Color(0xFF5A3A20), Offset(pierLeft, pierTop), Size(pierRight - pierLeft, unit * 0.4f))
        // Pier planks
        repeat(4) { i ->
            drawLine(
                Color(0xFF3A2410),
                Offset(pierLeft + (pierRight - pierLeft) * (i + 1) / 5f, pierTop),
                Offset(pierLeft + (pierRight - pierLeft) * (i + 1) / 5f, pierTop + unit * 0.4f),
                unit * 0.04f
            )
        }
        // Pier supports going into water
        repeat(2) { i ->
            val sx = pierLeft + (pierRight - pierLeft) * (0.25f + i * 0.5f)
            drawRect(Color(0xFF3A2410), Offset(sx - unit * 0.08f, pierTop + unit * 0.4f), Size(unit * 0.16f, h - pierTop - unit * 0.4f))
        }

        // ---- Fishing rod and line ----
        // Bot center on pier
        val botCx = pierLeft + (pierRight - pierLeft) * 0.5f
        val botCy = pierTop - unit * 2.0f

        // Rod tip extends out to the right over the water
        val rodTipX = w * 0.62f
        val rodTipY = waterY - h * 0.22f

        // Fish biting beat: 0.85..1.0 → bite + reel
        val isBite = phase > 0.85f
        val biteT = ((phase - 0.85f) / 0.15f).coerceIn(0f, 1f)

        // Bobber position (idles on water with bob, snaps up during reel)
        val bobIdleX = rodTipX + w * 0.08f
        val bobIdleY = waterY + sin(phase * 4f * PI).toFloat() * h * 0.01f
        val bobX = if (isBite) bobIdleX - biteT * (bobIdleX - botCx) * 0.7f else bobIdleX
        val bobY = if (isBite) bobIdleY - biteT * h * 0.30f else bobIdleY

        // Bot's right hand holds rod handle
        val rodHandX = botCx + unit * 1.6f
        val rodHandY = botCy + unit * 0.5f

        // Rod (curves up from hand to tip; bends harder during bite)
        val rodBend = if (isBite) -h * 0.04f * (1f - biteT) - h * 0.04f else 0f
        val rodPath = Path().apply {
            moveTo(rodHandX, rodHandY)
            quadraticTo(
                (rodHandX + rodTipX) / 2f,
                (rodHandY + rodTipY) / 2f + rodBend,
                rodTipX,
                rodTipY
            )
        }
        drawPath(rodPath, Color(0xFF2A1F1A), style = Stroke(width = unit * 0.14f, cap = StrokeCap.Round))

        // Fishing line (rod tip → bobber)
        drawLine(
            Color(0xFFE0E0E0).copy(alpha = 0.85f),
            Offset(rodTipX, rodTipY),
            Offset(bobX, bobY),
            unit * 0.04f
        )

        // Bobber (red/white)
        drawCircle(Color(0xFFE15454), unit * 0.18f, Offset(bobX, bobY))
        drawCircle(Color.White, unit * 0.10f, Offset(bobX, bobY - unit * 0.05f))

        // Concentric ripples around bobber on water surface
        if (!isBite) {
            repeat(3) { i ->
                val rT = (phase * 2f + i * 0.33f) % 1f
                drawCircle(
                    Color.White.copy(alpha = (1f - rT) * 0.4f),
                    unit * (0.3f + rT * 0.8f),
                    Offset(bobIdleX, waterY),
                    style = Stroke(width = unit * 0.04f)
                )
            }
        }

        // Caught creature during reel (deterministic alternation: by phase it's the same each cycle)
        // We'll show a fish — could vary if you want.
        if (isBite && biteT > 0.4f) {
            val fishX = bobX
            val fishY = bobY
            drawSimpleFish(Offset(fishX, fishY + unit * 0.4f), unit * 0.7f, biteT)
            // Splash water beads
            repeat(5) { i ->
                val ang = -PI / 2 + (i - 2) * 0.4
                val spread = unit * (0.5f + biteT * 0.6f)
                drawCircle(
                    Color(0xFF9FD7E8).copy(alpha = 1f - biteT),
                    unit * 0.10f,
                    Offset(fishX + (kotlin.math.cos(ang).toFloat()) * spread, fishY + (kotlin.math.sin(ang).toFloat()) * spread)
                )
            }
        }

        // ---- BOT ----
        // Slight bob with breathing; surprise eyes during bite
        val botBob = sin(phase * 2f * PI).toFloat() * unit * 0.08f
        val mood = if (isBite) BabyBotEyeMood.WIDE else BabyBotEyeMood.SQUINT
        drawBabyBotChar(
            center = Offset(botCx, botCy),
            unit = unit,
            eyeMood = mood,
            antennaSway = sin(phase * 1.2f * PI).toFloat() * 0.15f,
            bobY = botBob,
            rightHand = Offset(rodHandX, rodHandY),
            leftHand = Offset(botCx - unit * 1.4f, botCy + unit * 0.4f)
        )

        // "!" emote during bite
        if (isBite) {
            val popT = sin(biteT * PI).toFloat()
            drawExclamation(
                center = Offset(botCx + unit * 0.3f, botCy - unit * 4.0f - popT * unit * 0.5f),
                size = unit * (0.6f + popT * 0.15f),
                color = Color(0xFFFFEB3B)
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSimpleFish(center: Offset, scale: Float, t: Float) {
    val body = Color(0xFFFF9C4D)
    val belly = Color(0xFFFFD9A0)
    // Body oval
    drawOval(body, Offset(center.x - scale * 0.7f, center.y - scale * 0.35f), Size(scale * 1.4f, scale * 0.7f))
    // Belly
    drawOval(belly, Offset(center.x - scale * 0.5f, center.y - scale * 0.05f), Size(scale * 1.0f, scale * 0.30f))
    // Tail (triangle on left)
    val tail = Path().apply {
        moveTo(center.x - scale * 0.7f, center.y)
        lineTo(center.x - scale * 1.1f, center.y - scale * 0.40f)
        lineTo(center.x - scale * 1.1f, center.y + scale * 0.40f)
        close()
    }
    drawPath(tail, body)
    // Eye
    drawCircle(Color.White, scale * 0.13f, Offset(center.x + scale * 0.40f, center.y - scale * 0.10f))
    drawCircle(Color(0xFF101820), scale * 0.07f, Offset(center.x + scale * 0.42f, center.y - scale * 0.10f))
    // Mouth
    drawLine(Color(0xFF101820), Offset(center.x + scale * 0.65f, center.y + scale * 0.05f), Offset(center.x + scale * 0.55f, center.y + scale * 0.12f), scale * 0.04f, StrokeCap.Round)
    // Wiggle highlight
    drawArc(Color.White.copy(alpha = 0.5f * (1f - t)), 200f, 80f, false,
        Offset(center.x - scale * 0.5f, center.y - scale * 0.30f),
        Size(scale * 1.0f, scale * 0.30f),
        style = Stroke(width = scale * 0.06f))
}

/* ============================================================
 * SUNSET CHILL — quiet golden-hour scene
 *   Bot sits on a hill, watching the sun dip below horizon. Sky cycles
 *   peach → magenta → indigo across the phase. Fireflies emerge in the
 *   later half. No big beats — pure vibe.
 * ============================================================ */
@Composable
private fun SunsetChillScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val unit = size.minDimension * 0.05f

        // Sky color — interpolate between three palettes across phase
        val t = phase
        // 0..0.5: peach to magenta. 0.5..1: magenta to deep indigo.
        val skyTop: Color
        val skyMid: Color
        val skyBot: Color
        if (t < 0.5f) {
            val k = t / 0.5f
            skyTop = lerpColor(Color(0xFFFFC58F), Color(0xFFE05B7E), k)
            skyMid = lerpColor(Color(0xFFFFB1A6), Color(0xFFB04C8C), k)
            skyBot = lerpColor(Color(0xFFFFE3C8), Color(0xFFFFC4C2), k)
        } else {
            val k = (t - 0.5f) / 0.5f
            skyTop = lerpColor(Color(0xFFE05B7E), Color(0xFF2A1F4D), k)
            skyMid = lerpColor(Color(0xFFB04C8C), Color(0xFF4A2A66), k)
            skyBot = lerpColor(Color(0xFFFFC4C2), Color(0xFF8B5A82), k)
        }
        drawRect(Brush.verticalGradient(listOf(skyTop, skyMid, skyBot)))

        // Sun — descends across phase
        val sunY = h * (0.30f + t * 0.50f)
        val sunR = w * 0.10f
        // Glow halo
        drawCircle(Color(0xFFFFE07A).copy(alpha = 0.35f * (1f - t * 0.4f)), sunR * 2.8f, Offset(w * 0.5f, sunY))
        drawCircle(Color(0xFFFFE07A).copy(alpha = 0.55f), sunR * 1.6f, Offset(w * 0.5f, sunY))
        drawCircle(lerpColor(Color(0xFFFFE07A), Color(0xFFFF8855), t), sunR, Offset(w * 0.5f, sunY))

        // Ocean / horizon line
        val horizonY = h * 0.62f
        // Reflection of sun on water — vertical streak
        drawRect(
            Brush.verticalGradient(
                listOf(lerpColor(Color(0xFF4A6F90), Color(0xFF1A2240), t), lerpColor(Color(0xFF2C4663), Color(0xFF0F1530), t)),
                startY = horizonY, endY = h
            ),
            topLeft = Offset(0f, horizonY),
            size = Size(w, h - horizonY)
        )
        // Sun reflection streak
        if (sunY < horizonY) {
            val streakX = w * 0.5f
            repeat(8) { i ->
                val rY = horizonY + i * h * 0.04f
                val rW = w * (0.04f + i * 0.012f)
                drawRoundRect(
                    Color(0xFFFFE07A).copy(alpha = (0.45f - i * 0.05f) * (1f - t * 0.5f)),
                    Offset(streakX - rW / 2f, rY - h * 0.005f),
                    Size(rW, h * 0.012f),
                    CornerRadius(h * 0.006f, h * 0.006f)
                )
            }
        }

        // Hill silhouette in foreground
        val hillPath = Path().apply {
            moveTo(0f, h)
            quadraticTo(w * 0.25f, h * 0.72f, w * 0.55f, h * 0.78f)
            quadraticTo(w * 0.85f, h * 0.85f, w, h * 0.80f)
            lineTo(w, h)
            close()
        }
        drawPath(hillPath, lerpColor(Color(0xFF3F5A4A), Color(0xFF1A1830), t))

        // Distant trees on hill (simple silhouettes)
        repeat(5) { i ->
            val tx = w * (0.10f + i * 0.18f)
            val ty = h * 0.78f + sin(i.toFloat()) * h * 0.01f
            // Simple tree: triangle stack
            val tCol = lerpColor(Color(0xFF2C3F38), Color(0xFF101220), t)
            val tri = Path().apply {
                moveTo(tx, ty - unit * 1.2f)
                lineTo(tx - unit * 0.4f, ty)
                lineTo(tx + unit * 0.4f, ty)
                close()
            }
            drawPath(tri, tCol)
        }

        // Fireflies emerge in second half
        if (t > 0.55f) {
            val fT = (t - 0.55f) / 0.45f
            repeat(12) { i ->
                val seedX = (i * 137 % 100) / 100f
                val seedY = (i * 211 % 100) / 100f
                val fx = w * (0.05f + seedX * 0.9f) + sin(phase * 4f * PI + i).toFloat() * w * 0.02f
                val fy = h * (0.50f + seedY * 0.30f) + sin(phase * 3f * PI + i * 1.3f).toFloat() * h * 0.015f
                val pulse = 0.5f + 0.5f * sin(phase * 6f * PI + i * 0.7f).toFloat()
                drawCircle(Color(0xFFFFEB3B).copy(alpha = 0.3f * fT * pulse), unit * 0.3f, Offset(fx, fy))
                drawCircle(Color(0xFFFFFFB0).copy(alpha = fT * pulse), unit * 0.10f, Offset(fx, fy))
            }
        }

        // Stars in upper sky, fading in
        if (t > 0.65f) {
            val sT = (t - 0.65f) / 0.35f
            repeat(20) { i ->
                val sx = w * ((i * 71 % 100) / 100f)
                val sy = h * (0.05f + ((i * 37 % 100) / 100f) * 0.30f)
                drawCircle(Color.White.copy(alpha = sT * 0.8f), unit * 0.04f, Offset(sx, sy))
            }
        }

        // ---- BOT — sits on hill watching ----
        val botCx = w * 0.30f
        val botCy = h * 0.72f
        // Slow breathing bob
        val botBob = sin(phase * 2f * PI).toFloat() * unit * 0.06f
        // Eyes: peaceful squint as evening progresses, then closed
        val mood = when {
            t > 0.85f -> BabyBotEyeMood.CLOSED
            t > 0.50f -> BabyBotEyeMood.SQUINT
            else -> BabyBotEyeMood.NORMAL
        }
        drawBabyBotChar(
            center = Offset(botCx, botCy),
            unit = unit * 0.85f,
            eyeMood = mood,
            antennaSway = sin(phase * 1.2f * PI).toFloat() * 0.08f,
            bobY = botBob,
            // Both arms hanging — a peaceful pose
            glow = 1f + (if (t > 0.7f) (t - 0.7f) * 1.5f else 0f)
        )
    }
}

private fun lerpColor(a: Color, b: Color, t: Float): Color {
    val k = t.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * k,
        green = a.green + (b.green - a.green) * k,
        blue = a.blue + (b.blue - a.blue) * k,
        alpha = a.alpha + (b.alpha - a.alpha) * k
    )
}

/* ============================================================
 * WATERMELON — Juicy lil' guy
 *   Bot holds a slice of watermelon, takes bites out of it. Each bite
 *   removes a chunk and spits a seed (small black oval arcing across
 *   screen). When slice is gone, a fresh one appears.
 * ============================================================ */
@Composable
private fun WatermelonScene(phase: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val unit = size.minDimension * 0.06f

        // Sunny picnic sky
        drawRect(Brush.verticalGradient(listOf(Color(0xFFA9DAF0), Color(0xFFCDE9F2), Color(0xFFE8F4D9))))

        // Distant cloud
        drawCloud(Offset(w * (0.20f + (phase * 0.12f) % 0.3f), h * 0.18f), size.minDimension * 0.06f)

        // Picnic blanket — checker pattern
        val blanketY = h * 0.78f
        drawRect(Color(0xFFE15454), Offset(0f, blanketY), Size(w, h - blanketY))
        // White checker squares
        val sq = w * 0.12f
        var bx = 0f
        var row = 0
        while (bx < w) {
            var by = blanketY
            row = 0
            while (by < h) {
                if (((bx / sq).toInt() + row) % 2 == 0) {
                    drawRect(
                        Color.White.copy(alpha = 0.55f),
                        Offset(bx, by),
                        Size(sq, sq)
                    )
                }
                by += sq
                row++
            }
            bx += sq
        }

        // Grass strip behind blanket
        drawRect(
            Brush.verticalGradient(listOf(Color(0xFF8FCB6E), Color(0xFF5A9F44)), startY = blanketY - h * 0.06f, endY = blanketY),
            topLeft = Offset(0f, blanketY - h * 0.06f),
            size = Size(w, h * 0.06f)
        )

        // ---- STATE ----
        // 4 bites per phase, each takes 0.20 of phase. Last 0.20: fresh slice.
        val biteCount = 4
        val phasePerBite = 0.20f
        val bitesEaten: Int
        val biteLocalT: Float
        if (phase < phasePerBite * biteCount) {
            bitesEaten = (phase / phasePerBite).toInt()
            biteLocalT = (phase / phasePerBite) - bitesEaten
        } else {
            bitesEaten = biteCount
            biteLocalT = (phase - phasePerBite * biteCount) / (1f - phasePerBite * biteCount)
        }
        val inChomp = bitesEaten < biteCount && biteLocalT < 0.4f
        val isFresh = bitesEaten >= biteCount

        // ---- BOT ----
        val botCx = w * 0.40f
        val botCy = h * 0.55f
        val botUnit = unit * 0.95f

        // Slice held in right hand
        val sliceCx = botCx + unit * 2.0f
        val sliceCy = botCy - unit * 0.2f
        val sliceR = unit * 1.3f

        // Draw watermelon slice — green rind + pink flesh + bites taken out
        drawWatermelonSlice(
            center = Offset(sliceCx, sliceCy),
            radius = sliceR,
            bitesEaten = if (isFresh) 0 else bitesEaten,
            biteLocalT = if (isFresh) 0f else biteLocalT,
            unit = unit
        )

        // Mood: chomping squint, otherwise wide
        val mood = if (inChomp) BabyBotEyeMood.SQUINT else if (isFresh) BabyBotEyeMood.HEART else BabyBotEyeMood.NORMAL
        val botBob = if (inChomp) -unit * 0.1f * sin(biteLocalT / 0.4f * PI).toFloat() else sin(phase * 2f * PI).toFloat() * unit * 0.05f

        drawBabyBotChar(
            center = Offset(botCx, botCy),
            unit = botUnit,
            eyeMood = mood,
            antennaSway = sin(phase * 2f * PI).toFloat() * 0.12f,
            bobY = botBob,
            rightHand = Offset(sliceCx - sliceR * 0.7f, sliceCy + sliceR * 0.2f),
            leftHand = Offset(botCx - unit * 2.0f, botCy + unit * 0.7f)
        )

        // Spit seed — fires once per bite at moment biteLocalT crosses 0.5
        if (!isFresh && bitesEaten < biteCount && biteLocalT > 0.4f && biteLocalT < 0.95f) {
            val sT = (biteLocalT - 0.4f) / 0.55f
            val seedStartX = botCx + unit * 0.4f
            val seedStartY = botCy - unit * 1.0f
            val seedEndX = w * 0.05f
            val seedEndY = h * 0.65f
            val seedX = seedStartX + (seedEndX - seedStartX) * sT
            // Arc trajectory
            val arc = -h * 0.20f * sin(sT * PI).toFloat()
            val seedY = seedStartY + (seedEndY - seedStartY) * sT + arc
            // Rotate the seed (just draw oval at angle approx)
            drawOval(
                Color(0xFF101820),
                Offset(seedX - unit * 0.10f, seedY - unit * 0.05f),
                Size(unit * 0.20f, unit * 0.10f)
            )
        }

        // Sparkle when fresh slice appears
        if (isFresh) {
            val sparkT = biteLocalT
            repeat(6) { i ->
                val ang = i * (PI / 3.0) + sparkT * PI
                val r = unit * (0.4f + sparkT * 1.0f)
                drawCircle(
                    Color(0xFFFFEB3B).copy(alpha = (1f - sparkT) * 0.9f),
                    unit * 0.10f,
                    Offset(sliceCx + (kotlin.math.cos(ang).toFloat()) * r, sliceCy + (kotlin.math.sin(ang).toFloat()) * r)
                )
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawWatermelonSlice(
    center: Offset,
    radius: Float,
    bitesEaten: Int,
    biteLocalT: Float,
    unit: Float
) {
    // The slice is a half-circle (semicircle), flat side facing the bot.
    // Bites are taken out as small inward arcs along the curved edge.
    val flesh = Color(0xFFEF5F77)
    val rind = Color(0xFF3F8A2F)
    val rindLight = Color(0xFF6BC050)

    // Draw flesh (semicircle facing right — flat edge on left toward bot)
    val rect = Rect(center.x - radius, center.y - radius, center.x + radius, center.y + radius)
    // Outer green rind
    drawArc(
        rind,
        startAngle = -90f,
        sweepAngle = 180f,
        useCenter = true,
        topLeft = Offset(rect.left, rect.top),
        size = Size(rect.width, rect.height)
    )
    // Light green stripe
    drawArc(
        rindLight,
        startAngle = -90f,
        sweepAngle = 180f,
        useCenter = true,
        topLeft = Offset(rect.left + radius * 0.10f, rect.top + radius * 0.10f),
        size = Size(rect.width - radius * 0.20f, rect.height - radius * 0.20f)
    )
    // Pink flesh
    drawArc(
        flesh,
        startAngle = -90f,
        sweepAngle = 180f,
        useCenter = true,
        topLeft = Offset(rect.left + radius * 0.20f, rect.top + radius * 0.20f),
        size = Size(rect.width - radius * 0.40f, rect.height - radius * 0.40f)
    )

    // Seeds inside the flesh
    val seedC = Color(0xFF202020)
    val seedPositions = listOf(
        Offset(center.x + radius * 0.20f, center.y - radius * 0.30f),
        Offset(center.x + radius * 0.35f, center.y + radius * 0.10f),
        Offset(center.x + radius * 0.10f, center.y + radius * 0.35f),
        Offset(center.x + radius * 0.45f, center.y - radius * 0.10f),
        Offset(center.x + radius * 0.18f, center.y - radius * 0.05f),
    )
    seedPositions.take(5 - bitesEaten).forEach {
        drawOval(seedC, Offset(it.x - unit * 0.07f, it.y - unit * 0.04f), Size(unit * 0.14f, unit * 0.08f))
    }

    // Bite marks — circular cutouts along the curved edge.
    // Each bite is a flesh-color half-disc taken out of the curved edge
    // by drawing a SKY-COLOR circle clipped to the slice's curved side.
    // Approximate: just draw a half-moon notch at top, then progressing.
    val biteRadius = radius * 0.32f
    val biteCenters = listOf(
        Offset(center.x + radius * 0.85f, center.y - radius * 0.30f),
        Offset(center.x + radius * 0.70f, center.y + radius * 0.50f),
        Offset(center.x + radius * 0.30f, center.y - radius * 0.85f),
        Offset(center.x + radius * 0.30f, center.y + radius * 0.85f)
    )
    val sky = Color(0xFFCDE9F2) // matches scene background gradient mid
    for (i in 0 until bitesEaten.coerceAtMost(biteCenters.size)) {
        drawCircle(sky, biteRadius, biteCenters[i])
    }
    // Animate the active bite: opening from 0 to full size as biteLocalT goes 0..0.4
    if (bitesEaten < biteCenters.size && biteLocalT < 0.4f) {
        val openT = (biteLocalT / 0.4f).coerceIn(0f, 1f)
        drawCircle(sky, biteRadius * openT, biteCenters[bitesEaten])
    }
}
