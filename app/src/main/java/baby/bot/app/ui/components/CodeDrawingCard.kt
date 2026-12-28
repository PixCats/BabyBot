package baby.bot.app.ui.components

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import baby.bot.draw.code.CodePage
import baby.bot.draw.code.CodeVideo
import baby.bot.draw.code.CodeView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The program of a draw_code message, or null if it is another kind of living drawing. */
internal fun drawingCode(json: String): String? = if (!json.startsWith("{\"code\"")) null else try {
    com.google.gson.JsonParser.parseString(json).asJsonObject.get("code")?.asString
} catch (_: Exception) { null }

/** A drawing program of the AI in the chat: moves on its own, tap = full screen. */
@Composable
fun CodeDrawingCard(code: String, id: Long = 0) {
    var full by remember { mutableStateOf(false) }; var asked by remember { mutableStateOf(false) }; var error by remember(code) { mutableStateOf<String?>(null) }
    var small by remember(code) { mutableStateOf<CodeView?>(null) }; var still by remember(code) { mutableStateOf<Bitmap?>(null) }
    fun close() { full = false; asked = false; small?.paused = false; still = null }
    val shape = remember(code) { CodePage.size(code) }; val ratio = shape.ratio
    val tallest = (LocalConfiguration.current.screenHeightDp * (if (ratio < 1f) 0.5f else 0.38f)).dp
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        val h = minOf(maxWidth / ratio, tallest)
        Box(Modifier.size(h * ratio, h).clip(RoundedCornerShape(12.dp)).background(Color(0xFF161B26))) {
            key(code) { AndroidView(factory = { CodeView(it, code).also { v -> v.onError = { e -> error = e }; small = v } }, onRelease = { it.close() }, modifier = Modifier.fillMaxSize()) }
            // on top, so that the page never gets a touch and the chat can be scrolled
            Box(Modifier.fillMaxSize().clickable(onClickLabel = "Full screen") {
                val v = small; if (v == null || asked || error != null) return@clickable
                asked = true; v.picture(shape.width(750_000)) { b -> still = b; v.paused = true; full = true }
            })
            error?.let { Text("This drawing stopped: $it", color = Color.LightGray, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center).padding(16.dp)) }
        }
    }
    val looking by baby.bot.app.tools.builtin.CodeDrawTool.looking.collectAsState(); val state by baby.bot.app.managers.StateManager.botState.collectAsState()
    val looks = looking == id && id != 0L && state != baby.bot.app.model.BabyBotState.IDLE
    Text(if (looks) "drawn by code · having a look at it…" else "drawn by code · tap for full screen", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp))

    if (full) Dialog(onDismissRequest = { close() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            var view by remember { mutableStateOf<CodeView?>(null) }; val ctx = LocalContext.current; val scope = rememberCoroutineScope()
            var ready by remember { mutableStateOf(false) }; val cover by animateFloatAsState(if (ready) 0f else 1f, tween(if (ready) 300 else 0), label = "cover")
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val w = minOf(maxWidth, maxHeight * ratio)
                Box(Modifier.size(w, w / ratio)) {
                    // a new size (turned, unfolded) gets a new page with as many pixels as it can show
                    key(w) { AndroidView(factory = { CodeView(it, code, small?.time ?: 0f).also { v -> v.onReady = { ready = true }; view = v } }, onRelease = { it.close() }, modifier = Modifier.fillMaxSize()) }
                    still?.let { if (cover > 0f) Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), alpha = cover, contentScale = ContentScale.FillBounds) }
                }
            }
            IconButton(onClick = { close() }, modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f))) {
                Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
            }
            IconButton(
                onClick = {
                    view?.picture(shape.width(4_320_000)) { bmp ->
                        scope.launch {
                            val ok = bmp != null && withContext(Dispatchers.IO) { saveBitmapToGallery(ctx, bmp) }
                            Toast.makeText(ctx, if (ok) "Saved to gallery" else "Could not save", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                modifier = Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(8.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f))
            ) { Icon(Icons.Filled.Download, contentDescription = "Save picture", tint = Color.White) }
            var made by remember { mutableStateOf<Float?>(null) }
            Row(Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(start = 64.dp, top = 8.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)), verticalAlignment = Alignment.CenterVertically) {
                IconButton(enabled = made == null, onClick = {
                    made = 0f; view?.paused = true
                    scope.launch {
                        val ok = CodeVideo.save(ctx, code, 8, view?.time ?: 0f) { made = it }
                        made = null; view?.paused = false; Toast.makeText(ctx, if (ok) "Video saved to gallery" else "Could not make the video", Toast.LENGTH_SHORT).show()
                    }
                }) { Icon(Icons.Filled.Videocam, contentDescription = "Save video", tint = Color.White) }
                made?.let { Text("painting the video… ${(it * 100).toInt()}%", color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(end = 16.dp)) }
            }
        }
    }
}
