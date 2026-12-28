package baby.bot.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.tools.ToolExecutor
import baby.bot.app.ui.theme.*

/**
 * Listens to ToolExecutor.pendingConfirmation and pops a dialog when a
 * destructive tool wants to run. The dialog itself blocks until the user picks.
 */
@Composable
fun ToolConfirmationDialog() {
    val pending by ToolExecutor.pendingConfirmation.collectAsState()
    val request = pending ?: return

    Dialog(onDismissRequest = { /* must explicitly accept or deny */ }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = Color(0xFFFFB74D),  // warning amber
                    modifier = Modifier.size(28.dp)
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = "BabyBot wants to:",
                    color = BabyBotText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // The tool's preview text - human-readable description of what's about to happen.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(BabyBotCard)
                    .padding(16.dp)
            ) {
                Text(
                    text = request.preview,
                    color = BabyBotAccent,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Text(
                text = "Allow this action?",
                color = BabyBotSubtext,
                fontSize = 13.sp
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { ToolExecutor.resolveConfirmation(false) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = BabyBotSubtext
                    )
                ) {
                    Text("Deny")
                }
                Button(
                    onClick = { ToolExecutor.resolveConfirmation(true) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BabyBotAccent,
                        contentColor = BabyBotBlack
                    )
                ) {
                    Text("Allow", fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}
