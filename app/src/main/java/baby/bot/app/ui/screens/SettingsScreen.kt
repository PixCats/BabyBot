package baby.bot.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.managers.ApiKeysManager
import baby.bot.app.managers.ClientFactory
import baby.bot.app.managers.OllamaLifecycleManager
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.TtsManager
import baby.bot.app.managers.SttManager
import baby.bot.app.model.LlmBackend
import baby.bot.app.ui.components.AddBackendDialog
import baby.bot.app.ui.components.VoicePickerDialog
import baby.bot.app.ui.theme.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val activeBackend by StateManager.activeBackend.collectAsState()
    val alwaysListen by StateManager.alwaysListen.collectAsState()
    val keepScreenOn by StateManager.keepScreenOn.collectAsState()
    val reverseGeocodeImages by StateManager.reverseGeocodeImages.collectAsState()
    val showPlanDebug by StateManager.showPlanDebug.collectAsState()
    val idleAnimationsEnabled by StateManager.idleAnimationsEnabled.collectAsState()
    val screenDimAfterSecs by StateManager.screenDimAfterSecs.collectAsState()
    val screenDimBrightnessPct by StateManager.screenDimBrightnessPct.collectAsState()
    val contextWindowTokens by StateManager.contextWindowTokens.collectAsState()
    val backends by StateManager.backends.collectAsState()

    // Baby Assist (planner+worker mode)
    val plannerEnabled by StateManager.plannerEnabled.collectAsState()
    val plannerReviewMode by StateManager.plannerReviewMode.collectAsState()
    val plannerBackend by StateManager.plannerBackend.collectAsState()

    val unloadOnSwitch by OllamaLifecycleManager.unloadOnSwitch.collectAsState()
    val idleUnload by OllamaLifecycleManager.idleUnloadEnabled.collectAsState()
    val idleMinutes by OllamaLifecycleManager.idleMinutes.collectAsState()

    val ttsEnabled by TtsManager.enabled.collectAsState()
    val ttsRate by TtsManager.speechRate.collectAsState()
    val ttsPitch by TtsManager.pitch.collectAsState()
    val ttsVoices by TtsManager.availableVoices.collectAsState()
    val ttsSelectedVoice by TtsManager.selectedVoiceName.collectAsState()
    val sttLanguageTag by SttManager.languageTag.collectAsState()
    val tavilyKey by ApiKeysManager.tavilyKey.collectAsState()
    val tavilyEnabled by ApiKeysManager.tavilyEnabled.collectAsState()

    var showAddBackend by remember { mutableStateOf(false) }
    var showModelSwitcher by remember { mutableStateOf(false) }
    var showBackendList by remember { mutableStateOf(false) }
    var showIdleMinutesDialog by remember { mutableStateOf(false) }
    var showVoicePicker by remember { mutableStateOf(false) }
    // Picker for the Baby Assist planner backend. Reuses the same
    // saved-backends list as the main "Active backend" picker, but
    // assigns to the planner slot instead.
    var showPlannerPicker by remember { mutableStateOf(false) }
    // "+ Add new backend" from inside the Baby Assist picker. Uses the
    // same AddBackendDialog but routes the result through
    // addBackendAsPlanner so it doesn't steal the active-worker slot.
    var showAddBackendForPlanner by remember { mutableStateOf(false) }

    var showSttLanguageDialog by remember { mutableStateOf(false) }
    var showTavilyDialog by remember { mutableStateOf(false) }
    var showThemePicker by remember { mutableStateOf(false) }
    var showSeasonModeDialog by remember { mutableStateOf(false) }
    val seasonMode by baby.bot.app.managers.SeasonResolver.mode.collectAsState()
    var showEventModeDialog by remember { mutableStateOf(false) }
    val eventMode by baby.bot.app.managers.EventResolver.mode.collectAsState()
    val eventCostumeEnabled by baby.bot.app.managers.EventResolver.costumeEnabled.collectAsState()

    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "Settings",
                        color = BabyBotText,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.5.sp
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = BabyBotText
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BabyBotBlack
                )
            )
        },
        containerColor = BabyBotBlack
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 16.dp)
        ) {
            item {
                SettingsSection(title = "Models & Backends") {
                    SettingsItem(
                        label = "Add backend",
                        sublabel = "Ollama, llama.cpp, OpenAI, custom..."
                    ) { showAddBackend = true }

                    SettingsItem(
                        label = "Active backend",
                        sublabel = activeBackend?.let { "${it.name} • ${it.modelName}" }
                            ?: "None selected"
                    ) {
                        if (backends.isNotEmpty()) showBackendList = true
                    }

                    if (activeBackend != null) {
                        SettingsItem(
                            label = "Change model",
                            sublabel = activeBackend?.modelName ?: ""
                        ) { showModelSwitcher = true }
                    }

                    SettingsItem(
                        label = "Saved backends",
                        sublabel = if (backends.isEmpty()) "None" else "${backends.size} saved"
                    ) {
                        if (backends.isNotEmpty()) showBackendList = true
                    }
                }
            }

            // ---- Visual Intelligence ----
            // Optional downloadable ML models for higher-quality online
            // image matching. Off by default; users opt in by tapping
            // Download for one of the tiers (Good/Best). Visible to all
            // users regardless of opt-in - the description explains
            // what they're choosing.
            item {
                baby.bot.app.ui.components.VisualIntelligenceSection()
            }

            // ---- Folder Access (SAF grant) ----
            // The Play-compliant replacement for All Files Access: a
            // one-time persisted grant on Download/BabyBot that lets
            // BabyBot see files placed there by file managers, PC
            // transfers, and previous installs. Without it, only files
            // this install created (via MediaStore) are visible.
            item {
                SettingsSection(title = "Folder Access") {
                    FolderAccessSection()
                }
            }

            // ---- Image creation ----
            // Where pictures come from: BabyDraw on the phone (Android 13+),
            // the ACTIVE backend's image generation, or both (Auto).
            item {
                SettingsSection(title = "Image creation") {
                    baby.bot.app.ui.components.ImageCreationSection()
                }
            }

            // ---- Email Accounts ----
            // Configure SMTP credentials for sending real HTML emails
            // (with images, headers, attachments, branded layouts).
            // Multiple accounts supported; one marked active is the
            // default sender. The model can also override the active
            // account via the send_email tool's account_name arg.
            item {
                SettingsSection(title = "Email Accounts") {
                    baby.bot.app.ui.components.EmailAccountsSection()
                }
            }

            // ---- Baby Assist ----
            // A second backend (the "planner") drafts a plan that the
            // active backend (the "worker") executes. Lets users with
            // multiple loaded models pair a reasoning model with a
            // worker model: e.g. local gpt-oss 120b plans, local
            // qwen 27b executes.
            item {
                SettingsSection(title = "Baby Assist") {
                    SettingsSwitchItem(
                        label = "Use Baby Assist",
                        sublabel = "A second model plans before the active backend works",
                        checked = plannerEnabled,
                        onToggle = { StateManager.setPlannerEnabled(ctx, it) }
                    )
                    SettingsItem(
                        label = "Baby Assist backend",
                        sublabel = plannerBackend?.let { "${it.name} • ${it.modelName}" }
                            ?: "None selected - tap to choose or add one"
                    ) {
                        showPlannerPicker = true
                    }
                    if (plannerEnabled) {
                        SettingsSwitchItem(
                            label = "Baby Assist reviews result",
                            sublabel = "After the worker finishes, the planner takes one more pass to summarize/review (uses more tokens)",
                            checked = plannerReviewMode,
                            onToggle = { StateManager.setPlannerReviewMode(ctx, it) }
                        )
                    }
                }
            }

            // Ollama lifecycle - only relevant if Ollama is active
            if (activeBackend?.type == baby.bot.app.model.BackendType.OLLAMA) {
                item {
                    SettingsSection(title = "Ollama Lifecycle") {
                        SettingsSwitchItem(
                            label = "Unload on model switch",
                            sublabel = "Drop the previous model from VRAM when switching",
                            checked = unloadOnSwitch,
                            onToggle = { OllamaLifecycleManager.setUnloadOnSwitch(ctx, it) }
                        )
                        SettingsSwitchItem(
                            label = "Auto-unload when idle",
                            sublabel = "Free VRAM after inactivity",
                            checked = idleUnload,
                            onToggle = { OllamaLifecycleManager.setIdleUnloadEnabled(ctx, it) }
                        )
                        if (idleUnload) {
                            SettingsItem(
                                label = "Idle timeout",
                                sublabel = "$idleMinutes minutes"
                            ) { showIdleMinutesDialog = true }
                        }
                        SettingsItem(
                            label = "Unload now",
                            sublabel = "Manually free VRAM"
                        ) {
                            scope.launch { OllamaLifecycleManager.unloadNow() }
                        }
                    }
                }
            }

            item {
                SettingsSection(title = "Voice") {
                    SettingsSwitchItem(
                        label = "Speak responses",
                        sublabel = "Read AI replies out loud",
                        checked = ttsEnabled,
                        onToggle = { TtsManager.setEnabled(ctx, !ttsEnabled) }
                    )
                    if (ttsEnabled) {
                        SettingsItem(
                            label = "Voice",
                            sublabel = ttsSelectedVoice?.let { name ->
                                ttsVoices.firstOrNull { it.name == name }?.displayName
                                    ?: "System default"
                            } ?: "System default · Tap to pick"
                        ) { showVoicePicker = true }

                        TtsSliderItem(
                            label = "Speech speed",
                            value = ttsRate,
                            valueLabel = "%.1fx".format(ttsRate),
                            valueRange = 0.5f..2.0f,
                            onChange = { TtsManager.setSpeechRate(ctx, it) }
                        )
                        TtsSliderItem(
                            label = "Pitch",
                            value = ttsPitch,
                            valueLabel = "%.1f".format(ttsPitch),
                            valueRange = 0.5f..2.0f,
                            onChange = { TtsManager.setPitch(ctx, it) }
                        )
                        SettingsItem(
                            label = "Test voice",
                            sublabel = "Tap to hear a sample with current settings"
                        ) {
                            TtsManager.speak("Hi, I'm BabyBot. This is how I sound.")
                        }
                    }
                    // STT controls are deliberately outside the TTS gate -
                    // a user might want speech recognition (mic input) while
                    // keeping voice replies muted, e.g. in a quiet room.
                    SettingsItem(
                        label = "Speech recognition language",
                        sublabel = sttLanguageDisplayName(sttLanguageTag)
                    ) { showSttLanguageDialog = true }
                    SettingsSwitchItem(
                        label = "Always listen",
                        sublabel = "Wake word activation (coming soon)",
                        checked = alwaysListen,
                        onToggle = { StateManager.toggleAlwaysListen(ctx) }
                    )
                }
            }

            item {
                SettingsSection(title = "APIs") {
                    SettingsItem(
                        label = "Tavily",
                        sublabel = when {
                            tavilyKey.isBlank() -> "Not set · Free DuckDuckGo used"
                            !tavilyEnabled -> "Configured (paused) · " + maskKey(tavilyKey)
                            else -> "Configured · " + maskKey(tavilyKey)
                        }
                    ) { showTavilyDialog = true }
                    // Toggle row is only shown when a key exists - nothing
                    // meaningful to switch otherwise, and hiding it keeps
                    // the Settings surface clean for fresh installs.
                    if (tavilyKey.isNotBlank()) {
                        SettingsSwitchItem(
                            label = "Use Tavily",
                            sublabel = if (tavilyEnabled) {
                                "Searches go through Tavily first, DuckDuckGo on failure"
                            } else {
                                "Paused - all searches use DuckDuckGo, quota preserved"
                            },
                            checked = tavilyEnabled,
                            onToggle = { ApiKeysManager.setTavilyEnabled(ctx, it) }
                        )
                    }
                }
            }

            item {
                SettingsSection(title = "Personality") {
                    SettingsItem(
                        label = "App theme",
                        sublabel = baby.bot.app.ui.theme.currentThemeChoice.displayName
                    ) {
                        showThemePicker = true
                    }
                    SettingsSwitchItem(
                        label = "Idle animations",
                        sublabel = "After a stretch of inactivity, BabyBot drifts off into a little scene (rabbit chase, ice cream, beach…)",
                        checked = idleAnimationsEnabled,
                        onToggle = { StateManager.setIdleAnimationsEnabled(ctx, it) }
                    )
                    // Master on/off — flipping this OFF hides the backdrop +
                    // foreground entirely, regardless of which season mode
                    // is selected. Mode is preserved so flipping back ON
                    // returns to the same scenery.
                    val seasonSceneryEnabled by baby.bot.app.managers.SeasonResolver
                        .enabled.collectAsState()
                    SettingsSwitchItem(
                        label = "Season scenery",
                        sublabel = "Show seasonal sky and ground around BabyBot",
                        checked = seasonSceneryEnabled,
                        onToggle = { baby.bot.app.managers.SeasonResolver.setEnabled(ctx, it) }
                    )
                    // Sub-row: the mode picker is only meaningful when the
                    // master toggle is ON. Greys out otherwise so users
                    // understand the relationship.
                    if (seasonSceneryEnabled) {
                        SettingsItem(
                            label = "Which season",
                            sublabel = seasonMode.label
                        ) {
                            showSeasonModeDialog = true
                        }
                        // Holiday events temporarily replace the season scene
                        // around Christmas / Easter / Halloween.
                        SettingsItem(
                            label = "Holidays & events",
                            sublabel = eventMode.label
                        ) {
                            showEventModeDialog = true
                        }
                        SettingsSwitchItem(
                            label = "BabyBot costume",
                            sublabel = "Wear a little hat / bunny ears during a holiday",
                            checked = eventCostumeEnabled,
                            onToggle = { baby.bot.app.managers.EventResolver.setCostumeEnabled(ctx, it) }
                        )
                    }
                    SettingsItem(label = "Bot name", sublabel = "BabyBot") {}
                }
            }

            item {
                SettingsSection(title = "Commands & Actions") {
                    SettingsSwitchItem(
                        label = "Share photo location with model",
                        sublabel = "When ON, photos you attach send their EXIF GPS " +
                            "coordinates and a reverse-geocoded address, to the model, so it can " +
                            "answer 'where was this taken' automatically. When OFF " +
                            "(default), photo location stays on your device — the " +
                            "model only sees the image and any visible text. " +
                            "Maps and search still work for places you ask about " +
                            "explicitly. Recommended OFF for privacy and snappier " +
                            "photo attaches.",
                        checked = reverseGeocodeImages,
                        onToggle = { StateManager.toggleReverseGeocodeImages(ctx) }
                    )
                    SettingsItem(label = "Home location", sublabel = "Not set") {}
                    SettingsItem(label = "Work location", sublabel = "Not set") {}
                    SettingsItem(label = "Preferred browser", sublabel = "Chrome") {}
                    SettingsItem(label = "Preferred maps app", sublabel = "Google Maps") {}
                }
            }

            item {
                SettingsSection(title = "Conversation") {
                    ContextWindowSlider(
                        currentTokens = contextWindowTokens,
                        onChange = { newTokens ->
                            StateManager.setContextWindowTokens(ctx, newTokens)
                        }
                    )
                    // Per-backend output cap. Anthropic only; other clients
                    // have their own conventions (Ollama: num_predict,
                    // Gemini: maxOutputTokens, OpenAI: model defaults).
                    if (activeBackend?.type == baby.bot.app.model.BackendType.ANTHROPIC) {
                        MaxOutputTokensSlider(
                            currentTokens = activeBackend?.maxOutputTokens ?: 0,
                            onChange = { newTokens ->
                                StateManager.setActiveBackendMaxOutputTokens(ctx, newTokens)
                            }
                        )
                    }
                    SettingsItem(
                        label = "Start new conversation",
                        sublabel = "Current stays saved in the drawer",
                    ) {
                        StateManager.newConversation(ctx)
                    }
                }
            }

            item {
                SettingsSection(title = "Display") {
                    SettingsSwitchItem(
                        label = "Keep screen on",
                        sublabel = "Prevents the screen from sleeping while BabyBot is open",
                        checked = keepScreenOn,
                        onToggle = { StateManager.toggleKeepScreenOn(ctx) }
                    )
                    // Dim controls only matter when keep-on is enabled. Hidden
                    // otherwise to reduce clutter and avoid implying the dim
                    // happens regardless of keep-on (it doesn't).
                    if (keepScreenOn) {
                        DimAfterSlider(
                            currentSecs = screenDimAfterSecs,
                            onChange = { StateManager.setScreenDimAfterSecs(ctx, it) }
                        )
                        DimBrightnessSlider(
                            currentPct = screenDimBrightnessPct,
                            onChange = { StateManager.setScreenDimBrightnessPct(ctx, it) }
                        )
                    }
                }
            }

            item {
                SettingsSection(title = "Debug") {
                    SettingsSwitchItem(
                        label = "Show plan execution",
                        sublabel = "Surface the planner's step list in chat as multi-step tasks run. Off by default - the planner is meant as an invisible aid for the model.",
                        checked = showPlanDebug,
                        onToggle = { StateManager.setShowPlanDebug(ctx, !showPlanDebug) }
                    )
                }
            }

            item {
                SettingsSection(title = "About") {
                    SettingsItem(label = "Version", sublabel = "1.0.31") {}
                    SettingsItem(label = "Created by", sublabel = "Robert Nilges") {}
                    SettingsItem(
                        label = "Backend status",
                        sublabel = if (activeBackend != null) "Active" else "Not connected"
                    ) {}
                }
            }
        }
    }

    if (showAddBackend) {
        AddBackendDialog(
            onDismiss = { showAddBackend = false },
            onSave = { backend ->
                StateManager.setActiveBackend(ctx, backend)
                showAddBackend = false
            }
        )
    }

    if (showModelSwitcher && activeBackend != null) {
        ModelSwitcherDialog(
            backend = activeBackend!!,
            onDismiss = { showModelSwitcher = false },
            onPicked = { newModel ->
                StateManager.switchActiveModel(ctx, newModel)
                showModelSwitcher = false
            }
        )
    }

    if (showBackendList) {
        BackendListDialog(
            backends = backends,
            activeId = activeBackend?.id,
            onDismiss = { showBackendList = false },
            onSelect = { b ->
                StateManager.setActiveBackend(ctx, b)
                showBackendList = false
            },
            onDelete = { b ->
                StateManager.deleteBackend(ctx, b.id)
            }
        )
    }

    // Baby Assist picker - same dialog as the active-backend picker
    // but it assigns the chosen backend as the PLANNER instead of
    // making it active. Active backend stays unchanged.
    //
    // The picker now includes a "+ Add new backend" button so users can
    // register a planner backend without polluting the active-worker
    // dropdown. Picked backends still end up in the global list (so they
    // can be reused as worker later if desired); only the activation
    // behavior differs.
    if (showPlannerPicker) {
        BackendListDialog(
            backends = backends,
            activeId = plannerBackend?.id,
            onDismiss = { showPlannerPicker = false },
            onSelect = { b ->
                StateManager.setPlannerBackendId(ctx, b.id)
                showPlannerPicker = false
            },
            onDelete = { b ->
                StateManager.deleteBackend(ctx, b.id)
            },
            onAddNew = {
                // Keep the picker on the stack so the user lands back here
                // after saving the new backend - they'll see it pre-selected.
                showAddBackendForPlanner = true
            }
        )
    }

    // Planner-mode add dialog. Same UI as the main add-backend flow but
    // the resulting backend is registered AS PLANNER (not as worker).
    if (showAddBackendForPlanner) {
        AddBackendDialog(
            onDismiss = { showAddBackendForPlanner = false },
            onSave = { backend ->
                StateManager.addBackendAsPlanner(ctx, backend)
                showAddBackendForPlanner = false
                // Picker stays open underneath; the new backend now shows
                // in the list with the checkmark on it.
            }
        )
    }

    if (showIdleMinutesDialog) {
        IdleMinutesDialog(
            current = idleMinutes,
            onDismiss = { showIdleMinutesDialog = false },
            onSelect = {
                OllamaLifecycleManager.setIdleMinutes(ctx, it)
                showIdleMinutesDialog = false
            }
        )
    }

    if (showVoicePicker) {
        VoicePickerDialog(onDismiss = { showVoicePicker = false })
    }

    if (showThemePicker) {
        ThemePickerDialog(onDismiss = { showThemePicker = false })
    }

    if (showSeasonModeDialog) {
        SeasonModeDialog(
            current = seasonMode,
            onDismiss = { showSeasonModeDialog = false },
            onPick = { mode ->
                baby.bot.app.managers.SeasonResolver.setMode(ctx, mode)
                showSeasonModeDialog = false
            }
        )
    }
    if (showEventModeDialog) {
        EventModeDialog(
            current = eventMode,
            onDismiss = { showEventModeDialog = false },
            onPick = { mode ->
                baby.bot.app.managers.EventResolver.setMode(ctx, mode)
                showEventModeDialog = false
            }
        )
    }

    if (showTavilyDialog) {
        TavilyKeyDialog(
            current = tavilyKey,
            onDismiss = { showTavilyDialog = false },
            onSave = { newKey ->
                ApiKeysManager.setTavilyKey(ctx, newKey)
                showTavilyDialog = false
                // Probe the new key right away so the user knows whether it
                // works - much better than a silent fallback to DDG later.
                if (newKey.isNotBlank()) {
                    scope.launch {
                        val error = ApiKeysManager.validateTavilyKey(newKey)
                        val msg = if (error == null) {
                            "Tavily key works ✓"
                        } else {
                            "Tavily key check failed: $error"
                        }
                        android.widget.Toast.makeText(
                            ctx, msg, android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        )
    }

    if (showSttLanguageDialog) {
        SttLanguageDialog(
            current = sttLanguageTag,
            onDismiss = { showSttLanguageDialog = false },
            onPick = { tag ->
                SttManager.setLanguageTag(ctx, tag)
                showSttLanguageDialog = false
            }
        )
    }

}

// ----- STT language helpers -----

// The languages Android speech recognition reliably supports. BCP-47 tags.
// "" represents "use Android system default", which is what existing users
// have today.
private val sttLanguages: List<Pair<String, String>> = listOf(
    "" to "System default",
    "en-GB" to "English (UK)",
    "en-US" to "English (US)",
    "ro-RO" to "Romanian",
    "it-IT" to "Italian",
    "hu-HU" to "Hungarian",
    "es-ES" to "Spanish (Spain)",
    "es-MX" to "Spanish (Mexico)",
    "fr-FR" to "French",
    "de-DE" to "German",
    "pt-PT" to "Portuguese (Portugal)",
    "pt-BR" to "Portuguese (Brazil)",
    "nl-NL" to "Dutch",
    "pl-PL" to "Polish",
    "ru-RU" to "Russian",
    "tr-TR" to "Turkish",
    "ja-JP" to "Japanese",
    "ko-KR" to "Korean",
    "zh-CN" to "Chinese (Simplified)",
    "zh-TW" to "Chinese (Traditional)",
    "ar-SA" to "Arabic",
    "hi-IN" to "Hindi"
)

private fun sttLanguageDisplayName(tag: String): String {
    if (tag.isBlank()) return "System default (${java.util.Locale.getDefault().displayLanguage})"
    return sttLanguages.firstOrNull { it.first == tag }?.second
        ?: tag  // unknown tag - just show the raw value
}

@Composable
private fun SttLanguageDialog(
    current: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp)
        ) {
            Text(
                "Speech recognition language",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Pick the language you'll speak in. Switching here makes Android's recognizer match your speech against the right phonemes - otherwise non-English speech gets decoded as gibberish.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
            Spacer(Modifier.height(12.dp))

            androidx.compose.foundation.lazy.LazyColumn(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
            ) {
                items(sttLanguages.size) { idx ->
                    val (tag, name) = sttLanguages[idx]
                    val selected = tag == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onPick(tag) }
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        androidx.compose.material3.RadioButton(
                            selected = selected,
                            onClick = { onPick(tag) },
                            colors = androidx.compose.material3.RadioButtonDefaults.colors(
                                selectedColor = BabyBotAccent,
                                unselectedColor = BabyBotSubtext
                            )
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = name,
                                color = BabyBotText,
                                fontSize = 14.sp
                            )
                            if (tag.isNotBlank()) {
                                Text(
                                    text = tag,
                                    color = BabyBotSubtext,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
            }
        }
    }
}

// Mask a key for display: shows first 4 + last 4 chars, asterisks in between.
// e.g. "tvly-1234567890abcdef" -> "tvly...cdef"
private fun maskKey(key: String): String {
    if (key.length <= 8) return "•".repeat(key.length)
    return key.take(4) + "…" + key.takeLast(4)
}

@Composable
private fun TavilyKeyDialog(
    current: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var input by remember { mutableStateOf(current) }

    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp)
        ) {
            Text(
                "Tavily API Key",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Tavily provides high-quality search results designed for AI. " +
                        "Get a free key at tavily.com (1000 searches/month). " +
                        "Without a key, BabyBot falls back to DuckDuckGo.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
            Spacer(Modifier.height(16.dp))

            OutlinedTextField(
                value = input,
                onValueChange = {
                    input = it
                    // Keep the dim idle timer fresh while typing into Settings
                    // text fields. Soft keyboard input doesn't reach the
                    // Activity's dispatchTouchEvent so without this the screen
                    // dims mid-typing (especially noticeable for slow-typed
                    // API keys where the user is checking each character).
                    StateManager.notifyUserActivity()
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("API key", color = BabyBotSubtext) },
                placeholder = { Text("tvly-...", color = BabyBotSubtext.copy(alpha = 0.6f)) },
                singleLine = true,
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    focusedTextColor = BabyBotText,
                    unfocusedTextColor = BabyBotText,
                    focusedBorderColor = BabyBotAccent,
                    unfocusedBorderColor = BabyBotBorder,
                    cursorColor = BabyBotAccent
                )
            )

            Spacer(Modifier.height(20.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                if (current.isNotBlank()) {
                    TextButton(onClick = { onSave("") }) {
                        Text("Clear", color = BabyBotSubtext)
                    }
                    Spacer(Modifier.width(8.dp))
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { onSave(input) }) {
                    Text("Save", color = BabyBotAccent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ModelSwitcherDialog(
    backend: LlmBackend,
    onDismiss: () -> Unit,
    onPicked: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    // Live search filter. Empty string shows all models. Match is
    // case-insensitive substring against the model name. Useful for
    // backends with many models (Anthropic ~10, OpenAI ~50, Ollama
    // local can be 20+ if the user has pulled lots of variants) where
    // scrolling to find "gemma3" or "claude-sonnet-4-7" is annoying.
    var filter by remember { mutableStateOf("") }
    val filteredModels = remember(models, filter) {
        if (filter.isBlank()) models
        else models.filter { it.contains(filter, ignoreCase = true) }
    }

    LaunchedEffect(backend.id) {
        loading = true
        error = null
        val client = ClientFactory.forBackend(backend)
        if (client == null) {
            error = "Provider not supported"
            loading = false
            return@LaunchedEffect
        }
        val result = client.listModels(backend)
        loading = false
        result.fold(
            onSuccess = { models = it },
            onFailure = { error = it.message }
        )
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Change model",
                    color = BabyBotText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        scope.launch {
                            loading = true
                            error = null
                            val r = ClientFactory.forBackend(backend)?.listModels(backend)
                            loading = false
                            r?.fold(
                                onSuccess = { models = it },
                                onFailure = { error = it.message }
                            )
                        }
                    },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Refresh",
                        tint = BabyBotSubtext,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Text(
                "On ${backend.name}",
                color = BabyBotSubtext,
                fontSize = 12.sp
            )

            // Live search filter. Shown only once models have loaded so
            // it doesn't take up space during loading/error states. Local
            // text filter only - no API call - so it's instant for any
            // backend size.
            if (!loading && error == null && models.isNotEmpty()) {
                OutlinedTextField(
                    value = filter,
                    onValueChange = {
                        filter = it
                        StateManager.notifyUserActivity()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(
                            "Search models…",
                            color = BabyBotSubtext.copy(alpha = 0.6f),
                            fontSize = 13.sp
                        )
                    },
                    singleLine = true,
                    trailingIcon = {
                        if (filter.isNotEmpty()) {
                            IconButton(
                                onClick = { filter = "" },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Clear search",
                                    tint = BabyBotSubtext,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    },
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedTextColor = BabyBotText,
                        unfocusedTextColor = BabyBotText,
                        focusedBorderColor = BabyBotAccent,
                        unfocusedBorderColor = BabyBotBorder,
                        cursorColor = BabyBotAccent
                    )
                )
            }

            when {
                loading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            color = BabyBotAccent,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
                error != null -> {
                    Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
                models.isEmpty() -> {
                    Text("No models available", color = BabyBotSubtext, fontSize = 13.sp)
                }
                filteredModels.isEmpty() -> {
                    // We have models but the filter eliminated them all.
                    // Distinct UI message from the "no models from server"
                    // case above so the user knows it's their filter, not
                    // a connection problem.
                    Text(
                        "No models match \"$filter\"",
                        color = BabyBotSubtext,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(BabyBotCard)
                            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                            .verticalScroll(rememberScrollState())
                    ) {
                        filteredModels.forEach { m ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPicked(m) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = m,
                                    color = if (m == backend.modelName) BabyBotAccent else BabyBotText,
                                    fontSize = 14.sp,
                                    fontWeight = if (m == backend.modelName) FontWeight.Medium else FontWeight.Normal,
                                    modifier = Modifier.weight(1f)
                                )
                                if (m == backend.modelName) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = BabyBotAccent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss) {
                    Text("Close", color = BabyBotSubtext)
                }
            }
        }
    }
}

@Composable
private fun BackendListDialog(
    backends: List<LlmBackend>,
    activeId: String?,
    onDismiss: () -> Unit,
    onSelect: (LlmBackend) -> Unit,
    onDelete: (LlmBackend) -> Unit,
    onAddNew: (() -> Unit)? = null
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "Saved backends",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(BabyBotCard)
                    .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                    .verticalScroll(rememberScrollState())
            ) {
                // Optional "+ Add new backend" row at the top of the list.
                // Shown only when the caller wires up onAddNew (e.g. the
                // Baby Assist picker, so users can register a planner
                // backend without it being auto-activated as worker).
                if (onAddNew != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onAddNew() }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = null,
                            tint = BabyBotAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "Add new backend",
                            color = BabyBotAccent,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    if (backends.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(BabyBotBorder)
                        )
                    }
                }
                backends.forEach { b ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(b) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = b.name,
                                    color = if (b.id == activeId) BabyBotAccent else BabyBotText,
                                    fontSize = 14.sp,
                                    fontWeight = if (b.id == activeId) FontWeight.Medium else FontWeight.Normal
                                )
                                if (b.id == activeId) {
                                    Spacer(Modifier.width(6.dp))
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = BabyBotAccent,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                            Text(
                                text = "${b.type.displayName} • ${b.modelName}",
                                color = BabyBotSubtext,
                                fontSize = 11.sp
                            )
                        }
                        IconButton(
                            onClick = { onDelete(b) },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Delete",
                                tint = BabyBotSubtext,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss) {
                    Text("Close", color = BabyBotSubtext)
                }
            }
        }
    }
}

@Composable
private fun IdleMinutesDialog(
    current: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit
) {
    val options = listOf(1, 2, 5, 10, 15, 30, 60)
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(vertical = 12.dp)
        ) {
            Text(
                "Idle timeout",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
            )
            options.forEach { mins ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(mins) }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "$mins minute${if (mins != 1) "s" else ""}",
                        color = if (mins == current) BabyBotAccent else BabyBotText,
                        fontSize = 15.sp,
                        modifier = Modifier.weight(1f)
                    )
                    if (mins == current) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            tint = BabyBotAccent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column {
        Text(
            text = title.uppercase(),
            color = BabyBotAccent,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.5.sp,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp, top = 8.dp)
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(BabyBotSurface),
            content = content
        )
    }
}

@Composable
fun SettingsItem(
    label: String,
    sublabel: String,
    isDestructive: Boolean = false,
    onClick: () -> Unit
) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(0.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                text = label,
                color = if (isDestructive) MaterialTheme.colorScheme.error else BabyBotText,
                fontSize = 15.sp
            )
            Text(
                text = sublabel,
                color = BabyBotSubtext,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

@Composable
fun SettingsSwitchItem(
    label: String,
    sublabel: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, color = BabyBotText, fontSize = 15.sp)
            Text(text = sublabel, color = BabyBotSubtext, fontSize = 12.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = BabyBotBlack,
                checkedTrackColor = BabyBotAccent
            )
        )
    }
}

/**
 * A row with a label, current value indicator, and horizontal slider.
 */
@Composable
private fun TtsSliderItem(
    label: String,
    value: Float,
    valueLabel: String,
    valueRange: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                color = BabyBotText,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = valueLabel,
                color = BabyBotAccent,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = BabyBotAccent,
                activeTrackColor = BabyBotAccent,
                inactiveTrackColor = BabyBotBorder
            )
        )
    }
}

/**
 * Context window slider that snaps to the standard sizes local LLMs ship
 * with. Stored as Int via slider step positions so the user can't pick a
 * non-power-of-2 value that wastes memory. Higher = more conversation
 * history retained, but more RAM and slower inference.
 *
 * Snap points: 2k, 4k, 8k, 16k, 32k, 64k, 128k, 256k. The 64k+ tail is
 * only useful for big-context models (Llama 4, GLM 4.7, Qwen long-context)
 * and will OOM most phones - we show the slider option and let the user
 * decide whether their device + model can handle it.
 */
@Composable
private fun ContextWindowSlider(
    currentTokens: Int,
    onChange: (Int) -> Unit
) {
    val snapPoints = remember { listOf(2048, 4096, 8192, 16384, 32768, 68000, 128000, 256000) }
    // Find the closest snap point to the current value (graceful for migrated
    // values that might be off-grid).
    val currentIndex = remember(currentTokens) {
        snapPoints.indexOfFirst { it >= currentTokens }
            .takeIf { it >= 0 } ?: snapPoints.lastIndex
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Context window",
                    color = BabyBotText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "Higher = more memory of the chat, but slower",
                    color = BabyBotSubtext,
                    fontSize = 12.sp
                )
            }
            Text(
                text = formatTokens(snapPoints[currentIndex]),
                color = BabyBotAccent,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Slider(
            value = currentIndex.toFloat(),
            onValueChange = { newPos ->
                val idx = newPos.toInt().coerceIn(0, snapPoints.lastIndex)
                onChange(snapPoints[idx])
            },
            valueRange = 0f..snapPoints.lastIndex.toFloat(),
            steps = snapPoints.size - 2,  // steps BETWEEN endpoints
            colors = SliderDefaults.colors(
                thumbColor = BabyBotAccent,
                activeTrackColor = BabyBotAccent,
                inactiveTrackColor = BabyBotBorder
            )
        )
    }
}

private fun formatTokens(t: Int): String = when (t) {
    // Explicit labels for known snap points so users see canonical values
    // regardless of whether the stored number is 1024-base (powers of 2
    // from earlier versions) or 1000-base (newer snap points).
    2048 -> "2k tokens"
    4096 -> "4k tokens"
    8192 -> "8k tokens"
    16384 -> "16k tokens"
    32768 -> "32k tokens"
    68000 -> "68k tokens"
    128000 -> "128k tokens"
    256000 -> "256k tokens"
    else -> if (t >= 1000) "${(t + 500) / 1000}k tokens" else "$t tokens"
}

/**
 * Per-backend max-output-tokens slider. Caps the max_tokens field sent
 * to the LLM provider. Used today only by AnthropicClient (which
 * requires max_tokens on every request); other clients have their own
 * conventions and ignore this value.
 *
 * Snap points span 1k to 200k. Newer Claude models cap at 64k output;
 * we go higher to leave room for whatever Anthropic ships next without
 * a UI update. A value of 0 means "use the client's safe default
 * (16k)" - shown as such in the slider label.
 */
@Composable
private fun MaxOutputTokensSlider(
    currentTokens: Int,
    onChange: (Int) -> Unit
) {
    val snapPoints = remember {
        listOf(2048, 4096, 8192, 16384, 32768, 68000, 128000, 200000)
    }
    // 0 = "not configured, use default". Map to 16k snap so the slider
    // position matches what the user would actually get.
    val effectiveTokens = if (currentTokens == 0) 16384 else currentTokens
    val currentIndex = remember(effectiveTokens) {
        snapPoints.indexOfFirst { it >= effectiveTokens }
            .takeIf { it >= 0 } ?: snapPoints.lastIndex
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Max output tokens",
                    color = BabyBotText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = if (currentTokens == 0)
                        "Cap on each reply (Anthropic only). Default 16k."
                    else
                        "Cap on each reply (Anthropic only).",
                    color = BabyBotSubtext,
                    fontSize = 12.sp
                )
            }
            Text(
                text = formatTokens(snapPoints[currentIndex]),
                color = BabyBotAccent,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Slider(
            value = currentIndex.toFloat(),
            onValueChange = { newPos ->
                val idx = newPos.toInt().coerceIn(0, snapPoints.lastIndex)
                onChange(snapPoints[idx])
            },
            valueRange = 0f..snapPoints.lastIndex.toFloat(),
            steps = snapPoints.size - 2,
            colors = SliderDefaults.colors(
                thumbColor = BabyBotAccent,
                activeTrackColor = BabyBotAccent,
                inactiveTrackColor = BabyBotBorder
            )
        )
    }
}

/**
 * Idle-timeout slider for screen dimming. Snaps to durations that make sense
 * in practice: 10s/30s/1min/2min/5min/10min/30min. Stored as raw seconds in
 * StateManager so the dim controller (in MainActivity) can compare against
 * a millisecond timestamp directly.
 */
@Composable
private fun DimAfterSlider(
    currentSecs: Int,
    onChange: (Int) -> Unit
) {
    val snapPoints = remember { listOf(10, 30, 60, 120, 300, 600, 1800) }
    val currentIndex = remember(currentSecs) {
        // Find the snap point closest to (or matching) the persisted value.
        // indexOfFirst gives the first >= match; if persisted is bigger than
        // any snap, fall back to the last snap.
        snapPoints.indexOfFirst { it >= currentSecs }
            .takeIf { it >= 0 } ?: snapPoints.lastIndex
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Dim after",
                    color = BabyBotText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "Reduces brightness when idle (OLED burn-in protection)",
                    color = BabyBotSubtext,
                    fontSize = 12.sp
                )
            }
            Text(
                text = formatDimDuration(snapPoints[currentIndex]),
                color = BabyBotAccent,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Slider(
            value = currentIndex.toFloat(),
            onValueChange = { newPos ->
                val idx = newPos.toInt().coerceIn(0, snapPoints.lastIndex)
                onChange(snapPoints[idx])
            },
            valueRange = 0f..snapPoints.lastIndex.toFloat(),
            steps = snapPoints.size - 2,
            colors = SliderDefaults.colors(
                thumbColor = BabyBotAccent,
                activeTrackColor = BabyBotAccent,
                inactiveTrackColor = BabyBotBorder
            )
        )
    }
}

/**
 * Brightness slider for the dim state. Snap points: 1/5/10/25/50%. Lower is
 * safer for OLED panels but harder to read; 5% is a sane default for ambient
 * use without strain.
 */
@Composable
private fun DimBrightnessSlider(
    currentPct: Int,
    onChange: (Int) -> Unit
) {
    val snapPoints = remember { listOf(1, 5, 10, 25, 50) }
    val currentIndex = remember(currentPct) {
        snapPoints.indexOfFirst { it >= currentPct }
            .takeIf { it >= 0 } ?: snapPoints.lastIndex
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Dim brightness",
                    color = BabyBotText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "How dim to go when idle (lower = safer for OLED)",
                    color = BabyBotSubtext,
                    fontSize = 12.sp
                )
            }
            Text(
                text = "${snapPoints[currentIndex]}%",
                color = BabyBotAccent,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Slider(
            value = currentIndex.toFloat(),
            onValueChange = { newPos ->
                val idx = newPos.toInt().coerceIn(0, snapPoints.lastIndex)
                onChange(snapPoints[idx])
            },
            valueRange = 0f..snapPoints.lastIndex.toFloat(),
            steps = snapPoints.size - 2,
            colors = SliderDefaults.colors(
                thumbColor = BabyBotAccent,
                activeTrackColor = BabyBotAccent,
                inactiveTrackColor = BabyBotBorder
            )
        )
    }
}

private fun formatDimDuration(secs: Int): String = when {
    secs < 60 -> "${secs}s"
    secs == 60 -> "1 min"
    secs < 3600 -> "${secs / 60} min"
    else -> "${secs / 3600}h"
}
/**
 * Theme picker dialog. Shows curated [THEME_PRESETS] as a 4-column grid
 * of swatches, plus a "Custom..." row that opens a 2D colour wheel for
 * arbitrary user-chosen accents.
 */
@Composable
private fun ThemePickerDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val current = baby.bot.app.ui.theme.currentThemeChoice
    var showCustomPicker by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(BabyBotSurface)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(12.dp))
                .padding(16.dp)
        ) {
            Text(
                "App theme",
                color = BabyBotText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Pick a colour for accents throughout the app.",
                color = BabyBotSubtext,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(16.dp))

            // 4-column grid of preset swatches
            val presets = baby.bot.app.ui.theme.THEME_PRESETS
            presets.chunked(4).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    row.forEach { choice ->
                        val isActive = choice.isPreset == current.isPreset &&
                            choice.accent.toArgb() == current.accent.toArgb()
                        SwatchTile(
                            choice = choice,
                            active = isActive,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                baby.bot.app.ui.theme.setThemeChoice(ctx, choice)
                                onDismiss()
                            }
                        )
                    }
                    repeat(4 - row.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            Spacer(Modifier.height(4.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { showCustomPicker = true }
                    .padding(vertical = 10.dp, horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (!current.isPreset) current.accent
                            else Color(0xFF555555)
                        )
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    "Custom…",
                    color = BabyBotText,
                    fontSize = 14.sp,
                    modifier = Modifier.weight(1f)
                )
                if (!current.isPreset) {
                    Icon(
                        Icons.Default.Check,
                        contentDescription = "Custom theme active",
                        tint = BabyBotAccent,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Close", color = BabyBotSubtext)
                }
            }
        }
    }

    if (showCustomPicker) {
        CustomColorDialog(
            initialColor = current.accent,
            onDismiss = { showCustomPicker = false },
            onApply = { picked ->
                baby.bot.app.ui.theme.setThemeChoice(
                    ctx,
                    baby.bot.app.ui.theme.customChoice(picked)
                )
                showCustomPicker = false
                onDismiss()
            }
        )
    }
}

/** Single preset tile: coloured circle with display name. Ringed when [active]. */
@Composable
private fun SwatchTile(
    choice: baby.bot.app.ui.theme.ThemeChoice,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(choice.accent)
                .then(
                    if (active) Modifier.border(
                        2.dp,
                        BabyBotText,
                        RoundedCornerShape(18.dp)
                    ) else Modifier
                )
        )
        Spacer(Modifier.height(4.dp))
        Text(
            choice.displayName,
            color = if (active) BabyBotText else BabyBotSubtext,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
        )
    }
}

/**
 * Custom colour picker dialog. Uses a 2D hue/saturation wheel plus a
 * separate value (brightness) slider, mirroring the standard colour-
 * picker UX. Hex input is editable too for users who know the code
 * they want.
 *
 * Touch on the wheel sets H (angle around centre) and S (distance from
 * centre, 0=white at centre, 1=fully saturated at edge). Drag on the
 * slider sets V (0=black, 1=full brightness).
 *
 * Brightness warning fires when perceived brightness drops below 0.25 -
 * those colours are very hard to read on the dark background.
 */
@Composable
private fun CustomColorDialog(
    initialColor: Color,
    onDismiss: () -> Unit,
    onApply: (Color) -> Unit
) {
    // Track HSV separately so the controls feel natural and we don't
    // lose information at saturation/value extremes (e.g. pure white
    // can't recover its hue from RGB alone).
    val initialHsv = remember(initialColor) {
        val r = (initialColor.red * 255).toInt()
        val g = (initialColor.green * 255).toInt()
        val b = (initialColor.blue * 255).toInt()
        FloatArray(3).also { android.graphics.Color.RGBToHSV(r, g, b, it) }
    }
    var hue by remember { mutableStateOf(initialHsv[0]) }      // 0..360
    var sat by remember { mutableStateOf(initialHsv[1]) }      // 0..1
    var value by remember { mutableStateOf(initialHsv[2]) }    // 0..1

    val pickedColor = remember(hue, sat, value) {
        Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, sat, value)))
    }
    // Pure-hue colour at (H, S, 1.0) - used for the value slider's
    // gradient max so the slider always shows the user's currently-
    // selected hue, not a random fixed colour.
    val pureColor = remember(hue, sat) {
        Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, sat, 1f)))
    }

    val brightness = baby.bot.app.ui.theme.perceivedBrightness(pickedColor)
    val tooDark = brightness < 0.25f

    var hexInput by remember { mutableStateOf("") }
    // Sync hex display with current HSV. Run as a side-effect so user
    // typing into the field doesn't fight with this updater.
    LaunchedEffect(hue, sat, value) {
        val argb = android.graphics.Color.HSVToColor(floatArrayOf(hue, sat, value))
        hexInput = "%06X".format(argb and 0xFFFFFF)
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(BabyBotSurface)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(12.dp))
                .padding(16.dp)
        ) {
            Text(
                "Custom colour",
                color = BabyBotText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(12.dp))

            // The wheel itself. Centred, 220dp diameter.
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                ColorWheel(
                    hue = hue,
                    saturation = sat,
                    value = value,
                    onChange = { newHue, newSat ->
                        hue = newHue
                        sat = newSat
                    },
                    modifier = Modifier.size(220.dp)
                )
            }

            Spacer(Modifier.height(12.dp))

            // Value (brightness) slider. Black at left, pure colour at right.
            ValueSlider(
                value = value,
                trackEndColor = pureColor,
                onChange = { value = it }
            )

            Spacer(Modifier.height(12.dp))

            // Live preview swatch + hex input row
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(pickedColor)
                        .border(1.dp, BabyBotBorder, RoundedCornerShape(8.dp))
                )
                BasicTextField(
                    value = hexInput,
                    onValueChange = { typed ->
                        val cleaned = typed.uppercase()
                            .filter { it in '0'..'9' || it in 'A'..'F' }
                            .take(6)
                        hexInput = cleaned
                        if (cleaned.length == 6) {
                            try {
                                val argb = (0xFF000000.toInt()) or cleaned.toInt(16)
                                val hsv = FloatArray(3)
                                android.graphics.Color.colorToHSV(argb, hsv)
                                hue = hsv[0]
                                sat = hsv[1]
                                value = hsv[2]
                            } catch (_: Exception) { /* invalid */ }
                        }
                    },
                    singleLine = true,
                    textStyle = TextStyle(
                        color = BabyBotText,
                        fontSize = 16.sp,
                        fontFamily = FontFamily.Monospace
                    ),
                    cursorBrush = SolidColor(BabyBotAccent),
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(BabyBotBlack)
                        .border(1.dp, BabyBotBorder, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    decorationBox = { inner ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "#",
                                color = BabyBotSubtext,
                                fontSize = 16.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            Spacer(Modifier.width(4.dp))
                            inner()
                        }
                    }
                )
            }

            if (tooDark) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "⚠ This colour may be hard to read on the dark " +
                        "background. Try increasing brightness.",
                    color = BabyBotSubtext,
                    fontSize = 11.sp
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { onApply(pickedColor) },
                    colors = ButtonDefaults.buttonColors(containerColor = BabyBotAccent)
                ) {
                    Text("Apply", color = BabyBotBlack)
                }
            }
        }
    }
}

/**
 * 2D HSV colour wheel. Renders by layering:
 *   1. Sweep gradient through the rainbow (hue varies with angle)
 *   2. Radial gradient from white centre to transparent edge (saturation
 *      grows outward; centre always white regardless of hue)
 *   3. Black overlay with alpha = (1 - value), darkens the whole disc
 *      proportional to selected brightness
 *
 * Touch handling: tap or drag converts pointer position to polar coords
 * around the centre. Outside the wheel radius, saturation clamps to 1.0
 * (so dragging past the edge still works smoothly).
 *
 * Pointer indicator: small white-ringed dot drawn over the wheel at the
 * current (hue, saturation) position.
 */
@Composable
private fun ColorWheel(
    hue: Float,
    saturation: Float,
    @Suppress("UNUSED_PARAMETER") value: Float,
    onChange: (newHue: Float, newSat: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    // Sweep gradient: 7 stops covering the full hue range, last stop
    // wraps back to red so the seam at angle=0 is invisible.
    val sweepColors = remember {
        listOf(
            Color(0xFFFF0000), Color(0xFFFFFF00), Color(0xFF00FF00),
            Color(0xFF00FFFF), Color(0xFF0000FF), Color(0xFFFF00FF),
            Color(0xFFFF0000)
        )
    }

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val (h, s) = offsetToHueSat(offset, size.width.toFloat(), size.height.toFloat())
                    onChange(h, s)
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    val (h, s) = offsetToHueSat(change.position, size.width.toFloat(), size.height.toFloat())
                    onChange(h, s)
                }
            }
    ) {
        val radius = size.minDimension / 2f
        val centre = Offset(size.width / 2f, size.height / 2f)

        // Layer 1: hue sweep
        drawCircle(
            brush = Brush.sweepGradient(sweepColors, center = centre),
            radius = radius,
            center = centre
        )

        // Layer 2: saturation radial fade (white centre -> transparent edge)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color.White, Color.Transparent),
                center = centre,
                radius = radius
            ),
            radius = radius,
            center = centre
        )

        // Border for crisp edge
        drawCircle(
            color = BabyBotBorder,
            radius = radius,
            center = centre,
            style = Stroke(width = 1.dp.toPx())
        )

        // Pointer at current (hue, saturation). Convert hue (0..360)
        // back to angle in radians (0 = right, going clockwise like a
        // standard sweep).
        val angleRad = (hue.toDouble() * Math.PI / 180.0).toFloat()
        val pointerR = radius * saturation
        val px = centre.x + pointerR * kotlin.math.cos(angleRad)
        val py = centre.y + pointerR * kotlin.math.sin(angleRad)
        // White ring + small black dot inside, so the indicator stays
        // visible regardless of underlying colour.
        drawCircle(
            color = Color.White,
            radius = 8.dp.toPx(),
            center = Offset(px, py),
            style = Stroke(width = 2.dp.toPx())
        )
        drawCircle(
            color = Color.Black.copy(alpha = 0.4f),
            radius = 3.dp.toPx(),
            center = Offset(px, py)
        )
    }
}

/**
 * Convert a pointer offset (in canvas pixel space) to (hue, saturation).
 * Uses polar coords around canvas centre. Saturation is clamped to 0..1
 * so dragging outside the wheel still produces sensible values.
 */
private fun offsetToHueSat(
    offset: Offset,
    canvasWidth: Float,
    canvasHeight: Float
): Pair<Float, Float> {
    val cx = canvasWidth / 2f
    val cy = canvasHeight / 2f
    val radius = kotlin.math.min(canvasWidth, canvasHeight) / 2f
    val dx = offset.x - cx
    val dy = offset.y - cy
    val distance = kotlin.math.sqrt(dx * dx + dy * dy)
    val sat = (distance / radius).coerceIn(0f, 1f)
    // atan2 returns -PI..PI; convert to 0..360 with 0 = east (right),
    // increasing clockwise (since canvas Y grows downward, the math
    // direction is naturally clockwise).
    val angleRad = kotlin.math.atan2(dy, dx)
    val angleDeg = (angleRad * 180f / Math.PI.toFloat() + 360f) % 360f
    return angleDeg to sat
}

/**
 * Horizontal value/brightness slider. Draws a gradient from black at the
 * left edge to [trackEndColor] at the right edge, with a draggable dot
 * at the current value position.
 */
@Composable
private fun ValueSlider(
    value: Float,
    trackEndColor: Color,
    onChange: (Float) -> Unit
) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val v = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                    onChange(v)
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    val v = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                    onChange(v)
                }
            }
    ) {
        val trackHeight = 16.dp.toPx()
        val cornerR = trackHeight / 2f
        val trackTop = (size.height - trackHeight) / 2f

        // Track gradient
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Black, trackEndColor)
            ),
            topLeft = Offset(0f, trackTop),
            size = androidx.compose.ui.geometry.Size(size.width, trackHeight),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerR, cornerR)
        )
        // Track outline
        drawRoundRect(
            color = BabyBotBorder,
            topLeft = Offset(0f, trackTop),
            size = androidx.compose.ui.geometry.Size(size.width, trackHeight),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerR, cornerR),
            style = Stroke(width = 1.dp.toPx())
        )

        // Pointer dot - white ring with track-coloured fill
        val px = size.width * value
        val py = size.height / 2f
        drawCircle(
            color = Color.White,
            radius = 10.dp.toPx(),
            center = Offset(px, py),
            style = Stroke(width = 2.dp.toPx())
        )
        drawCircle(
            color = Color.Black.copy(alpha = 0.4f),
            radius = 4.dp.toPx(),
            center = Offset(px, py)
        )
    }
}
@Composable
private fun SeasonModeDialog(
    current: baby.bot.app.model.SeasonMode,
    onDismiss: () -> Unit,
    onPick: (baby.bot.app.model.SeasonMode) -> Unit
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp)
        ) {
            // Header stays pinned at the top so users always know what
            // dialog they're in even when scrolling.
            Text(
                "Season scenery",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Pick how BabyBot decides what season to show. Auto uses your phone's location to figure out which hemisphere you're in — no prompt, just a cached fix.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
            Spacer(Modifier.height(12.dp))

            // Scrollable options list - weight(1f) means it takes all the
            // space between the header above and the Close button below,
            // and verticalScroll lets users reach options that overflow
            // (the bug we just fixed: in landscape with limited vertical
            // space, options past the visible area were unreachable).
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                baby.bot.app.model.SeasonMode.values().forEach { mode ->
                    val selected = mode == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onPick(mode) }
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = { onPick(mode) },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = BabyBotAccent,
                                unselectedColor = BabyBotSubtext
                            )
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = mode.label,
                            color = BabyBotText,
                            fontSize = 14.sp
                        )
                    }
                }
            }

            // Close button stays pinned at the bottom - always reachable
            // regardless of how many options exist.
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text("Close", color = BabyBotSubtext)
                }
            }
        }
    }
}

@Composable
private fun EventModeDialog(
    current: baby.bot.app.model.EventMode,
    onDismiss: () -> Unit,
    onPick: (baby.bot.app.model.EventMode) -> Unit
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp)
        ) {
            // Header pinned at top - same pattern as SeasonModeDialog.
            Text(
                "Holidays & events",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Auto shows a festive scene for a few days around Christmas, Easter and Halloween — it takes over the season scene while it's on. Or pin one, or turn events off to always keep the season.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
            Spacer(Modifier.height(12.dp))

            // Scrollable options - this is the list that grew from a few
            // entries to many (Auto, Off, Christmas, Easter, Halloween,
            // New Year and counting). Without verticalScroll the bottom
            // entries were unreachable in landscape.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                baby.bot.app.model.EventMode.values().forEach { mode ->
                    val selected = mode == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onPick(mode) }
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = { onPick(mode) },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = BabyBotAccent,
                                unselectedColor = BabyBotSubtext
                            )
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(text = mode.label, color = BabyBotText, fontSize = 14.sp)
                    }
                }
            }

            // Close button pinned at bottom.
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text("Close", color = BabyBotSubtext)
                }
            }
        }
    }
}

/**
 * Settings row for the persisted SAF grant on Download/BabyBot.
 * Shows live status, launches the system folder picker (pre-aimed at
 * the right folder), and offers revoke. The grant is remembered by the
 * system across reboots - this is a one-time action, never re-asked.
 */
@androidx.compose.runtime.Composable
private fun FolderAccessSection() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var granted by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(
            baby.bot.app.utils.SafFolderManager.isGranted(ctx)
        )
    }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            baby.bot.app.utils.SafFolderManager.persistGrant(ctx, uri)
            granted = baby.bot.app.utils.SafFolderManager.isGranted(ctx)
        }
    }

    androidx.compose.foundation.layout.Column(
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
    ) {
        androidx.compose.material3.Text(
            text = if (granted) {
                "Granted - BabyBot can see every file in its Downloads/BabyBot folder, including files you copy there from a PC or file manager."
            } else {
                "Not granted - BabyBot can only see files it created itself. Files you place in Downloads/BabyBot manually stay invisible. Grant access once and it's remembered permanently."
            },
            color = baby.bot.app.ui.theme.BabyBotSubtext,
            fontSize = 13.sp
        )
        androidx.compose.foundation.layout.Row(
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
        ) {
            androidx.compose.material3.Button(
                onClick = { picker.launch(baby.bot.app.utils.SafFolderManager.pickerInitialUri()) },
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = baby.bot.app.ui.theme.BabyBotAccent,
                    contentColor = baby.bot.app.ui.theme.BabyBotBlack
                )
            ) {
                androidx.compose.material3.Text(if (granted) "Change folder" else "Grant access")
            }
            if (granted) {
                androidx.compose.material3.OutlinedButton(
                    onClick = {
                        baby.bot.app.utils.SafFolderManager.releaseGrant(ctx)
                        granted = false
                    }
                ) {
                    androidx.compose.material3.Text(
                        "Revoke",
                        color = baby.bot.app.ui.theme.BabyBotSubtext
                    )
                }
            }
        }

    }
}

