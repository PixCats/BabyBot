package baby.bot.app.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.managers.HttpClientHolder
import baby.bot.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Lightweight markdown renderer tuned for LLM chat output. Handles:
 *  - **bold**, *italic*, `inline code`
 *  - # headers (one level)
 *  - - bullet lists, 1. numbered lists
 *  - ```code blocks``` with copy button
 *  - markdown tables with fullscreen view-on-tap
 *  - inline images via `![alt](url)` on their own line
 *  - Plain paragraphs
 *
 * Not a full CommonMark implementation - intentionally minimal. The LLM
 * produces a predictable subset of markdown and we render that subset well.
 */
@Composable
fun MarkdownText(
    text: String,
    textColor: Color,
    fontSize: Int = 17,
    lineHeight: Int = 24,
    onTableTap: (headers: List<String>, rows: List<List<String>>) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    // Pre-process LaTeX-style math fragments to Unicode equivalents.
    // Done here (rather than in each block renderer) so the substitution
    // happens once per message, and so the parser sees the cleaned text.
    // Code fences are protected - source code with backslashes survives.
    val cleaned = remember(text) { translateMathSymbols(text) }
    val blocks = remember(cleaned) { parseBlocks(cleaned) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        blocks.forEach { block ->
            when (block) {
                is Block.Paragraph -> ParagraphBlock(block.text, textColor, fontSize, lineHeight)
                is Block.Header -> HeaderBlock(block.text, textColor, block.level)
                is Block.BulletList -> ListBlock(block.items, textColor, fontSize, lineHeight, numbered = false)
                is Block.NumberedList -> ListBlock(block.items, textColor, fontSize, lineHeight, numbered = true)
                is Block.CodeBlock -> CodeBlockView(block.code, block.language)
                is Block.Table -> TableChip(
                    headers = block.headers,
                    rows = block.rows,
                    // Bubble the tap up to the host (MainScreen) so the
                    // single dialog at app level can open. Previously
                    // we owned the dialog state per-MarkdownText, which
                    // caused multiple stacked dialogs across the chat
                    // and made later taps unresponsive.
                    onTap = { onTableTap(block.headers, block.rows) }
                )
                is Block.Image -> ImageBlock(url = block.url, alt = block.alt)
            }
        }
    }
}

// ---- Block models ----

private sealed class Block {
    data class Paragraph(val text: String) : Block()
    data class Header(val text: String, val level: Int) : Block()
    data class BulletList(val items: List<String>) : Block()
    data class NumberedList(val items: List<String>) : Block()
    data class CodeBlock(val code: String, val language: String?) : Block()
    /** A rendered markdown table: |a|b|c| / |---|---|---| / |x|y|z| */
    data class Table(val headers: List<String>, val rows: List<List<String>>) : Block()
    /**
     * An inline image from markdown syntax `![alt](url)` on its own line.
     * Used primarily for the model to surface visually-matched images
     * inline in chat (e.g. `find_image_match_online` STRONG matches).
     * The image is loaded async over HTTP via OkHttp + BitmapFactory.
     */
    data class Image(val url: String, val alt: String) : Block()
}

// ---- Block parser ----

private fun parseBlocks(source: String): List<Block> {
    val blocks = mutableListOf<Block>()
    val lines = source.split("\n")
    var i = 0

    while (i < lines.size) {
        val line = lines[i]

        // Code block: ```
        if (line.trimStart().startsWith("```")) {
            val fence = line.trimStart()
            val language = fence.removePrefix("```").trim().takeIf { it.isNotEmpty() }
            val code = StringBuilder()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                if (code.isNotEmpty()) code.append("\n")
                code.append(lines[i])
                i++
            }
            // consume closing fence if present
            if (i < lines.size) i++
            blocks.add(Block.CodeBlock(code.toString(), language))
            continue
        }

        // Blank line = paragraph separator
        if (line.isBlank()) {
            i++
            continue
        }

        // Image: ![alt](url) on its own line.
        // Used for inline image rendering, e.g. the model surfacing a
        // STRONG photo match returned by find_image_match_online.
        // Only matches when the entire trimmed line IS the image syntax;
        // image markdown embedded inside a paragraph is left to the
        // inline span parser (which will currently render it as text -
        // models should put images on their own line for inline display).
        val imageMatch = Regex("""^!\[([^]]*)]\(((?:https?://)[^)\s]+)\)$""")
            .find(line.trim())
        if (imageMatch != null) {
            val alt = imageMatch.groupValues[1]
            val url = imageMatch.groupValues[2]
            blocks.add(Block.Image(url = url, alt = alt))
            i++
            continue
        }

        // Header: #, ##, ###
        val headerMatch = Regex("^(#{1,3})\\s+(.+)$").find(line)
        if (headerMatch != null) {
            val level = headerMatch.groupValues[1].length
            blocks.add(Block.Header(headerMatch.groupValues[2], level))
            i++
            continue
        }

        // Bullet list: - item or * item
        if (Regex("^[-*]\\s+.+$").matches(line.trimStart())) {
            val items = mutableListOf<String>()
            while (i < lines.size && Regex("^[-*]\\s+.+$").matches(lines[i].trimStart())) {
                items.add(lines[i].trimStart().replaceFirst(Regex("^[-*]\\s+"), ""))
                i++
            }
            blocks.add(Block.BulletList(items))
            continue
        }

        // Numbered list: 1. item
        if (Regex("^\\d+\\.\\s+.+$").matches(line.trimStart())) {
            val items = mutableListOf<String>()
            while (i < lines.size && Regex("^\\d+\\.\\s+.+$").matches(lines[i].trimStart())) {
                items.add(lines[i].trimStart().replaceFirst(Regex("^\\d+\\.\\s+"), ""))
                i++
            }
            blocks.add(Block.NumberedList(items))
            continue
        }

        // Markdown table:
        //   | Date    | Numbers     | Jackpot |
        //   |---------|-------------|---------|
        //   | 24 Apr  | 25 26 30    | £14M    |
        //
        // Discriminator is the SEPARATOR row. A line that just looks like
        // "| something |" without a separator below it is treated as normal
        // text. The separator is a row of dashes in each cell, optionally
        // with alignment colons like |:---|---:|:---:|.
        if (line.trimStart().startsWith("|") &&
            i + 1 < lines.size &&
            isTableSeparatorLine(lines[i + 1])) {
            val headers = parseTableRow(line)
            i += 2  // consume header + separator
            val rows = mutableListOf<List<String>>()
            while (i < lines.size && lines[i].trimStart().startsWith("|") &&
                   !isTableSeparatorLine(lines[i])) {
                rows.add(parseTableRow(lines[i]))
                i++
            }
            blocks.add(Block.Table(headers, rows))
            continue
        }

        // Paragraph: consume until blank line or other block starts
        val paragraphLines = mutableListOf<String>()
        while (i < lines.size) {
            val l = lines[i]
            if (l.isBlank()) break
            if (l.trimStart().startsWith("```")) break
            if (Regex("^(#{1,3})\\s+.+$").matches(l)) break
            if (Regex("^[-*]\\s+.+$").matches(l.trimStart())) break
            if (Regex("^\\d+\\.\\s+.+$").matches(l.trimStart())) break
            // Stop on standalone image markdown ![alt](url) so it gets
            // routed through Block.Image rendering, not glued into prose.
            if (Regex("""^!\[([^]]*)]\(((?:https?://)[^)\s]+)\)$""")
                    .matches(l.trim())) break
            // Stop if a table is starting on the next line
            if (l.trimStart().startsWith("|") &&
                i + 1 < lines.size &&
                isTableSeparatorLine(lines[i + 1])) break
            paragraphLines.add(l)
            i++
        }
        if (paragraphLines.isNotEmpty()) {
            blocks.add(Block.Paragraph(paragraphLines.joinToString(" ").trim()))
        }
    }

    return blocks
}

// ---- Table helpers ----

/**
 * Detect the separator row between a table header and body. Examples:
 *   |---|---|---|
 *   | --- | --- |
 *   |:---|:---:|---:|
 * The cells must contain only dashes, optional surrounding colons, and
 * whitespace. We deliberately accept loose formatting (varying dash
 * counts, missing trailing |) since LLMs aren't always pedantic about it.
 */
private fun isTableSeparatorLine(line: String): Boolean {
    val trimmed = line.trim()
    if (!trimmed.startsWith("|") && !trimmed.contains("|")) return false
    val core = trimmed.removePrefix("|").removeSuffix("|")
    if (!core.contains("|")) {
        // Single-column "table" - require at least one |---| pattern
        return Regex("^\\s*:?-{3,}:?\\s*$").matches(core)
    }
    val cells = core.split("|").map { it.trim() }
    if (cells.isEmpty()) return false
    return cells.all { Regex("^:?-{3,}:?$").matches(it) }
}

/**
 * Split a table row into its cell contents. Strips the leading/trailing
 * pipes and trims each cell. Inline markdown (bold, italic, links, code)
 * inside cells is preserved as-is - parseInlineSpans handles it later.
 */
private fun parseTableRow(line: String): List<String> {
    val trimmed = line.trim().removePrefix("|").removeSuffix("|")
    return trimmed.split("|").map { it.trim() }
}

// ---- Inline span parser (bold/italic/inline code) ----

private fun parseInlineSpans(
    text: String,
    baseColor: Color
): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        val remaining = text.substring(i)

        // [link text](url) - markdown link syntax. URL may be http(s):// OR
        // bare www. - both accepted (we'll prepend https:// when opening
        // the www-only variant).
        val mdLinkMatch = Regex("""^\[([^]]+)]\(((?:https?://|www\.)[^)\s]+)\)""").find(remaining)
        if (mdLinkMatch != null) {
            val linkText = mdLinkMatch.groupValues[1]
            val rawUrl = mdLinkMatch.groupValues[2]
            val linkUrl = if (rawUrl.startsWith("www.")) "https://$rawUrl" else rawUrl
            // LinkAnnotation handles tap natively via Text's UriHandler -
            // no ClickableText needed, no custom pointerInput. The style
            // goes inside the link annotation itself so the link span
            // owns its appearance.
            withLink(
                LinkAnnotation.Url(
                    url = linkUrl,
                    styles = TextLinkStyles(
                        style = SpanStyle(
                            color = BabyBotAccent,
                            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline
                        )
                    )
                )
            ) {
                append(linkText)
            }
            i += mdLinkMatch.value.length
            continue
        }

        // <https://...> - markdown autolink syntax. Some LLM outputs wrap
        // URLs in angle brackets, which were previously rendered as plain
        // text because the bareUrl regex required the URL to be the first
        // thing in `remaining`.
        val autoLinkMatch = Regex("""^<((?:https?://|www\.)[^>\s]+)>""").find(remaining)
        if (autoLinkMatch != null) {
            val rawUrl = autoLinkMatch.groupValues[1]
            val url = if (rawUrl.startsWith("www.")) "https://$rawUrl" else rawUrl
            withLink(
                LinkAnnotation.Url(
                    url = url,
                    styles = TextLinkStyles(
                        style = SpanStyle(
                            color = BabyBotAccent,
                            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline
                        )
                    )
                )
            ) {
                append(rawUrl)
            }
            i += autoLinkMatch.value.length
            continue
        }

        // Bare URL - http(s)://... OR www.... up to whitespace or closing
        // paren or angle. Strip trailing sentence punctuation so "Visit
        // https://example.com." opens https://example.com not the period.
        val bareUrlMatch = Regex("""^((?:https?://|www\.)[^\s)<>]+)""").find(remaining)
        if (bareUrlMatch != null) {
            var matchedUrl = bareUrlMatch.groupValues[1]
            // Strip trailing punctuation that's almost certainly part of
            // the sentence, not the URL: , . ; : ! ? ) ] }
            val trailingChars = ",.;:!?)]}"
            while (matchedUrl.isNotEmpty() && trailingChars.contains(matchedUrl.last())) {
                matchedUrl = matchedUrl.dropLast(1)
            }
            if (matchedUrl.isNotEmpty()) {
                val url = if (matchedUrl.startsWith("www.")) "https://$matchedUrl" else matchedUrl
                withLink(
                    LinkAnnotation.Url(
                        url = url,
                        styles = TextLinkStyles(
                            style = SpanStyle(
                                color = BabyBotAccent,
                                textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline
                            )
                        )
                    )
                ) {
                    append(matchedUrl)
                }
                i += matchedUrl.length
                continue
            } else {
                // Degenerate: regex matched but post-strip is empty.
                // Advance past the original match to avoid infinite loop,
                // dropping into the bold/italic/etc fallthrough below.
                // Render as plain text.
                withStyle(SpanStyle(color = baseColor)) {
                    append(bareUrlMatch.value)
                }
                i += bareUrlMatch.value.length
                continue
            }
        }

        // **bold** (two asterisks)
        val boldMatch = Regex("^\\*\\*([^*]+?)\\*\\*").find(remaining)
        if (boldMatch != null) {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = baseColor)) {
                append(boldMatch.groupValues[1])
            }
            i += boldMatch.value.length
            continue
        }

        // *italic* (single asterisk, not followed by another asterisk)
        val italicMatch = Regex("^\\*([^*]+?)\\*(?!\\*)").find(remaining)
        if (italicMatch != null) {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = baseColor)) {
                append(italicMatch.groupValues[1])
            }
            i += italicMatch.value.length
            continue
        }

        // `inline code`
        val codeMatch = Regex("^`([^`]+?)`").find(remaining)
        if (codeMatch != null) {
            withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = BabyBotBlack.copy(alpha = 0.5f),
                    color = BabyBotAccent
                )
            ) {
                append(" ${codeMatch.groupValues[1]} ")
            }
            i += codeMatch.value.length
            continue
        }

        // Plain char
        withStyle(SpanStyle(color = baseColor)) {
            append(text[i])
        }
        i++
    }
}

// ---- Block renderers ----

@Composable
private fun ParagraphBlock(
    text: String,
    color: Color,
    fontSize: Int,
    lineHeight: Int
) {
    val annotated = parseInlineSpans(text, color)
    Text(
        text = annotated,
        style = androidx.compose.ui.text.TextStyle(
            color = color,
            fontSize = fontSize.sp,
            lineHeight = lineHeight.sp
        )
    )
}

@Composable
private fun HeaderBlock(text: String, color: Color, level: Int) {
    val size = when (level) {
        1 -> 22
        2 -> 19
        else -> 17
    }
    val annotated = parseInlineSpans(text, color)
    Text(
        text = annotated,
        style = androidx.compose.ui.text.TextStyle(
            color = color,
            fontSize = size.sp,
            fontWeight = FontWeight.Bold,
            lineHeight = (size + 6).sp
        ),
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
    )
}

@Composable
private fun ListBlock(
    items: List<String>,
    color: Color,
    fontSize: Int,
    lineHeight: Int,
    numbered: Boolean
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEachIndexed { index, item ->
            Row {
                Text(
                    text = if (numbered) "${index + 1}." else "•",
                    color = BabyBotAccent,
                    fontSize = fontSize.sp,
                    lineHeight = lineHeight.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.widthIn(min = 24.dp)
                )
                val annotated = parseInlineSpans(item, color)
                Text(
                    text = annotated,
                    style = androidx.compose.ui.text.TextStyle(
                        color = color,
                        fontSize = fontSize.sp,
                        lineHeight = lineHeight.sp
                    ),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun CodeBlockView(code: String, language: String?) {
    val ctx = LocalContext.current
    val scrollState = rememberScrollState()
    var justCopied by remember { mutableStateOf(false) }

    // The block: language label + scrollable code + floating copy button.
    // The copy button is positioned ABOVE the code (overlaid), anchored to the
    // top-right of the block itself. It doesn't scroll with the code
    // horizontally because it sits in the parent Box coordinate space, not
    // inside the horizontally-scrollable area. It also doesn't leave the block
    // when you scroll the chat vertically because it belongs to this block's
    // layout tree.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            // Use BabyBotCard (slightly LIGHTER than page bg) so the code
            // block pops against the chat background when rendered outside
            // a bubble (de-bubbled assistant messages). Inside a bubble it
            // still reads clearly because BabyBotCard is the bubble bg too -
            // the rounded clip + slight padding break the boundary visually.
            .background(BabyBotCard)
    ) {
        // Scrollable code content, with padding at top for label and right for
        // copy button so those overlays don't obscure anything.
        SelectionContainer {
            Text(
                text = CodeHighlighter.highlight(code, language),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .horizontalScroll(scrollState)
                    .padding(
                        start = 12.dp,
                        end = 48.dp,   // leaves room for copy button
                        top = 28.dp,   // leaves room for language label
                        bottom = 10.dp
                    )
            )
        }

        // Language label - top-left, inside the block, doesn't scroll
        Text(
            text = language ?: "code",
            color = BabyBotSubtext,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )

        // Copy button - top-right corner of the block, overlaid on the code.
        // Stays pinned to the corner regardless of horizontal scroll.
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (justCopied) {
                Text(
                    text = "Copied",
                    color = BabyBotAccent,
                    fontSize = 11.sp
                )
                Spacer(Modifier.width(6.dp))
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(6.dp))
                    // Darker than the code-block bg (Card) so it reads as
                    // a distinct affordance against the lightened block.
                    .background(BabyBotBlack.copy(alpha = 0.5f))
                    .clickable {
                        copyToClipboard(ctx, code)
                        justCopied = true
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = "Copy",
                    tint = BabyBotAccent,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }

    // Reset copied indicator after 1.5s
    LaunchedEffect(justCopied) {
        if (justCopied) {
            kotlinx.coroutines.delay(1500)
            justCopied = false
        }
    }
}

private fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("BabyBot code", text))
}

/**
 * Inline image block rendered from markdown `![alt](url)` on its own line.
 *
 * The model uses this to surface visually-matched images (e.g. from
 * `find_image_match_online` STRONG matches) inline next to its answer.
 * Standalone images are rendered full-width within the chat bubble,
 * height-capped so a panoramic image doesn't push everything else off
 * the screen. ContentScale.Fit preserves the aspect ratio so the image
 * looks right regardless of whether it's portrait, square, or landscape.
 *
 * Three states:
 *  - loading: small spinner centered in a placeholder box
 *  - success: actual bitmap displayed, scaled to fit
 *  - failure: broken-image icon + the alt text as caption (so the user
 *    still gets the textual context)
 */
@Composable
private fun ImageBlock(url: String, alt: String) {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    // Tap-to-open-fullscreen: when true, show the URL viewer dialog
    // on top, which gives the user pinch-zoom + download + close.
    var viewerOpen by remember(url) { mutableStateOf(false) }

    LaunchedEffect(url) {
        try {
            val bmp = withContext(Dispatchers.IO) { fetchBitmapForMarkdown(url) }
            if (bmp != null) bitmap = bmp else failed = true
        } catch (_: Exception) {
            failed = true
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 120.dp, max = 280.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(BabyBotCard)
            .clickable(enabled = bitmap != null) { viewerOpen = true },
        contentAlignment = Alignment.Center
    ) {
        when {
            bitmap != null -> Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = alt.ifEmpty { "Image" },
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
            failed -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.BrokenImage,
                    contentDescription = null,
                    tint = BabyBotSubtext,
                    modifier = Modifier.size(32.dp)
                )
                if (alt.isNotEmpty()) {
                    Text(
                        text = alt,
                        color = BabyBotSubtext,
                        fontSize = 13.sp
                    )
                }
            }
            else -> CircularProgressIndicator(
                color = BabyBotAccent,
                strokeWidth = 2.dp,
                modifier = Modifier.size(24.dp)
            )
        }
    }

    // Fullscreen viewer with pinch-zoom + save + close. Reuses the
    // existing dialog patterns (lives in ImageViewerDialog.kt) so the
    // UX matches what users already know from tapping their own
    // attached photos.
    if (viewerOpen) {
        UrlImageViewerDialog(
            url = url,
            onDismiss = { viewerOpen = false }
        )
    }
}

/**
 * Download and decode a remote image to a Bitmap. Returns null on any
 * failure (HTTP error, decode error, network exception). Mirrors the
 * pattern used by [SearchImageCard]'s private fetchBitmap; duplicated
 * here rather than promoted to a shared helper because the call sites
 * are in different files and the helper is only ~15 lines.
 */
private fun fetchBitmapForMarkdown(url: String): Bitmap? {
    return try {
        val req = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"
            )
            .get()
            .build()
        HttpClientHolder.client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val bytes = response.body?.bytes() ?: return@use null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    } catch (_: Exception) {
        null
    }
}

/**
 * Compact in-chat preview of a markdown table. Shows the column
 * headers as a title line and the row count, plus a hint to tap.
 * Tapping opens the [TableViewerDialog] for fullscreen viewing.
 *
 * Replaces the old inline TableBlock. Inline rendering kept hitting
 * nested-scroll gesture conflicts with the parent LazyColumn that
 * made horizontal table swipes unreliable. Moving the actual rendering
 * to a fullscreen dialog sidesteps the problem entirely - the dialog
 * has no scrollable parent, so both horizontalScroll and verticalScroll
 * work natively without gesture tricks.
 */
@Composable
private fun TableChip(
    headers: List<String>,
    rows: List<List<String>>,
    onTap: () -> Unit
) {
    // Preview strategy: show up to 3 columns and 3 data rows, with
    // truncated cell text. Gives the user a real glance at the data
    // instead of just a row count. If the table is bigger than the
    // preview, we add visual "..." cues so they know there's more.
    val previewColCount = minOf(headers.size, 3).coerceAtLeast(1)
    val previewRowCount = minOf(rows.size, 3)
    val hasMoreCols = headers.size > previewColCount
    val hasMoreRows = rows.size > previewRowCount

    val previewHeaders = headers.take(previewColCount)
    val previewRows = rows.take(previewRowCount).map { it.take(previewColCount) }

    val borderColor = baby.bot.app.ui.theme.BabyBotBorder
    val accentColor = baby.bot.app.ui.theme.BabyBotAccent
    val textColor = baby.bot.app.ui.theme.BabyBotText
    val subtextColor = baby.bot.app.ui.theme.BabyBotSubtext

    fun trimCell(s: String, max: Int = 14): String =
        if (s.length > max) s.take(max - 1) + "…" else s

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            // Use BabyBotCard so the table chip is visible against the
            // chat background outside a bubble. Inside a bubble it still
            // reads as a contained element thanks to its border + radius.
            .background(baby.bot.app.ui.theme.BabyBotCard)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable { onTap() }
    ) {
        // Inner grid takes the full chip area - no outer padding so the
        // cells touch the rounded border on all four sides. This was the
        // "missing sides + bottom" bug: previously an 8dp pad sat between
        // the border and the grid, leaving the cells visually unclosed.
        // Mini grid preview. Each cell shows truncated content; the
        // "..." marker columns/rows hint at hidden data.
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(accentColor.copy(alpha = 0.12f))
                    .height(IntrinsicSize.Min)
            ) {
                previewHeaders.forEachIndexed { col, cell ->
                    if (col > 0) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(borderColor)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = trimCell(cell),
                            color = textColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }
                if (hasMoreCols) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(borderColor)
                    )
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = "…",
                            color = subtextColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            // Body rows
            previewRows.forEach { row ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(borderColor)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                ) {
                    row.forEachIndexed { col, cell ->
                        if (col > 0) {
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(borderColor)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = trimCell(cell),
                                color = textColor,
                                fontSize = 12.sp,
                                maxLines = 1
                            )
                        }
                    }
                    if (hasMoreCols) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(borderColor)
                        )
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = "…",
                                color = subtextColor,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
            // "More rows" row marker - separator + a row of "..." cells.
            if (hasMoreRows) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(borderColor)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                ) {
                    repeat(previewColCount) { col ->
                        if (col > 0) {
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(borderColor)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = "…",
                                color = subtextColor,
                                fontSize = 12.sp
                            )
                        }
                    }
                    if (hasMoreCols) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(borderColor)
                        )
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = "…",
                                color = subtextColor,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }
        // Divider between the grid and the footer row so the grid feels
        // properly closed off at the bottom.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(borderColor)
        )
        // Footer line: row × col count and tap hint, plus chevron.
        // Has its own padding so it doesn't touch the chip's rounded
        // edge or the grid's bottom border directly above.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Text(
                text = "${rows.size} row${if (rows.size == 1) "" else "s"} × ${headers.size} col${if (headers.size == 1) "" else "s"} · tap to view",
                color = subtextColor,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "›",
                color = accentColor,
                fontSize = 18.sp
            )
        }
    }
}

/**
 * Fullscreen dialog that renders the actual table with both-axis
 * scroll. No LazyColumn parent here - this is a sibling of the main
 * Activity surface - so horizontalScroll and verticalScroll work
 * natively without gesture-classification fights.
 *
 * Layout:
 *  - Top bar with title + close button
 *  - Inner panel with horizontalScroll + verticalScroll, holding the
 *    actual table headers + body rows
 *
 * The table itself uses IntrinsicSize.Max so each column sizes to its
 * widest cell - no truncation, no awkward wrap.
 */
@Composable
internal fun TableViewerDialog(
    headers: List<String>,
    rows: List<List<String>>,
    onDismiss: () -> Unit
) {
    val columnCount = maxOf(
        headers.size,
        rows.maxOfOrNull { it.size } ?: 0
    )
    if (columnCount == 0) {
        // Nothing to show - dismiss immediately to avoid an empty dialog.
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    fun padded(row: List<String>): List<String> =
        if (row.size >= columnCount) row.take(columnCount)
        else row + List(columnCount - row.size) { "" }

    val paddedHeaders = padded(headers)
    val paddedRows = rows.map { padded(it) }

    val hScroll = rememberScrollState()
    val vScroll = rememberScrollState()
    val borderColor = baby.bot.app.ui.theme.BabyBotBorder
    val accentColor = baby.bot.app.ui.theme.BabyBotAccent
    val textColor = baby.bot.app.ui.theme.BabyBotText
    val subtextColor = baby.bot.app.ui.theme.BabyBotSubtext
    val surfaceColor = baby.bot.app.ui.theme.BabyBotSurface
    val cellHPad = 12.dp
    val cellVPad = 8.dp

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(baby.bot.app.ui.theme.BabyBotBlack)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top inset spacing so the title doesn't collide with
                // the system clock/battery icons.
                Spacer(modifier = Modifier.statusBarsPadding())

                // Title row - small, just label + dimensions. No close
                // button here - we put close at the bottom for better
                // thumb reach.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Table",
                        color = textColor,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${paddedRows.size} × $columnCount",
                        color = subtextColor,
                        fontSize = 13.sp
                    )
                }

                // Scrollable table panel. Wrapped in a bordered rounded
                // container with margin from screen edges so it reads as
                // a discrete "panel" rather than naked content against
                // the background. The rounded clip + border give it
                // visual polish.
                //
                // weight(1f) makes this stretch to fill all space between
                // the title row above and the close-button bar below.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(surfaceColor)
                        .border(1.dp, borderColor, RoundedCornerShape(12.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .horizontalScroll(hScroll)
                            .verticalScroll(vScroll)
                            .padding(12.dp)
                    ) {
                        Column(modifier = Modifier.width(IntrinsicSize.Max)) {
                            // Top edge of the grid - horizontal line above
                            // the header row. Without this the header cells
                            // sit "open" on top, only relying on the panel
                            // border 12dp away which reads disconnected.
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(borderColor)
                            )
                            // Header row.
                            Row(
                                modifier = Modifier
                                    .background(accentColor.copy(alpha = 0.15f))
                                    .height(IntrinsicSize.Min)
                            ) {
                                // Left edge of the grid - vertical line
                                // before the first header cell, mirrored
                                // for every body row below.
                                Box(
                                    modifier = Modifier
                                        .width(1.dp)
                                        .fillMaxHeight()
                                        .background(borderColor)
                                )
                                paddedHeaders.forEachIndexed { col, cell ->
                                    if (col > 0) {
                                        Box(
                                            modifier = Modifier
                                                .width(1.dp)
                                                .fillMaxHeight()
                                                .background(borderColor)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .padding(
                                                horizontal = cellHPad,
                                                vertical = cellVPad
                                            )
                                    ) {
                                        Text(
                                            text = cell,
                                            color = textColor,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                // Right edge of the grid - vertical line
                                // after the last header cell.
                                Box(
                                    modifier = Modifier
                                        .width(1.dp)
                                        .fillMaxHeight()
                                        .background(borderColor)
                                )
                            }
                            // Body rows.
                            paddedRows.forEach { row ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(1.dp)
                                        .background(borderColor)
                                )
                                Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                                    // Left edge of body row.
                                    Box(
                                        modifier = Modifier
                                            .width(1.dp)
                                            .fillMaxHeight()
                                            .background(borderColor)
                                    )
                                    row.forEachIndexed { col, cell ->
                                        if (col > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .width(1.dp)
                                                    .fillMaxHeight()
                                                    .background(borderColor)
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .padding(
                                                    horizontal = cellHPad,
                                                    vertical = cellVPad
                                                )
                                        ) {
                                            Text(
                                                text = parseInlineSpans(cell, textColor),
                                                color = textColor,
                                                fontSize = 14.sp
                                            )
                                        }
                                    }
                                    // Right edge of body row.
                                    Box(
                                        modifier = Modifier
                                            .width(1.dp)
                                            .fillMaxHeight()
                                            .background(borderColor)
                                    )
                                }
                            }
                            // Bottom edge of the grid - horizontal line
                            // below the last body row. Closes the grid.
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(borderColor)
                            )
                        }
                    }
                }

                // Bottom close button row. Big touch target, easy thumb
                // reach. Solid background so it stands out from the
                // dark surface above.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(24.dp))
                            .background(accentColor)
                            .clickable { onDismiss() }
                            .padding(horizontal = 48.dp, vertical = 14.dp)
                    ) {
                        Text(
                            text = "Close",
                            color = baby.bot.app.ui.theme.BabyBotBlack,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Bottom inset for gesture-nav bar.
                Spacer(modifier = Modifier.navigationBarsPadding())
            }
        }
    }
}


// ============================================================================
// LaTeX-style math -> Unicode translation
// ============================================================================
//
// LLMs trained on scientific text often emit math as LaTeX fragments
// (\sqrt{x}, \pi, ^2, $...$, \frac{a}{b}). Without translation the user
// sees raw backslash commands. We translate the common cases to Unicode
// so simple expressions read as intended.
//
// Constraints:
//  - Don't touch text inside fenced code blocks (``` ... ```) - source
//    code with backslashes and dollar signs must render verbatim.
//  - Don't try to handle nested LaTeX or anything beyond simple cases.
//    A real LaTeX renderer is out of scope; we're optimising for the
//    99% case of "model wrote sqrt(2) inline in chat".
//
// Coverage:
//  - Greek letters: \pi, \theta, \alpha ... -> π, θ, α ...
//  - Operators: \times, \div, \pm, \neq, \leq, \geq, \infty, \approx
//  - Roots: \sqrt{x} -> √(x), \sqrt[n]{x} -> ⁿ√(x) where n is 0..9
//  - Powers/subscripts: x^2, x^3, x_2 (only single-digit superscripts)
//  - Fractions: \frac{a}{b} -> (a)/(b) - readable, not pretty
//  - Math delimiters: $...$ and $$...$$ stripped (content kept)

private fun translateMathSymbols(text: String): String {
    if (text.isEmpty()) return text

    // Split on triple-backtick fences so we can pass code blocks through
    // untouched. Even-indexed segments are prose; odd-indexed are code.
    val parts = text.split("```")
    val out = StringBuilder(text.length)
    for ((i, part) in parts.withIndex()) {
        if (i % 2 == 1) {
            // Inside a code fence: re-attach the fences and the source
            // verbatim. (If the input was malformed - odd number of
            // fences - we still preserve the trailing chunk as-is.)
            out.append("```").append(part)
            if (i < parts.size - 1) out.append("```")
        } else {
            out.append(translateProseMathSymbols(part))
            if (i < parts.size - 1) out.append("```")
        }
    }
    return out.toString()
}

private fun translateProseMathSymbols(prose: String): String {
    var s = prose

    // Strip $$ ... $$ display math delimiters (keep content). Done first
    // because $$ is a longer prefix; doing $ first would consume them.
    s = Regex("""\$\$([^$]+)\$\$""").replace(s, "$1")
    // Strip $ ... $ inline math delimiters (keep content). Match must
    // not cross newlines so we don't accidentally consume two unrelated
    // dollar signs.
    s = Regex("""\$([^$\n]+)\$""").replace(s, "$1")

    // \frac{a}{b} -> (a)/(b). Greedy matches inside braces are safe
    // for simple cases; nested fractions won't render perfectly but
    // won't break either.
    s = Regex("""\\frac\{([^{}]+)\}\{([^{}]+)\}""").replace(s, "($1)/($2)")

    // \sqrt[n]{x} -> ⁿ√(x) - only when n is a single digit
    s = Regex("""\\sqrt\[(\d)\]\{([^{}]+)\}""").replace(s) { m ->
        val n = m.groupValues[1].toInt()
        val sup = SUPERSCRIPT_DIGITS[n]
        "$sup√(${m.groupValues[2]})"
    }
    // \sqrt{x} -> √(x)
    s = Regex("""\\sqrt\{([^{}]+)\}""").replace(s, "√($1)")

    // ^N -> ⁿ where N is a single digit. Only after an alphanumeric or
    // closing paren so we don't munge things like "^^^" or "^abc".
    s = Regex("""([a-zA-Z0-9\)\]])\^(\d)""").replace(s) { m ->
        val base = m.groupValues[1]
        val digit = m.groupValues[2].toInt()
        "$base${SUPERSCRIPT_DIGITS[digit]}"
    }

    // _N -> ₙ where N is a single digit, only after alphanumeric.
    // Common in chemistry (H_2 O) and indexed variables (x_1).
    s = Regex("""([a-zA-Z0-9\)\]])_(\d)""").replace(s) { m ->
        val base = m.groupValues[1]
        val digit = m.groupValues[2].toInt()
        "$base${SUBSCRIPT_DIGITS[digit]}"
    }

    // Greek + operators. Order matters slightly: longer command names
    // first so \theta isn't half-matched by a shorter prefix.
    for ((cmd, repl) in LATEX_REPLACEMENTS) {
        // Word-boundary \b doesn't work after a backslash in regex (it's
        // already a boundary). Match the command followed by anything
        // that isn't an alpha character (so \pi doesn't match \pim).
        s = s.replace(Regex("""\\$cmd(?![a-zA-Z])"""), repl)
    }

    return s
}

private val SUPERSCRIPT_DIGITS = arrayOf(
    "⁰", "¹", "²", "³", "⁴", "⁵", "⁶", "⁷", "⁸", "⁹"
)

private val SUBSCRIPT_DIGITS = arrayOf(
    "₀", "₁", "₂", "₃", "₄", "₅", "₆", "₇", "₈", "₉"
)

// Pairs of (latex_command_without_backslash, unicode). Order: longer
// commands first within each section so prefixes don't shadow them.
private val LATEX_REPLACEMENTS: List<Pair<String, String>> = listOf(
    // Operators (multi-char first)
    "approx" to "≈",
    "infty" to "∞",
    "times" to "×",
    "cdot" to "·",
    "div" to "÷",
    "neq" to "≠",
    "leq" to "≤",
    "geq" to "≥",
    "pm" to "±",
    "mp" to "∓",
    "sum" to "∑",
    "prod" to "∏",
    "int" to "∫",
    "partial" to "∂",
    "nabla" to "∇",
    "forall" to "∀",
    "exists" to "∃",
    "in" to "∈",
    "notin" to "∉",
    "subset" to "⊂",
    "supset" to "⊃",
    "cup" to "∪",
    "cap" to "∩",
    "rightarrow" to "→",
    "leftarrow" to "←",
    "Rightarrow" to "⇒",
    "Leftarrow" to "⇐",
    "to" to "→",

    // Greek lowercase
    "alpha" to "α",
    "beta" to "β",
    "gamma" to "γ",
    "delta" to "δ",
    "epsilon" to "ε",
    "zeta" to "ζ",
    "eta" to "η",
    "theta" to "θ",
    "iota" to "ι",
    "kappa" to "κ",
    "lambda" to "λ",
    "mu" to "μ",
    "nu" to "ν",
    "xi" to "ξ",
    "omicron" to "ο",
    "pi" to "π",
    "rho" to "ρ",
    "sigma" to "σ",
    "tau" to "τ",
    "upsilon" to "υ",
    "phi" to "φ",
    "chi" to "χ",
    "psi" to "ψ",
    "omega" to "ω",

    // Greek uppercase
    "Alpha" to "Α",
    "Beta" to "Β",
    "Gamma" to "Γ",
    "Delta" to "Δ",
    "Epsilon" to "Ε",
    "Zeta" to "Ζ",
    "Eta" to "Η",
    "Theta" to "Θ",
    "Iota" to "Ι",
    "Kappa" to "Κ",
    "Lambda" to "Λ",
    "Mu" to "Μ",
    "Nu" to "Ν",
    "Xi" to "Ξ",
    "Pi" to "Π",
    "Rho" to "Ρ",
    "Sigma" to "Σ",
    "Tau" to "Τ",
    "Upsilon" to "Υ",
    "Phi" to "Φ",
    "Chi" to "Χ",
    "Psi" to "Ψ",
    "Omega" to "Ω"
)
