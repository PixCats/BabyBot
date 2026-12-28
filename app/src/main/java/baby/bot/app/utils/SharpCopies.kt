package baby.bot.app.utils

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest

// ============================================================
// Pictures in the chat are at most 1280 px: they are sent again with every
// message. As a reference for a drawing small things matter (a clock, a
// face), so the last few attached pictures are also kept at 2560 px, in the
// cache, found by the content of the small one. Only draw_ref and the image
// memory use them. 2560 is measured (Dec 2026): Kimi read all test clocks at
// 2560, not at 1280, and no better at 4000 for more than twice the tokens.
// ============================================================

object SharpCopies {
    const val SIDE = 2560
    private const val KEEP = 12

    private fun dir(ctx: Context) = File(ctx.applicationContext.cacheDir, "sharp").apply { mkdirs() }
    internal fun key(small: String) = MessageDigest.getInstance("SHA-256").digest(small.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    fun put(ctx: Context, small: String, sharp: ByteArray) {
        try {
            val d = dir(ctx); File(d, key(small) + ".jpg").writeBytes(sharp)
            d.listFiles()?.sortedByDescending { it.lastModified() }?.drop(KEEP)?.forEach { it.delete() }
        } catch (e: Exception) { Log.w("SharpCopies", "not kept: ${e.message}") }
    }

    fun get(ctx: Context, small: String): ByteArray? = try { File(dir(ctx), key(small) + ".jpg").takeIf { it.exists() }?.readBytes() } catch (_: Exception) { null }
}
