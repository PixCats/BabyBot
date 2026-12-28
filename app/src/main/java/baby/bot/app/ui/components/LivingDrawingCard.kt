package baby.bot.app.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import baby.bot.draw.living.LivingEngine
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import baby.bot.draw.living.LivingView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A living drawing in the chat: moves on its own, sideways drag moves the sun, tap = full screen. */
@Composable
fun LivingDrawingCard(json: String) {
    val scene = remember(json) { LivingView.read(json) } ?: return
    var full by remember { mutableStateOf(false) }
    var small by remember(json) { mutableStateOf<LivingView?>(null) }; var still by remember(json) { mutableStateOf<Bitmap?>(null) }
    fun close() { full = false; small?.paused = false; still = null }
    // 4:3, but never taller than the chat panel can show (unfolded phones, tablets, sideways)
    val tallest = (LocalConfiguration.current.screenHeightDp * 0.38f).dp
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) { Box(
        Modifier
            .fillMaxWidth()
            .height(minOf(maxWidth * 0.75f, tallest))
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF161B26))
    ) {
        // the small one rests while the big one is open, and its picture fills the screen until that is ready
        AndroidView(factory = { LivingView(it, scene, free = false) { small?.let { v -> still = v.bitmap; v.paused = true }; full = true }.also { v -> small = v } }, modifier = Modifier.fillMaxSize())
    } }
    Text("living drawing · drag to move the sun", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp))

    if (full) Dialog(onDismissRequest = { close() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            var view by remember { mutableStateOf<LivingView?>(null) }; val ctx = LocalContext.current; val scope = rememberCoroutineScope()
            var ready by remember { mutableStateOf(false) }; val cover by animateFloatAsState(if (ready) 0f else 1f, tween(if (ready) 350 else 0), label = "cover")
            AndroidView(factory = { LivingView(it, scene, free = true).also { v -> small?.let { s -> v.follow(s) }; v.onReady = { r -> ready = r }; view = v } }, onRelease = { v -> small?.follow(v) }, modifier = Modifier.fillMaxSize())
            still?.let { if (cover > 0f) Cover(it, cover) }
            IconButton(
                onClick = { close() },
                modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f))
            ) { Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White) }
            IconButton(
                onClick = {
                    val bmp = view?.bitmap
                    if (bmp != null) scope.launch {
                        val ok = withContext(Dispatchers.IO) { saveBitmapToGallery(ctx, bmp).also { bmp.recycle() } }
                        Toast.makeText(ctx, if (ok) "Saved to gallery" else "Could not save", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(8.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f))
            ) { Icon(Icons.Filled.Download, contentDescription = "Save picture", tint = Color.White) }
        }
    }
}

/** The small picture, blown up so that everything is where the big one will have it; above and below its edge colours go on. */
@Composable
private fun Cover(bmp: Bitmap, alpha: Float) {
    val img = remember(bmp) { bmp.asImageBitmap() }
    val rows = remember(bmp) { val n = (bmp.height / 40).coerceAtLeast(1); listOf(0, bmp.height - n).map { y -> val strip = Bitmap.createBitmap(bmp, 0, y, bmp.width, n); Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(strip, 64, 1, true), 8, 1, true).asImageBitmap() } }
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width.toInt(); val h = size.height.toInt(); if (w < 8 || h < 8) return@Canvas
        val k = LivingEngine.zoom(w, h) / LivingEngine.zoom(bmp.width, bmp.height); val iw = (bmp.width * k).toInt(); val ih = (bmp.height * k).toInt()
        val x = (w - iw) / 2; val y = (LivingEngine.horizon(w, h) * h - LivingEngine.horizon(bmp.width, bmp.height) * bmp.height * k).toInt()
        if (y > 0) drawImage(rows[0], dstOffset = IntOffset(x, 0), dstSize = IntSize(iw, y + 1), alpha = alpha)
        if (y + ih < h) drawImage(rows[1], dstOffset = IntOffset(x, y + ih - 1), dstSize = IntSize(iw, h - y - ih + 1), alpha = alpha)
        drawImage(img, dstOffset = IntOffset(x, y), dstSize = IntSize(iw, ih), alpha = alpha)
    }
}
