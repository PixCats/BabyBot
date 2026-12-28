package baby.bot.app.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import baby.bot.app.ui.theme.*
import kotlinx.coroutines.delay

/**
 * What to show in the floating area.
 */
sealed class FloatingContent {
    /** The user's own message, flashed briefly before the AI responds. */
    data class UserMessage(val text: String) : FloatingContent()
    /** The AI's streaming or final response text. */
    data class AssistantResponse(val text: String, val isComplete: Boolean) : FloatingContent()
    /** A tool bubble summary, e.g. "🔧 set_timer(180s)  ↳ Timer set". */
    data class ToolActivity(val text: String) : FloatingContent()
    /** Nothing to show. */
    data object None : FloatingContent()
}

/**
 * Renders a semi-transparent text overlay positioned below the eyes.
 * Automatically fades out based on the content type:
 *  - User message: stays ~1.5s then fades as assistant starts responding
 *  - Assistant response: stays while streaming, fades ~4s after Done
 *  - Tool activity: fades ~2.5s after appearing
 */
@Composable
fun FloatingResponse(
    content: FloatingContent,
    modifier: Modifier = Modifier,
    // When a bright seasonal scene is active behind the eyes, the default
    // near-white assistant text is invisible. Flip it to dark in that case.
    // Only affects AssistantResponse; UserMessage/ToolActivity use the cyan
    // accent which reads fine on both light and dark backgrounds.
    seasonActive: Boolean = false
) {
    // Track what we last showed so we can trigger fade timers on transitions
    var currentContent by remember { mutableStateOf<FloatingContent>(FloatingContent.None) }
    var visible by remember { mutableStateOf(false) }

    // Replace the displayed content whenever new content arrives
    LaunchedEffect(content) {
        when (content) {
            is FloatingContent.None -> {
                // Just fade out whatever we had
                visible = false
            }
            else -> {
                currentContent = content
                visible = true
            }
        }
    }

    // Fade-out timers per content type
    LaunchedEffect(content) {
        when (content) {
            is FloatingContent.UserMessage -> {
                // User message is brief - fades after 2s to give room for assistant response
                delay(2_000)
                if (currentContent === content) visible = false
            }
            is FloatingContent.AssistantResponse -> {
                if (content.isComplete) {
                    // Response is done streaming - start fade countdown
                    delay(4_500)
                    if (currentContent === content) visible = false
                }
                // If not complete, stay visible while streaming
            }
            is FloatingContent.ToolActivity -> {
                delay(2_500)
                if (currentContent === content) visible = false
            }
            else -> {}
        }
    }

    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = if (visible) 200 else 800),
        label = "floatingAlpha"
    )

    if (alpha < 0.02f && !visible) return

    val current = currentContent
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .alpha(alpha),
        contentAlignment = Alignment.Center
    ) {
        when (current) {
            is FloatingContent.UserMessage -> {
                Text(
                    text = current.text,
                    color = BabyBotAccent.copy(alpha = 0.7f),
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                    maxLines = 3
                )
            }
            is FloatingContent.AssistantResponse -> {
                Text(
                    text = truncate(stripMarkdownForDisplay(current.text), maxChars = 280),
                    color = if (seasonActive) {
                        androidx.compose.ui.graphics.Color(0xFF111111).copy(alpha = 0.9f)
                    } else {
                        BabyBotText.copy(alpha = 0.85f)
                    },
                    fontSize = 16.sp,
                    lineHeight = 22.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 6
                )
            }
            is FloatingContent.ToolActivity -> {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(BabyBotAccent.copy(alpha = 0.12f))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = current.text,
                        color = BabyBotAccent.copy(alpha = 0.9f),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )
                }
            }
            is FloatingContent.None -> { /* nothing */ }
        }
    }
}

private fun truncate(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    return text.take(maxChars).trimEnd() + "…"
}

/**
 * Strip markdown formatting characters for display in the floating
 * overlay, which renders raw text (not markdown). Without this, the
 * user sees literal "### Title" or "**bold**" markers on screen
 * during assistant streaming. We keep emojis (read fine visually).
 *
 * Mirrors TtsManager.cleanTextForSpeech but slightly less aggressive
 * (keeps emojis, doesn't touch tool-bubble prefixes which never reach
 * here).
 */
private fun stripMarkdownForDisplay(text: String): String {
    var t = text
    // Drop leading header markers: "### Title" -> "Title"
    t = t.replace(Regex("(?m)^#{1,6}\\s+"), "")
    // Drop leading blockquote markers: "> quoted" -> "quoted"
    t = t.replace(Regex("(?m)^>\\s+"), "")
    // Drop leading unordered list markers: "- item" -> "item"
    t = t.replace(Regex("(?m)^[-*+]\\s+"), "")
    // Drop leading ordered list markers: "1. item" -> "item"
    t = t.replace(Regex("(?m)^\\d+\\.\\s+"), "")
    // Drop inline emphasis/code markers
    t = t.replace(Regex("[*_`~]+"), "")
    // Collapse whitespace
    t = t.replace(Regex("\\s+"), " ").trim()
    return t
}
