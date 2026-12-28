package baby.bot.app.managers

import android.content.Context
import baby.bot.app.model.BabyBotState
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.Conversation
import baby.bot.app.model.LlmBackend
import baby.bot.app.model.MessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import baby.bot.app.model.EyeOverlay

object StateManager {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // --- Runtime state ---
    /**
     * Event bus for content delivered by the IME (Gboard) via
     * OnReceiveContentListener - screenshot thumbnails, clipboard
     * images, GIFs etc. that the user taps in the keyboard\'s
     * suggestion strip. Emits the base64-encoded JPEG so the
     * receiver can hand it straight to onAddImage. SharedFlow with
     * replay=0 because each tap is a one-shot event - we don\'t want
     * a late collector to re-attach an image the user already sent.
     */
    private val _incomingImeImage = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 4)
    val incomingImeImage: SharedFlow<String> = _incomingImeImage.asSharedFlow()

    suspend fun emitImeImage(base64: String) {
        _incomingImeImage.emit(base64)
    }

    private val _botState = MutableStateFlow(BabyBotState.IDLE)
    val botState: StateFlow<BabyBotState> = _botState.asStateFlow()

    // Current emotional mood - set by LLM via [mood:X] tags or explicit triggers.
    // Decays back to NEUTRAL after a timeout or on new user turn.
    private val _mood = MutableStateFlow(baby.bot.app.model.Mood.NEUTRAL)
    val mood: StateFlow<baby.bot.app.model.Mood> = _mood.asStateFlow()

    // Ambient particle effect overlay (rain, sun, snow, sparkles).
    // Auto-clears after a duration via a launched coroutine in triggerEffect.

    private val _screenEffect = MutableStateFlow(baby.bot.app.model.ScreenEffect.NONE)
    // Transient eye-slot overlay — shows clock numbers, search globe, etc.
    private val _eyeOverlay = MutableStateFlow(baby.bot.app.model.EyeOverlay.NONE)
    val eyeOverlay: StateFlow<baby.bot.app.model.EyeOverlay> = _eyeOverlay.asStateFlow()

    private var eyeOverlayClearJob: kotlinx.coroutines.Job? = null
    val screenEffect: StateFlow<baby.bot.app.model.ScreenEffect> = _screenEffect.asStateFlow()

    private val _historyVisible = MutableStateFlow(false)
    val historyVisible: StateFlow<Boolean> = _historyVisible.asStateFlow()

    // Active plan for the current turn. Cleared at the start of each new
    // user message (see ModelManager.sendMessage). The model populates this
    // via the make_plan tool and updates it via update_plan_step.
    //
    // Stored as a StateFlow so a debug UI overlay can observe and render
    // it - though by default it's invisible (no chat tool bubbles for plan
    // tools, and no UI panel unless the user opts into the Settings debug
    // toggle).
    private val _plan = MutableStateFlow<List<baby.bot.app.model.PlanStep>>(emptyList())
    val plan: StateFlow<List<baby.bot.app.model.PlanStep>> = _plan.asStateFlow()

    // --- Continuation ("Continue" affordance) ---
    //
    // Set when a tool run hits MAX_TOOL_ROUNDS while the plan STILL has
    // pending/in-progress steps (i.e. the build genuinely ran out of budget
    // mid-task, NOT a model-looping-with-nothing case). Instead of firing the
    // synthesis fallback and producing half a deliverable, ModelManager stops
    // cleanly, stashes everything needed to resume, and flips this flag true.
    //
    // The UI observes _continuationAvailable and renders a left-aligned
    // assistant message + Continue button above the input bar. Tapping it
    // calls ModelManager.continueLastRun(ctx), which re-enters runWithTools
    // from where it left off (plan + research_result + history are all still
    // in StateManager, so the context is intact). Typing anything instead
    // abandons the continuation (ModelManager.sendMessage clears it + the plan
    // and treats the message as a fresh request).
    private val _continuationAvailable = MutableStateFlow(false)
    val continuationAvailable: StateFlow<Boolean> = _continuationAvailable.asStateFlow()

    // Stashed re-entry context for continueLastRun(). Holds the SAME backend,
    // system prompt and tools the interrupted run was using so the resume is
    // byte-identical (no re-derivation drift). Null whenever no continuation
    // is pending. Kept as a plain holder (not a StateFlow) - the UI only needs
    // the boolean flag; this is internal plumbing for ModelManager.
    data class PendingContinuation(
        val backend: LlmBackend,
        val systemPrompt: String,
        val tools: List<baby.bot.app.tools.Tool>,
        val originalUserText: String,
        // Snapshot of files written so far this turn (canonical relative
        // paths). Re-seeded into the tracker on resume so the next segment
        // knows what already exists and won't re-create it.
        val writtenFiles: List<String> = emptyList()
    )
    @Volatile
    var pendingContinuation: PendingContinuation? = null
        private set

    // Arm the Continue affordance: stash the re-entry context and flip the
    // observable flag true. Called by ModelManager when a budgeted build runs
    // out of tool rounds with the plan still unfinished.
    fun armContinuation(pending: PendingContinuation) {
        pendingContinuation = pending
        _continuationAvailable.value = true
    }

    // Disarm the Continue affordance: drop the stash and flip the flag false.
    // Called when the continuation is consumed (continueLastRun) or abandoned
    // (user typed a fresh message). Idempotent.
    fun clearContinuation() {
        pendingContinuation = null
        _continuationAvailable.value = false
    }

    // --- Written-files tracker (turn-scoped) ---
    //
    // Every file successfully written via create_file THIS TURN, by its
    // canonical relative path under Downloads/BabyBot (e.g. "index.html",
    // "js/player.js"). Insertion-ordered + de-duplicated.
    //
    // Why this exists: when a budgeted build hits MAX_TOOL_ROUNDS mid-step and
    // the user taps Continue, the resume sees the plan step as not-yet-DONE
    // (the round budget ran out AFTER create_file but BEFORE update_plan_step)
    // and re-does the step. With no memory of what it already wrote, the model
    // re-creates the file from scratch - often with a DIFFERENT folder layout
    // ("style.css" one segment, "css/style.css" the next), and since
    // create_file overwrites by name the project ends up internally
    // inconsistent. Surfacing this list in the plan_state line (see
    // ModelManager.llmHistory) lets the model see "these already exist, don't
    // re-create them" and move to the next step instead.
    //
    // Cleared at the start of each fresh user turn (sendMessage). NOT cleared
    // on continueLastRun - it's stashed in PendingContinuation and re-seeded so
    // it survives the resume boundary. Plain holder (not a StateFlow) - only
    // ModelManager reads it; no UI surface.
    private val _writtenFiles = LinkedHashSet<String>()

    fun recordWrittenFile(path: String) {
        val clean = path.trim()
        if (clean.isNotEmpty()) _writtenFiles.add(clean)
    }

    // Snapshot copy so callers can't mutate the backing set, and so iteration
    // is safe even if a write lands concurrently.
    fun writtenFiles(): List<String> = _writtenFiles.toList()

    fun clearWrittenFiles() {
        _writtenFiles.clear()
    }

    // Re-seed the tracker from a stashed snapshot (used by continueLastRun to
    // carry the prior segment's writes across the resume boundary). Replaces
    // the current contents.
    fun seedWrittenFiles(paths: List<String>) {
        _writtenFiles.clear()
        paths.forEach { recordWrittenFile(it) }
    }

    // Settings-controlled debug toggle: surface the plan to the user via
    // a small inline panel. Off by default; useful when developing or
    // diagnosing why a multi-step task stopped early.
    private val _showPlanDebug = MutableStateFlow(false)
    val showPlanDebug: StateFlow<Boolean> = _showPlanDebug.asStateFlow()

    // Wall-clock time of the last meaningful user/system activity. The idle
    // animation tracker watches this — when the bot has been IDLE and no fresh
    // activity has happened for the configured cooldown, the idle scene takes
    // over the face. Bumped automatically on setState() and addMessage();
    // UI layers also call notifyInteraction() directly for taps/typing/etc.
    private val _lastInteractionAt = MutableStateFlow(System.currentTimeMillis())
    val lastInteractionAt: StateFlow<Long> = _lastInteractionAt.asStateFlow()

    fun notifyInteraction() {
        _lastInteractionAt.value = System.currentTimeMillis()
        // An interaction also dismisses any manual scene that was requested
        // (e.g. user typed "good night", saw the sleep scene, then tapped or
        // typed something else — the scene should drop just like the auto
        // idle scene does on tap). null = no manual scene currently active.
        if (_requestedScene.value.second != null) {
            _requestedScene.value = System.currentTimeMillis() to null
        }
    }

    // Whether the idle screen takeover is currently active. Set by BabyBotEyes
    // when its rememberIdleScene tracker flips. Other UI surfaces (e.g. the
    // floating response overlay) read this to stay out of the way.
    private val _idleSceneActive = MutableStateFlow(false)
    val idleSceneActive: StateFlow<Boolean> = _idleSceneActive.asStateFlow()

    fun setIdleSceneActive(active: Boolean) {
        _idleSceneActive.value = active
    }

    // Manual scene trigger. The user types a keyword like "good night" or
    // "let's play a game" → the input parser pushes a request here. The Pair's
    // first element is a unique timestamp so re-triggering the SAME scene
    // (e.g. typing "sleep" twice in a row) still re-fires the LaunchedEffect
    // in rememberIdleScene. Encoded as String so this manager has zero UI
    // package coupling — IdleSceneOverlay maps the string to its enum.
    //   Allowed values: "RETRO_GAME", "VECTOR_ARCADE", "MUSIC", "SLEEP"
    //   Pass null to clear (e.g. on tap-to-dismiss).
    private val _requestedScene = MutableStateFlow<Pair<Long, String?>>(0L to null)
    val requestedScene: StateFlow<Pair<Long, String?>> = _requestedScene.asStateFlow()

    fun requestScene(sceneKey: String?) {
        _requestedScene.value = System.currentTimeMillis() to sceneKey
    }

    private val _streamingText = MutableStateFlow("")
    val streamingText: StateFlow<String> = _streamingText.asStateFlow()

    // --- Persisted state ---
    private val _backends = MutableStateFlow<List<LlmBackend>>(emptyList())
    val backends: StateFlow<List<LlmBackend>> = _backends.asStateFlow()

    private val _activeBackendId = MutableStateFlow<String?>(null)

    private val _activeBackend = MutableStateFlow<LlmBackend?>(null)
    val activeBackend: StateFlow<LlmBackend?> = _activeBackend.asStateFlow()

    // --- Baby Assist (planner+worker mode) ---
    // The planner is a SECOND backend (one of the saved backends - same
    // pool the user picks the active backend from). When enabled, the
    // planner runs first to draft a plan, then the active backend (the
    // worker) carries it out. Review mode adds a final planner pass.
    private val _plannerBackendId = MutableStateFlow<String?>(null)
    private val _plannerBackend = MutableStateFlow<LlmBackend?>(null)
    val plannerBackend: StateFlow<LlmBackend?> = _plannerBackend.asStateFlow()
    private val _plannerEnabled = MutableStateFlow(false)
    val plannerEnabled: StateFlow<Boolean> = _plannerEnabled.asStateFlow()
    private val _plannerReviewMode = MutableStateFlow(false)
    val plannerReviewMode: StateFlow<Boolean> = _plannerReviewMode.asStateFlow()

    /**
     * Status indicator visible in the chat UI during Baby Assist work.
     * Null = no Baby Assist activity in progress (regular chat).
     * Set by ModelManager.sendMessage during multi-phase routing so
     * the UI can show "Planning..." / "Working..." / "Reviewing..."
     * to the user.
     */
    sealed class BabyAssistStatus {
        object Planning : BabyAssistStatus()
        object Working : BabyAssistStatus()
        object Reviewing : BabyAssistStatus()
    }
    private val _babyAssistStatus = MutableStateFlow<BabyAssistStatus?>(null)
    val babyAssistStatus: StateFlow<BabyAssistStatus?> = _babyAssistStatus.asStateFlow()

    fun setBabyAssistStatus(status: BabyAssistStatus?) {
        _babyAssistStatus.value = status
    }

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    // Derived - messages of the currently active conversation
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _alwaysListen = MutableStateFlow(false)
    val alwaysListen: StateFlow<Boolean> = _alwaysListen.asStateFlow()

    // User-controlled toggle for the AUTOMATIC idle scene takeover (rabbit
    // chase / ice cream / beach / sunset / etc). Default OFF — eyes stay
    // in their plain idle look unless the user enables it in Settings →
    // Personality. Manual scene triggers via requestScene() (typing "good
    // night", "play a game"…) still work regardless of this flag — it
    // only governs the auto path inside rememberIdleScene.
    private val _idleAnimationsEnabled = MutableStateFlow(false)
    val idleAnimationsEnabled: StateFlow<Boolean> = _idleAnimationsEnabled.asStateFlow()

    // Last time the user interacted with the app in any way (touch event,
    // keystroke, anything). Read by MainActivity's idle/dim watcher to
    // decide when to dim the screen. Updated by:
    //   - MainActivity.dispatchTouchEvent (any touch)
    //   - MainActivity.dispatchKeyEvent (hardware keyboard / nav keys)
    //   - InputBar's onValueChange (soft keyboard typing - the failure
    //     mode where dim was kicking in mid-typing because IME events
    //     don't flow through dispatchTouchEvent on most devices)
    //
    // @Volatile because writes happen on whatever thread events arrive on
    // and the watcher reads from a coroutine on a different thread. No
    // need for atomicity beyond that - we only read for an idle comparison.
    @Volatile
    var lastUserActivityAtMs: Long = android.os.SystemClock.uptimeMillis()
        private set

    /**
     * Mark "the user just did something" - resets the dim idle timer.
     * Cheap (a single volatile write); safe to call from any thread,
     * any frequency. Call this from any UI element that should count
     * as user activity but isn't already covered by dispatchTouchEvent.
     */
    fun notifyUserActivity() {
        lastUserActivityAtMs = android.os.SystemClock.uptimeMillis()
    }

    private val _keepScreenOn = MutableStateFlow(false)
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn.asStateFlow()

    // When ON: extractFromUri geocodes photo EXIF GPS to a human-readable
    // address. When OFF: only raw coords are kept (snappy attach, no network
    // round-trip). Default OFF.
    private val _reverseGeocodeImages = MutableStateFlow(false)
    val reverseGeocodeImages: StateFlow<Boolean> = _reverseGeocodeImages.asStateFlow()

    // Always-on screen dim settings. Both subordinate to keepScreenOn -
    // they only have effect when keep-screen-on is true. Defaults match
    // PersistenceManager's defaults: 60s before dim, 5% brightness.
    private val _screenDimAfterSecs = MutableStateFlow(60)
    val screenDimAfterSecs: StateFlow<Int> = _screenDimAfterSecs.asStateFlow()

    private val _screenDimBrightnessPct = MutableStateFlow(5)
    val screenDimBrightnessPct: StateFlow<Int> = _screenDimBrightnessPct.asStateFlow()

    private val _contextWindowTokens = MutableStateFlow(4096)
    val contextWindowTokens: StateFlow<Int> = _contextWindowTokens.asStateFlow()

    private var initialised = false
    private var saveJob: Job? = null

    /**
     * Call once from MainActivity onCreate. Loads everything from disk.
     */
    fun init(ctx: Context) {
        if (initialised) return
        initialised = true
        val appCtx = ctx.applicationContext

        // Email accounts live in their own manager (parallel to LLM
        // backends). Init kicks off its own IO load; the StateFlow
        // populates whenever it finishes. Defensive: the tool will
        // also call init() if for any reason this didn't fire first.
        baby.bot.app.email.EmailAccountManager.init(appCtx)

        ioScope.launch {
            val backends = PersistenceManager.loadBackends(appCtx)
            val activeBackendId = PersistenceManager.loadActiveBackendId(appCtx)
            val conversations = PersistenceManager.loadConversations(appCtx)
                .sortedByDescending { it.updatedAt }
            val activeConvId = PersistenceManager.loadActiveConversationId(appCtx)
            val alwaysListen = PersistenceManager.loadAlwaysListen(appCtx)
            val keepScreenOn = PersistenceManager.loadKeepScreenOn(appCtx)
            val reverseGeocodeImages = PersistenceManager.loadReverseGeocodeImages(appCtx)
            val screenDimAfterSecs = PersistenceManager.loadScreenDimAfterSecs(appCtx)
            val screenDimBrightnessPct = PersistenceManager.loadScreenDimBrightnessPct(appCtx)
            val contextWindowTokens = PersistenceManager.loadContextWindowTokens(appCtx)
            val showPlanDebug = PersistenceManager.loadShowPlanDebug(appCtx)
            val idleAnimationsEnabled = PersistenceManager.loadIdleAnimationsEnabled(appCtx)
            // Baby Assist state
            val plannerBackendId = PersistenceManager.loadPlannerBackendId(appCtx)
            val plannerEnabled = PersistenceManager.loadPlannerEnabled(appCtx)
            val plannerReviewMode = PersistenceManager.loadPlannerReviewMode(appCtx)

            _backends.value = backends
            _activeBackendId.value = activeBackendId
            _activeBackend.value = backends.firstOrNull { it.id == activeBackendId }
            // Resolve the planner the same way - by ID lookup against the
            // saved backends. If the user previously picked a planner and
            // then deleted that backend, plannerBackend resolves to null
            // and Baby Assist effectively turns off (we also gate sending
            // on it being non-null in ModelManager).
            _plannerBackendId.value = plannerBackendId
            _plannerBackend.value = backends.firstOrNull { it.id == plannerBackendId }
            _plannerEnabled.value = plannerEnabled
            _plannerReviewMode.value = plannerReviewMode
            _alwaysListen.value = alwaysListen
            _keepScreenOn.value = keepScreenOn
            _reverseGeocodeImages.value = reverseGeocodeImages
            _screenDimAfterSecs.value = screenDimAfterSecs
            _screenDimBrightnessPct.value = screenDimBrightnessPct
            _contextWindowTokens.value = contextWindowTokens
            _showPlanDebug.value = showPlanDebug
            _idleAnimationsEnabled.value = idleAnimationsEnabled

            // Ensure there's always at least one conversation
            val convList = if (conversations.isEmpty()) listOf(Conversation.new()) else conversations
            _conversations.value = convList

            val active = convList.firstOrNull { it.id == activeConvId } ?: convList.first()
            _activeConversationId.value = active.id
            _messages.value = active.messages
        }
    }

    // --- Runtime setters ---
    fun setState(state: BabyBotState) {
        _botState.value = state
        // Any state change counts as activity — a fresh response just landed,
        // user just tapped the mic, etc. Resets the idle countdown so the
        // scene won't pop in for another full cooldown window.
        _lastInteractionAt.value = System.currentTimeMillis()
    }

    // Tracks the currently-scheduled mood decay so back-to-back setMood calls
    // replace the timer instead of stacking ghost decays.
    private var moodDecayJob: kotlinx.coroutines.Job? = null

    // Set the emotional mood. Non-NEUTRAL moods auto-decay back to NEUTRAL after
    // a random 5-10s window so BabyBot's "default face" is still its emotional
    // baseline - moods are reactions, not permanent personality shifts. The LLM
    // can also flip the mood explicitly with the next response, which cancels
    // the pending decay.
    fun setMood(mood: baby.bot.app.model.Mood) {
        moodDecayJob?.cancel()
        _mood.value = mood
        if (mood != baby.bot.app.model.Mood.NEUTRAL) {
            val delayMs = (5_000L..10_000L).random()
            moodDecayJob = ioScope.launch {
                kotlinx.coroutines.delay(delayMs)
                // Only clear if the mood is still what we set - if the LLM
                // changed it during our wait, that newer mood owns its own
                // decay timer (set above by its own setMood call).
                if (_mood.value == mood) {
                    _mood.value = baby.bot.app.model.Mood.NEUTRAL
                }
            }
        }
    }

    /**
     * Push a mood that DOES NOT auto-decay. Used by the idle scene system
     * so the body color (e.g. SLEEPY grey-blue) sticks for as long as the
     * scene is up. The caller is responsible for clearing it later — typically
     * by passing [baby.bot.app.model.Mood.NEUTRAL] when the scene dismisses.
     *
     * Cancels any pending auto-decay from a prior [setMood] so the persistent
     * mood doesn't get yanked back to NEUTRAL halfway through.
     */
    fun setMoodPersistent(mood: baby.bot.app.model.Mood) {
        moodDecayJob?.cancel()
        _mood.value = mood
    }

    // A single job tracks the currently-scheduled effect clear, so triggering
    // a new effect replaces the previous one cleanly.
    private var effectClearJob: kotlinx.coroutines.Job? = null

    /**
     * Briefly take over the robot's eye slots with [overlay]. Auto-clears to
     * NONE after [durationMs]. Calling again replaces the previous overlay.
     *
     * Used by tools that want a visual confirmation:
     *   StateManager.triggerEyeOverlay(EyeOverlay.CLOCK, 4000L)
     */
    fun triggerEyeOverlay(
        overlay: baby.bot.app.model.EyeOverlay,
        durationMs: Long = 4_000L
    ) {
        eyeOverlayClearJob?.cancel()
        _eyeOverlay.value = overlay
        if (overlay != baby.bot.app.model.EyeOverlay.NONE) {
            eyeOverlayClearJob = ioScope.launch {
                kotlinx.coroutines.delay(durationMs)
                _eyeOverlay.value = baby.bot.app.model.EyeOverlay.NONE
            }
        }
    }

    // Show a screen particle effect for the given duration. Auto-clears to NONE
    // when the duration elapses. Calling again cancels any pending clear.
    fun triggerEffect(
        ctx: Context,
        effect: baby.bot.app.model.ScreenEffect,
        durationMs: Long = 12_000L
    ) {

        effectClearJob?.cancel()
        _screenEffect.value = effect
        if (effect != baby.bot.app.model.ScreenEffect.NONE) {
            effectClearJob = ioScope.launch {
                kotlinx.coroutines.delay(durationMs)
                _screenEffect.value = baby.bot.app.model.ScreenEffect.NONE
            }
        }
    }

    fun toggleHistory() {
        _historyVisible.value = !_historyVisible.value
    }

    fun setHistoryVisible(visible: Boolean) {
        _historyVisible.value = visible
    }

    /**
     * Replace the plan. Called by the make_plan tool with a fresh plan, and
     * by update_plan_step with an updated copy of the same list. Also called
     * with emptyList() at the start of each user turn to clear any leftover
     * plan from the previous turn.
     */
    fun setPlan(plan: List<baby.bot.app.model.PlanStep>) {
        _plan.value = plan
    }

    /** Toggle the debug UI surface for the plan. Persisted by PersistenceManager. */
    fun setShowPlanDebug(ctx: Context, value: Boolean) {
        _showPlanDebug.value = value
        ioScope.launch {
            PersistenceManager.saveShowPlanDebug(ctx.applicationContext, value)
        }
    }

    fun appendStreamingText(chunk: String) {
        _streamingText.value = _streamingText.value + chunk
    }

    fun clearStreamingText() {
        _streamingText.value = ""
    }

    // --- Always listen ---
    fun toggleAlwaysListen(ctx: Context) {
        val newValue = !_alwaysListen.value
        _alwaysListen.value = newValue
        ioScope.launch { PersistenceManager.saveAlwaysListen(ctx.applicationContext, newValue) }
    }

    fun toggleKeepScreenOn(ctx: Context) {
        val newValue = !_keepScreenOn.value
        _keepScreenOn.value = newValue
        ioScope.launch { PersistenceManager.saveKeepScreenOn(ctx.applicationContext, newValue) }
    }

    /** Toggle whether photo EXIF GPS gets reverse-geocoded to a human-readable
     *  address on attach. When OFF (default), photos still get their raw
     *  coords extracted - we just skip the slow network call. */
    fun toggleReverseGeocodeImages(ctx: Context) {
        val newValue = !_reverseGeocodeImages.value
        _reverseGeocodeImages.value = newValue
        ioScope.launch {
            PersistenceManager.saveReverseGeocodeImages(ctx.applicationContext, newValue)
        }
    }

    /**
     * Set the idle timeout in seconds before the screen dims. Snap to the
     * nearest UI value to keep clamping centralised. Caller (slider) already
     * passes a snap-point value; this guards against accidental mis-call.
     */
    fun setScreenDimAfterSecs(ctx: Context, secs: Int) {
        val clamped = secs.coerceIn(10, 1800)
        _screenDimAfterSecs.value = clamped
        ioScope.launch { PersistenceManager.saveScreenDimAfterSecs(ctx.applicationContext, clamped) }
    }

    fun setScreenDimBrightnessPct(ctx: Context, pct: Int) {
        val clamped = pct.coerceIn(1, 50)
        _screenDimBrightnessPct.value = clamped
        ioScope.launch { PersistenceManager.saveScreenDimBrightnessPct(ctx.applicationContext, clamped) }
    }

    /**
     * Update the context window size. UI clamps to known-safe range; we still
     * sanity-check here so a programmatic call can't break the StateFlow.
     * Upper bound 262144 (256k) matches Ollama's max for big models like
     * Llama 4 / GLM 4.7 / Qwen long-context variants.
     */
    fun setContextWindowTokens(ctx: Context, tokens: Int) {
        val clamped = tokens.coerceIn(1024, 262144)
        _contextWindowTokens.value = clamped
        ioScope.launch { PersistenceManager.saveContextWindowTokens(ctx.applicationContext, clamped) }
    }

    /**
     * Enable / disable the automatic idle-scene takeover. Persisted so the
     * choice survives restarts.
     *
     * When the user turns scenes OFF mid-scene, also clears any active
     * manual scene + the idleSceneActive flag immediately, so the face
     * snaps back to the regular eyes — otherwise the user would have to
     * tap the bot to dismiss the takeover, which feels broken.
     */
    fun setIdleAnimationsEnabled(ctx: Context, enabled: Boolean) {
        if (_idleAnimationsEnabled.value == enabled) return
        _idleAnimationsEnabled.value = enabled
        if (!enabled) {
            _requestedScene.value = System.currentTimeMillis() to null
            _idleSceneActive.value = false
        }
        ioScope.launch {
            PersistenceManager.saveIdleAnimationsEnabled(ctx.applicationContext, enabled)
        }
    }

    // --- Backends ---
    fun setActiveBackend(ctx: Context, backend: LlmBackend) {
        val previous = _activeBackend.value
        val existing = _backends.value.any { it.id == backend.id }
        val updated = if (existing) {
            _backends.value.map { if (it.id == backend.id) backend else it }
        } else {
            _backends.value + backend
        }
        _backends.value = updated
        _activeBackendId.value = backend.id
        _activeBackend.value = backend

        // If the edited backend is ALSO the assigned planner, refresh
        // the planner pointer so it sees the updated config (new model
        // name, host change, etc.) instead of staying stuck on the
        // pre-edit version.
        if (_plannerBackendId.value == backend.id) {
            _plannerBackend.value = backend
        }

        // Tell Ollama to drop the previous model if applicable
        OllamaLifecycleManager.onBackendChanged(previous, backend)

        ioScope.launch {
            val appCtx = ctx.applicationContext
            PersistenceManager.saveBackends(appCtx, updated)
            PersistenceManager.saveActiveBackendId(appCtx, backend.id)
        }
    }

    /**
     * Just change the model on the active backend without re-adding it.
     * Convenience for the model switcher in Settings.
     */
    fun switchActiveModel(ctx: Context, newModelName: String) {
        val current = _activeBackend.value ?: return
        if (current.modelName == newModelName) return
        val updated = current.copy(modelName = newModelName)
        setActiveBackend(ctx, updated)
    }

    /**
     * Update the max-output-tokens cap on the currently-active backend.
     * Currently consulted by AnthropicClient; other clients ignore it.
     * No-op if the value is unchanged.
     */
    fun setActiveBackendMaxOutputTokens(ctx: Context, newMax: Int) {
        val current = _activeBackend.value ?: return
        if (current.maxOutputTokens == newMax) return
        val updated = current.copy(maxOutputTokens = newMax)
        setActiveBackend(ctx, updated)
    }

    /**
     * Update the reasoning effort on the currently-active backend
     * ("low" | "medium" | "high" | "xhigh"). Only OpenAI reasoning
     * models on the /v1/responses path use it. No-op if unchanged or
     * the value isn't one OpenAI accepts.
     */
    fun setActiveBackendReasoningEffort(ctx: Context, effort: String) {
        if (effort !in setOf("low", "medium", "high", "xhigh")) return
        val current = _activeBackend.value ?: return
        if (current.reasoningEffort == effort) return
        setActiveBackend(ctx, current.copy(reasoningEffort = effort))
    }

    /** How long the active model may think ("" = Auto). For Gemini, Claude and Ollama, see ModelThinking. */
    fun setActiveBackendThinking(ctx: Context, level: String) {
        val current = _activeBackend.value ?: return
        if (current.thinking != level) setActiveBackend(ctx, current.copy(thinking = level))
    }

    // --- Baby Assist (planner) setters ---

    /**
     * Set the planner backend by picking one of the saved backends by
     * ID. Pass null to clear the planner selection (which effectively
     * disables Baby Assist regardless of the enabled flag).
     */
    fun setPlannerBackendId(ctx: Context, id: String?) {
        if (_plannerBackendId.value == id) return
        _plannerBackendId.value = id
        _plannerBackend.value = id?.let { wanted ->
            _backends.value.firstOrNull { it.id == wanted }
        }
        ioScope.launch {
            PersistenceManager.savePlannerBackendId(ctx.applicationContext, id)
        }
    }

    /**
     * Register a brand-new backend AND set it as the Baby Assist planner,
     * without touching the active backend. Used by the "+ Add backend"
     * affordance inside the Baby Assist picker so users can add a planner
     * model without it stealing the active-worker slot.
     *
     * If a backend with the same id already exists it's updated in place
     * (same semantics as setActiveBackend's add-or-update path).
     */
    fun addBackendAsPlanner(ctx: Context, backend: LlmBackend) {
        val existing = _backends.value.any { it.id == backend.id }
        val updated = if (existing) {
            _backends.value.map { if (it.id == backend.id) backend else it }
        } else {
            _backends.value + backend
        }
        _backends.value = updated
        _plannerBackendId.value = backend.id
        _plannerBackend.value = backend

        ioScope.launch {
            val appCtx = ctx.applicationContext
            PersistenceManager.saveBackends(appCtx, updated)
            PersistenceManager.savePlannerBackendId(appCtx, backend.id)
        }
    }

    /**
     * Master toggle for Baby Assist. When true AND a planner backend is
     * selected, message sends route through the planner first.
     */
    fun setPlannerEnabled(ctx: Context, enabled: Boolean) {
        if (_plannerEnabled.value == enabled) return
        _plannerEnabled.value = enabled
        ioScope.launch {
            PersistenceManager.savePlannerEnabled(ctx.applicationContext, enabled)
        }
    }

    /**
     * When on, after the active backend finishes its work the planner
     * does one more pass to review/summarize. Burns more planner
     * tokens but produces a polished final answer.
     */
    fun setPlannerReviewMode(ctx: Context, enabled: Boolean) {
        if (_plannerReviewMode.value == enabled) return
        _plannerReviewMode.value = enabled
        ioScope.launch {
            PersistenceManager.savePlannerReviewMode(ctx.applicationContext, enabled)
        }
    }

    /**
     * Remove a saved backend. If it was active, clear the active selection.
     */
    fun deleteBackend(ctx: Context, id: String) {
        val remaining = _backends.value.filter { it.id != id }
        _backends.value = remaining
        if (_activeBackendId.value == id) {
            _activeBackendId.value = null
            _activeBackend.value = null
        }
        // Clear planner reference too if it pointed at the deleted
        // backend. Without this we'd keep a stale ID in DataStore and
        // re-resolve to null on next launch anyway, but cleaning up
        // immediately makes the UI reflect the change right away.
        if (_plannerBackendId.value == id) {
            _plannerBackendId.value = null
            _plannerBackend.value = null
        }
        ioScope.launch {
            val appCtx = ctx.applicationContext
            PersistenceManager.saveBackends(appCtx, remaining)
            if (_activeBackendId.value == null) {
                PersistenceManager.saveActiveBackendId(appCtx, null)
            }
            if (_plannerBackendId.value == null) {
                PersistenceManager.savePlannerBackendId(appCtx, null)
            }
        }
    }

    // --- Conversation management ---

    fun addMessage(ctx: Context, message: ChatMessage) {
        val newMessages = _messages.value + message
        _messages.value = newMessages
        _lastInteractionAt.value = System.currentTimeMillis()
        updateActiveConversation(ctx, newMessages, touch = true)
    }

    /** Change one message of the active conversation in place. False = it is not there (anymore). */
    fun updateMessage(ctx: Context, id: Long, change: (ChatMessage) -> ChatMessage): Boolean {
        if (_messages.value.none { it.id == id }) return false
        val newMessages = _messages.value.map { if (it.id == id) change(it) else it }
        _messages.value = newMessages
        updateActiveConversation(ctx, newMessages, touch = true)
        return true
    }

    /**
     * Remove a single message from the active conversation by id.
     * Used by the long-press "Delete" action in ChatHistoryPanel.
     */
    fun deleteMessage(ctx: Context, id: Long) {
        val newMessages = _messages.value.filterNot { it.id == id }
        if (newMessages.size != _messages.value.size) {
            _messages.value = newMessages
            updateActiveConversation(ctx, newMessages, touch = true)
        }
    }

    /**
     * Start a brand new conversation and make it active.
     */
    fun newConversation(ctx: Context) {
        val conv = Conversation.new()
        val list = listOf(conv) + _conversations.value
        _conversations.value = list
        _activeConversationId.value = conv.id
        _messages.value = emptyList()
        // Wipe search cache so prior conversation's results don't leak into
        // this new one (different topic, different intent).
        SearchManager.clearCache()
        scheduleSave(ctx)
        ioScope.launch {
            PersistenceManager.saveActiveConversationId(ctx.applicationContext, conv.id)
        }
    }

    /**
     * Switch the active conversation.
     */
    fun openConversation(ctx: Context, id: String) {
        val conv = _conversations.value.firstOrNull { it.id == id } ?: return
        _activeConversationId.value = id
        _messages.value = conv.messages
        _streamingText.value = ""
        // Cache is per-active-conversation; switching means a fresh slate.
        SearchManager.clearCache()
        ioScope.launch {
            PersistenceManager.saveActiveConversationId(ctx.applicationContext, id)
        }
    }

    /**
     * Delete a conversation. If it was active, switch to the most recent other one,
     * or create a fresh one if none left.
     */
    fun deleteConversation(ctx: Context, id: String) {
        val remaining = _conversations.value.filter { it.id != id }
        val newList = if (remaining.isEmpty()) listOf(Conversation.new()) else remaining
        _conversations.value = newList

        if (_activeConversationId.value == id) {
            val newActive = newList.first()
            _activeConversationId.value = newActive.id
            _messages.value = newActive.messages
            ioScope.launch {
                PersistenceManager.saveActiveConversationId(ctx.applicationContext, newActive.id)
            }
        }
        // Wipe persistent search cache for this conversation. ONLY conversation
        // deletion does this - switching/new conversation does NOT touch the
        // disk cache, so coming back to a conversation rehydrates its searches.
        ioScope.launch {
            baby.bot.app.managers.search.PersistentSearchCache.clearConversation(
                ctx.applicationContext, id
            )
        }
        scheduleSave(ctx)
    }

    /**
     * Rename a conversation.
     */
    fun renameConversation(ctx: Context, id: String, title: String) {
        _conversations.value = _conversations.value.map {
            if (it.id == id) it.copy(title = title, updatedAt = System.currentTimeMillis()) else it
        }
        scheduleSave(ctx)
    }

    /**
     * Auto-title a conversation from its first user message if it still has the default title.
     */
    private fun autoTitleIfNeeded(conv: Conversation): Conversation {
        if (conv.title != "New conversation") return conv
        val firstUser = conv.messages.firstOrNull { it.role == MessageRole.USER } ?: return conv
        val title = firstUser.content.take(40).let {
            if (firstUser.content.length > 40) "$it…" else it
        }
        return conv.copy(title = title)
    }

    private fun updateActiveConversation(
        ctx: Context,
        messages: List<ChatMessage>,
        touch: Boolean
    ) {
        val activeId = _activeConversationId.value ?: return
        val now = System.currentTimeMillis()
        _conversations.value = _conversations.value.map { c ->
            if (c.id == activeId) {
                autoTitleIfNeeded(
                    c.copy(
                        messages = messages,
                        updatedAt = if (touch) now else c.updatedAt
                    )
                )
            } else c
        }
        scheduleSave(ctx)
    }

    /**
     * Debounced save so we don't hammer the disk on every single token.
     */
    private fun scheduleSave(ctx: Context) {
        val appCtx = ctx.applicationContext
        saveJob?.cancel()
        saveJob = ioScope.launch {
            delay(400)
            PersistenceManager.saveConversations(appCtx, _conversations.value)
        }
    }
}
