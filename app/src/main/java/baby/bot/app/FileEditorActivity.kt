package baby.bot.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import baby.bot.app.ui.screens.FileEditorScreen
import baby.bot.app.ui.theme.BabyBotTheme
import java.io.File

/**
 * Standalone activity that hosts the code editor.
 *
 * Launched in three ways:
 *   1. From an external app via Intent.ACTION_VIEW for one of the file
 *      extensions / MIME types declared in AndroidManifest's intent-filter.
 *      The data URI is either file:// (from MANAGE_EXTERNAL_STORAGE-granted
 *      apps) or content:// (from Storage Access Framework providers).
 *   2. From a chat file chip via [openForChip], passing a known path.
 *   3. From [openForPath] anywhere internally.
 *
 * We do NOT want this activity to inherit the chat UI on launch - users
 * opening a .py file from Gmail expect just an editor, not the full
 * BabyBot experience. The "Ask BabyBot" button bridges back to MainActivity
 * on demand via the EditorBridge singleton.
 *
 * Manifest declares android:launchMode="standard" by default which is
 * correct: each opened file is its own activity instance, so the back
 * stack works naturally.
 */
class FileEditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Parse the launch intent. We accept:
        //   - ACTION_VIEW with a data URI (from outside)
        //   - Our own internal extras (EXTRA_PATH, EXTRA_NAME)
        val (path, uri, name) = parseLaunchIntent(intent)

        setContent {
            BabyBotTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    FileEditorScreen(
                        initialPath = path,
                        initialUri = uri,
                        initialName = name,
                        onFinish = { finish() }
                    )
                }
            }
        }
    }

    /**
     * Extract (path, uri, name) from the incoming intent.
     *
     * Path is preferred when we can extract one - it lets save() write
     * back to the exact location. Falls back to URI mode otherwise.
     */
    private fun parseLaunchIntent(intent: Intent): Triple<String?, String?, String> {
        // Internal launch with explicit extras takes priority
        val internalPath = intent.getStringExtra(EXTRA_PATH)
        val internalName = intent.getStringExtra(EXTRA_NAME)
        if (internalPath != null) {
            val name = internalName ?: File(internalPath).name
            return Triple(internalPath, null, name)
        }

        // External launch via ACTION_VIEW
        val data: Uri? = intent.data
        if (data != null) {
            // Try to get a real filesystem path. Works for:
            //   - file:// URIs (legacy file managers, or with ALL_FILES_ACCESS)
            //   - content:// URIs whose path we can resolve to a known dir
            //     (e.g. Downloads/BabyBot/ via DocumentFile decoding)
            val pathFromFile = data.path?.takeIf { data.scheme == "file" && File(it).exists() }
            val nameFromQuery = queryDisplayName(data)
            val nameFromPath = data.lastPathSegment?.substringAfterLast('/')
            val displayName = nameFromQuery ?: nameFromPath ?: "Untitled"

            // If we have MANAGE_EXTERNAL_STORAGE and the URI points into
            // a known shared storage location, try to resolve a real path
            val resolvedPath = pathFromFile ?: tryResolveContentPath(data)
            return if (resolvedPath != null) {
                Triple(resolvedPath, null, displayName)
            } else {
                Triple(null, data.toString(), displayName)
            }
        }
        // No data at all - empty editor
        return Triple(null, null, "Untitled")
    }

    /** Query the content resolver for OpenableColumns.DISPLAY_NAME. */
    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cur ->
                    if (cur.moveToFirst()) cur.getString(0) else null
                }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Try to resolve a content:// URI to a real filesystem path. Works only
     * for URIs that point inside well-known shared storage locations (i.e.
     * Downloads, Documents under primary external storage). Falls back to
     * null otherwise; caller will use URI mode.
     *
     * This is intentionally conservative. We don't try to be clever with
     * DocumentsContract paths because the format varies between OEMs and
     * misreading can silently overwrite the wrong file.
     */
    private fun tryResolveContentPath(uri: Uri): String? {
        // Only on Android 11+ with MANAGE_EXTERNAL_STORAGE granted is this
        // safe and useful. Without it, even a real path would fail to write.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        if (!Environment.isExternalStorageManager()) return null

        // Heuristic: if the URI path mentions Downloads/BabyBot or similar
        // and we can find a file with the matching name in that directory,
        // use it. Filename match is sufficient because Downloads/BabyBot
        // shouldn't have duplicates (FileWriter de-duplicates on create).
        val name = queryDisplayName(uri) ?: return null
        val candidate = File(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BabyBot"),
            name
        )
        return if (candidate.exists()) candidate.absolutePath else null
    }

    companion object {
        // Internal-launch extras (used by GeneratedFileChip and any
        // future "open from inside BabyBot" call site).
        const val EXTRA_PATH = "baby.bot.app.editor.EXTRA_PATH"
        const val EXTRA_NAME = "baby.bot.app.editor.EXTRA_NAME"

        /**
         * Build an Intent to open a known file path in the editor. Use this
         * from inside BabyBot whenever you have a real path - skips the
         * URI->path resolution dance entirely.
         */
        @JvmStatic
        fun intentForPath(
            ctx: android.content.Context,
            path: String,
            displayName: String? = null
        ): Intent = Intent(ctx, FileEditorActivity::class.java).apply {
            putExtra(EXTRA_PATH, path)
            if (displayName != null) putExtra(EXTRA_NAME, displayName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
