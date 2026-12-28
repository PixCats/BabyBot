package baby.bot.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.managers.ClientFactory
import baby.bot.app.managers.StateManager
import baby.bot.app.model.BackendType
import baby.bot.app.model.LlmBackend
import baby.bot.app.ui.theme.*
import kotlinx.coroutines.launch

@Composable
fun AddBackendDialog(
    onDismiss: () -> Unit,
    onSave: (LlmBackend) -> Unit
) {
    var type by remember { mutableStateOf(BackendType.OLLAMA) }
    var showTypePicker by remember { mutableStateOf(false) }

    var name by remember { mutableStateOf(type.displayName) }
    var host by remember { mutableStateOf(initialHostFor(type)) }
    var port by remember { mutableStateOf(initialPortFor(type)) }
    var useHttps by remember { mutableStateOf(type.defaultHttps) }
    var apiKey by remember { mutableStateOf("") }
    var modelName by remember { mutableStateOf("") }
    var imageModelName by remember { mutableStateOf("") }
    var videoModelName by remember { mutableStateOf("") }

    var detectedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var isConnecting by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()

    // Reset fields when type changes
    LaunchedEffect(type) {
        name = type.displayName
        host = initialHostFor(type)
        port = initialPortFor(type)
        useHttps = type.defaultHttps
        apiKey = ""
        modelName = ""
        imageModelName = ""
        videoModelName = ""
        detectedModels = emptyList()
        connected = false
        errorMsg = null
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Add Backend",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium
            )

            // Expectation-setting before any field. Play review (an
            // appeal, Nov 2026) flagged "add backend function leads
            // to error popup": the reviewer pressed Connect with nothing
            // running at the address and got a raw connection error. The
            // dialog works - it just never said it needs a server the user
            // provides. Rose's guidance: "notify users that the
            // button/feature may return no results."
            Text(
                text = if (isLanPlaceholder(type.defaultHost))
                    "${type.displayName} runs on your own computer. Start it there, then enter that computer's address on your Wi-Fi below. BabyBot can't connect if nothing is running at that address."
                else if (type.needsApiKey)
                    "${type.displayName} needs an account with them. Paste your own API key below - BabyBot doesn't include one."
                else
                    "Enter the address of a server you run. BabyBot can't connect if nothing is running there.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )

            // Type selector
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Provider", color = BabyBotSubtext, fontSize = 11.sp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(BabyBotCard)
                        .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                        .clickable { showTypePicker = true }
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(type.displayName, color = BabyBotText, fontSize = 14.sp)
                        Text("▾", color = BabyBotSubtext, fontSize = 14.sp)
                    }
                }
            }

            LabeledField(label = "Display name", value = name, onChange = { name = it })

            // Host + port OR full host (depending on provider)
            when (type) {
                BackendType.OLLAMA, BackendType.LLAMA_CPP,
                // Local image renderers live on the LAN like Ollama
                // does - host + port + optional https, no API key.
                BackendType.COMFYUI, BackendType.SD_WEBUI -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(modifier = Modifier.weight(2f)) {
                            LabeledField(
                                label = if (useHttps) "Host (https://...)" else "Host (IP or domain)",
                                value = host,
                                onChange = { host = it },
                                // Shown greyed in an EMPTY field. Pre-filling a
                                // made-up LAN IP as real text let Connect be
                                // pressed on an untouched form -> guaranteed
                                // timeout -> the error Play flagged.
                                placeholder = "e.g. ${type.defaultHost}"
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            LabeledField(
                                label = "Port",
                                value = port,
                                onChange = { port = it.filter { c -> c.isDigit() } },
                                keyboardType = KeyboardType.Number,
                                // Empty field + hint, same reasoning as Host.
                                // Left blank, buildPreviewBackend() uses this
                                // standard port.
                                placeholder = if (type.defaultPort > 0) type.defaultPort.toString() else null
                            )
                        }
                    }
                    HttpsToggle(checked = useHttps, onToggle = { useHttps = !useHttps })
                }
                else -> {
                    val customLabel = if (type == BackendType.CUSTOM)
                        "Host (e.g. example.com:8080)"
                    else "Host"
                    LabeledField(label = customLabel, value = host, onChange = { host = it })
                }
            }

            if (type.needsApiKey) {
                LabeledField(
                    label = "API key",
                    value = apiKey,
                    onChange = { apiKey = it },
                    password = true
                )
            }

            // Connect button
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val preview = buildPreviewBackend(
                            type, name, host, port, useHttps, apiKey, "", "", ""
                        ) ?: return@launch
                        val client = ClientFactory.forBackend(preview)
                        if (client == null) {
                            errorMsg = "Provider not supported yet"
                            return@launch
                        }

                        isConnecting = true
                        errorMsg = null
                        val result = client.listModels(preview)
                        isConnecting = false

                        result.fold(
                            onSuccess = { list ->
                                connected = true
                                // For OpenAI, /v1/models returns EVERYTHING on
                                // the account - sora video models, dall-e /
                                // gpt-image image models, whisper/tts audio,
                                // embeddings, moderation. None of those can
                                // hold a conversation, and picking one as the
                                // CHAT model 404s every message with "This is
                                // not a chat model... not supported in
                                // v1/chat/completions" (real user report,
                                // 2026-07-17: sora-2 selected as chat model).
                                // Filter them out of the chat-model picker;
                                // they still belong in the Image model /
                                // Video model fields, which are free-text.
                                val chatOnly = if (type == BackendType.OPENAI) {
                                    val nonChatMarkers = listOf(
                                        "sora", "dall-e", "gpt-image", "whisper",
                                        "tts", "embedding", "moderation",
                                        "realtime", "transcribe", "audio",
                                        "davinci", "babbage"
                                    )
                                    list.filter { m ->
                                        val lm = m.lowercase()
                                        nonChatMarkers.none { lm.contains(it) }
                                    }
                                } else list
                                detectedModels = chatOnly
                                if (chatOnly.isNotEmpty() && modelName.isBlank()) {
                                    modelName = chatOnly.first()
                                }
                                if (chatOnly.isEmpty()) {
                                    errorMsg = "Connected, but no models returned. Type a model name manually below."
                                }
                            },
                            onFailure = {
                                connected = false
                                // Plain-language guidance, never raw exception
                                // text - see friendlyConnectError().
                                errorMsg = friendlyConnectError(it, type, host, port)
                            }
                        )
                    }
                },
                enabled = !isConnecting && host.isNotBlank() && (!type.needsApiKey || apiKey.isNotBlank()),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = BabyBotAccent),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    when {
                        isConnecting -> "Connecting..."
                        connected -> "✓ Reconnect"
                        else -> "Connect"
                    }
                )
            }

            // Model picker - shown as a compact dropdown so the dialog
            // doesn't grow tall enough to push the Save button off
            // screen. The previous version was an inline scrollable
            // list inside the already-scrollable Dialog Column, which
            // creates a nested-scroll situation Compose handles poorly.
            if (detectedModels.isNotEmpty()) {
                ModelDropdown(
                    models = detectedModels,
                    selected = modelName,
                    onSelect = { modelName = it }
                )
            } else if (connected || !type.hasModelListing) {
                LabeledField(
                    label = "Model name (enter manually)",
                    value = modelName,
                    onChange = { modelName = it }
                )
            }

            // Optional image-generation model field for backend types
            // that support it (OpenAI, Gemini, OpenRouter, Custom).
            // Empty = use the client's safe default for the type.
            // Separate "Image model" field for CLOUD image backends
            // only. ComfyUI / SD WebUI are excluded on purpose: their
            // checkpoint lives in the main Model field above (populated
            // by the Connect button's checkpoint listing), so showing a
            // second image-model box for them would just be confusing.
            if (type.supportsImageGeneration &&
                type != BackendType.COMFYUI && type != BackendType.SD_WEBUI
            ) {
                val imageHint = when (type) {
                    BackendType.OPENAI -> "Image model (optional, default: dall-e-3)"
                    BackendType.GEMINI -> "Image model (optional, default: gemini-3.1-flash-image-preview)"
                    BackendType.OPENROUTER -> "Image model (optional, e.g. openai/dall-e-3)"
                    BackendType.CUSTOM -> "Image model (e.g. an LM Studio image model name)"
                    else -> "Image model (optional)"
                }
                LabeledField(
                    label = imageHint,
                    value = imageModelName,
                    onChange = { imageModelName = it }
                )
            }

            // Optional video-generation model field for backend types
            // that support it (Gemini/Veo, OpenAI/Sora). Empty = use the
            // client's safe default for the type. Same pattern as the
            // image model field above.
            if (type.supportsVideoGeneration) {
                val videoHint = when (type) {
                    BackendType.GEMINI -> "Video model (optional, default: veo-3.1-generate-preview)"
                    BackendType.OPENAI -> "Video model (optional, default: sora-2)"
                    else -> "Video model (optional)"
                }
                LabeledField(
                    label = videoHint,
                    value = videoModelName,
                    onChange = { videoModelName = it }
                )
            }

            errorMsg?.let {
                // Amber hint, not error-red: a failed connect here almost
                // always means "nothing running at that address yet", which
                // is expected setup state, not an app fault.
                Text(it, color = ConnectHintAmber, fontSize = 12.sp, lineHeight = 16.sp)
            }

            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth()
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
                Spacer(modifier = Modifier.width(4.dp))
                Button(
                    onClick = {
                        val b = buildPreviewBackend(
                            type, name, host, port, useHttps, apiKey, modelName, imageModelName, videoModelName
                        ) ?: return@Button
                        onSave(b)
                    },
                    enabled = modelName.isNotBlank() && host.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BabyBotAccent,
                        contentColor = BabyBotBlack
                    )
                ) {
                    Text("Save & activate")
                }
            }
        }
    }

    if (showTypePicker) {
        TypePickerDialog(
            current = type,
            onSelect = {
                type = it
                showTypePicker = false
            },
            onDismiss = { showTypePicker = false }
        )
    }
}

@Composable
private fun TypePickerDialog(
    current: BackendType,
    onSelect: (BackendType) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(vertical = 12.dp)
        ) {
            Text(
                "Provider",
                color = BabyBotSubtext,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
            )
            BackendType.values().filter { it != BackendType.ON_DEVICE }.forEach { t ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(t) }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = t.displayName,
                        color = if (t == current) BabyBotAccent else BabyBotText,
                        fontSize = 15.sp,
                        modifier = Modifier.weight(1f)
                    )
                    if (t == current) {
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
private fun HttpsToggle(checked: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Switch(
            checked = checked,
            onCheckedChange = { onToggle() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = BabyBotBlack,
                checkedTrackColor = BabyBotAccent
            )
        )
        Text(
            text = if (checked) "Use HTTPS" else "Use HTTP",
            color = BabyBotSubtext,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun LabeledField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    placeholder: String? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = BabyBotSubtext, fontSize = 11.sp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(BabyBotCard)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 12.dp)
        ) {
            BasicTextField(
                value = value,
                onValueChange = {
                    onChange(it)
                    // Reset the dim idle timer on every keystroke. AddBackend
                    // dialog is one of the slower forms to fill (typing API
                    // keys, URLs) so without this it dims mid-form.
                    StateManager.notifyUserActivity()
                },
                modifier = Modifier.fillMaxWidth(),
                textStyle = TextStyle(color = BabyBotText, fontSize = 14.sp),
                cursorBrush = SolidColor(BabyBotAccent),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                decorationBox = { inner ->
                    if (value.isEmpty() && placeholder != null) {
                        Text(placeholder, color = BabyBotSubtext.copy(alpha = 0.6f), fontSize = 14.sp)
                    }
                    inner()
                }
            )
        }
    }
}

private val ConnectHintAmber = androidx.compose.ui.graphics.Color(0xFFE0B060)

/** The LAN-server types ship a made-up example IP as their defaultHost. */
private fun isLanPlaceholder(host: String): Boolean = host.startsWith("192.168.")

/**
 * Starting value for the Host field. Cloud providers keep their real
 * host pre-filled (api.openai.com etc. is correct for everyone). LAN
 * servers start EMPTY - their defaultHost is only an example and is
 * shown as a greyed placeholder instead, so Connect stays disabled
 * until the user types an address they actually own.
 */
private fun initialHostFor(type: BackendType): String =
    if (isLanPlaceholder(type.defaultHost)) "" else type.defaultHost

/**
 * Starting value for the Port field. LAN servers start empty and show
 * their standard port as a hint (blank falls back to it on save/connect).
 * Other types keep whatever they had.
 */
private fun initialPortFor(type: BackendType): String = when {
    isLanPlaceholder(type.defaultHost) -> ""
    type.defaultPort > 0 -> type.defaultPort.toString()
    else -> ""
}

/**
 * Turn a listModels() failure into guidance a stranger can act on.
 * Clients wrap the network exception (cause chain) or report
 * "HTTP <code> ..." in the message; handle both. Never surface raw
 * exception text - "failed to connect to /192.168.1.100 (port 11434)
 * after 15000ms" reads as a crash to a reviewer.
 */
private fun friendlyConnectError(
    t: Throwable,
    type: BackendType,
    host: String,
    port: String
): String {
    // Show the port actually dialled - a blank field means the default.
    val effectivePort = port.trim().ifBlank { if (type.defaultPort > 0) type.defaultPort.toString() else "" }
    val where = if (effectivePort.isNotBlank()) "$host:$effectivePort" else host
    val chain = generateSequence(t) { it.cause }.take(6).toList()
    val httpCode = chain.firstNotNullOfOrNull { e ->
        Regex("""HTTP (\d{3})""").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
    }
    val local = isLanPlaceholder(type.defaultHost)
    return when {
        httpCode == 401 || httpCode == 403 ->
            "The server rejected the request. Check that your API key is correct and active."
        httpCode == 404 ->
            "Reached $where, but it doesn't look like a ${type.displayName} server. Check the address and port."
        httpCode == 429 ->
            "The provider says you've hit a usage limit. Check your plan or try again later."
        httpCode != null && httpCode >= 500 ->
            "The server at $where had a problem (error $httpCode). Try again in a moment."
        chain.any { it is java.net.UnknownHostException } ->
            "Can't find \"$host\". Check the address for typos."
        chain.any { it is java.net.ConnectException || it is java.net.SocketTimeoutException || it is java.net.NoRouteToHostException } ->
            if (local) "Couldn't reach $where. Make sure ${type.displayName} is running on that computer, and that your phone is on the same Wi-Fi."
            else "Couldn't reach $where. Check your internet connection."
        chain.any { it is javax.net.ssl.SSLException } ->
            "Secure connection failed. If this is a local server, try turning HTTPS off."
        else ->
            if (local) "Couldn't connect to $where. Check that ${type.displayName} is running and the address and port are right."
            else "Couldn't connect. Check the address and your API key."
    }
}

private fun buildPreviewBackend(
    type: BackendType,
    name: String,
    host: String,
    port: String,
    useHttps: Boolean,
    apiKey: String,
    modelName: String,
    imageModelName: String,
    videoModelName: String
): LlmBackend? {
    if (host.isBlank()) return null
    val cleanedHost = host.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .removeSuffix("/")

    // For CUSTOM (and any other type that doesn't expose a separate port
    // field), parse a trailing ":NNNN" out of the host string. This lets
    // users type "my-server.example.com:11434" into the single Host field and
    // have it Just Work.
    //
    // Constraint: only treat the suffix as a port if it's purely digits.
    // Avoids accidentally splitting IPv6 addresses (which contain colons)
    // or URLs with paths (which we'd want to keep verbatim and let the
    // HTTP client handle).
    val (parsedHost, parsedPort) = if (type == BackendType.CUSTOM) {
        extractTrailingPort(cleanedHost)
    } else {
        // Blank port = the provider's standard port (11434 for Ollama,
        // 8080 for llama.cpp, ...). The field now starts empty with that
        // number as a greyed hint, so blank must mean "use the default",
        // not 0 - port 0 drops the port from the URL entirely and Ollama
        // would be dialled on :80.
        cleanedHost to (port.trim().toIntOrNull() ?: type.defaultPort.coerceAtLeast(0))
    }

    return LlmBackend(
        id = "${type.name.lowercase()}_${System.currentTimeMillis()}",
        name = name.ifBlank { type.displayName },
        type = type,
        host = parsedHost,
        port = parsedPort,
        useHttps = useHttps,
        apiKey = apiKey.trim(),
        modelName = modelName.trim(),
        imageModelName = imageModelName.trim(),
        videoModelName = videoModelName.trim(),
        isActive = true
    )
}

/**
 * Split "host:port" into (host, port). Returns (input, 0) if the input
 * doesn't look like a host:port - i.e. the part after the LAST colon
 * isn't purely digits, or there's no colon at all.
 *
 * Examples:
 *   "my-server.example.com:11434" -> ("my-server.example.com", 11434)
 *   "my-server.example.com"       -> ("my-server.example.com", 0)
 *   "192.168.1.5:8080"       -> ("192.168.1.5", 8080)
 *   "host.com/v1"            -> ("host.com/v1", 0)         // path, leave alone
 *   "[::1]:8080"             -> ("[::1]", 8080)            // IPv6 still works
 *   "foo:bar"                -> ("foo:bar", 0)             // not digits, leave alone
 */
private fun extractTrailingPort(input: String): Pair<String, Int> {
    val lastColon = input.lastIndexOf(':')
    if (lastColon < 0 || lastColon == input.length - 1) return input to 0
    val portPart = input.substring(lastColon + 1)
    val portNum = portPart.toIntOrNull() ?: return input to 0
    if (portNum !in 1..65535) return input to 0
    return input.substring(0, lastColon) to portNum
}

/**
 * Compact model picker. Renders as a single tappable row showing the
 * currently-selected model. Tapping opens a search dialog with a live
 * filter and the full model list. Tapping a result closes the dialog
 * and selects that model.
 *
 * Why a dropdown rather than the previous inline list:
 *  - The inline list took ~220dp of vertical space which (combined with
 *    the new Image model field) pushed the Save & activate button off
 *    screen on shorter devices.
 *  - The inline list had its own verticalScroll inside the Dialog's
 *    outer verticalScroll - nested same-axis scrolling that Compose
 *    handles unevenly.
 *  - A search field is way more useful when a backend exposes 50+ models
 *    (OpenRouter especially - hundreds of options).
 */
@Composable
private fun ModelDropdown(
    models: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    var showPicker by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Model", color = BabyBotSubtext, fontSize = 11.sp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(BabyBotCard)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                .clickable { showPicker = true }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = selected.ifBlank { "Select a model…" },
                color = if (selected.isBlank()) BabyBotSubtext else BabyBotText,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${models.size} available",
                color = BabyBotSubtext,
                fontSize = 11.sp,
                modifier = Modifier.padding(end = 8.dp)
            )
            Icon(
                Icons.Default.KeyboardArrowDown,
                contentDescription = "Open model picker",
                tint = BabyBotSubtext,
                modifier = Modifier.size(20.dp)
            )
        }
    }

    if (showPicker) {
        ModelPickerDialog(
            models = models,
            selected = selected,
            onSelect = {
                onSelect(it)
                showPicker = false
            },
            onDismiss = { showPicker = false }
        )
    }
}

/**
 * Search dialog for selecting from a (potentially long) model list.
 * The search field at top filters the list as the user types - case-
 * insensitive substring match. Tapping a result selects it and
 * dismisses.
 */
@Composable
private fun ModelPickerDialog(
    models: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, models) {
        if (query.isBlank()) models
        else models.filter { it.contains(query, ignoreCase = true) }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(vertical = 12.dp)
        ) {
            Text(
                "Select model",
                color = BabyBotText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
            )

            // Search field
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(BabyBotCard)
                    .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    Icons.Default.Search,
                    contentDescription = null,
                    tint = BabyBotSubtext,
                    modifier = Modifier.size(18.dp)
                )
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = BabyBotText, fontSize = 14.sp),
                    cursorBrush = SolidColor(BabyBotAccent),
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (query.isEmpty()) {
                            Text("Search…", color = BabyBotSubtext, fontSize = 14.sp)
                        }
                        inner()
                    }
                )
            }

            // Filtered model list
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
            ) {
                if (filtered.isEmpty()) {
                    Text(
                        "No matches",
                        color = BabyBotSubtext,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                    )
                }
                filtered.forEach { m ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(m) }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = m,
                            color = if (m == selected) BabyBotAccent else BabyBotText,
                            fontSize = 14.sp,
                            fontWeight = if (m == selected) FontWeight.Medium else FontWeight.Normal,
                            modifier = Modifier.weight(1f)
                        )
                        if (m == selected) {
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
}
