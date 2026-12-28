package baby.bot.app.ui.components

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.utils.VideoUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fullscreen video player for generated clips. Opened by tapping a video
 * thumbnail in the chat (ChatBubble's video row -> MainScreen's
 * viewerVideoPath state -> here). Layout mirrors ImageViewerDialog so
 * the two media viewers feel like one family:
 *
 *   top-left     Save (exports a copy to Movies/BabyBot via MediaStore)
 *   top-right    X close
 *   centre       tap toggles play/pause; replay icon when ended
 *   bottom       position label - seek bar - duration label
 *
 * Playback is Media3 ExoPlayer inside an AndroidView (PlayerView with
 * useController=false - the stock controller is a styling mismatch and
 * fights Compose for gestures; all controls here are Compose).
 *
 * Position tracking: ExoPlayer has no position listener by design, so a
 * LaunchedEffect polls currentPosition at ~30fps while the dialog is
 * open. While the user drags the slider, the drag value takes display
 * priority and the actual seek fires on release (seeking continuously
 * during the drag stutters on longer clips).
 *
 * Lifecycle: the player is created once per dialog open with
 * remember(path) and released in DisposableEffect's onDispose -
 * guaranteed to run on dismiss AND on the activity being torn down, so
 * no codec leak either way.
 *
 * DEPENDENCY NOTE: needs Media3 in app/build.gradle:
 *   implementation("androidx.media3:media3-exoplayer:1.4.1")
 *   implementation("androidx.media3:media3-ui:1.4.1")
 */
@Composable
fun VideoPlayerDialog(
    path: String,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val player = remember(path) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(java.io.File(path))))
            prepare()
            playWhenReady = true
        }
    }

    var isPlaying by remember { mutableStateOf(true) }
    var ended by remember { mutableStateOf(false) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableLongStateOf(0L) }

    // Mirror player state into Compose state. isPlaying drives the
    // centre icon; STATE_ENDED swaps it for a replay affordance;
    // duration becomes reliable once STATE_READY hits (it's TIME_UNSET
    // before prepare completes, hence the coerceAtLeast on read).
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    durationMs = player.duration.coerceAtLeast(0L)
                    ended = false
                }
                if (state == Player.STATE_ENDED) {
                    ended = true
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // Position poll - ~30fps keeps the seek bar glassy without
    // measurable cost. Paused while dragging so the thumb doesn't fight
    // the user's finger.
    LaunchedEffect(player) {
        while (true) {
            if (!dragging) {
                positionMs = player.currentPosition.coerceAtLeast(0L)
            }
            delay(33)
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
            // The video surface. Tap anywhere on it toggles play/pause
            // (or restarts after the clip ended).
            AndroidView(
                factory = { viewCtx ->
                    PlayerView(viewCtx).apply {
                        this.player = player
                        useController = false
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .clickable {
                        when {
                            ended -> {
                                player.seekTo(0L)
                                player.play()
                                ended = false
                            }
                            player.isPlaying -> player.pause()
                            else -> player.play()
                        }
                    }
            )

            // Centre state hint: paused -> play glyph, ended -> replay.
            // Nothing while playing (the video is the show).
            if (!isPlaying || ended) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (ended) Icons.Filled.Replay else Icons.Filled.PlayArrow,
                        contentDescription = if (ended) "Replay" else "Play",
                        tint = Color.White,
                        modifier = Modifier.size(44.dp)
                    )
                }
            }

            // Top controls - same placement + chip styling as
            // ImageViewerDialog: Save left, X right.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(12.dp)
                    .align(Alignment.TopCenter),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    VideoUtils.saveVideoToGallery(ctx, path)
                                }
                                Toast.makeText(
                                    ctx,
                                    if (ok) "Saved to Movies/BabyBot"
                                    else "Failed to save video",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = "Save video",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Close",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // Bottom bar: play/pause - position - seek - duration.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable {
                                when {
                                    ended -> {
                                        player.seekTo(0L)
                                        player.play()
                                        ended = false
                                    }
                                    player.isPlaying -> player.pause()
                                    else -> player.play()
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = when {
                                ended -> Icons.Filled.Replay
                                isPlaying -> Icons.Filled.Pause
                                else -> Icons.Filled.PlayArrow
                            },
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    Text(
                        text = VideoUtils.formatTime(
                            if (dragging) dragPositionMs else positionMs
                        ),
                        color = Color.White,
                        fontSize = 12.sp
                    )

                    // The seek bar. Displays the drag value while the
                    // user's finger is down; the actual seek fires once
                    // on release.
                    Slider(
                        value = (if (dragging) dragPositionMs else positionMs)
                            .toFloat()
                            .coerceIn(0f, durationMs.coerceAtLeast(1L).toFloat()),
                        onValueChange = { v ->
                            dragging = true
                            dragPositionMs = v.toLong()
                        },
                        onValueChangeFinished = {
                            player.seekTo(dragPositionMs)
                            positionMs = dragPositionMs
                            if (ended && dragPositionMs < durationMs) ended = false
                            dragging = false
                        },
                        valueRange = 0f..durationMs.coerceAtLeast(1L).toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = BabyBotAccent,
                            activeTrackColor = BabyBotAccent,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )

                    Text(
                        text = VideoUtils.formatTime(durationMs),
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}
