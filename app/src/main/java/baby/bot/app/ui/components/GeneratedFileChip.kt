package baby.bot.app.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import baby.bot.app.model.GeneratedFile
import baby.bot.app.ui.theme.*
import java.io.File

/**
 * Visual representation of an assistant-generated file in the chat. Tap to
 * open with the system app appropriate for the file's mime type (e.g. .py
 * with a code editor, .md with a markdown viewer, .txt with notes).
 *
 * If no app can handle the type, falls back to opening the Downloads folder
 * so the user can find the file manually.
 */
@Composable
fun GeneratedFileChip(file: GeneratedFile) {
    val ctx = LocalContext.current

    Row(
        modifier = Modifier
            .fillMaxWidth(0.85f)
            .clip(RoundedCornerShape(12.dp))
            .background(BabyBotCard)
            .border(1.dp, BabyBotAccent.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .clickable { openFile(ctx, file) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(BabyBotAccent.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.InsertDriveFile,
                contentDescription = null,
                tint = BabyBotAccent,
                modifier = Modifier.size(22.dp)
            )
        }

        Spacer(Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.name,
                color = BabyBotText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${file.displaySize()} · Tap to open",
                color = BabyBotSubtext,
                fontSize = 11.sp
            )
            Text(
                text = "Saved to Downloads/BabyBot",
                color = BabyBotAccent,
                fontSize = 10.sp
            )
        }

        Icon(
            imageVector = Icons.Default.Download,
            contentDescription = "Open",
            tint = BabyBotAccent,
            modifier = Modifier.size(20.dp)
        )
    }
}

/**
 * Open the file via the system "Open with" flow - the SAME flow for
 * every chip, whether the file was just created or just edited.
 *
 * HISTORY (2026-07-18): there used to be a fast path here that sent
 * editable text/code files with a real file:// path straight into
 * FileEditorActivity, on the theory that "users tapped a chip inside
 * BabyBot so they want to stay in BabyBot". Real usage falsified that:
 * created files (MediaStore -> content:// on API 29+) took the slow
 * path and showed the chooser, while EDITED files (filesystem-first ->
 * file://) hit the fast path and jumped into the editor with no
 * choice - so the app behaved differently before and after an edit of
 * the same file, and after editing an HTML file (exactly when you want
 * to open Chrome and LOOK at the result) the chooser was unreachable.
 * The editor loses nothing: BabyBot Editor still appears in the sheet
 * via its manifest intent-filters, it's just no longer forced. If the
 * user picks a default app with "Always", Android honours that -
 * their choice, which is the whole point.
 *
 * Prefers FileProvider for file:// URIs because raw file:// is blocked on
 * API 24+ when sharing across apps.
 */
private fun openFile(ctx: Context, file: GeneratedFile) {
    try {
        val originalUri = Uri.parse(file.uri)

        // Regular ACTION_VIEW. The system shows its app-disambiguation
        // sheet when several handlers are registered (Chrome, BabyBot
        // Editor, etc.) - identical behaviour for created and edited
        // files, since both funnel through here now.
        val viewUri = if (originalUri.scheme == "file") {
            // Wrap raw file:// in a FileProvider URI so other apps can read it
            val f = File(originalUri.path ?: return)
            FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                f
            )
        } else {
            originalUri
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(viewUri, file.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        // No app registered for this MIME type. Try a chooser instead.
        try {
            val originalUri = Uri.parse(file.uri)
            val viewUri = if (originalUri.scheme == "file") {
                val f = File(originalUri.path ?: return)
                FileProvider.getUriForFile(
                    ctx,
                    "${ctx.packageName}.fileprovider",
                    f
                )
            } else {
                originalUri
            }
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(viewUri, "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(Intent.createChooser(intent, "Open with"))
        } catch (_: Exception) { /* give up silently */ }
    } catch (e: Exception) {
        e.printStackTrace()
    }
}
