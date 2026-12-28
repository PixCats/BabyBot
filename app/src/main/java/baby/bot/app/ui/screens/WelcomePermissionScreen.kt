package baby.bot.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.ui.theme.*

/**
 * Shown once on first launch. Single section: runtime permissions
 * (location, contacts, mic, etc.) - one "Grant permissions" button
 * kicks off the system dialog chain. Skippable; skipped perms just
 * mean those features don't work.
 *
 * Folder grants used to live here too (2026-06-13 history) but were
 * removed once Modifier.contentReceiver replaced the SAF screenshot
 * detector - we no longer need any SAF tree grants at first launch.
 * The Settings → Folder Access section still has the BabyBot folder
 * grant for power users who want to drop files into Downloads/BabyBot.
 */
@Composable
fun WelcomePermissionScreen(
    onGrantAll: () -> Unit,
    onSkip: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BabyBotBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp, vertical = 24.dp)
    ) {
        Spacer(Modifier.height(16.dp))

        Text(
            text = "Welcome to BabyBot",
            color = BabyBotText,
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Your AI companion with access to your phone.",
            color = BabyBotSubtext,
            fontSize = 15.sp,
            lineHeight = 22.sp
        )

        Spacer(Modifier.height(32.dp))

        // ----- Permissions (single section now that folder grants are gone) -----
        Text(
            text = "BabyBot needs permission to:",
            color = BabyBotText,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )

        Spacer(Modifier.height(20.dp))

        PermissionRow(
            icon = Icons.Default.LocationOn,
            title = "Location",
            description = "Tell you where you are, get local weather, help with navigation."
        )

        Spacer(Modifier.height(16.dp))

        PermissionRow(
            icon = Icons.Default.Person,
            title = "Contacts",
            description = "Call or text people by name \u2014 'call Anna' instead of typing a number."
        )

        Spacer(Modifier.height(16.dp))

        PermissionRow(
            icon = Icons.Default.Notifications,
            title = "Microphone (optional)",
            description = "Talk to BabyBot instead of typing. Enable later in voice settings."
        )

        Spacer(Modifier.height(20.dp))

        Button(
            onClick = onGrantAll,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = BabyBotAccent,
                contentColor = BabyBotBlack
            ),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text("Grant permissions", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }

        Spacer(Modifier.height(28.dp))

        Text(
            text = "You can change everything later in Settings.",
            color = BabyBotSubtext,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(16.dp))

        Button(
            onClick = onSkip,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = BabyBotAccent,
                contentColor = BabyBotBlack
            ),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(
                text = "Continue to BabyBot",
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp
            )
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    description: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(BabyBotCard)
            .padding(16.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(BabyBotAccent.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = BabyBotAccent,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = BabyBotText,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = description,
                color = BabyBotSubtext,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        }
    }
}
