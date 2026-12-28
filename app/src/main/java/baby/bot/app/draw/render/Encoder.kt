package baby.bot.draw.render

import androidx.annotation.RequiresApi
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.max

// Bitmap -> file bytes. PNG gets the full scene embedded (iTXt,
// compressed) so the image itself is re-editable later; JPEG gets the
// drawing id in a COM segment. WebP is written plain.

enum class Format(val ext: String, val mime: String) {
    JPG("jpg", "image/jpeg"), PNG("png", "image/png"), WEBP("webp", "image/webp");

    companion object {
        fun parse(s: String?): Format? = when (s?.trim()?.lowercase()?.removePrefix(".")) {
            null, "", "jpg", "jpeg" -> JPG
            "png" -> PNG
            "webp" -> WEBP
            else -> null
        }
    }
}

@RequiresApi(33)
object Encoder {

    fun encode(bmp: Bitmap, fmt: Format, quality: Int, flattenColor: Int, drawingId: String?, sceneJson: String?): ByteArray {
        val out = ByteArrayOutputStream()
        when (fmt) {
            Format.JPG -> {
                val flat = flatten(bmp, flattenColor)
                flat.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
                if (flat !== bmp) flat.recycle()
                val bytes = out.toByteArray()
                return if (drawingId != null) jpegComment(bytes, "babydraw:$drawingId") else bytes
            }
            Format.PNG -> {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                val bytes = out.toByteArray()
                return if (sceneJson != null) pngText(bytes, "babydraw", (if (drawingId != null) "$drawingId\n" else "") + sceneJson) else bytes
            }
            Format.WEBP -> {
                val f = if (quality >= 100) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
                bmp.compress(f, quality.coerceIn(1, 100), out)
                return out.toByteArray()
            }
        }
    }

    fun flatten(bmp: Bitmap, color: Int): Bitmap {
        if (!bmp.hasAlpha()) return bmp
        val flat = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(flat)
        c.drawColor(color or (0xFF shl 24))
        c.drawBitmap(bmp, 0f, 0f, null)
        return flat
    }

    fun preview(bmp: Bitmap, longEdge: Int, flattenColor: Int): ByteArray {
        val long = max(bmp.width, bmp.height)
        val scale = if (long > longEdge) longEdge.toFloat() / long else 1f
        val pw = (bmp.width * scale).toInt().coerceAtLeast(1)
        val ph = (bmp.height * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val c = Canvas(small)
        c.drawColor(flattenColor or (0xFF shl 24))
        c.save()
        c.scale(scale, scale)
        c.drawBitmap(bmp, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        c.restore()
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 88, out)
        small.recycle()
        return out.toByteArray()
    }

    // Insert a COM segment right after SOI.
    private fun jpegComment(jpeg: ByteArray, text: String): ByteArray {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return jpeg
        val payload = text.toByteArray(Charsets.UTF_8).take(60000).toByteArray()
        val len = payload.size + 2
        val out = ByteArrayOutputStream(jpeg.size + len + 4)
        out.write(jpeg, 0, 2)
        out.write(0xFF); out.write(0xFE); out.write(len shr 8); out.write(len and 0xFF)
        out.write(payload)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    // Compressed iTXt chunk inserted before IEND.
    private fun pngText(png: ByteArray, keyword: String, text: String): ByteArray {
        val iend = findIend(png) ?: return png
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(text.toByteArray(Charsets.UTF_8))
        deflater.finish()
        val comp = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!deflater.finished()) { val n = deflater.deflate(buf); comp.write(buf, 0, n) }
        deflater.end()
        val data = ByteArrayOutputStream()
        data.write(keyword.toByteArray(Charsets.ISO_8859_1)); data.write(0)
        data.write(1); data.write(0)   // compressed, zlib
        data.write(0)                  // language tag ""
        data.write(0)                  // translated keyword ""
        data.write(comp.toByteArray())
        val d = data.toByteArray()
        val type = "iTXt".toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(type); update(d) }.value
        val chunk = ByteArrayOutputStream()
        chunk.write(int4(d.size)); chunk.write(type); chunk.write(d); chunk.write(int4(crc.toInt()))
        val out = ByteArrayOutputStream(png.size + d.size + 12)
        out.write(png, 0, iend)
        out.write(chunk.toByteArray())
        out.write(png, iend, png.size - iend)
        return out.toByteArray()
    }

    private fun int4(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun findIend(png: ByteArray): Int? {
        var i = 8
        while (i + 8 <= png.size) {
            val len = ((png[i].toInt() and 0xFF) shl 24) or ((png[i + 1].toInt() and 0xFF) shl 16) or
                ((png[i + 2].toInt() and 0xFF) shl 8) or (png[i + 3].toInt() and 0xFF)
            val type = String(png, i + 4, 4, Charsets.ISO_8859_1)
            if (type == "IEND") return i
            i += 12 + len
            if (len < 0) return null
        }
        return null
    }
}
