package baby.bot.app.utils

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri

// Detects and reads images from the system clipboard.
// Screenshots, Copy Image from Chrome, Gallery share-to-clip etc. put a
// content URI with MIME image-slash-something on the clipboard. We read
// it and hand back the same base64 JPEG that gallery picks produce.
object ClipboardImageHelper {

    // True if the primary clipboard currently holds an image.
    fun hasImage(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) return false
        val clip: ClipData? = cm.primaryClip
        if (clip == null) return false
        if (clip.itemCount == 0) return false

        // Check declared MIME types on the clip description.
        val desc = clip.description
        if (desc != null) {
            val count = desc.mimeTypeCount
            var i = 0
            while (i < count) {
                val type = desc.getMimeType(i)
                if (type != null && type.startsWith("image/")) return true
                i++
            }
        }

        // Fallback: resolve each item URI and check its MIME.
        var j = 0
        while (j < clip.itemCount) {
            val item: ClipData.Item = clip.getItemAt(j)
            val uri: Uri? = item.uri
            if (uri != null) {
                val resolvedType = ctx.contentResolver.getType(uri)
                if (resolvedType != null && resolvedType.startsWith("image/")) return true
            }
            j++
        }
        return false
    }

    // Returns a stable identifier for the image currently on the clipboard
    // (or null if there is none). Callers can use this as a remember-key so
    // the decode cost is paid once per clipboard change.
    fun currentImageSignature(ctx: Context): String? {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) return null
        val clip: ClipData? = cm.primaryClip
        if (clip == null) return null
        if (clip.itemCount == 0) return null

        var i = 0
        while (i < clip.itemCount) {
            val item: ClipData.Item = clip.getItemAt(i)
            val uri: Uri? = item.uri
            if (uri != null) {
                val mime = ctx.contentResolver.getType(uri)
                val byMime = mime != null && mime.startsWith("image/")
                val byDesc = descSaysImage(clip, i)
                if (byMime || byDesc) return uri.toString()
            }
            i++
        }
        return null
    }

    // Reads the first image from the clipboard, returns it as base64 JPEG.
    // Returns null if nothing usable is there.
    fun readImageAsBase64(ctx: Context): String? {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) return null
        val clip: ClipData? = cm.primaryClip
        if (clip == null) return null

        var i = 0
        while (i < clip.itemCount) {
            val item: ClipData.Item = clip.getItemAt(i)
            val uri: Uri? = item.uri
            if (uri != null) {
                val mime = ctx.contentResolver.getType(uri)
                val byMime = mime != null && mime.startsWith("image/")
                val byDesc = descSaysImage(clip, i)
                if (byMime || byDesc) {
                    return ImageUtils.uriToBase64Jpeg(ctx, uri)
                }
            }
            i++
        }
        return null
    }

    private fun descSaysImage(clip: ClipData, index: Int): Boolean {
        val desc = clip.description
        if (desc == null) return false
        if (index >= desc.mimeTypeCount) return false
        val type = desc.getMimeType(index)
        if (type == null) return false
        return type.startsWith("image/")
    }
}
