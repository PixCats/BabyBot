package baby.bot.app.ui.components

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import baby.bot.app.ui.theme.*
import baby.bot.app.utils.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream

/**
 * Fullscreen image viewer with swipe-between-images support.
 *
 * Pass [images] as the full list and [initialIndex] for which one starts
 * showing. If the list has more than one item, a page indicator shows in
 * the top centre and horizontal swipe moves between them.
 *
 * Each page is independently zoomable: scale/offset state lives per-page
 * via remember(page) so zooming page 0 doesn't carry to page 1.
 *
 * Tap to dismiss (when zoomed out), pinch to zoom, drag to pan when zoomed.
 * Top-right close button. Top-left save-to-gallery button (saves current page).
 */
@Composable
fun ImageViewerDialog(
    images: List<String>,
    initialIndex: Int = 0,
    onDismiss: () -> Unit
) {
    if (images.isEmpty()) {
        // Defensive: if we somehow get an empty list, just dismiss.
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, images.lastIndex),
        pageCount = { images.size }
    )
    var savedNotice by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                ZoomablePage(
                    base64 = images[page],
                    onTapDismiss = onDismiss
                )
            }

            // Top controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Save button - saves the CURRENTLY VISIBLE page
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable {
                            scope.launch {
                                val currentB64 = images[pagerState.currentPage]
                                val bmp = ImageUtils.base64ToBitmap(currentB64) ?: return@launch
                                val ok = withContext(Dispatchers.IO) {
                                    saveBitmapToGallery(ctx, bmp)
                                }
                                if (ok) {
                                    savedNotice = true
                                    Toast.makeText(
                                        ctx,
                                        "Saved to Pictures/BabyBot",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        ctx,
                                        "Failed to save image",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = "Save",
                        tint = BabyBotText,
                        modifier = Modifier.size(22.dp)
                    )
                }

                // Page indicator (only if more than 1 image) - centred-ish.
                // Placed in the middle slot of SpaceBetween via a weighted
                // spacer trick: just include it inline and let SpaceBetween
                // distribute the gap.
                if (images.size > 1) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "${pagerState.currentPage + 1} / ${images.size}",
                            color = BabyBotText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Close button
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = BabyBotText,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // Briefly show "Saved" notice if needed
            if (savedNotice) {
                LaunchedEffect(savedNotice) {
                    kotlinx.coroutines.delay(1500)
                    savedNotice = false
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 48.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    Text(
                        "Saved to gallery",
                        color = BabyBotAccent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

/**
 * Fullscreen viewer for a single remote URL image. Used by inline
 * markdown images in chat (e.g. `![](url)` from `find_image_match_online`
 * strong matches). Reuses the same UI scaffold as the multi-image
 * [ImageViewerDialog]: top-left save-to-gallery button, top-right close,
 * pinch-zoom + double-tap zoom + tap-to-dismiss.
 *
 * Difference from [ImageViewerDialog]: no pager (single image only), and
 * the bitmap is fetched async over HTTP via the same OkHttp+BitmapFactory
 * pattern used by the inline preview, rather than decoded from base64.
 *
 * Three states:
 *  - loading: centred spinner on black
 *  - failure: short error message + close button still active
 *  - success: zoomable image with the standard top controls
 */
@Composable
fun UrlImageViewerDialog(
    url: String,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    var savedNotice by remember { mutableStateOf(false) }

    LaunchedEffect(url) {
        try {
            val bmp = withContext(Dispatchers.IO) { fetchBitmapForViewer(url) }
            if (bmp != null) bitmap = bmp else failed = true
        } catch (_: Exception) {
            failed = true
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            // Main content area: loading / error / image.
            when {
                bitmap != null -> ZoomablePageFromBitmap(
                    bitmap = bitmap!!,
                    key = url,
                    onTapDismiss = onDismiss
                )
                failed -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Couldn't load image",
                        color = BabyBotText,
                        fontSize = 15.sp
                    )
                }
                else -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.material3.CircularProgressIndicator(
                        color = BabyBotAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }

            // Top controls - same buttons as the main viewer.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Save button - only enabled once the bitmap is loaded.
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable(enabled = bitmap != null) {
                            val bmp = bitmap ?: return@clickable
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    saveBitmapToGallery(ctx, bmp)
                                }
                                if (ok) {
                                    savedNotice = true
                                    Toast.makeText(
                                        ctx,
                                        "Saved to Pictures/BabyBot",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        ctx,
                                        "Failed to save image",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = "Save",
                        tint = if (bitmap != null) BabyBotText else BabyBotSubtext,
                        modifier = Modifier.size(22.dp)
                    )
                }

                // Close button
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = BabyBotText,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // "Saved" toast bubble
            if (savedNotice) {
                LaunchedEffect(savedNotice) {
                    kotlinx.coroutines.delay(1500)
                    savedNotice = false
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 48.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    Text(
                        "Saved to gallery",
                        color = BabyBotAccent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

/**
 * Fetch and decode a remote image for the URL viewer. Same approach as
 * the inline image preview - download with a desktop UA header, decode
 * via BitmapFactory. Returns null on any failure.
 */
private fun fetchBitmapForViewer(url: String): Bitmap? {
    return try {
        val req = okhttp3.Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"
            )
            .get()
            .build()
        baby.bot.app.managers.HttpClientHolder.client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val bytes = response.body?.bytes() ?: return@use null
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    } catch (_: Exception) {
        null
    }
}
 /** shared helper means the URL-based viewer ([UrlImageViewerDialog]) can
 * reuse the exact same zoom + tap-to-dismiss behaviour without
 * duplicating ~80 lines of gesture-handling code.
 */
@Composable
private fun ZoomablePage(base64: String, onTapDismiss: () -> Unit) {
    val bitmap = remember(base64) { ImageUtils.base64ToBitmap(base64) }
    if (bitmap == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Couldn't load image", color = BabyBotText)
        }
        return
    }
    ZoomablePageFromBitmap(bitmap = bitmap, key = base64, onTapDismiss = onTapDismiss)
}

/**
 * The actual zoom + pan + tap-to-dismiss UI, operating directly on a
 * decoded Bitmap. Shared between the base64-backed [ImageViewerDialog]
 * and the URL-backed [UrlImageViewerDialog].
 *
 * [key] is used for state-resetting `remember`s and pointerInput
 * recomposition triggers - pass whatever identifies "this is a new
 * image" (base64 string for chat attachments, URL string for inline
 * markdown images). When the key changes, scale/pan state resets and
 * the gesture handlers re-bind.
 */
@Composable
private fun ZoomablePageFromBitmap(
    bitmap: Bitmap,
    key: Any,
    onTapDismiss: () -> Unit
) {
    var scale by remember(key) { mutableStateOf(1f) }
    var offsetX by remember(key) { mutableStateOf(0f) }
    var offsetY by remember(key) { mutableStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(key) {
                // Custom gesture loop that's friendly to the parent
                // HorizontalPager. detectTransformGestures (the easy API)
                // greedily consumes ALL drags - including pure horizontal
                // swipes at scale==1 - which kills the pager's swipe.
                //
                // Instead: we pick events up ourselves, decide what they
                // are, and only consume them if we're going to act on them.
                // - Pinch (>1 finger zoom): always consume.
                // - Drag while zoomed in (>1x): consume + pan the image.
                // - Drag while zoomed out (==1x): DON'T consume. The pager
                //   above us gets it and pages between images.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        val isPinch = event.changes.size > 1 && zoomChange != 1f
                        val shouldHandlePan = scale > 1f && panChange != androidx.compose.ui.geometry.Offset.Zero

                        if (isPinch) {
                            scale = (scale * zoomChange).coerceIn(1f, 6f)
                            if (scale <= 1f) {
                                offsetX = 0f
                                offsetY = 0f
                            }
                            event.changes.forEach { it.consume() }
                        } else if (shouldHandlePan) {
                            offsetX += panChange.x
                            offsetY += panChange.y
                            event.changes.forEach { it.consume() }
                        }
                        // else: don't consume - lets HorizontalPager swipe.
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(key) {
                detectTapGestures(
                    onTap = {
                        // Reset zoom on single tap, or dismiss if already reset
                        if (scale > 1f) {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        } else {
                            onTapDismiss()
                        }
                    },
                    onDoubleTap = {
                        // Double-tap toggles 1x <-> 2.5x
                        if (scale > 1f) {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        } else {
                            scale = 2.5f
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "Image",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offsetX,
                    translationY = offsetY
                )
        )
    }
}

/**
 * Save a bitmap to the device's gallery under Pictures/BabyBot/.
 * Uses MediaStore on API 29+ for scoped storage, legacy path otherwise.
 */
internal fun saveBitmapToGallery(ctx: Context, bitmap: Bitmap): Boolean {
    return try {
        val filename = "BabyBot_${System.currentTimeMillis()}.jpg"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Scoped storage via MediaStore
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/BabyBot"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            ) ?: return false

            val stream: OutputStream = resolver.openOutputStream(uri) ?: return false
            stream.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } else {
            // Legacy: write to external Pictures dir and notify MediaScanner
            @Suppress("DEPRECATION")
            val picturesDir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES
            )
            val babybotDir = java.io.File(picturesDir, "BabyBot")
            if (!babybotDir.exists()) babybotDir.mkdirs()
            val file = java.io.File(babybotDir, filename)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            android.media.MediaScannerConnection.scanFile(
                ctx, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null
            )
            true
        }
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }
}
