package baby.bot.app.utils

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Helpers for the generate_video pipeline: where generated MP4s live,
 * how chat thumbnails get made, and how "Save" exports to the gallery.
 *
 * Storage model mirrors the reasoning on ChatMessage.videos: clips are
 * several MB, so they live as FILES in app-private external storage and
 * messages carry only the path. App-private (getExternalFilesDir) means:
 *  - zero permissions on any API level (no MANAGE_EXTERNAL_STORAGE
 *    regression - that permission was deliberately removed in v1.0.16)
 *  - survives restarts, cleared on uninstall
 *  - invisible to the user's gallery until they explicitly tap Save,
 *    which exports a COPY to Movies/BabyBot via MediaStore, the exact
 *    same pattern ImageViewerDialog uses for Pictures/BabyBot.
 */
object VideoUtils {

    /**
     * Directory for generated clips. Created on first use.
     * Typically /storage/emulated/0/Android/data/baby.bot.app/files/Movies/BabyBotVideos
     */
    fun videosDir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: ctx.filesDir  // no external storage mounted - rare, but don't crash
        val dir = File(base, "BabyBotVideos")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Write raw MP4 bytes to a fresh timestamped file in [videosDir].
     * Returns the absolute path for storage on the ChatMessage, or null
     * if the write failed (disk full etc.).
     */
    fun writeVideoFile(ctx: Context, bytes: ByteArray): String? {
        return try {
            val file = File(videosDir(ctx), "bb_video_${System.currentTimeMillis()}.mp4")
            file.outputStream().use { it.write(bytes) }
            file.absolutePath
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * Extract a representative frame for the chat thumbnail.
     *
     * Frame at 1s rather than 0: generated clips very often fade in
     * from black, so frame zero is a black square that makes the chat
     * look broken. 1s is safely inside even the shortest (4s) clip.
     * Falls back to frame 0 if 1s can't be read.
     *
     * Callers cache the result with remember(path) - the retriever is
     * not cheap, so it must not run on every recomposition. Returns
     * null when the file is missing (user cleared app storage) or
     * unreadable; the UI shows a placeholder card in that case.
     */
    fun extractThumbnail(path: String): Bitmap? {
        if (!File(path).exists()) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            retriever.getFrameAtTime(1_000_000L)  // microseconds -> 1s
                ?: retriever.getFrameAtTime(0L)
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) { }
        }
    }

    /**
     * Duration of the clip in milliseconds, or 0 if unreadable. Used
     * for the seek bar's max and the duration label on the thumbnail.
     */
    fun durationMs(path: String): Long {
        if (!File(path).exists()) return 0L
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            try { retriever.release() } catch (_: Exception) { }
        }
    }

    /** "0:08" style label from a millisecond duration/position. */
    fun formatTime(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return "%d:%02d".format(minutes, seconds)
    }

    /**
     * Heuristic: does this generation-failure message look like a
     * transient provider-side blip worth one automatic retry?
     *
     * Grounded in a real capture (2026-07-17): Veo returned "Video
     * generation failed due to an internal server issue. Please try
     * again in a few minutes" and the SAME prompt succeeded 60 seconds
     * later. Failed generations aren't billed by the cloud providers,
     * so a single retry is free insurance. Also matters for the local
     * renderers (ComfyUI / SD WebUI): the first call after rig boot
     * can catch the server mid-checkpoint-load and time out.
     * Content-filter rejections and auth/model-name errors
     * deliberately DON'T match - retrying those wastes time and hides
     * the real problem from the user.
     *
     * Used by GenerateImageTool and (when the long-form video package
     * lands) the video tools - it lives here so every media tool
     * shares one definition of "transient".
     */
    fun isTransientVideoError(message: String?): Boolean {
        if (message == null) return false
        val m = message.lowercase()
        return listOf(
            "internal server", "internal error", "try again",
            "overloaded", "unavailable", "deadline", "timed out",
            "502", "503", "504"
        ).any { m.contains(it) }
    }

    /**
     * Export a copy of the clip to the device gallery under
     * Movies/BabyBot/. Same Android-version split as
     * ImageViewerDialog.saveBitmapToGallery:
     *  - API 29+: MediaStore.Video with RELATIVE_PATH + IS_PENDING
     *  - API 28-: direct file copy into public Movies + MediaScanner
     */
    fun saveVideoToGallery(ctx: Context, path: String): Boolean {
        val src = File(path)
        if (!src.exists()) return false
        return try {
            val filename = "BabyBot_${System.currentTimeMillis()}.mp4"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Scoped storage via MediaStore
                val resolver = ctx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/BabyBot"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: return false

                val stream = resolver.openOutputStream(uri) ?: return false
                stream.use { out -> src.inputStream().use { it.copyTo(out) } }

                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                // Legacy: write to public Movies dir and notify MediaScanner
                @Suppress("DEPRECATION")
                val moviesDir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES
                )
                val babybotDir = File(moviesDir, "BabyBot")
                if (!babybotDir.exists()) babybotDir.mkdirs()
                val dest = File(babybotDir, filename)
                dest.outputStream().use { out -> src.inputStream().use { it.copyTo(out) } }
                android.media.MediaScannerConnection.scanFile(
                    ctx, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null
                )
                true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
