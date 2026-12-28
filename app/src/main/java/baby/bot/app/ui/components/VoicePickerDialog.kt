package baby.bot.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.managers.TtsManager
import baby.bot.app.ui.theme.*

/**
 * Dialog that lists all TTS voices from all installed engines.
 * User taps a voice to select it; play-arrow icon plays a sample.
 */
@Composable
fun VoicePickerDialog(
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val voices by TtsManager.availableVoices.collectAsState()
    val selected by TtsManager.selectedVoiceName.collectAsState()

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 600.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
        ) {
            // Header
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    "Pick a voice",
                    color = BabyBotText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "${voices.size} available • tap ▶ to preview, tap row to select",
                    color = BabyBotSubtext,
                    fontSize = 12.sp
                )
            }

            HorizontalDivider(color = BabyBotBorder)

            if (voices.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "No voices detected yet. TTS engine might still be loading - close and reopen this dialog.",
                        color = BabyBotSubtext,
                        fontSize = 13.sp
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                ) {
                    items(
                        count = voices.size,
                        key = { idx -> voices[idx].name }
                    ) { idx ->
                        val v = voices[idx]
                        val isSelected = v.name == selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { TtsManager.setVoice(ctx, v.name) }
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = v.displayName,
                                    color = if (isSelected) BabyBotAccent else BabyBotText,
                                    fontSize = 14.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                                )
                                if (v.isNetwork) {
                                    Text(
                                        "Requires internet",
                                        color = BabyBotSubtext,
                                        fontSize = 11.sp
                                    )
                                }
                            }

                            Spacer(Modifier.width(8.dp))

                            // Sample play button
                            IconButton(
                                onClick = { TtsManager.speakSample(v.name) },
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(BabyBotCard)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = "Preview",
                                    tint = BabyBotAccent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            // Selected indicator
                            if (isSelected) {
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = "Selected",
                                    tint = BabyBotAccent,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        if (idx < voices.size - 1) {
                            HorizontalDivider(
                                color = BabyBotBorder.copy(alpha = 0.4f),
                                modifier = Modifier.padding(horizontal = 20.dp)
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = BabyBotBorder)

            // Close button
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp)
            ) {
                Text("Done", color = BabyBotAccent, fontSize = 15.sp)
            }
        }
    }
}
