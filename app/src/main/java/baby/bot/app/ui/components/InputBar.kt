package baby.bot.app.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.managers.ModelCapabilities
import baby.bot.app.managers.StateManager
import baby.bot.app.model.BabyBotState
import baby.bot.app.ui.theme.*
import baby.bot.app.model.AttachedFile
import baby.bot.app.utils.ClipboardImageHelper
import baby.bot.app.utils.EditorBridge
import baby.bot.app.utils.FileAttachmentHelper
import baby.bot.app.utils.ImageUtils
import baby.bot.app.utils.LocationHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun InputBar(
    botState: BabyBotState,
    alwaysListen: Boolean,
    attachedImages: List<String>,
    attachedFiles: List<AttachedFile>,
    onAddImage: (String) -> Unit,
    /**
     * Optional companion to [onAddImage] that delivers EXIF metadata
     * extracted from the source URI BEFORE the base64-JPEG conversion
     * strips it. Called once per added image, in the same order as
     * [onAddImage] - so the receiver can build a list parallel to its
     * images-list-by-index.
     *
     * Defaults to a no-op so callers that surface images without
     * metadata (clipboard paste, screenshot suggestions) don't need to
     * supply this - those sources don't have useful EXIF anyway.
     */
    onAddImageMetadata: (baby.bot.app.model.PhotoMetadata?) -> Unit = {},
    /**
     * Optional companion to [onAddImage] / [onAddImageMetadata] that delivers
     * the ML Kit decomposition results (visible text + content labels)
     * extracted from the source URI. Called once per added image, in the
     * same order as [onAddImage], so the receiver can build a list parallel
     * to its images-list-by-index.
     *
     * Defaults to a no-op so callers that surface images without
     * decomposition (clipboard paste, screenshot suggestions) don't need to
     * supply this - decomposition for those paths can be added later if
     * needed but isn't critical for the primary use cases.
     */
    onAddImageClues: (baby.bot.app.model.PhotoClues?) -> Unit = {},
    /**
     * Optional companion that delivers the full [baby.bot.app.signals.InterrogationResult]
     * for an attached image. The interrogator runs ALL signals (EXIF, OCR,
     * labels, object detection) in parallel and packages them into one
     * unified result - the metadata+clues callbacks above receive the
     * backwards-compat-extracted PhotoMetadata + PhotoClues derived from
     * the same interrogation, so the work runs ONCE not twice.
     *
     * Same no-op default as the other extraction callbacks for paths
     * that skip interrogation (clipboard paste, screenshot suggestions).
     */
    onAddImageInterrogation: (baby.bot.app.signals.InterrogationResult?) -> Unit = {},
    onRemoveImage: (Int) -> Unit,
    onAddFile: (AttachedFile) -> Unit,
    onRemoveFile: (Int) -> Unit,
    onSend: (String, List<String>, List<AttachedFile>) -> Unit,
    onMicTap: () -> Unit,
    onMicHoldStart: () -> Unit = onMicTap,
    onMicHoldEnd: () -> Unit = {},
    onStop: () -> Unit = {},
    onHistoryToggle: () -> Unit,
    onAlwaysListenToggle: () -> Unit,
    onShowError: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // State-based TextFieldState (Compose 1.7+) instead of String, so the
    // Modifier.contentReceiver below correctly propagates its accepted MIME
    // types into EditorInfo.contentMimeTypes - the legacy value-based
    // BasicTextField didn\'t feed that hint to the IME (verified
    // 2026-06-13: contentReceiver compiled fine but Gboard never showed
    // the image-suggest chip in BabyBot while showing it in every
    // other text field on the device). All readers/writers below use
    // .text (CharSequence read) / .edit { } (mutation).
    val textInput = rememberTextFieldState()
    val isListening = botState == BabyBotState.LISTENING

    val activeBackend by StateManager.activeBackend.collectAsState()
    val visionSupported = activeBackend?.let { ModelCapabilities.supportsVision(it) } ?: false

    // Staged code snippet from FileEditorActivity. Set when the user taps
    // "Ask BabyBot about this" inside the editor; cleared either when the
    // user dismisses the chip below, or when ModelManager consumes it on
    // send. The bridge is process-global so the editor (a different
    // activity) can set it before launching MainActivity.
    val stagedSnippet by EditorBridge.pending.collectAsState()

    // Image picker. Uses the Android Photo Picker (PickMultipleVisualMedia)
    // which is multi-select, native on Android 13+, and polyfilled on older
    // versions. GPS EXIF recovery is handled by PhotoMetadataExtractor which
    // reads base EXIF from the picker URI and recovers GPS separately via
    // MediaStore.setRequireOriginal() on a converted MediaStore URI.
    val pickImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 10)
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                // Process sequentially in the background to avoid spawning
                // 10 parallel decode jobs that fight over IO. onAddImage
                // is called once per success, in pick order.
                withContext(Dispatchers.IO) {
                    // Fetch the device's current location ONCE for this
                    // pick batch. LocationHelper uses a cached fix where
                    // possible, so even calling it per-image would mostly
                    // be free - but doing it once is cleaner and produces
                    // identical results across all images in the same
                    // batch (they were all attached at the same moment).
                    // Null if no location permission, services off, or
                    // no fix available - in which case we still surface
                    // EXIF + clues, just without the device-location row.
                    // Device location fetched once at the start of the
                    // batch. Gated on the same "Share photo location"
                    // toggle as photo EXIF GPS - when the user has opted
                    // out of photo location entirely, we don't ask
                    // LocationHelper at all. This was a regression: when
                    // we previously gated only photo GPS, the model still
                    // received the device's current location and used
                    // THAT as the photo's location, which is exactly the
                    // confusion we saw ("model says photo was in
                    // Oxford when actually it's from Japan / etc").
                    // Single coherent toggle now: when OFF, ZERO location
                    // data flows to the model.
                    val deviceLoc = if (
                        baby.bot.app.managers.StateManager
                            .reverseGeocodeImages.value
                    ) {
                        try {
                            LocationHelper.getCurrent(ctx)
                        } catch (_: Exception) { null }
                    } else null

                    uris.forEach { uri ->
                        // NEW signal-based extraction. Single call to the
                        // interrogator runs OCR + labels + EXIF + object
                        // detection in parallel and produces one unified
                        // InterrogationResult. The backwards-compat
                        // extractors then derive PhotoMetadata + PhotoClues
                        // from the same result so legacy fields stay
                        // populated for tools that consume them directly.
                        val interrogation = baby.bot.app.signals.ImageInterrogator
                            .interrogate(ctx, uri)
                        val baseMetadata = interrogation.toPhotoMetadata()
                        val metadata = mergeDeviceLocation(baseMetadata, deviceLoc)
                        val clues = interrogation.toPhotoClues()
                        val b64 = ImageUtils.uriToBase64Jpeg(ctx, uri)
                        if (b64 != null) {
                            withContext(Dispatchers.Main) {
                                onAddImage(b64)
                                onAddImageMetadata(metadata)
                                onAddImageClues(clues)
                                onAddImageInterrogation(interrogation)
                            }
                        }
                    }
                }
            }
        }
    }

    // Camera capture. We create a temp file in cache and hand its FileProvider
    // URI to the system camera via TakePicture. On success the file has the
    // full-resolution photo which we then down-scale + base64 via ImageUtils.
    //
    // CRITICAL: stored as a String via rememberSaveable, NOT a Uri via plain
    // remember. Reason: when the camera intent fires, Samsung's One UI
    // aggressively backgrounds BabyBot to free RAM for the camera app -
    // observed as silent process death (no exception, no crash log) with the
    // photo arriving after BabyBot has been recreated. rememberSaveable
    // survives process death by serializing into Activity savedInstanceState;
    // Uri isn't directly Parcelable in a way Compose's saver handles, so we
    // round-trip as String. (2026-06-12: documented + tested fix.)
    var pendingCameraUriStr by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUriStr?.let { android.net.Uri.parse(it) }
        pendingCameraUriStr = null
        // Release the foreground-service pin acquired before launching the
        // camera. Symmetric with acquire() at the launch site below.
        baby.bot.app.services.BackgroundWorkService.release(ctx)
        if (success && uri != null) {
            scope.launch {
                // Same EXIF-before-compress pattern as the gallery picker,
                // plus the Pass-3 decomposition step. Camera captures
                // typically have the richest EXIF (GPS if location perm
                // was granted, date, full device info) AND often have
                // visible-text content if the user is shooting a sign,
                // storefront, menu, plaque, or anything with writing on it.
                // Same photo-location toggle gate as the picker path.
                // When the user opted out, we don't fetch device location
                // for camera captures either.
                val deviceLoc = if (
                    baby.bot.app.managers.StateManager
                        .reverseGeocodeImages.value
                ) {
                    withContext(Dispatchers.IO) {
                        try { LocationHelper.getCurrent(ctx) } catch (_: Exception) { null }
                    }
                } else null
                val interrogation = withContext(Dispatchers.IO) {
                    baby.bot.app.signals.ImageInterrogator.interrogate(ctx, uri)
                }
                val baseMetadata = interrogation.toPhotoMetadata()
                val metadata = mergeDeviceLocation(baseMetadata, deviceLoc)
                val clues = interrogation.toPhotoClues()
                val b64 = withContext(Dispatchers.IO) { ImageUtils.uriToBase64Jpeg(ctx, uri) }
                if (b64 != null) {
                    onAddImage(b64)
                    onAddImageMetadata(metadata)
                    onAddImageClues(clues)
                    onAddImageInterrogation(interrogation)
                }
            }
        }
    }

    // File picker. OpenMultipleDocuments returns a List<Uri> for
    // multi-select. We process each through FileAttachmentHelper which
    // rejects unsupported types per-file (so one bad PDF in a batch
    // doesn't kill the whole pick). The "*/*" filter lets the user
    // pick anything; helper enforces the actual whitelist.
    val pickFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    uris.forEach { uri ->
                        val result = FileAttachmentHelper.read(ctx, uri)
                        withContext(Dispatchers.Main) {
                            when (result) {
                                is FileAttachmentHelper.Result.Success -> onAddFile(result.file)
                                is FileAttachmentHelper.Result.Failure -> onShowError(result.reason)
                            }
                        }
                    }
                }
            }
        }
    }

    // True when the + menu is open
    var attachMenuOpen by remember { mutableStateOf(false) }

    val canSend = textInput.text.isNotBlank() ||
            attachedImages.isNotEmpty() ||
            attachedFiles.isNotEmpty() ||
            stagedSnippet != null

    // Suggestion bar dismiss memory - keyed by signature so we don't re-nag
    // the same image. A new screenshot or new clipboard image gets a fresh
    // signature and the bar shows again.
    // suppressedSuggestionSig removed with the in-app chip 2026-06-13.

    Column(modifier = modifier.fillMaxWidth()) {

        // In-app screenshot/clipboard suggestion strip REMOVED 2026-06-13.
        // Replaced by the IME OnReceiveContentListener registered in
        // MainActivity - Gboard now shows the suggestion strip natively
        // above the keyboard (works in every text field that opts in),
        // and the tap result flows here via StateManager.incomingImeImage,
        // collected in MainScreen. No more SAF screenshot scanning, no
        // more polling, no more dismissal-state bugs.

        // Staged code snippet from the editor. Sits above the attachments row
        // and is dismissible. The chip shows the file + line range; tapping
        // the X clears the snippet from EditorBridge so it won't be sent.
        stagedSnippet?.let { snip ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(BabyBotCard)
                        .border(1.dp, BabyBotAccent.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "\uD83D\uDCCE ${snip.summaryLabel()}  (${snip.lineCount()} line${if (snip.lineCount() == 1) "" else "s"})",
                        color = BabyBotText,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { EditorBridge.clear() },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Discard snippet",
                            tint = BabyBotSubtext,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        // Attached previews - images and files in the same scrolling row
        if (attachedImages.isNotEmpty() || attachedFiles.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(
                    count = attachedImages.size,
                    key = { idx -> "img_$idx" + attachedImages[idx].hashCode() }
                ) { idx ->
                    AttachmentPreview(
                        base64 = attachedImages[idx],
                        onRemove = { onRemoveImage(idx) }
                    )
                }
                items(
                    count = attachedFiles.size,
                    key = { idx -> "file_$idx" + attachedFiles[idx].name }
                ) { idx ->
                    FileAttachmentChip(
                        file = attachedFiles[idx],
                        onRemove = { onRemoveFile(idx) }
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // History
            IconButton(
                onClick = onHistoryToggle,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(BabyBotCard)
            ) {
                Icon(
                    imageVector = Icons.Default.History,
                    contentDescription = "History",
                    tint = BabyBotSubtext,
                    modifier = Modifier.size(18.dp)
                )
            }

            // Attachment + button - replaces the row of separate icons.
            // Opens a dropdown with Image / Camera / File options.
            // File is always available; Image and Camera only when current
            // backend supports vision.
            Box {
                IconButton(
                    onClick = { attachMenuOpen = true },
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(BabyBotCard)
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "Attach",
                        tint = BabyBotAccent,
                        modifier = Modifier.size(20.dp)
                    )
                }

                if (attachMenuOpen) {
                    // Horizontal row of square tiles, positioned ABOVE the +
                    // button via a Popup with negative-Y offset. Tiles are
                    // 64dp squares with icon + label, lighter on tap. Tapping
                    // outside dismisses via the Popup's dismiss handler.
                    androidx.compose.ui.window.Popup(
                        alignment = Alignment.TopStart,
                        offset = androidx.compose.ui.unit.IntOffset(0, -260),
                        onDismissRequest = { attachMenuOpen = false },
                        properties = androidx.compose.ui.window.PopupProperties(
                            focusable = true,
                            dismissOnBackPress = true,
                            dismissOnClickOutside = true
                        )
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .background(
                                    color = BabyBotSurface,
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .border(
                                    width = 1.dp,
                                    color = BabyBotBorder,
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .padding(8.dp)
                        ) {
                            if (visionSupported) {
                                AttachTile(
                                    icon = Icons.Default.AddPhotoAlternate,
                                    label = "Image",
                                    onClick = {
                                        attachMenuOpen = false
                                        pickImageLauncher.launch(
                                            PickVisualMediaRequest(
                                                ActivityResultContracts.PickVisualMedia.ImageOnly
                                            )
                                        )
                                    }
                                )
                                AttachTile(
                                    icon = Icons.Default.CameraAlt,
                                    label = "Camera",
                                    onClick = {
                                        attachMenuOpen = false
                                        scope.launch {
                                            val uri = withContext(Dispatchers.IO) {
                                                createCameraCaptureUri(ctx)
                                            }
                                            if (uri != null) {
                                                // Pin BabyBot as a foreground
                                                // service before launching the
                                                // camera intent, so Samsung's
                                                // LMK is less inclined to kill
                                                // us. Released in the result
                                                // callback above (both success
                                                // AND cancel - the lambda runs
                                                // either way).
                                                baby.bot.app.services.BackgroundWorkService.acquire(ctx)
                                                pendingCameraUriStr = uri.toString()
                                                takePictureLauncher.launch(uri)
                                            }
                                        }
                                    }
                                )
                            }
                            AttachTile(
                                icon = Icons.Default.AttachFile,
                                label = "File",
                                onClick = {
                                    attachMenuOpen = false
                                    pickFileLauncher.launch(arrayOf("*/*"))
                                }
                            )
                            // Reasoning effort for OpenAI reasoning models
                            // (gpt-5+, o-series). Tap cycles Low -> Medium ->
                            // High -> Extra high; the menu stays open so the
                            // level can be stepped in place. Hidden for every
                            // other backend/model - nothing else reads it.
                            val effortBackend = activeBackend
                            if (effortBackend != null &&
                                effortBackend.type == baby.bot.app.model.BackendType.OPENAI &&
                                baby.bot.app.managers.isOpenAiReasoningFamily(effortBackend.modelName)
                            ) {
                                val levels = listOf("low", "medium", "high", "xhigh")
                                val current = effortBackend.reasoningEffort
                                    .takeIf { it in levels } ?: "low"
                                AttachTile(
                                    icon = Icons.Default.Psychology,
                                    label = when (current) {
                                        "medium" -> "Medium"
                                        "high" -> "High"
                                        "xhigh" -> "Max"
                                        else -> "Low"
                                    },
                                    onClick = {
                                        val next = levels[(levels.indexOf(current) + 1) % levels.size]
                                        StateManager.setActiveBackendReasoningEffort(ctx, next)
                                    }
                                )
                            }
                            // The same for Gemini, Claude and Ollama: Auto, then
                            // the levels this very model has (see ModelThinking).
                            val thinkers by produceState(baby.bot.app.managers.ModelThinking.Levels(emptyList()), effortBackend?.id, effortBackend?.modelName) {
                                value = effortBackend?.let { baby.bot.app.managers.ModelThinking.levels(it) } ?: baby.bot.app.managers.ModelThinking.Levels(emptyList())
                            }
                            if (effortBackend != null && thinkers.values.isNotEmpty()) {
                                val now = effortBackend.thinking.takeIf { it in thinkers.values } ?: ""
                                AttachTile(
                                    icon = Icons.Default.Psychology,
                                    label = if (now.isEmpty()) "Auto" else now.replaceFirstChar { it.uppercase() },
                                    onClick = { StateManager.setActiveBackendThinking(ctx, baby.bot.app.managers.ModelThinking.next(now, thinkers)) }
                                )
                            }
                        }
                    }
                }
            }

            // Text field
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(22.dp))
                    .background(BabyBotCard)
                    .border(
                        width = 1.dp,
                        color = if (canSend) BabyBotAccent.copy(alpha = 0.4f) else BabyBotBorder,
                        shape = RoundedCornerShape(22.dp)
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                // Side-effect previously done in the value-based
                // onValueChange (reset dim timer on every keystroke) - now
                // observed by snapshotFlow on the new TextFieldState\'s text.
                androidx.compose.runtime.LaunchedEffect(textInput) {
                    snapshotFlow { textInput.text }
                        .collect { _ -> StateManager.notifyUserActivity() }
                }
                BasicTextField(
                    state = textInput,
                    modifier = Modifier
                        .fillMaxWidth()
                        // Compose-native IME rich content receiver
                        // (androidx.compose.foundation 1.7+). Tells Gboard
                        // this field accepts image/gif/video/audio - Gboard
                        // then surfaces the clipboard/screenshot suggestion
                        // strip ABOVE the keyboard, and when the user taps
                        // one it dispatches to our lambda. Failed earlier
                        // attempt via View-level OnReceiveContentListener
                        // didn't reach Compose's focused TextField - this
                        // modifier attaches the listener at exactly the
                        // right Compose node. (Snippet
                        // pattern 2026-06-13.)
                        .contentReceiver(
                            // ReceiveContentListener is an interface, not a
                            // SAM - must implement as object : ... and the
                            // entry point is onReceive(TransferableContent).
                            // (Verified against compose foundation 1.7+ docs.)
                            receiveContentListener = object : androidx.compose.foundation.content.ReceiveContentListener {
                                override fun onReceive(
                                    transferableContent: androidx.compose.foundation.content.TransferableContent
                                ): androidx.compose.foundation.content.TransferableContent? {
                                    val clip = transferableContent.clipEntry.clipData
                                    if (transferableContent.hasMediaType(
                                            androidx.compose.foundation.content.MediaType.Image
                                        ) && clip.itemCount > 0
                                    ) {
                                        val uri = clip.getItemAt(0).uri
                                        if (uri != null) {
                                            android.util.Log.d(
                                                "BabyBotIME",
                                                "contentReceiver onReceive: uri=$uri"
                                            )
                                            scope.launch(Dispatchers.IO) {
                                                try {
                                                    val b64 = ImageUtils.uriToBase64Jpeg(ctx, uri)
                                                    if (b64 != null) {
                                                        withContext(Dispatchers.Main) {
                                                            onAddImage(b64)
                                                        }
                                                    }
                                                } catch (e: Exception) {
                                                    android.util.Log.w(
                                                        "BabyBotIME",
                                                        "decode failed: ${e.message}"
                                                    )
                                                }
                                            }
                                            // null = fully consumed
                                            return null
                                        }
                                    }
                                    // Not an image - hand back so normal text
                                    // typing/pasting keeps working.
                                    return transferableContent
                                }
                            }
                        ),
                    textStyle = TextStyle(
                        color = BabyBotText,
                        fontSize = 15.sp,
                        fontFamily = FontFamily.Default
                    ),
                    // Mirror what every other chat app does: capitalize the
                    // first letter of each sentence, autocorrect on, multiline.
                    // Without these, Gboard doesn't get the hints it uses for
                    // its post-period uppercase / suggestion strip behavior.
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences,
                        autoCorrect = true,
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Text,
                        imeAction = androidx.compose.ui.text.input.ImeAction.Default
                    ),
                    cursorBrush = SolidColor(BabyBotAccent),
                    // decorator (new name in state-based BasicTextField; the
                    // value-based version used `decorationBox`).
                    decorator = TextFieldDecorator { inner ->
                        if (textInput.text.isEmpty()) {
                            Text(
                                text = if (attachedImages.isNotEmpty()) "Add a caption..." else "Message BabyBot...",
                                color = BabyBotSubtext,
                                fontSize = 15.sp
                            )
                        }
                        inner()
                    },
                    // maxLines via lineLimits (state-based API):
                    lineLimits = TextFieldLineLimits.MultiLine(
                        maxHeightInLines = 4
                    )
                )
            }

            // Send / Stop / Mic - mutually exclusive
            val isWorking = botState == BabyBotState.THINKING ||
                botState == BabyBotState.RESPONDING ||
                botState == BabyBotState.EXECUTING
            when {
                isWorking -> {
                    // Stop button - tap to cancel the in-flight LLM job and any
                    // running tool. Visually distinct (warm tint + square icon)
                    // so it doesn't look like a send/mic that you'd habitually
                    // tap.
                    IconButton(
                        onClick = onStop,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(BabyBotAccent.copy(alpha = 0.85f))
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = "Stop",
                            tint = BabyBotBlack,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                canSend -> {
                    IconButton(
                        onClick = {
                            onSend(textInput.text.toString(), attachedImages, attachedFiles)
                            textInput.edit { replace(0, length, "") }
                        },
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(BabyBotAccent)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Send",
                            tint = BabyBotBlack,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                else -> {
                // Mic button supports both:
                //  - short tap = regular toggle (current behavior, auto-send on speech end)
                //  - long press & hold = push-to-talk (release = stop listening and send)
                //
                // We use awaitEachGesture to distinguish: if finger stays down
                // past the long-press threshold we enter "hold" mode and fire
                // onMicHoldStart; when the finger lifts we fire onMicHoldEnd.
                // If it lifts before that, it was a short tap.
                val longPressTimeoutMs = android.view.ViewConfiguration.getLongPressTimeout().toLong()

                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(
                            if (isListening) BabyBotAccent
                            else if (alwaysListen) BabyBotAccent.copy(alpha = 0.25f)
                            else BabyBotCard
                        )
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val downId = down.id
                                var releasedEarly = false

                                // Race: either user lifts finger within the long-press
                                // window (= tap), or timeout fires (= hold started).
                                // Compose's PointerEventScope provides its own withTimeout
                                // that throws PointerEventTimeoutCancellationException.
                                try {
                                    withTimeout(longPressTimeoutMs) {
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == downId }
                                            if (change == null || !change.pressed) {
                                                releasedEarly = true
                                                return@withTimeout
                                            }
                                        }
                                    }
                                } catch (_: androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException) {
                                    // Timed out - finger held past long-press threshold
                                }

                                if (releasedEarly) {
                                    // Short tap
                                    onMicTap()
                                } else {
                                    // Push-to-talk started
                                    onMicHoldStart()
                                    // Wait for finger lift
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == downId }
                                        if (change == null || !change.pressed) break
                                    }
                                    onMicHoldEnd()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (alwaysListen || isListening) Icons.Default.Mic else Icons.Default.MicOff,
                        contentDescription = "Mic",
                        tint = if (isListening) BabyBotBlack
                        else if (alwaysListen) BabyBotAccent
                        else BabyBotSubtext,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun AttachmentPreview(
    base64: String,
    onRemove: () -> Unit
) {
    val bitmap = remember(base64) { ImageUtils.base64ToBitmap(base64) }
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(BabyBotCard)
            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "Attached image",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        IconButton(
            onClick = onRemove,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(22.dp)
                .clip(CircleShape)
                .background(BabyBotBlack.copy(alpha = 0.7f))
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Remove",
                tint = BabyBotText,
                modifier = Modifier.size(12.dp)
            )
        }
    }
}
/**
 * Create a temp file in cache/camera/ and return a FileProvider URI the system
 * camera can write to. Caller hands this URI to TakePicture launcher.
 */
private fun createCameraCaptureUri(ctx: android.content.Context): android.net.Uri? {
    return try {
        val cameraDir = java.io.File(ctx.cacheDir, "camera").apply {
            if (!exists()) mkdirs()
        }
        val file = java.io.File(cameraDir, "capture_${System.currentTimeMillis()}.jpg")
        androidx.core.content.FileProvider.getUriForFile(
            ctx,
            "${ctx.packageName}.fileprovider",
            file
        )
    } catch (e: Exception) {
        e.printStackTrace()
        null
    }
}

/**
 * Merge the device's current location into a PhotoMetadata captured from
 * EXIF. The device location is distinct from EXIF GPS (see [baby.bot.app
 * .model.PhotoMetadata.deviceLat] docs) and lives on separate fields, so
 * this is purely additive - EXIF lat/lon/placeName are untouched.
 *
 * Handles the case where EXIF extraction returned null (image had no
 * readable EXIF at all - e.g. weird formats, broken files) by still
 * constructing a fresh PhotoMetadata if we have a device location to
 * surface. That way an unreadable EXIF doesn't mean zero context - the
 * model still gets the device-location signal which is often the most
 * useful one anyway for "where am I?" type queries.
 *
 * Returns null only if BOTH baseMetadata is null AND deviceLoc is null
 * - i.e. truly nothing to surface.
 */
private fun mergeDeviceLocation(
    baseMetadata: baby.bot.app.model.PhotoMetadata?,
    deviceLoc: baby.bot.app.utils.LocationHelper.LocationInfo?
): baby.bot.app.model.PhotoMetadata? {
    // Diagnostic logging - lets us verify in logcat that the device
    // location actually flowed through. LocationHelper only logs
    // "using cached fused lastLocation" without the actual coords,
    // and nothing else in the pipeline prints them - so without this
    // line you can't tell if the model got the GPS or just inferred
    // the city from system prompts / user memory.
    if (deviceLoc != null) {
        android.util.Log.i(
            "PhotoMetadata",
            "Device location merged into image metadata: " +
                "lat=${"%.5f".format(deviceLoc.lat)} " +
                "lon=${"%.5f".format(deviceLoc.lng)} " +
                "place='${deviceLoc.humanAddress}'"
        )
    } else {
        android.util.Log.w(
            "PhotoMetadata",
            "Device location NOT available for this attach - " +
                "image metadata will not include device coords. " +
                "Check: (a) FINE/COARSE location permission granted? " +
                "(b) Location services on? (c) Any cached fix available?"
        )
    }

    if (baseMetadata == null && deviceLoc == null) return null
    val seed = baseMetadata ?: baby.bot.app.model.PhotoMetadata()
    return if (deviceLoc != null) {
        seed.copy(
            deviceLat = deviceLoc.lat,
            deviceLon = deviceLoc.lng,
            devicePlaceName = deviceLoc.humanAddress.takeIf { it.isNotBlank() }
        )
    } else seed
}

// File attachment chip - shows filename + size + remove button.
// Looks similar to attachment chips in Slack/WhatsApp/Discord etc.
@Composable
private fun FileAttachmentChip(
    file: AttachedFile,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier
            .heightIn(min = 56.dp)
            .widthIn(max = 220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(BabyBotCard)
            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // File icon
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(BabyBotAccent.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.AttachFile,
                contentDescription = null,
                tint = BabyBotAccent,
                modifier = Modifier.size(18.dp)
            )
        }

        Spacer(Modifier.width(8.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.name,
                color = BabyBotText,
                fontSize = 12.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            Text(
                text = file.displaySize() + if (file.truncated) " · truncated" else "",
                color = BabyBotSubtext,
                fontSize = 10.sp
            )
        }

        Spacer(Modifier.width(4.dp))

        IconButton(
            onClick = onRemove,
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(BabyBotBlack.copy(alpha = 0.5f))
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Remove",
                tint = BabyBotText,
                modifier = Modifier.size(12.dp)
            )
        }
    }
}
/**
 * Square tile for the horizontal attach menu. 64dp icon + label, accent-
 * tinted icon over a card-coloured background, with a subtle border so
 * the row reads as distinct buttons rather than a smear of icons.
 *
 * Why a custom composable instead of inlining the Box: three near-identical
 * tiles in the menu means rendering them via a helper saves ~30 lines of
 * duplicated styling and keeps the menu definition readable.
 */
@Composable
private fun AttachTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .size(72.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BabyBotCard)
            .border(
                width = 1.dp,
                color = BabyBotBorder,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = BabyBotAccent,
            modifier = Modifier.size(28.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            color = BabyBotText,
            fontSize = 12.sp,
            maxLines = 1
        )
    }
}
