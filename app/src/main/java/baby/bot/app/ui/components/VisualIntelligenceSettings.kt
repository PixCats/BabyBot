package baby.bot.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.managers.ModelDownloadManager
import baby.bot.app.managers.ModelDownloadManager.DownloadState
import baby.bot.app.managers.ModelDownloadManager.ModelSpec
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.ui.theme.BabyBotSurface
import baby.bot.app.ui.theme.BabyBotText
import kotlinx.coroutines.launch

/**
 * "Visual Intelligence" Settings section. Renders one row per available
 * downloadable model + an introductory explanation.
 *
 * Slotted directly inside the LazyColumn's `item { ... }` block from
 * [SettingsScreen]. Style matches the other SettingsSection / SettingsItem
 * composables - same header treatment, same surface background, same
 * padding.
 *
 * # State management
 *
 * The active model id is observed via [ModelDownloadManager.activeModelId].
 * Each download state row observes its own per-spec flow from
 * [ModelDownloadManager.stateOf]. Composition recomposes only the row
 * whose state changed - downloading one model doesn't redraw the other
 * row or the rest of settings.
 */
@Composable
fun VisualIntelligenceSection() {
    Column {
        Text(
            text = "VISUAL INTELLIGENCE",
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
        ) {
            // Top-of-section explainer. Not a row - a brief paragraph
            // so users understand what they're opting into BEFORE they
            // tap a download. ~2 sentences max.
            Text(
                text = "Optional ~22MB download. When enabled " +
                    "improves online image search " ,
                color = BabyBotText.copy(alpha = 0.85f),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )

            // One row per available model. Adding more models later (e.g.
            // MobileCLIP, EfficientNet) is just appending entries to
            // ModelDownloadManager.ALL_MODELS - no UI changes needed.
            ModelDownloadManager.ALL_MODELS.forEach { spec ->
                ModelRow(spec)
            }
        }
    }
}

@Composable
private fun ModelRow(spec: ModelSpec) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by ModelDownloadManager.stateOf(ctx, spec).collectAsState()
    val activeId by ModelDownloadManager.activeModelId.collectAsState()
    val isActive = activeId == spec.id
    val isReady = state is DownloadState.Ready

    var showDeleteConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Radio selects the model as active (used for inference).
            // Only enabled when the model is Ready - selecting a not-
            // downloaded model would activate nothing.
            RadioButton(
                selected = isActive,
                enabled = isReady,
                onClick = {
                    if (isReady) {
                        ModelDownloadManager.setActiveModel(ctx, spec)
                    }
                },
                colors = RadioButtonDefaults.colors(
                    selectedColor = BabyBotAccent,
                    unselectedColor = BabyBotText.copy(alpha = 0.5f),
                )
            )
            Spacer(modifier = Modifier.width(8.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = spec.displayName,
                        color = BabyBotText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                    // Tier pill - subtle accent showing whether this is
                    // the "Good" or "Best" choice. Lets the user grok
                    // which one to try first without reading the
                    // description. Hidden when tierLabel is blank
                    // (current single-model offering doesn't need a
                    // tier distinction - there's nothing to compare it
                    // against).
                    if (spec.tierLabel.isNotBlank()) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = spec.tierLabel.uppercase(),
                            color = BabyBotAccent,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.0.sp,
                            modifier = Modifier
                                .background(
                                    BabyBotAccent.copy(alpha = 0.15f),
                                    RoundedCornerShape(4.dp)
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                Text(
                    text = spec.description,
                    color = BabyBotText.copy(alpha = 0.7f),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        // State + action row underneath the model info. Different
        // content based on current DownloadState - downloading shows
        // a progress bar + percent, ready shows Delete + Active marker,
        // failed shows the error + Retry, not-downloaded shows Download.
        Spacer(modifier = Modifier.height(8.dp))
        when (val s = state) {
            DownloadState.NotDownloaded -> {
                Button(
                    onClick = {
                        scope.launch {
                            ModelDownloadManager.download(ctx, spec)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BabyBotAccent,
                        contentColor = Color.Black
                    )
                ) {
                    Text("Download (≈${formatBytes(spec.approxSizeBytes)})")
                }
            }
            is DownloadState.Downloading -> {
                Column(modifier = Modifier.fillMaxWidth()) {
                    LinearProgressIndicator(
                        progress = { s.percent / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = BabyBotAccent,
                    )
                    Text(
                        text = "${s.percent}% (${formatBytes(s.bytesReceived)} / ${formatBytes(s.totalBytes)})",
                        color = BabyBotText.copy(alpha = 0.7f),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
            DownloadState.Ready -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (isActive) "ACTIVE • Downloaded" else "Downloaded",
                        color = if (isActive) BabyBotAccent else BabyBotText.copy(alpha = 0.7f),
                        fontSize = 12.sp,
                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    TextButton(onClick = { showDeleteConfirm = true }) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            is DownloadState.Failed -> {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Download failed: ${s.message}",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                ModelDownloadManager.download(ctx, spec)
                            }
                        },
                        modifier = Modifier.padding(top = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = BabyBotAccent,
                            contentColor = Color.Black
                        )
                    ) {
                        Text("Retry")
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete ${spec.displayName}?") },
            text = { Text("Frees ≈${formatBytes(spec.approxSizeBytes)} of storage. You can re-download anytime.") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    ModelDownloadManager.delete(ctx, spec)
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

/**
 * Human-readable byte size. Tuned for what we actually display: file
 * sizes in the 5MB–50MB range. KB threshold not super-relevant.
 */
private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1fGB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "%.1fMB".format(bytes / 1_000_000.0)
    bytes >= 1_000L -> "%.1fKB".format(bytes / 1_000.0)
    else -> "${bytes}B"
}
