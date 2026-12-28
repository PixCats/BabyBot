package baby.bot.app

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import baby.bot.app.managers.AdsManager
import baby.bot.app.managers.ApiKeysManager
import baby.bot.app.managers.ImageMemoryManager
import baby.bot.app.managers.MemoryManager
import baby.bot.app.managers.ModelManager
import baby.bot.app.managers.OllamaLifecycleManager
import baby.bot.app.managers.PermissionManager
import baby.bot.app.managers.PersistenceManager
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.SttManager
import baby.bot.app.managers.TtsManager
import baby.bot.app.ui.components.MainScreen
import baby.bot.app.ui.screens.WelcomePermissionScreen
import baby.bot.app.ui.theme.BabyBotTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    // Single permission launcher (used by tools at runtime)
    private val singleLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        PermissionManager.resolve(granted)
    }

    // Batch launcher (used by the welcome screen on first launch)
    private val batchLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        PermissionManager.resolveBatch(results)
    }

    // null = still loading, false = show welcome, true = show main
    private val welcomeShown = MutableStateFlow<Boolean?>(null)

    // Tracks whether the MANAGE_EXTERNAL_STORAGE permission is granted.
    // Recomputed in onResume() so returning from the system Settings
    // screen immediately reflects the grant. The "asked this session"
    // flag stays in-memory only - if user dismisses the prompt, we
    // don't re-pester until next app launch, but a fresh launch will
    // ask again.

    // ---- Always-on screen dim controller ----
    //
    // Tracks the last user touch and fades the window brightness down/up
    // based on the StateManager dim settings. Only active while keep-screen-
    // on is ON.
    //
    // Why activity-level: the brightness override lives on the Activity's
    // window, not on the Compose tree, and dispatchTouchEvent is the cleanest
    // single point that catches every touch (chat, settings, dialogs, etc.).
    // Putting it in a Composable Modifier would miss touches on overlays
    // outside the chat area.
    //
    // BRIGHTNESS_OVERRIDE_NONE (= -1f) means "use the system default" -
    // important to set this on pause so we don't leak our dim into the
    // settings app or whatever else the user navigates to.
    //
    // The "last user activity" timestamp lives on StateManager (not here)
    // so InputBar's onValueChange can also poke it - keyboard typing
    // doesn't flow through dispatchTouchEvent on most devices, so without
    // that path the dim kicks in even mid-typing. See StateManager.

    private var dimWatcherJob: Job? = null
    private var fadeJob: Job? = null
    /** Currently applied brightness, 0f-1f or -1f (system default). */
    private var currentBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    /** True when we've pushed the screen into the dim state (i.e. faded down). */
    private var isDimmed: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        StateManager.init(this)
        MemoryManager.init(this)
        ImageMemoryManager.init(this)
        OllamaLifecycleManager.init(this)
        AdsManager.init(this)
        TtsManager.init(this)
        SttManager.init(this)
        ApiKeysManager.init(this)
        baby.bot.app.managers.ModelDownloadManager.bootstrap(this)
        baby.bot.app.managers.SeasonResolver.init(this)
        baby.bot.app.managers.EventResolver.init(this)
        // PdfBox-Android needs a Context to find its bundled resources
        // (font metrics, CMaps). Idempotent - safe to call multiple times.
        // Must run before any PDF attachment is opened.
        baby.bot.app.utils.fileformats.PdfHandler.init(this)

        // Load whether the user has seen the welcome screen before
        lifecycleScope.launch {
            welcomeShown.value = PersistenceManager.loadWelcomeShown(this@MainActivity)
        }

        // One-shot POST_NOTIFICATIONS prompt for existing users.
        //
        // The welcome screen now asks for this in its batch (see below)
        // for new users. But anyone who passed the welcome screen
        // before the foreground service existed never got asked, and
        // without notification permission Samsung's battery manager
        // will silently kill mid-flight chats.
        //
        // We ask once - on the next launch after this update - then
        // save a flag so we don't pester them every launch regardless
        // of whether they granted or denied.
        lifecycleScope.launch {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@launch
            val alreadyAsked = PersistenceManager
                .loadNotificationPromptShown(this@MainActivity)
            if (alreadyAsked) return@launch
            // Skip if welcome batch will handle it (welcome not shown yet
            // means new user; the welcome batch will include POST_NOTIFICATIONS).
            val welcomeAlreadyShown = PersistenceManager
                .loadWelcomeShown(this@MainActivity)
            if (!welcomeAlreadyShown) return@launch
            // Skip if already granted (e.g. user toggled it on manually).
            if (PermissionManager.isGranted(
                    this@MainActivity,
                    android.Manifest.permission.POST_NOTIFICATIONS
                )
            ) {
                PersistenceManager.saveNotificationPromptShown(
                    this@MainActivity, true
                )
                return@launch
            }
            // Ask. Set the flag regardless of result so we don't repeat.
            PermissionManager.request(
                this@MainActivity,
                android.Manifest.permission.POST_NOTIFICATIONS
            )
            PersistenceManager.saveNotificationPromptShown(
                this@MainActivity, true
            )
        }

        // Watch for single-permission requests from tools
        lifecycleScope.launch {
            PermissionManager.pendingRequest.collect { request ->
                if (request != null) {
                    singleLauncher.launch(request.permission)
                }
            }
        }

        // Watch for batch permission requests from the welcome screen
        lifecycleScope.launch {
            PermissionManager.pendingBatchRequest.collect { request ->
                if (request != null) {
                    batchLauncher.launch(request.permissions.toTypedArray())
                }
            }
        }

        // ===== TTS-KILLS-STT GUARD =====
        //
        // When TTS starts speaking, immediately stop STT if it's
        // running. Without this, in hands-free mode the mic happily
        // transcribes BabyBot's own reply back into the conversation
        // history. The visible bleed-back symptom: user asks "who
        // invented the airplane", bot replies, then STT captures the
        // bot's reply as the next user message ("airplane on
        // December 17 1903 they achieved..."). This watcher closes
        // the window between LLM-round-end and TTS-speak-start.
        lifecycleScope.launch {
            TtsManager.speaking.collect { speaking ->
                if (speaking && SttManager.listening.value) {
                    Log.d(
                        "MainActivity",
                        "TTS started speaking - stopping STT to prevent bleed-back"
                    )
                    SttManager.stop()
                    if (StateManager.botState.value == baby.bot.app.model.BabyBotState.LISTENING) {
                        StateManager.setState(baby.bot.app.model.BabyBotState.RESPONDING)
                    }
                }
            }
        }

        // ===== ALWAYS-LISTEN SERVICE PIN WATCHER =====
        //
        // When always-listen toggles ON, pin BackgroundWorkService so
        // it stays alive across LLM rounds, TTS playback, and idle
        // gaps between user turns. Without this pin, the service
        // bounces between started and stopped each time refCount hits
        // zero - which is fatal in background mode because Android 12+
        // forbids starting a foreground service from a backgrounded
        // process. The pin keeps the service running continuously
        // through the whole hands-free session.
        //
        // When always-listen toggles OFF, unpin so the service can
        // stop when no work is in flight. The notification's IDLE
        // state (with FOREGROUND_SERVICE_DEFERRED on Android 12+)
        // keeps the visible footprint minimal during the in-between
        // moments while the toggle is on.
        lifecycleScope.launch {
            StateManager.alwaysListen.collect { always ->
                if (always) {
                    baby.bot.app.services.BackgroundWorkService
                        .pinAlwaysListen(this@MainActivity)
                } else {
                    baby.bot.app.services.BackgroundWorkService
                        .unpinAlwaysListen(this@MainActivity)
                }
            }
        }

        // ===== HANDS-FREE AUTO-LISTEN WATCHER =====
        //
        // Drives STT based on three flows:
        //   - StateManager.alwaysListen: user toggle in hamburger
        //     ("Always Listen" = hands-free; in-conversation auto-mic).
        //     Separate from the future wake-word setting in Settings.
        //   - TtsManager.speaking: bot currently speaking a reply?
        //   - StateManager.botState: idle? thinking? listening?
        //
        // Rules:
        //   1. alwaysListen=OFF → never auto-start; stop any auto-listen
        //   2. alwaysListen=ON + TTS speaking → wait (the bleed-back
        //      guard above also handles this)
        //   3. alwaysListen=ON + TTS silent + botState=IDLE →
        //      start STT with handsFree=true
        //   4. alwaysListen=ON + busy state → wait
        lifecycleScope.launch {
            // Tracks the previous alwaysListen value so we can detect the
            // true->false TOGGLE EDGE. The phantom-LISTENING cleanup below must
            // fire ONLY on that edge, never on every combine emission - see the
            // comment on the reset itself for why.
            var previousAlways = StateManager.alwaysListen.value
            kotlinx.coroutines.flow.combine(
                StateManager.alwaysListen,
                TtsManager.speaking,
                StateManager.botState
            ) { always, speaking, state -> Triple(always, speaking, state) }
                .collect { (always, speaking, state) ->
                    val justToggledOff = previousAlways && !always
                    previousAlways = always

                    val isListeningAlready = SttManager.listening.value
                    if (!always) {
                        if (isListeningAlready) {
                            SttManager.stop()
                        }
                        // Reset botState to IDLE ONLY on the always-listen
                        // toggle-OFF edge (justToggledOff). This unsticks the
                        // "phantom LISTENING" state where the watcher set
                        // botState=LISTENING but STT never actually engaged
                        // (onReadyForSpeech didn't fire).
                        //
                        // CRITICAL: this must NOT fire on every emission. The
                        // combine re-fires whenever botState changes - including
                        // when the user MANUALLY taps the mic (alwaysListen is
                        // OFF the whole time), whose MainScreen lambda sets
                        // botState=LISTENING then calls SttManager.start(). If we
                        // reset here on a non-edge emission we stomp that manual
                        // LISTENING straight back to IDLE: the STT hardware
                        // starts (mic notification shows active) but the icon
                        // stays gray/MicOff because botState never stays
                        // LISTENING. Gating on justToggledOff fixes exactly that
                        // bug while preserving the toggle-off phantom unstick.
                        if (justToggledOff &&
                            StateManager.botState.value == baby.bot.app.model.BabyBotState.LISTENING
                        ) {
                            StateManager.setState(baby.bot.app.model.BabyBotState.IDLE)
                        }
                        return@collect
                    }
                    // alwaysListen is ON.
                    if (speaking) return@collect
                    if (isListeningAlready) return@collect
                    if (state != baby.bot.app.model.BabyBotState.IDLE) return@collect
                    // Conditions met. Start listening.
                    StateManager.setState(baby.bot.app.model.BabyBotState.LISTENING)
                    SttManager.start(
                        ctx = this@MainActivity,
                        handsFree = true
                    ) { finalText ->
                        // Do NOT set state to IDLE here - sendMessage()
                        // moves to THINKING immediately, and any IDLE
                        // window between would race with this watcher
                        // and start STT during the LLM round.
                        ModelManager.handleVoiceTranscript(
                            this@MainActivity,
                            finalText
                        )
                    }

                    // STT engagement watchdog. onReadyForSpeech should
                    // fire within 200ms of startListening; if it doesn't
                    // fire within 3s the recognizer is wedged (this
                    // happens occasionally after force-kill / fresh-
                    // process startup where Android's system recognizer
                    // hasn't fully released its old binding). When that
                    // occurs, the UI is stuck showing "Listening" / blue
                    // mic but no audio is actually captured. Reset state
                    // to IDLE and force-destroy the recognizer so the
                    // next watcher emission creates a fresh one and
                    // retries cleanly.
                    lifecycleScope.launch {
                        kotlinx.coroutines.delay(3000)
                        val stillListeningState =
                            StateManager.botState.value ==
                                baby.bot.app.model.BabyBotState.LISTENING
                        val sttActuallyEngaged = SttManager.listening.value
                        if (stillListeningState && !sttActuallyEngaged &&
                            StateManager.alwaysListen.value
                        ) {
                            Log.w(
                                "MainActivity",
                                "STT engagement watchdog: recognizer wedged, resetting state"
                            )
                            SttManager.stop()
                            StateManager.setState(
                                baby.bot.app.model.BabyBotState.IDLE
                            )
                            // Watcher will re-fire on the state transition
                            // and attempt start again with a fresh recognizer.
                        }
                    }
                }
        }

        // Watch the keep-screen-on toggle. When ON, set FLAG_KEEP_SCREEN_ON
        // on the window so Android won't sleep the display while BabyBot is
        // foregrounded. When OFF, clear the flag AND wake the screen back to
        // full brightness in case we're currently dimmed.
        lifecycleScope.launch {
            StateManager.keepScreenOn.collect { keepOn ->
                if (keepOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    startDimWatcher()
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    stopDimWatcher()
                    // If we were dimmed when the user turned keep-on off,
                    // restore brightness immediately - they want screen back.
                    fadeBrightnessTo(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, animate = false)
                    isDimmed = false
                }
            }
        }

        // Watch slider changes while keep-screen-on is active. If the user
        // changes the dim brightness while currently dimmed, the new value
        // should apply immediately for visible feedback. The dim-after value
        // doesn't need this - it only affects the next idle cycle.
        lifecycleScope.launch {
            StateManager.screenDimBrightnessPct.collect { pct ->
                if (isDimmed) {
                    fadeBrightnessTo(pct / 100f, animate = false)
                }
            }
        }

        setContent {
            BabyBotTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val shown by welcomeShown.collectAsState()
                    when (shown) {
                        null -> {
                            // Still loading the flag - render nothing briefly
                        }
                        false -> {
                            WelcomePermissionScreen(
                                onGrantAll = {
                                    lifecycleScope.launch {
                                        // Build the permission list dynamically because the
                                        // media-images permission only exists on API 33+.
                                        // Both COARSE and FINE are requested up-front: COARSE
                                        // is enough for AdMob/weather but FINE is what users
                                        // expect when BabyBot says "tell you where you are"
                                        // and is needed for accurate navigation. On Android
                                        // 12+ the user gets to choose Approximate vs Precise
                                        // in the system dialog regardless, so asking for both
                                        // doesn't bypass the user's choice - it just lets
                                        // them upgrade to precise if they want.
                                        val perms = mutableListOf(
                                            android.Manifest.permission.ACCESS_FINE_LOCATION,
                                            android.Manifest.permission.ACCESS_COARSE_LOCATION,
                                            android.Manifest.permission.READ_CONTACTS,
                                            android.Manifest.permission.RECORD_AUDIO
                                        )
                                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                            // READ_MEDIA_IMAGES removed 2026-06-13: the
                                            // permission is restricted by Play policy
                                            // (declaration required for "core photo
                                            // functionality"), so we removed it from the
                                            // manifest. The DCIM and Pictures SAF tree
                                            // grants requested below the runtime-perm
                                            // section serve the same purpose without
                                            // Play risk.
                                            //
                                            // POST_NOTIFICATIONS is also Android 13+. Required
                                            // for the foreground-service notification that keeps
                                            // chat work alive when the app is backgrounded.
                                            // Without it, Samsung/Xiaomi battery managers will
                                            // kill mid-flight chats.
                                            perms.add(android.Manifest.permission.POST_NOTIFICATIONS)
                                        }
                                        // READ_EXTERNAL_STORAGE for <SDK 33 also dropped:
                                        // same reason. SAF tree grants are the modern
                                        // path on every supported version.
                                        // ACCESS_MEDIA_LOCATION is the permission that lets us
                                        // read original GPS-containing EXIF from MediaStore
                                        // images (paired with MediaStore.setRequireOriginal()
                                        // in PhotoMetadataExtractor). It only exists on
                                        // Android 10+, but is a dangerous runtime permission
                                        // - the OS won't grant it implicitly even though we've
                                        // declared it in the manifest. Without this granted,
                                        // every attached photo loses its GPS tags through the
                                        // privacy filter.
                                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                                            perms.add(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
                                        }
                                        PermissionManager.requestBatch(
                                            this@MainActivity,
                                            perms
                                        )
                                        PersistenceManager.saveWelcomeShown(this@MainActivity, true)
                                        welcomeShown.value = true
                                    }
                                },
                                onSkip = {
                                    lifecycleScope.launch {
                                        PersistenceManager.saveWelcomeShown(this@MainActivity, true)
                                        welcomeShown.value = true
                                    }
                                }
                            )
                        }
                        true -> {
                            MainScreen()
                            // All Files Access permission prompt. Sits on
                            // top of MainScreen and only shows when needed.
                            // All-Files-Access prompt removed 2026-06-12 (Play policy -
                            // MediaStore-only now).
                        }
                    }
                }
            }
        }
    }

    // ---- Dim controller helpers ----

    /**
     * Coroutine that polls every second: if keep-screen-on is ON and the user
     * has been idle for >= dimAfterSecs, fade the window brightness down to
     * the configured dim level. Only one watcher runs at a time - calling
     * start while one's already running is a no-op via the cancel-and-restart
     * pattern.
     */
    private fun startDimWatcher() {
        stopDimWatcher()  // ensure no double-running
        dimWatcherJob = lifecycleScope.launch {
            while (true) {
                delay(500)  // 0.5s polling - cheap, responsive enough
                if (!StateManager.keepScreenOn.value) {
                    // Defensive: if the flow flipped between collect and now,
                    // bail out. The keepScreenOn collector will stop us anyway.
                    break
                }
                // Belt-and-braces: if the soft keyboard is currently visible,
                // the user is actively typing or about to. Treat that as
                // "active" regardless of how long since the last keystroke.
                // This catches the slow-typing case (filling out an API key,
                // checking each character) where individual onValueChange
                // pings might be more than dimAfter apart but the user is
                // clearly still engaged. While IME is up, we also reset the
                // activity timestamp so when the keyboard hides, the dim
                // countdown starts fresh from that close-time.
                if (isImeVisible()) {
                    StateManager.notifyUserActivity()
                    if (isDimmed) {
                        fadeBrightnessTo(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, animate = true)
                        isDimmed = false
                    }
                    continue
                }
                val idleMs = SystemClock.uptimeMillis() - StateManager.lastUserActivityAtMs
                val dimAfterMs = StateManager.screenDimAfterSecs.value * 1000L
                val shouldDim = idleMs >= dimAfterMs
                if (shouldDim && !isDimmed) {
                    val targetPct = StateManager.screenDimBrightnessPct.value
                    fadeBrightnessTo(targetPct / 100f, animate = true)
                    isDimmed = true
                } else if (!shouldDim && isDimmed) {
                    // User touched and reset the timer - wake back up
                    fadeBrightnessTo(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, animate = true)
                    isDimmed = false
                }
            }
        }
    }

    /**
     * Reads the current IME (soft keyboard) visibility from the window's
     * root insets. Uses the platform API (getRootWindowInsets + Type.ime),
     * available since API 30. Returns false on any failure - we'd rather
     * miss a dim suppression than crash the watcher.
     */
    private fun isImeVisible(): Boolean {
        return try {
            val insets = window.decorView.rootWindowInsets ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.isVisible(android.view.WindowInsets.Type.ime())
            } else {
                TODO("VERSION.SDK_INT < R")
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun stopDimWatcher() {
        dimWatcherJob?.cancel()
        dimWatcherJob = null
    }

    /**
     * Set the window brightness, optionally fading over ~500ms. Pass
     * BRIGHTNESS_OVERRIDE_NONE (-1f) to release the override and let Android
     * use the system brightness. animate=false applies the value instantly,
     * used for non-visual changes (e.g. user-flipped-toggle-while-dimmed
     * where we want immediate feedback).
     */
    private fun fadeBrightnessTo(target: Float, animate: Boolean) {
        // Cancel any in-flight fade so we don't fight ourselves
        fadeJob?.cancel()
        if (!animate) {
            applyBrightness(target)
            return
        }
        val from = if (currentBrightness < 0f) 1f else currentBrightness
        // If we're going TO -1f (release), fade to 1f first (effectively the
        // same visual) and then release at the end. Avoids a jump.
        val to = if (target < 0f) 1f else target
        val durationMs = 500L
        val steps = 15  // ~33ms per frame, smooth enough
        val stepMs = durationMs / steps
        fadeJob = lifecycleScope.launch {
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                applyBrightness(from + (to - from) * t)
                delay(stepMs)
            }
            // Final value - if releasing, apply -1f now (system default)
            applyBrightness(target)
        }
    }

    private fun applyBrightness(value: Float) {
        currentBrightness = value
        val attrs = window.attributes
        attrs.screenBrightness = value
        window.attributes = attrs
    }

    /**
     * Called by every UI input we want to count as user activity (touch,
     * keyboard typing, key events). Updates the StateManager timestamp and
     * wakes the dim immediately if currently dimmed - so the user doesn't
     * have to wait the full 500ms watcher poll for the screen to brighten.
     */
    private fun onUserActivity() {
        StateManager.notifyUserActivity()
        if (isDimmed) {
            fadeBrightnessTo(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, animate = true)
            isDimmed = false
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        // Any touch counts as user activity. Returns through to super so
        // normal event dispatch is unaffected - we're piggybacking, not
        // intercepting.
        //
        // Note: we intentionally do NOT override dispatchKeyEvent. Soft-
        // keyboard typing (the case where the dim was kicking in mid-message)
        // is handled by InputBar.onValueChange calling notifyUserActivity()
        // directly. Hardware keys (volume, nav buttons) are arguably the
        // user trying NOT to interact with the screen content - they
        // shouldn't reset the dim timer.
        if (ev != null) onUserActivity()
        return super.dispatchTouchEvent(ev)
    }

    override fun onPause() {
        // Always release the brightness override when we lose foreground.
        // Without this, the system caches the override and applies it back
        // when we return - or worse, leaks dimness into other activities
        // launched from us.
        stopDimWatcher()
        fadeJob?.cancel()
        applyBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        isDimmed = false
        // Freeze the daily forced-ads cooldown: it only ticks in foreground.
        AdsManager.onAppBackgrounded(this)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // Reset idle timer when coming back so the user gets full keep-on
        // time before any dim happens. Restart watcher if keep-on is active.
        StateManager.notifyUserActivity()
        if (StateManager.keepScreenOn.value) {
            startDimWatcher()
        }
        // Resume the daily forced-ads cooldown ticker and re-arm if a new
        // calendar day started while we were away.
        AdsManager.onAppForegrounded(this)
        // Re-resolve season so the scenery flips if the user kept the app
        // running past midnight on the seasonal transition day.
        baby.bot.app.managers.SeasonResolver.refresh(this)
        baby.bot.app.managers.EventResolver.refresh(this)
    }

    override fun onDestroy() {
        TtsManager.shutdown()
        SttManager.shutdown()
        super.onDestroy()
    }
}

