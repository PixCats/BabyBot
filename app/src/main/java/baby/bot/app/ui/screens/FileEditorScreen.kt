package baby.bot.app.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.QuestionAnswer
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SaveAs
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import baby.bot.app.MainActivity
import baby.bot.app.ui.components.MarkdownText
import baby.bot.app.ui.components.SyntaxHighlighter
import baby.bot.app.ui.components.TableViewerDialog
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.ui.theme.BabyBotBorder
import baby.bot.app.ui.theme.BabyBotSubtext
import baby.bot.app.ui.theme.BabyBotSurface
import baby.bot.app.ui.theme.BabyBotText
import baby.bot.app.ui.theme.CodeColors
import baby.bot.app.ui.theme.CodeLanguage
import baby.bot.app.ui.theme.LanguageRegistry
import baby.bot.app.utils.EditorBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileEditorScreen(
    initialPath: String?,
    initialUri: String?,
    initialName: String,
    onFinish: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var fieldValue by remember { mutableStateOf(TextFieldValue("")) }
    var highlighted by remember { mutableStateOf<AnnotatedString>(AnnotatedString("")) }
    var originalText by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var fontSize by remember { mutableStateOf(14) }
    var menuOpen by remember { mutableStateOf(false) }
    var showSaveAs by remember { mutableStateOf(false) }

    val language = remember(initialName) { LanguageRegistry.detect(initialName) }
    val dirty = fieldValue.text != originalText && loaded
    val supportsViewMode = language == CodeLanguage.MARKDOWN || language == CodeLanguage.JSON
    val isMarkdown = language == CodeLanguage.MARKDOWN
    var viewMode by remember(supportsViewMode) { mutableStateOf(supportsViewMode) }

    var openTable by remember { mutableStateOf<Pair<List<String>, List<List<String>>>?>(null) }

    // Lifecycle: drop focus + keyboard whenever the editor goes to the
    // background. Without this, Android remembers the BasicTextField had
    // focus and reopens the IME the moment the user brings the app back —
    // the user just complained about exactly this on the main screen.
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

    // ----- Load file once -----
    LaunchedEffect(initialPath, initialUri) {
        val content = withContext(Dispatchers.IO) {
            try {
                when {
                    initialPath != null -> File(initialPath).readText()
                    initialUri != null -> {
                        ctx.contentResolver.openInputStream(Uri.parse(initialUri))
                            ?.use { it.bufferedReader().readText() } ?: ""
                    }
                    else -> ""
                }
            } catch (e: Exception) {
                "// Failed to read file: ${e.message}"
            }
        }
        if (content.length > 500_000) {
            Toast.makeText(
                ctx,
                "Large file (${content.length / 1024} KB) — editing may lag",
                Toast.LENGTH_LONG
            ).show()
        }
        fieldValue = TextFieldValue(content)
        originalText = content
        highlighted = withContext(Dispatchers.Default) {
            SyntaxHighlighter.highlight(content, language)
        }
        loaded = true
    }

    LaunchedEffect(fieldValue.text, language) {
        if (!loaded) return@LaunchedEffect
        delay(200)
        val snap = fieldValue.text
        val ann = withContext(Dispatchers.Default) {
            SyntaxHighlighter.highlight(snap, language)
        }
        if (fieldValue.text == snap) highlighted = ann
    }

    fun doSave(targetPath: String? = null, targetName: String? = null) {
        if (saving) return
        saving = true
        // "Save As" mode: a targetName was chosen in the dialog. We must write
        // a NEW file under that name (to Downloads/BabyBot), NOT overwrite the
        // currently-open file. So null out the original path/uri to force
        // writeFile down to its fallbackName branch. Plain Save (targetName ==
        // null) keeps writing in place via initialPath/initialUri as before.
        val isSaveAs = targetName != null
        val effectivePath = if (isSaveAs) null else (targetPath ?: initialPath)
        val effectiveUri = if (isSaveAs) null else (if (targetPath != null) null else initialUri)
        val effectiveName = targetName ?: initialName
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                writeFile(
                    ctx,
                    effectivePath,
                    effectiveUri,
                    effectiveName,
                    fieldValue.text
                )
            }
            saving = false
            if (ok) {
                originalText = fieldValue.text
                Toast.makeText(ctx, if (isSaveAs) "Saved as $effectiveName" else "Saved", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "Save failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Wraps current selection in markdown emphasis markers. If nothing is
    // selected, inserts the marker pair and places the caret between them
    // so the user can type the styled text directly. No-op outside
    // markdown — gated at the menu item level.
    fun applyMarkdownWrap(marker: String) {
        val sel = fieldValue.selection
        val text = fieldValue.text
        val before = text.substring(0, sel.min)
        val mid = text.substring(sel.min, sel.max)
        val after = text.substring(sel.max)
        val newText = before + marker + mid + marker + after
        val newSelectionStart = sel.min + marker.length
        val newSelectionEnd = newSelectionStart + mid.length
        fieldValue = TextFieldValue(
            text = newText,
            selection = TextRange(newSelectionStart, newSelectionEnd)
        )
    }

    val onAskBabyBot: () -> Unit = ask@{
        val snippet: String
        val startLine: Int
        val endLine: Int
        val totalLines = if (fieldValue.text.isEmpty()) 1 else fieldValue.text.count { it == '\n' } + 1
        if (viewMode && supportsViewMode) {
            val capped = capForLlm(fieldValue.text)
            snippet = capped.text
            startLine = 1
            endLine = capped.lineCount
            if (capped.truncated) {
                Toast.makeText(
                    ctx,
                    "File is large — sending first ${capped.lineCount} of $totalLines lines",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            val sel = fieldValue.selection
            if (sel.collapsed) return@ask
            snippet = fieldValue.text.substring(sel.min, sel.max)
            val (s, e) = charRangeToLineRange(fieldValue.text, sel.min, sel.max)
            startLine = s
            endLine = e
        }
        EditorBridge.stage(
            EditorBridge.Snippet(
                filename = initialName,
                startLine = startLine,
                endLine = endLine,
                language = language.name.lowercase(),
                text = snippet
            )
        )
        val intent = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EditorBridge.EXTRA_HAS_STAGED_SNIPPET, true)
        }
        ctx.startActivity(intent)
    }

    Scaffold(
        modifier = Modifier.imePadding(),  // <- shrinks the whole screen above the IME so the bottom lines stay visible while typing
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CodeColors.GutterBg,
                    titleContentColor = BabyBotText
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (dirty) "● $initialName" else initialName,
                            color = if (dirty) BabyBotAccent else BabyBotText,
                            fontSize = 15.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        if (language != CodeLanguage.PLAIN) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = language.name.lowercase(),
                                color = BabyBotSubtext,
                                fontSize = 11.sp
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (dirty) {
                            Toast.makeText(
                                ctx,
                                "Unsaved changes — tap Save first, or back again to discard",
                                Toast.LENGTH_SHORT
                            ).show()
                            onFinish()
                        } else onFinish()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = BabyBotText)
                    }
                },
                actions = {
                    if (supportsViewMode) {
                        IconButton(onClick = { viewMode = !viewMode }) {
                            Icon(
                                if (viewMode) Icons.Default.Edit else Icons.Default.Visibility,
                                contentDescription = if (viewMode) "Edit raw" else "View rendered",
                                tint = BabyBotAccent
                            )
                        }
                    }
                    // Hamburger / overflow menu: Save, Save As, Italic, Bold.
                    // Replaces the old single Save icon + standalone toggles.
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, "Menu", tint = BabyBotText)
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        containerColor = BabyBotSurface
                    ) {
                        DropdownMenuItem(
                            text = { Text("Save", color = BabyBotText) },
                            leadingIcon = { Icon(Icons.Default.Save, null, tint = BabyBotAccent) },
                            enabled = dirty && !saving,
                            onClick = {
                                menuOpen = false
                                doSave()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Save as…", color = BabyBotText) },
                            leadingIcon = { Icon(Icons.Default.SaveAs, null, tint = BabyBotAccent) },
                            onClick = {
                                menuOpen = false
                                showSaveAs = true
                            }
                        )
                        if (isMarkdown) {
                            HorizontalDivider(color = BabyBotBorder)
                            DropdownMenuItem(
                                text = { Text("Italic", color = BabyBotText) },
                                leadingIcon = { Icon(Icons.Default.FormatItalic, null, tint = BabyBotText) },
                                enabled = !viewMode,
                                onClick = {
                                    menuOpen = false
                                    applyMarkdownWrap("*")
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Bold", color = BabyBotText) },
                                leadingIcon = { Icon(Icons.Default.FormatBold, null, tint = BabyBotText) },
                                enabled = !viewMode,
                                onClick = {
                                    menuOpen = false
                                    applyMarkdownWrap("**")
                                }
                            )
                        }
                    }
                }
            )
        },
        // Floating ask button — appears when there's a non-empty
        // selection in Edit mode, or in any markdown/JSON View mode
        // (where selection isn't possible but the whole-file ask makes
        // sense). Replaces the old "Select lines to ask BabyBot" bottom
        // bar entirely.
        floatingActionButton = {
            val hasSelection = !fieldValue.selection.collapsed
            val showFab = (viewMode && supportsViewMode) || hasSelection
            if (showFab) {
                // Extended FAB — icon + "Ask BabyBot" label so the
                // affordance is discoverable even for users who don't
                // recognize the speech-bubble icon. Pill shape, accent
                // color, dark text/icon so it pops against the editor
                // background.
                ExtendedFloatingActionButton(
                    onClick = onAskBabyBot,
                    containerColor = BabyBotAccent,
                    contentColor = CodeColors.Background,
                    icon = { Icon(Icons.Default.QuestionAnswer, null) },
                    text = {
                        Text(
                            "Ask BabyBot",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                )
            }
        },
        containerColor = CodeColors.Background
    ) { padding ->
        if (!loaded) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = BabyBotAccent)
            }
            return@Scaffold
        }
        if (viewMode && supportsViewMode) {
            ViewModeBody(
                modifier = Modifier.fillMaxSize().padding(padding),
                text = fieldValue.text,
                language = language,
                fontSize = fontSize,
                onTableTap = { headers, rows -> openTable = headers to rows }
            )
        } else {
            EditorBody(
                modifier = Modifier.fillMaxSize().padding(padding),
                fieldValue = fieldValue,
                onValueChange = { fieldValue = it },
                highlighted = highlighted,
                fontSize = fontSize,
                onFontSizeChange = { fontSize = it.coerceIn(10, 22) }
            )
        }
    }

    openTable?.let { (headers, rows) ->
        TableViewerDialog(
            headers = headers,
            rows = rows,
            onDismiss = { openTable = null }
        )
    }

    if (showSaveAs) {
        SaveAsDialog(
            currentName = initialName,
            onDismiss = { showSaveAs = false },
            onConfirm = { newName ->
                showSaveAs = false
                // Always writes to Downloads/BabyBot/ — same fallback
                // path the regular save uses when no writable origin
                // exists. Keeps the behaviour predictable.
                doSave(targetPath = null, targetName = newName)
            }
        )
    }
}

@Composable
private fun SaveAsDialog(
    currentName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var name by remember { mutableStateOf(currentName) }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(BabyBotSurface)
                .padding(20.dp)
        ) {
            Text(
                "Save as",
                color = BabyBotText,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Saves a copy to Downloads/BabyBot/ with the chosen filename.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Filename", color = BabyBotSubtext) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = BabyBotText,
                    unfocusedTextColor = BabyBotText,
                    focusedBorderColor = BabyBotAccent,
                    unfocusedBorderColor = BabyBotBorder,
                    cursorColor = BabyBotAccent
                )
            )
            Spacer(Modifier.height(20.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("Cancel", color = BabyBotSubtext) }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = {
                    if (name.isNotBlank()) onConfirm(name.trim())
                }) {
                    Text("Save", color = BabyBotAccent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ViewModeBody(
    modifier: Modifier,
    text: String,
    language: CodeLanguage,
    fontSize: Int,
    onTableTap: (List<String>, List<List<String>>) -> Unit
) {
    val scrollState = rememberScrollState()
    Column(
        modifier = modifier
            .background(CodeColors.Background)
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        when (language) {
            CodeLanguage.MARKDOWN -> {
                MarkdownText(
                    text = text,
                    textColor = BabyBotText,
                    fontSize = fontSize + 3,
                    lineHeight = (fontSize + 3) + 7,
                    onTableTap = onTableTap
                )
            }
            CodeLanguage.JSON -> {
                val pretty = remember(text) { prettyPrintJson(text) }
                val annotated = remember(pretty) {
                    SyntaxHighlighter.highlight(pretty, CodeLanguage.JSON)
                }
                SelectionContainer {
                    Text(
                        text = annotated,
                        fontSize = fontSize.sp,
                        fontFamily = FontFamily.Monospace,
                        color = CodeColors.Default
                    )
                }
            }
            else -> Text(text, color = BabyBotText)
        }
    }
}

private fun prettyPrintJson(raw: String): String {
    return try {
        when (val v = JSONTokener(raw).nextValue()) {
            is JSONObject -> v.toString(2)
            is JSONArray -> v.toString(2)
            else -> raw
        }
    } catch (e: Exception) { raw }
}

@Composable
private fun EditorBody(
    modifier: Modifier,
    fieldValue: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    highlighted: AnnotatedString,
    fontSize: Int,
    onFontSizeChange: (Int) -> Unit
) {
    val scrollState = rememberScrollState()
    // NOTE: previous version auto-focused + showed the keyboard here.
    // Removed: opening a file should NOT slam the keyboard up. User taps
    // the field when they're ready to type.

    val lineCount = remember(fieldValue.text) {
        if (fieldValue.text.isEmpty()) 1 else fieldValue.text.count { it == '\n' } + 1
    }
    val gutterWidth = remember(lineCount) {
        val digits = lineCount.toString().length
        (28 + digits * 8).dp
    }

    Row(modifier = modifier.background(CodeColors.Background)) {
        Column(
            modifier = Modifier
                .width(gutterWidth)
                .fillMaxHeight()
                .background(CodeColors.GutterBg)
                .verticalScroll(scrollState)
                .padding(top = 12.dp, bottom = 12.dp, end = 8.dp)
        ) {
            for (n in 1..lineCount) {
                Text(
                    text = n.toString(),
                    color = CodeColors.GutterText,
                    fontSize = fontSize.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.fillMaxWidth().padding(end = 4.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End
                )
            }
        }
        val selectionColors = TextSelectionColors(
            handleColor = BabyBotAccent,
            backgroundColor = BabyBotAccent.copy(alpha = 0.35f)
        )
        CompositionLocalProvider(LocalTextSelectionColors provides selectionColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(12.dp)
            ) {
                BasicTextField(
                    value = fieldValue,
                    onValueChange = onValueChange,
                    textStyle = TextStyle(
                        color = CodeColors.Default,
                        fontSize = fontSize.sp,
                        fontFamily = FontFamily.Monospace
                    ),
                    cursorBrush = SolidColor(BabyBotAccent),
                    keyboardOptions = KeyboardOptions(
                        autoCorrect = false,
                        keyboardType = KeyboardType.Ascii
                    ),
                    visualTransformation = { input ->
                        val ann = if (highlighted.length == input.length) highlighted
                        else androidx.compose.ui.text.AnnotatedString(
                            input.text,
                            androidx.compose.ui.text.SpanStyle(color = CodeColors.Default)
                        )
                        androidx.compose.ui.text.input.TransformedText(
                            ann,
                            androidx.compose.ui.text.input.OffsetMapping.Identity
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 400.dp)
                )
            }
        }
    }
}

// ===== Helpers (unchanged) =====

internal fun charRangeToLineRange(text: String, a: Int, b: Int): Pair<Int, Int> {
    var line = 1
    var startLine = 1
    var endLine = 1
    val aClamped = a.coerceIn(0, text.length)
    val bClamped = b.coerceIn(0, text.length)
    for (i in 0 until aClamped) if (text[i] == '\n') line++
    startLine = line
    for (i in aClamped until bClamped) if (text[i] == '\n') line++
    endLine = line
    if (bClamped > aClamped && bClamped > 0 && text[bClamped - 1] == '\n' && endLine > startLine) endLine--
    return startLine to endLine
}

private data class CappedText(val text: String, val lineCount: Int, val truncated: Boolean)

private fun capForLlm(text: String): CappedText {
    val maxBytes = 80_000
    val maxLines = 2000
    if (text.length <= maxBytes && text.count { it == '\n' } + 1 <= maxLines) {
        return CappedText(text, if (text.isEmpty()) 1 else text.count { it == '\n' } + 1, false)
    }
    var lines = 0
    var i = 0
    val n = text.length
    while (i < n && lines < maxLines && i < maxBytes) {
        if (text[i] == '\n') lines++
        i++
    }
    return CappedText(text.substring(0, i), lines.coerceAtLeast(1), true)
}

private fun writeFile(ctx: Context, path: String?, uri: String?, fallbackName: String, text: String): Boolean {
    if (path != null) {
        try { File(path).writeText(text); return true } catch (_: Exception) {}
    }
    if (uri != null) {
        try {
            ctx.contentResolver.openOutputStream(Uri.parse(uri), "wt")?.use { os ->
                os.write(text.toByteArray()); return true
            }
        } catch (_: Exception) {}
    }
    return try {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BabyBot")
        if (!dir.exists()) dir.mkdirs()
        File(dir, fallbackName).writeText(text)
        android.media.MediaScannerConnection.scanFile(ctx, arrayOf(File(dir, fallbackName).absolutePath), null, null)
        true
    } catch (_: Exception) { false }
}