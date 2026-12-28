package baby.bot.app.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VolunteerActivism
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.Paid
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.R
import baby.bot.app.managers.AdsManager
import baby.bot.app.managers.ModelCapabilities
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.MemoryManager
import baby.bot.app.managers.ModelManager
import baby.bot.app.managers.SttManager
import baby.bot.app.model.AttachedFile
import baby.bot.app.model.BabyBotState
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.Conversation
import baby.bot.app.model.MessageRole
import baby.bot.app.ui.screens.MemoryScreen
import baby.bot.app.ui.screens.SettingsScreen
import baby.bot.app.ui.theme.*
import baby.bot.app.util.SceneTriggerParser
import baby.bot.app.ui.seasons.SeasonBackdrop
import baby.bot.app.ui.seasons.SeasonForeground
import baby.bot.app.utils.EditorBridge
import baby.bot.app.utils.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val ctx = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    // Clear text-field focus + dismiss the soft keyboard whenever the app
    // goes to the background. Without this, Android remembers that the
    // input bar's TextField had focus when we paused, and when the user
    // brings the app back the IME auto-reopens to "restore" their typing
    // session — even if they never tapped the input bar before backgrounding.
    // ON_STOP fires on minimize / app-switch / screen-off; we don't need
    // ON_PAUSE because the IME doesn't surface for transient overlays.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val botState by StateManager.botState.collectAsState()
    val babyAssistStatus by StateManager.babyAssistStatus.collectAsState()
    val mood by StateManager.mood.collectAsState()
    val screenEffect by StateManager.screenEffect.collectAsState()
    val messages by StateManager.messages.collectAsState()
    val historyVisible by StateManager.historyVisible.collectAsState()
    val idleSceneActive by StateManager.idleSceneActive.collectAsState()
    val seasonSceneryEnabled by baby.bot.app.managers.SeasonResolver.enabled.collectAsState()
    val alwaysListen by StateManager.alwaysListen.collectAsState()
    val keepScreenOn by StateManager.keepScreenOn.collectAsState()
    val streamingText by StateManager.streamingText.collectAsState()
    val conversations by StateManager.conversations.collectAsState()
    val activeConvId by StateManager.activeConversationId.collectAsState()
    val memories by MemoryManager.memories.collectAsState()
    val adsEnabled by AdsManager.enabled.collectAsState()
    val adsCooldownRemaining by AdsManager.remainingCooldownSecs.collectAsState()
    val adsCanToggleOff by AdsManager.canToggleOff.collectAsState()

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    var showSettings by remember { mutableStateOf(false) }
    var showMemories by remember { mutableStateOf(false) }
    var showImageMemories by remember { mutableStateOf(false) }
    var attachedImages by remember { mutableStateOf<List<String>>(emptyList()) }
    // Parallel to attachedImages by index. EXIF / camera metadata extracted
    // at attach time before Bitmap.compress strips it. Null entries mean the
    // attached image had no extractable metadata (clipboard paste, screenshot,
    // social-media download, etc) - very common case.
    var attachedImageMetadata by remember {
        mutableStateOf<List<baby.bot.app.model.PhotoMetadata?>>(emptyList())
    }
    // Parallel to attachedImages by index (alongside attachedImageMetadata).
    // ML Kit visual-clue extraction results - visible text + content labels.
    // Null entries mean decomposition was skipped (clipboard paste,
    // screenshot suggestion path). See [baby.bot.app.utils.ImageDecomposer].
    var attachedImageClues by remember {
        mutableStateOf<List<baby.bot.app.model.PhotoClues?>>(emptyList())
    }
    // Parallel to attachedImages by index. The full multi-signal
    // interrogation result for each attached image - produced by
    // [baby.bot.app.signals.ImageInterrogator] at attach time. Used
    // by the auto-context builder to produce the unified context block
    // the model sees (replacing the old metadata + clues per-modality
    // synthesis). The metadata/clues lists above are derived from the
    // SAME interrogation result (via toPhotoMetadata/toPhotoClues) so
    // they stay populated for legacy tool code that reads them directly.
    var attachedImageInterrogation by remember {
        mutableStateOf<List<baby.bot.app.signals.InterrogationResult?>>(emptyList())
    }
    var attachedFiles by remember { mutableStateOf<List<AttachedFile>>(emptyList()) }
    // When non-null, shows the fullscreen image viewer for these images,
    // initial page = the index the user tapped. List enables swipe between
    // images in the same message bubble.
    var viewerImages by remember { mutableStateOf<List<String>?>(null) }
    var viewerInitialIndex by remember { mutableStateOf(0) }
    // When non-null, shows the fullscreen video player for the generated
    // clip at this file path (tapped video thumbnail in the chat). Same
    // ownership pattern as viewerImages - state lives HERE so there's
    // exactly one dialog at app level.
    var viewerVideoPath by remember { mutableStateOf<String?>(null) }
    // True while we're downloading a remote search-result image to convert
    // it to base64 before opening in the viewer. Backs the loading overlay
    // so the user knows their tap registered.
    var fetchingImageUrl by remember { mutableStateOf(false) }
    val imageFetchScope = rememberCoroutineScope()
    // When non-null, shows the fullscreen table viewer. State lives here
    // (not inside MarkdownText) so we get ONE dialog at app level rather
    // than one per chat bubble - which previously caused stacked dialogs
    // that made later table taps unresponsive after 6+ chips were tapped.
    var openTable by remember { mutableStateOf<Pair<List<String>, List<List<String>>>?>(null) }

    val imeInsets = WindowInsets.ime
    val density = LocalDensity.current
    val imeBottomPx = imeInsets.getBottom(density)

    // Apply / clear the FLAG_KEEP_SCREEN_ON window flag whenever the user
    // toggles the setting. Walks up to the host Activity from LocalContext
    // and tweaks its window. Clears on dispose so we don't leak a wakelock
    // if the composable is removed.
    DisposableEffect(keepScreenOn, ctx) {
        val activity = run {
            var c: Context? = ctx
            while (c is ContextWrapper && c !is Activity) {
                c = c.baseContext
            }
            c as? Activity
        }
        if (activity != null) {
            if (keepScreenOn) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        onDispose {
            // Always clear on dispose - keeps lifecycle clean.
            activity?.window?.clearFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }
    val keyboardOpen = imeBottomPx > 0

    // Drag-to-expand state for the chat history panel. Owned here in
    // MainScreen because the expansion affects layout WEIGHT between
    // BabyBot and the panel - that split happens in this composable.
    // Reset whenever history closes so reopening lands in peek mode.
    var chatExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(historyVisible) {
        if (!historyVisible) chatExpanded = false
    }

    // Eyes only shrink when history panel is open. Keyboard alone doesn't trigger
    // shrink anymore because floating response handles the response display without
    // needing the full history UI.
    val compactEyes = historyVisible

    // Note: we intentionally do NOT auto-open history on keyboard. The new UI keeps
    // history closed and shows the response as transparent floating text below the eyes.
    // User can manually open history via the input-bar history button.

    // Track what to show in the floating text overlay. Updated reactively as
    // messages come in and as streaming progresses.
    var floatingContent by remember { mutableStateOf<FloatingContent>(
        FloatingContent.None
    ) }

    // Show-once guard for the floating overlay. Without this, the effect
    // below re-fires whenever this screen recomposes (returning from the
    // settings overlay) or is freshly composed (app reopened), re-surfacing
    // the LAST message every time even though nothing new arrived. We capture
    // the id of the last message at first composition as a baseline and only
    // flash content for messages newer than it. lastSurfacedId then prevents
    // re-flashing the same new message on subsequent recompositions.
    // The baseline is established from the first NON-EMPTY message list,
    // not at composition time. Reason: messages arrives via a flow, and on
    // the first frame after (re)composition - returning from settings,
    // switching conversations, reopening the app - the collected list is
    // momentarily EMPTY. A remember{} initializer that runs during that
    // frame captures baseline=-1, and when the real list lands a frame
    // later every pre-existing message looks "newer than the baseline"
    // and the last one re-surfaces. (Observed 2026-06-12: old messages
    // flashing again after settings round-trips and conversation
    // switches despite the guard.) null = not yet established; an empty
    // list resets it so a conversation switch (clear -> async load)
    // re-establishes against the NEW conversation's content.
    var floatingBaselineId by remember { mutableStateOf<Long?>(null) }
    var lastSurfacedId by remember { mutableStateOf(-1L) }
    // Wall-clock moment this screen composed. Any message stamped after
    // it was typed/produced live, not restored from disk - see below.
    val screenActiveAt = remember { System.currentTimeMillis() }

    // When a new user message is added, briefly show it
    LaunchedEffect(messages.size) {
        if (messages.isEmpty()) {
            // Conversation cleared/switching - drop the baseline so the
            // incoming conversation establishes its own.
            floatingBaselineId = null
            return@LaunchedEffect
        }
        val last = messages.lastOrNull() ?: return@LaunchedEffect
        // A message created after this screen came up is new by
        // definition, even when it's the first thing in an empty
        // conversation. The size-based baseline below can't tell
        // "restored a saved chat" from "user just typed into a fresh
        // one" - and when no backend is configured the user bubble AND
        // the "No backend configured" reply are both added synchronously
        // in the same frame, so the effect fires once with size=2,
        // mistakes both for pre-existing history, and surfaces nothing.
        // That is exactly the blank screen a reviewer sees on a cold
        // install (Play rejection v1.0.29, "doesn't open or load").
        val arrivedLive = last.timestamp >= screenActiveAt
        var baseline = floatingBaselineId
        if (baseline == null) {
            if (!arrivedLive) {
                // First non-empty snapshot after (re)composition and the
                // messages predate this screen: restored history. Set
                // the baseline, surface nothing.
                floatingBaselineId = last.id
                lastSurfacedId = last.id
                return@LaunchedEffect
            }
            // Live message with no baseline yet: everything in the list
            // is new. Put the baseline just below the first id so the
            // check below lets it through.
            baseline = messages.first().id - 1
            floatingBaselineId = baseline
        }
        // Only surface messages that arrived AFTER this screen became active
        // (newer than the baseline) and that we haven't already surfaced.
        if (last.id <= baseline || last.id == lastSurfacedId) return@LaunchedEffect
        // Hidden messages (planner internals) must never surface here -
        // without this check they appear as the assistant's "reply" via
        // FloatingResponse because they're isToolBubble=false but the
        // chat-history filter only runs in ChatHistoryPanel, not here.
        if (last.isHiddenFromChat) return@LaunchedEffect
        if (last.role == MessageRole.USER && last.content.isNotBlank()) {
            lastSurfacedId = last.id
            floatingContent = FloatingContent.UserMessage(last.content)
        } else if (last.role == MessageRole.ASSISTANT && last.isToolBubble) {
            lastSurfacedId = last.id
            floatingContent = FloatingContent.ToolActivity(last.content)
        } else if (last.role == MessageRole.ASSISTANT && !last.isToolBubble) {
            // Final assistant response landed in history - mark it complete for fade
            lastSurfacedId = last.id
            floatingContent = FloatingContent.AssistantResponse(
                text = last.content,
                isComplete = true
            )
        }
    }

    // While streaming, keep floating content updated with partial text
    LaunchedEffect(streamingText) {
        if (streamingText.isNotEmpty()) {
            floatingContent = FloatingContent.AssistantResponse(
                text = streamingText,
                isComplete = false
            )
        }
    }

    // When the user opens history panel, clear the floating overlay
    LaunchedEffect(historyVisible) {
        if (historyVisible) {
            floatingContent = FloatingContent.None
        }
    }

    // Note: SttManager's internal listening state flickers between false/true
    // as it auto-restarts chunks to bypass Android's forced silence timeouts.
    // We don't bridge that to BabyBotState - the user explicitly controls
    // recording state via tap/hold gestures on the mic button.

    val eyeColor = BabyBotAccent

    if (showSettings) {
        // Hardware back closes settings instead of exiting the app
        BackHandler { showSettings = false }
        SettingsScreen(onBack = { showSettings = false })
        return
    }

    if (showImageMemories) {
        BackHandler { showImageMemories = false }
        baby.bot.app.ui.screens.ImageMemoryScreen(onBack = { showImageMemories = false })
        return
    }

    if (showMemories) {
        BackHandler { showMemories = false }
        MemoryScreen(
            onBack = { showMemories = false },
            onOpenImageMemories = { showImageMemories = true }
        )
        return
    }

    // Main screen back-button handling: priority order from "most dismissible"
    // outward. Each layer is only enabled if it's actually visible/open, so
    // back falls through to the next layer naturally. If nothing is open,
    // the handler is disabled and Android's default back behavior (exit
    // the app) takes over, which is what we want.
    BackHandler(enabled = viewerVideoPath != null) {
        viewerVideoPath = null
    }
    BackHandler(enabled = viewerImages != null) {
        viewerImages = null
    }
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }
    // History close-on-back. Gated on IME visibility: if the soft keyboard
    // is up, we want back-press to close the keyboard FIRST (system default
    // behavior) and only close history on a second back. Without this gate,
    // if the user has both history AND keyboard up, back closes history
    // when they meant to dismiss the keyboard.
    val isImeVisible = imeBottomPx > 0
    BackHandler(enabled = historyVisible && viewerImages == null && viewerVideoPath == null && !drawerState.isOpen && !isImeVisible) {
        StateManager.setHistoryVisible(false)
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        // gesturesEnabled = true (default) gives us tap-outside-to-close
        // and swipe-to-close on the drawer scrim. Material 3 bundles
        // edge-swipe-to-open into the same flag so we get that too; it's
        // a worthwhile trade because tap-outside-to-close is a universal
        // user expectation and breaking it (the previous gesturesEnabled
        // = false setting) was more surprising than the occasional
        // accidental open from a one-handed reach near the left edge.
        gesturesEnabled = false,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = BabyBotSurface,
                modifier = Modifier.width(300.dp)
            ) {
                DrawerContent(
                    conversations = conversations,
                    activeConvId = activeConvId,
                    alwaysListen = alwaysListen,
                    memoryCount = memories.size,
                    adsEnabled = adsEnabled,
                    adsCooldownRemaining = adsCooldownRemaining,
                    adsCanToggleOff = adsCanToggleOff,
                    onNewConversation = {
                        StateManager.newConversation(ctx)
                        scope.launch { drawerState.close() }
                    },
                    onOpenConversation = { id ->
                        StateManager.openConversation(ctx, id)
                        scope.launch { drawerState.close() }
                    },
                    onDeleteConversation = { id ->
                        StateManager.deleteConversation(ctx, id)
                    },
                    onSettings = {
                        scope.launch { drawerState.close() }
                        showSettings = true
                    },
                    onMemories = {
                        scope.launch { drawerState.close() }
                        showMemories = true
                    },
                    onToggleAlwaysListen = { StateManager.toggleAlwaysListen(ctx) },
                    onToggleAds = {
                        AdsManager.setEnabled(ctx, !adsEnabled)
                    },
                    onOpenDiscord = {
                        // Open the Discord invite externally. ACTION_VIEW
                        // with the URL lets the user's installed Discord app
                        // intercept it (deep-link to the server), with
                        // browser fallback if Discord isn't installed.
                        try {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://discord.gg/qaSrVm2cAg")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(intent)
                        } catch (_: Exception) { /* no browser available */ }
                        scope.launch { drawerState.close() }
                    },
                    onOpenTipJar = {
                        // PayPal donation URL. The donate URL has the
                        // business ID + currency + item name embedded so
                        // the user lands on a pre-filled donation page.
                        try {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://www.paypal.com/donate/?business=NJGQW5PCCF5KQ&no_recurring=0&item_name=Help+BabyBot&currency_code=GBP")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(intent)
                        } catch (_: Exception) { /* no browser available */ }
                        scope.launch { drawerState.close() }
                    }
                )
            }
        }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(BabyBotBlack)
                .imePadding()
        ) {
            // Ambient particle effects render FIRST so they sit behind the UI.
            // Rain/sun/snow/sparkles overlay the background but stay under
            // the eyes, input bar, and chat.
            ScreenEffects(
                effect = screenEffect,
                modifier = Modifier.fillMaxSize()
            )

            // Seasonal backdrop — full-bleed, behind EVERYTHING in the chrome.
            // Lives at root level (not inside the eyes-area Box) so it
            // covers the status-bar zone and the input-bar zone too;
            // otherwise you get black bands top and bottom because those
            // zones sit outside the eyeWeight-weighted child. Hidden in
            // history view so the chat panel reads cleanly.
            if (!historyVisible && seasonSceneryEnabled) {
                SeasonBackdrop(modifier = Modifier.fillMaxSize())
            }

            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            // Detect landscape from actual measured size, not from
            // LocalConfiguration. The Activity declares configChanges=
            // "orientation|..." in the manifest, which means Android does
            // NOT recreate the Activity on rotation - so LocalConfiguration
            // can stay stale and miss the orientation change entirely.
            // BoxWithConstraints' maxWidth/maxHeight come from the real
            // layout pass and recompose correctly whenever the container
            // resizes (rotation, split-screen, foldable transitions).
            val isLandscape = maxWidth > maxHeight

            // Effective expanded: parent-tracked drag state OR auto-
            // expanded because landscape. Avatar weight resolves to 0
            // in either case.
            val effectiveExpanded = chatExpanded || (historyVisible && isLandscape)

            val eyeWeight by animateFloatAsState(
                targetValue = when {
                    !compactEyes -> 1f          // history closed -> avatar fills screen
                    effectiveExpanded -> 0f     // full-screen chat -> no avatar
                    else -> 0.28f               // peek mode -> avatar at top
                },
                animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
                label = "eyeWeight"
            )

            Column(modifier = Modifier.fillMaxSize()) {

                // Ad banner (above everything, respects status bar)
                if (adsEnabled) {
                    Column(
                        modifier = Modifier.statusBarsPadding()
                    ) {
                        AdBanner()
                    }
                }

                // Top bar - hidden in full-screen chat mode (expanded
                // in portrait OR landscape with history open). When the
                // bar is gone, the chat panel claims this vertical
                // space and reaches the very top of the layout, which
                // is the "full coverage" feeling we want. Users still
                // have three ways back to the top bar:
                //   1. "Close" button in the panel header
                //   2. Back key (existing BackHandler closes history)
                //   3. Portrait only: drag down to collapse to peek
                if (!effectiveExpanded) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (adsEnabled) Modifier else Modifier.statusBarsPadding())
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(
                                Icons.Default.Menu,
                                contentDescription = "Menu",
                                tint = BabyBotSubtext
                            )
                        }

                        AnimatedContent(
                            targetState = babyAssistStatus?.let { status ->
                                when (status) {
                                    StateManager.BabyAssistStatus.Planning -> "Planning..."
                                    StateManager.BabyAssistStatus.Working -> "Working..."
                                    StateManager.BabyAssistStatus.Reviewing -> "Reviewing..."
                                }
                            } ?: botState.label(),
                            transitionSpec = {
                                fadeIn(tween(200)) togetherWith fadeOut(tween(200))
                            },
                            label = "stateLabel"
                        ) { label ->
                            Text(
                                text = label,
                                color = BabyBotSubtext,
                                fontSize = 12.sp
                            )
                        }

                        Spacer(modifier = Modifier.size(48.dp))
                    }
                }

                // Eyes area - includes the animated eyes AND the floating response
                // overlay which appears below the eyes when messages come through.
                // Tap the area to dismiss keyboard + clear text selection.
                //
                // Skip rendering entirely when eyeWeight collapses to 0
                // (full-screen chat mode). Modifier.weight(0f) would throw -
                // weights must be positive. Symmetric to the panel-side guard
                // `historyVisible && eyeWeight < 0.99f` below.
                if (eyeWeight > 0.001f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(eyeWeight)
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = {
                                focusManager.clearFocus()
                                keyboardController?.hide()
                                // Tapping anywhere on the eyes area is a clear
                                // "I'm here" signal — wake the bot from any
                                // active idle scene immediately.
                                StateManager.notifyInteraction()
                            })
                        }
                ) {
                    // Backdrop is now at root level (see ScreenEffects sibling
                    // above) so it covers status-bar / input-bar zones too.
                    // Only the foreground stays here, because it represents
                    // the bot's actual ground (sand, foam, palm fronds) and
                    // belongs at the bot's feet, not behind the input bar.
                    //
                    // Eyes centered in the upper portion of the area
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        BabyBotEyes(
                            state = botState,
                            eyeColor = eyeColor,
                            mood = mood
                        )
                    }
                    // Seasonal foreground — sand/foam/palm fronds in front of
                    // the bot's feet. Drawn AFTER BabyBotEyes so it overlaps
                    // the bottom of the body. Hidden only in history view —
                    // when the keyboard is open the whole eye-area shrinks
                    // together (backdrop + bot + foreground) so proportions
                    // stay coherent. Master toggle below.
                    if (!historyVisible && seasonSceneryEnabled) {
                        SeasonForeground(modifier = Modifier.matchParentSize())
                    }

                    // State indicator - pulsing symbol above the eyes, shown
                    // while BabyBot is thinking / searching / executing.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .padding(top = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        StateIndicator(state = botState)
                    }

                    // Floating response overlay - pinned to the bottom of the eyes area,
                    // fading in/out as content flows. Hidden when history panel is open
                    // OR when the idle scene takeover is showing its own caption.
                    if (!historyVisible && !idleSceneActive) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 16.dp)
                        ) {
                            FloatingResponse(
                                content = floatingContent,
                                seasonActive = seasonSceneryEnabled
                            )
                        }
                    }
                }
                } // close `if (eyeWeight > 0.001f) {`

                // History panel fills remaining space when compact.
                // Using weight(1f - eyeWeight) guarantees no dead space —
                // the panel fills exactly up to the input bar.
                //
                // When fully expanded WITH the top bar hidden AND ads
                // disabled, the panel itself becomes the topmost UI in
                // the column - it would otherwise draw under the OS
                // status bar (clock/battery icons). Apply
                // statusBarsPadding in that case to keep content clear.
                // With ads enabled, AdBanner's parent already handles
                // status bar inset above.
                if (historyVisible && eyeWeight < 0.99f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f - eyeWeight)
                            .then(
                                if (effectiveExpanded && !adsEnabled) {
                                    Modifier.statusBarsPadding()
                                } else Modifier
                            )
                    ) {
                        ChatHistoryPanel(
                            messages = messages,
                            streamingText = streamingText,
                            visible = true,
                            onDismiss = { StateManager.setHistoryVisible(false) },
                            onRegenerate = { assistantMsg ->
                                // Find the preceding user message and resend it.
                                // Also remove the old assistant reply so a fresh
                                // one takes its place.
                                val idx = messages.indexOfFirst { it.id == assistantMsg.id }
                                if (idx > 0) {
                                    val priorUser = messages
                                        .take(idx)
                                        .lastOrNull { it.role == MessageRole.USER }
                                    if (priorUser != null) {
                                        StateManager.deleteMessage(ctx, assistantMsg.id)
                                        ModelManager.sendMessage(
                                            ctx,
                                            priorUser.content
                                        )
                                    }
                                }
                            },
                            onDelete = { msg ->
                                StateManager.deleteMessage(ctx, msg.id)
                            },
                            onImageTap = { images, idx ->
                                viewerImages = images
                                viewerInitialIndex = idx
                            },
                            onVideoTap = { path ->
                                viewerVideoPath = path
                            },
                            onSearchImageTap = { allImages, tappedIndex ->
                                // Step 1: fetch the tapped image first so the
                                // viewer opens immediately. Showing one image
                                // straight away is much better UX than spinning
                                // for 1-3 seconds while we fetch all 8.
                                imageFetchScope.launch {
                                    fetchingImageUrl = true
                                    val tapped = allImages.getOrNull(tappedIndex)
                                    if (tapped == null) {
                                        fetchingImageUrl = false
                                        return@launch
                                    }
                                    val tappedB64 = withContext(Dispatchers.IO) {
                                        ImageUtils.urlToBase64Jpeg(tapped.url)
                                    }
                                    if (tappedB64 == null) {
                                        fetchingImageUrl = false
                                        Toast.makeText(
                                            ctx,
                                            "Couldn't load that image",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        return@launch
                                    }
                                    // Open the viewer with just the tapped
                                    // image - user sees something instantly,
                                    // siblings will appear as they load.
                                    viewerImages = listOf(tappedB64)
                                    viewerInitialIndex = 0
                                    fetchingImageUrl = false

                                    // Step 2: fetch the siblings in parallel.
                                    // Layout strategy: the tapped image is
                                    // ALWAYS at index 0 in the final viewer
                                    // list, with siblings appended after. This
                                    // means the pager stays at page 0 across
                                    // the entire fetch - no jumpy reset, no
                                    // index-tracking gymnastics. User just
                                    // swipes RIGHT to see the rest.
                                    //
                                    // coroutineScope { } provides a proper
                                    // CoroutineScope receiver so async() can
                                    // be called - it's not allowed as a free
                                    // function. The block suspends until all
                                    // children (the sibling fetches) complete.
                                    val siblingResults = kotlinx.coroutines.coroutineScope {
                                        val fetches = allImages
                                            .mapIndexedNotNull { i, img ->
                                                if (i == tappedIndex) null
                                                else async(Dispatchers.IO) {
                                                    try { ImageUtils.urlToBase64Jpeg(img.url) }
                                                    catch (_: Exception) { null }
                                                }
                                            }
                                        fetches.map { it.await() }.filterNotNull()
                                    }
                                    val newImages = listOf(tappedB64) + siblingResults
                                    // Only swap if the viewer is still open
                                    // (user might have dismissed during fetch)
                                    // and we actually loaded any siblings.
                                    if (viewerImages != null && siblingResults.isNotEmpty()) {
                                        viewerImages = newImages
                                        viewerInitialIndex = 0
                                    }
                                }
                            },
                            onTableTap = { headers, rows ->
                                openTable = headers to rows
                            },
                            expanded = effectiveExpanded,
                            onExpandedChange = { newExpanded ->
                                // In landscape, expansion is automatic and
                                // dragging down to collapse would just reveal
                                // empty space (no avatar comes back until
                                // rotated back to portrait). So we ignore
                                // collapse attempts in landscape - the panel
                                // stays full-screen by design.
                                if (!isLandscape) {
                                    chatExpanded = newExpanded
                                }
                            }
                        )
                    }
                }

                // Plan debug panel - renders inline above the input bar when
                // the user has opted in via Settings > Debug > Show plan
                // execution. No-op when toggle is off or no active plan.
                PlanDebugPanel()

                // Continue affordance. Shown when a budgeted build hit
                // MAX_TOOL_ROUNDS with the plan still unfinished - ModelManager
                // armed StateManager.continuationAvailable instead of running
                // the synthesis fallback. Left-aligned (assistant side) above
                // the input bar, matching the app's card/accent style. Tapping
                // Continue re-enters the same run from where it left off via
                // ModelManager.continueLastRun(). Typing anything instead
                // abandons it (handled in ModelManager.sendMessage), and the
                // flag clears, so this Row disappears on the next recomposition.
                val continuationAvailable by StateManager.continuationAvailable.collectAsState()
                if (continuationAvailable) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.Start
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = BabyBotCard,
                            modifier = Modifier.fillMaxWidth(0.85f)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = "I've reached the maximum tools for this run. Tap Continue to finish the task.",
                                    color = BabyBotText,
                                    fontSize = 14.sp
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(BabyBotAccent)
                                        .clickable { ModelManager.continueLastRun(ctx) }
                                        .padding(horizontal = 18.dp, vertical = 9.dp)
                                ) {
                                    Text(
                                        text = "Continue",
                                        color = BabyBotBlack,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp
                                    )
                                }
                            }
                        }
                    }
                }

                // First-run / no-backend affordance. BabyBot is bring-your-
                // own-model: with nothing configured, every send ends in a
                // "No backend configured" reply and nothing else happens. A
                // stranger (Play reviewer, new user) just sees a mascot and
                // a text box and concludes the app is broken - that is what
                // the v1.0.29 rejection was. Show a card that names the
                // situation and opens Settings in one tap. Hidden as soon as
                // a backend exists, so it never competes with real chat.
                val activeBackendForHint by StateManager.activeBackend.collectAsState()
                if (activeBackendForHint == null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.Start
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = BabyBotCard,
                            modifier = Modifier.fillMaxWidth(0.85f)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = "No AI model connected yet. BabyBot runs on a model you choose - a local one (Ollama, LM Studio, on-device) or a cloud API key.",
                                    color = BabyBotText,
                                    fontSize = 14.sp
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(BabyBotAccent)
                                        .clickable { showSettings = true }
                                        .padding(horizontal = 18.dp, vertical = 9.dp)
                                ) {
                                    Text(
                                        text = "Set up a model",
                                        color = BabyBotBlack,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp
                                    )
                                }
                            }
                        }
                    }
                }

                // Collect images forwarded by the IME (Gboard rich-content
                // suggestions: screenshots / clipboard pictures the user taps
                // in the keyboard\'s suggestion strip). The receiver lives
                // in MainActivity.installImeContentReceiver(); it pushes
                // base64 JPEG to StateManager.incomingImeImage. Adding
                // here mirrors what the picker callback does (onAddImage),
                // minus EXIF/clues - those streams stay parallel-aligned
                // because the picker already tolerates short tails via
                // the IOOB guard in onRemoveImage.
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    StateManager.incomingImeImage.collect { b64 ->
                        attachedImages = attachedImages + b64
                    }
                }

                // Input bar
                InputBar(
                    botState = botState,
                    alwaysListen = alwaysListen,
                    attachedImages = attachedImages,
                    attachedFiles = attachedFiles,
                    onAddImage = { b64 -> attachedImages = attachedImages + b64 },
                    onAddImageMetadata = { meta ->
                        attachedImageMetadata = attachedImageMetadata + meta
                    },
                    onAddImageClues = { clues ->
                        attachedImageClues = attachedImageClues + clues
                    },
                    onAddImageInterrogation = { ir ->
                        attachedImageInterrogation = attachedImageInterrogation + ir
                    },
                    onRemoveImage = { idx ->
                        attachedImages = attachedImages.toMutableList().also { it.removeAt(idx) }
                        // Keep the parallel metadata, clues, AND interrogation
                        // lists aligned. Guarded because clipboard/screenshot
                        // paths only push to attachedImages, leaving these
                        // lists shorter - removing past the end would IOOB.
                        attachedImageMetadata =
                            attachedImageMetadata.toMutableList().also {
                                if (idx in it.indices) it.removeAt(idx)
                            }
                        attachedImageClues =
                            attachedImageClues.toMutableList().also {
                                if (idx in it.indices) it.removeAt(idx)
                            }
                        attachedImageInterrogation =
                            attachedImageInterrogation.toMutableList().also {
                                if (idx in it.indices) it.removeAt(idx)
                            }
                    },
                    onAddFile = { f -> attachedFiles = attachedFiles + f },
                    onRemoveFile = { idx ->
                        attachedFiles = attachedFiles.toMutableList().also { it.removeAt(idx) }
                    },
                    onShowError = { msg ->
                        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                    },
                    onSend = { text, imgs, files ->
                        // The chat bubble shows a clean summary like
                        // "explain this 📎 1 file: foo.py".
                        // The LLM receives the verbose version with full file
                        // content blocks via llmContentOverride - the
                        // ModelManager.llmHistory() swaps content for override
                        // when building the LLM-bound message list.
                        //
                        // Code snippet staged from FileEditorActivity follows
                        // the same pattern: clean reference in the bubble,
                        // full fenced code block in the LLM payload.
                        val snippet = EditorBridge.consume()
                        val visibleContent = buildString {
                            append(text.trim())
                            if (snippet != null) {
                                if (isNotEmpty()) append("\n\n")
                                append("\uD83D\uDCCE ${snippet.summaryLabel()} (${snippet.lineCount()} line${if (snippet.lineCount() == 1) "" else "s"})")
                            }
                            if (files.isNotEmpty()) {
                                if (isNotEmpty()) append("\n\n")
                                append("📎 ${files.size} file${if (files.size > 1) "s" else ""}: ")
                                append(files.joinToString(", ") { it.name })
                            }
                        }
                        // Align metadata length with images length. Picker
                        // and camera paths invoke onAddImage, onAddImageMetadata
                        // AND onAddImageClues, but clipboard/screenshot
                        // suggestions only invoke onAddImage - so both the
                        // metadata and clues lists may be SHORTER than the
                        // images list when both kinds of sources contributed.
                        // Pad with nulls at the end to keep them parallel
                        // by index. Worst case for misalignment is when
                        // images come in interleaved orders, but the
                        // common-case is picker-first-then-clipboard which
                        // this handles correctly.
                        val alignedMetadata = attachedImageMetadata.let { m ->
                            if (m.size == imgs.size) m
                            else m + List(imgs.size - m.size) { null }
                        }
                        val alignedClues = attachedImageClues.let { c ->
                            if (c.size == imgs.size) c
                            else c + List(imgs.size - c.size) { null }
                        }
                        val alignedInterrogation = attachedImageInterrogation.let { ir ->
                            if (ir.size == imgs.size) ir
                            else ir + List(imgs.size - ir.size) { null }
                        }
                        // Build per-image context blocks. Two paths:
                        //
                        //   A) Interrogation available (picker/camera): use
                        //      the unified signal-based synthesizer. ONE
                        //      coherent block per image with all signals
                        //      (EXIF, labels, object detection, OCR) in a
                        //      stable order plus the vision-aware prefix.
                        //
                        //   B) Interrogation missing (clipboard paste,
                        //      screenshot suggestion, very old saved chats):
                        //      fall back to the old per-modality path so we
                        //      still get SOME auto-context. This is the
                        //      same code that ran before the signals refactor.
                        //
                        // Compute once whether the active backend has vision.
                        // Used by both paths.
                        val activeBackendForAutoContext = StateManager.activeBackend.value
                        val backendHasVision = activeBackendForAutoContext?.let {
                            ModelCapabilities.supportsVision(it)
                        } ?: false

                        val imageContextBlocks: List<String> = imgs.indices.mapNotNull { i ->
                            val interrogation = alignedInterrogation.getOrNull(i)
                            val block: String? = if (interrogation != null && interrogation.isUseful()) {
                                // Path A: unified signal synthesis.
                                interrogation.toModelPromptText(backendHasVision)
                            } else {
                                // Path B: legacy per-modality fallback.
                                val meta = alignedMetadata.getOrNull(i)
                                val clues = alignedClues.getOrNull(i)
                                val metaText = meta?.toModelPromptText()
                                val cluesText = clues?.toModelPromptText(backendHasVision)
                                if (metaText == null && cluesText == null) null
                                else buildString {
                                    if (metaText != null) {
                                        append(metaText)
                                        append("\n")
                                    }
                                    if (cluesText != null) {
                                        if (metaText != null) append("\n")
                                        append(cluesText)
                                    }
                                }
                            }
                            if (block == null) return@mapNotNull null
                            val wrapped = buildString {
                                append("[Auto-extracted context for image #${i + 1}")
                                append(" — already provided, no need to call tools to re-fetch this]\n")
                                append(block)
                            }
                            // Diagnostic - lets us verify exactly what text the
                            // model receives for each attached image. Pairs
                            // with the InputBar/mergeDeviceLocation log to
                            // give end-to-end visibility: LocationHelper
                            // fetched lat/lon X → merged into PhotoMetadata
                            // as Y → assembled into the block below as Z.
                            android.util.Log.i(
                                "MainScreen",
                                "Auto-context for image #${i + 1} (sent to model):\n$wrapped"
                            )
                            wrapped
                        }
                        // Override is needed if there are files, a snippet,
                        // OR any image context to inject. Previously we only
                        // built the override for files/snippets; now images
                        // with EXIF or OCR clues also force it.
                        val needsOverrideForImages = imageContextBlocks.isNotEmpty()
                        val needsOverride = files.isNotEmpty() || snippet != null || needsOverrideForImages
                        val llmContent = if (!needsOverride) null else buildString {
                            append(text.trim())
                            if (snippet != null) {
                                if (isNotEmpty()) append("\n\n")
                                append("From `${snippet.filename}` lines ${snippet.startLine}")
                                if (snippet.endLine != snippet.startLine) append("-${snippet.endLine}")
                                append(":\n```${snippet.language}\n")
                                append(snippet.text)
                                if (!snippet.text.endsWith("\n")) append("\n")
                                append("```")
                            }
                            files.forEach { f ->
                                if (isNotEmpty()) append("\n\n")
                                append(f.toPromptBlock())
                            }
                            imageContextBlocks.forEach { block ->
                                if (isNotEmpty()) append("\n\n")
                                append(block)
                            }
                        }
                        StateManager.addMessage(
                            ctx,
                            ChatMessage(
                                role = MessageRole.USER,
                                content = visibleContent,
                                images = imgs,
                                imageMetadata = alignedMetadata,
                                imageClues = alignedClues,
                                imageInterrogation = alignedInterrogation,
                                llmContentOverride = llmContent
                            )
                        )
                        // Scan the user's typed text for scene-trigger
                        // keywords ("good night", "play a game", etc.).
                        // Match → pop that scene immediately. No match →
                        // clear any prior manual scene so the new send
                        // dismisses it cleanly. Pass `text` (raw user input)
                        // not visibleContent — visibleContent may include
                        // attachment summaries we don't want to scan.
                        StateManager.requestScene(
                            SceneTriggerParser.parse(text)
                        )
                        attachedImages = emptyList()
                        attachedImageMetadata = emptyList()
                        attachedImageClues = emptyList()
                        attachedImageInterrogation = emptyList()
                        attachedFiles = emptyList()
                        // sendMessage's userText is only used for memory
                        // extraction; the actual LLM input comes from
                        // StateManager.messages via llmHistory() with the
                        // override applied.
                        ModelManager.sendMessage(ctx, text)
                    },
                    onMicTap = {
                        if (botState == BabyBotState.LISTENING) {
                            // Tap 2: user is done. stopAndSend() sends captured
                            // speech if any; if nothing was captured it just
                            // tears the recognizer down. Either way the BUTTON
                            // must return to IDLE - botState is owned here in the
                            // UI (we set it to LISTENING on tap 1), and the STT
                            // no-speech path never flips it back, which is what
                            // left the mic stuck blue until an app restart. The
                            // real send path (handleVoiceTranscript -> sendMessage)
                            // sets its own state when there IS text, so resetting
                            // to IDLE here is safe: a blank tap returns to gray
                            // and is immediately reusable; a tap with speech still
                            // sends and the send path takes over the state.
                            SttManager.stopAndSend()
                            StateManager.setState(BabyBotState.IDLE)
                        } else {
                            // Tap 1: start recording. Keep recording until
                            // they tap again. Android's auto-silence timeout
                            // is handled inside SttManager by auto-restarting.
                            StateManager.setState(BabyBotState.LISTENING)
                            SttManager.start(
                                ctx = ctx,
                                onFinalTranscript = { finalText ->
                                    // Blank transcript = mistaken tap / no speech
                                    // captured. Make sure the mic button doesn't
                                    // orphan at LISTENING. Non-blank goes through
                                    // the normal send path which manages state.
                                    if (finalText.isBlank()) {
                                        StateManager.setState(BabyBotState.IDLE)
                                    } else {
                                        ModelManager.handleVoiceTranscript(ctx, finalText)
                                    }
                                }
                            )
                        }
                    },
                    onMicHoldStart = {
                        // Long-press: same as tap 1 - start recording.
                        if (botState != BabyBotState.LISTENING) {
                            StateManager.setState(BabyBotState.LISTENING)
                            SttManager.start(
                                ctx = ctx,
                                onFinalTranscript = { finalText ->
                                    if (finalText.isBlank()) {
                                        StateManager.setState(BabyBotState.IDLE)
                                    } else {
                                        ModelManager.handleVoiceTranscript(ctx, finalText)
                                    }
                                }
                            )
                        }
                    },
                    onMicHoldEnd = {
                        // Release after long-press: send what was captured.
                        // Reset the button to IDLE for the same reason as tap 2 -
                        // if nothing was captured the STT teardown won't flip
                        // botState back on its own.
                        SttManager.stopAndSend()
                        StateManager.setState(BabyBotState.IDLE)
                    },
                    onStop = {
                        // Cancel the in-flight LLM job and any running tool.
                        // Also stops TTS via cancel()'s internal cleanup.
                        ModelManager.cancel()
                    },
                    onHistoryToggle = { StateManager.toggleHistory() },
                    onAlwaysListenToggle = { StateManager.toggleAlwaysListen(ctx) },
                    modifier = Modifier.navigationBarsPadding()
                )
            }
            } // close BoxWithConstraints
        }
    }

    // Tool confirmation dialog overlays everything when ToolExecutor
    // raises a confirmation request. Renders at top of composition.
    ToolConfirmationDialog()

    // Fullscreen image viewer - activated by tapping any image in the chat.
    // Shows a HorizontalPager when there's more than one image so the user
    // can swipe between them.
    viewerImages?.let { imgs ->
        ImageViewerDialog(
            images = imgs,
            initialIndex = viewerInitialIndex,
            onDismiss = { viewerImages = null }
        )
    }

    // Fullscreen video player - activated by tapping a generated-video
    // thumbnail in the chat. Play/pause, seek bar, save-to-gallery and
    // close live inside the dialog; this level only owns open/closed.
    viewerVideoPath?.let { path ->
        VideoPlayerDialog(
            path = path,
            onDismiss = { viewerVideoPath = null }
        )
    }

    // Fullscreen table viewer - activated by tapping any table chip in the
    // chat. State lives here (not inside MarkdownText) so we get ONE
    // dialog at app level. Without this, each MarkdownText instance had
    // its own dialog state, and once a few stacked they blocked input.
    openTable?.let { (headers, rows) ->
        TableViewerDialog(
            headers = headers,
            rows = rows,
            onDismiss = { openTable = null }
        )
    }

    // Loading overlay shown while a search-result image is being downloaded
    // and decoded. Without this the user might think their tap did nothing.
    if (fetchingImageUrl) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(
                    color = BabyBotAccent,
                    strokeWidth = 3.dp
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "Loading image...",
                    color = BabyBotText,
                    fontSize = 13.sp
                )
            }
        }
    }
}

@Composable
private fun DrawerContent(
    conversations: List<Conversation>,
    activeConvId: String?,
    alwaysListen: Boolean,
    memoryCount: Int,
    adsEnabled: Boolean,
    adsCooldownRemaining: Long,
    adsCanToggleOff: Boolean,
    onNewConversation: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onSettings: () -> Unit,
    onMemories: () -> Unit,
    onToggleAlwaysListen: () -> Unit,
    onToggleAds: () -> Unit,
    onOpenDiscord: () -> Unit,
    onOpenTipJar: () -> Unit
) {
    // Single outer LazyColumn so everything in the drawer scrolls
    // naturally. In landscape the drawer height shrinks below the
    // total row height, and the previous Column(fillMaxSize) + inner
    // LazyColumn(weight=1f) layout meant only the conversation list
    // could scroll - the fixed top rows would clip. Now header,
    // quick-actions, and conversations all sit inside one scrollable
    // surface.
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Spacer(modifier = Modifier.height(48.dp))

            Text(
                text = "BabyBot",
                color = BabyBotAccent,
                fontSize = 22.sp,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
            )

            Text(
                text = "Your local AI companion",
                color = BabyBotSubtext,
                fontSize = 13.sp,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp)
            )

            HorizontalDivider(color = BabyBotBorder)

            // Quick actions
            DrawerRow(
                icon = { Icon(Icons.Default.Add, contentDescription = null, tint = BabyBotAccent) },
                label = "New conversation",
                onClick = onNewConversation
            )

            DrawerRow(
                icon = { Icon(Icons.Default.Settings, contentDescription = null, tint = BabyBotSubtext) },
                label = "Settings",
                onClick = onSettings
            )

            DrawerRow(
                icon = { Icon(Icons.Default.Psychology, contentDescription = null, tint = BabyBotAccent) },
                label = "Memories",
                onClick = onMemories,
                trailing = {
                    if (memoryCount > 0) {
                        Text(
                            text = "$memoryCount",
                            color = BabyBotSubtext,
                            fontSize = 11.sp
                        )
                    }
                }
            )

            // Ads row with the daily forced-ads cooldown. While locked
            // (cooldown still owed) the toggle is forced ON and a small live
            // countdown sits directly under it so the user understands the
            // timer belongs to ads. Once served, it becomes a normal ON/OFF.
            Column {
                DrawerRow(
                    icon = null,
                    label = "Ads",
                    labelColor = Color(0xFFE53935),
                    labelBold = true,
                    onClick = onToggleAds,
                    trailing = {
                        Text(
                            text = if (adsEnabled) "ON" else "OFF",
                            color = if (!adsCanToggleOff) {
                                // Locked: dim the ON so it reads as not-tappable.
                                BabyBotSubtext
                            } else if (adsEnabled) {
                                BabyBotAccent
                            } else {
                                BabyBotSubtext
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                )
                if (!adsCanToggleOff && adsCooldownRemaining > 0L) {
                    val mins = adsCooldownRemaining / 60L
                    val secs = adsCooldownRemaining % 60L
                    Text(
                        text = "Free in %02d:%02d".format(mins, secs),
                        color = BabyBotSubtext,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(
                            start = 58.dp,
                            end = 20.dp,
                            bottom = 10.dp
                        )
                    )
                }
            }

            DrawerRow(
                icon = null,
                label = "Always listen",
                onClick = onToggleAlwaysListen,
                trailing = {
                    Text(
                        text = if (alwaysListen) "ON" else "OFF",
                        color = if (alwaysListen) BabyBotAccent else BabyBotSubtext,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            )

            DrawerRow(
                icon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_discord),
                        contentDescription = null,
                        tint = Color.Unspecified
                    )
                },
                label = "Discord",
                onClick = onOpenDiscord
            )

            DrawerRow(
                icon = { Icon(Icons.Default.AttachMoney, contentDescription = null, tint = BabyBotAccent) },
                label = "Donate",
                onClick = onOpenTipJar
            )

            HorizontalDivider(color = BabyBotBorder)

            Text(
                text = "CONVERSATIONS",
                color = BabyBotAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp,
                modifier = Modifier.padding(start = 24.dp, top = 16.dp, bottom = 8.dp)
            )
        }

        items(conversations, key = { it.id }) { conv ->
            ConversationRow(
                conversation = conv,
                isActive = conv.id == activeConvId,
                onOpen = { onOpenConversation(conv.id) },
                onDelete = { onDeleteConversation(conv.id) }
            )
        }
        if (conversations.isEmpty()) {
            item {
                Text(
                    text = "No conversations yet",
                    color = BabyBotSubtext,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(24.dp)
                )
            }
        }
    }
}

@Composable
private fun DrawerRow(
    icon: (@Composable () -> Unit)?,
    label: String,
    onClick: () -> Unit,
    labelColor: Color = BabyBotText,
    labelBold: Boolean = false,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (icon != null) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                icon()
            }
        } else {
            Spacer(modifier = Modifier.size(24.dp))
        }
        Text(
            text = label,
            color = labelColor,
            fontSize = 15.sp,
            fontWeight = if (labelBold) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke()
    }
}

@Composable
private fun ConversationRow(
    conversation: Conversation,
    isActive: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (isActive) BabyBotAccent.copy(alpha = 0.12f) else Color.Transparent)
            .clickable(onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = conversation.title,
                color = if (isActive) BabyBotAccent else BabyBotText,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal
            )
            Text(
                text = "${conversation.messages.size} messages",
                color = BabyBotSubtext,
                fontSize = 11.sp
            )
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
            Icon(
                Icons.Default.Delete,
                contentDescription = "Delete",
                tint = BabyBotSubtext,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

private fun BabyBotState.label(): String = when (this) {
    BabyBotState.IDLE -> ""
    BabyBotState.LISTENING -> "Listening..."
    BabyBotState.THINKING -> "Thinking..."
    BabyBotState.SEARCHING -> "Searching..."
    BabyBotState.RESPONDING -> "Speaking..."
    BabyBotState.TYPING -> "Typing..."
    BabyBotState.EXECUTING -> "Running command..."
    BabyBotState.ERROR -> "Something went wrong"
}