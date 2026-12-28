package baby.bot.draw.code

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * A drawing program as an MP4. Nothing is filmed: every frame is painted on its own, as long as it takes,
 * so the video is sharp and smooth even if the program is too heavy to move like that live.
 */
object CodeVideo {
    const val FPS = 30

    /** Paints [seconds] from [from] on and puts the video into the gallery. False if that did not work. */
    suspend fun save(ctx: Context, code: String, seconds: Int, from: Float, progress: (Float) -> Unit): Boolean {
        val file = File(ctx.cacheDir, "drawing.mp4"); val start = SystemClock.uptimeMillis()
        return try {
            val n = make(ctx, code, seconds * FPS, from, file, progress); val ok = n > 0 && withContext(Dispatchers.IO) { toGallery(ctx, file) }
            Log.i("CodeDraw", "video: $n frames in ${SystemClock.uptimeMillis() - start}ms, ${file.length() / 1024} KB, saved $ok"); ok
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Log.w("CodeDraw", "video failed", e); false } finally { file.delete() }
    }

    private suspend fun make(ctx: Context, code: String, frames: Int, from: Float, file: File, progress: (Float) -> Unit): Int = withContext(Dispatchers.Main) {
        val z = CodePage.size(code); val w = z.width(1_500_000) / 16 * 16; val h = Math.round(w / z.ratio / 16) * 16; var gone = false
        val p = SealedPage(ctx.applicationContext) { gone = true }; var out: Encoder? = null
        try {
            p.load(CodePage.html(code, 800, false, calm = true)); p.patience = 30_000; val until = SystemClock.uptimeMillis() + 90_000
            while (true) { delay(60); val s = p.state(); if (s?.get("err")?.asString?.isNotEmpty() == true || gone || SystemClock.uptimeMillis() > until) return@withContext 0; if (s?.get("done")?.asInt == 1) break }
            out = withContext(Dispatchers.IO) { Encoder(w, h, file) }
            for (i in 0 until frames) {
                coroutineContext.ensureActive(); val b = p.picture(w, from + i / FPS.toFloat(), 6) ?: return@withContext 0
                withContext(Dispatchers.IO) { out.add(b); b.recycle() }; progress((i + 1f) / frames)
            }
            withContext(Dispatchers.IO) { out.end() }
        } finally { p.close(); out?.close() }
    }

    private class Encoder(val w: Int, val h: Int, file: File) {
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4); private val info = MediaCodec.BufferInfo(); private var track = -1; private var written = 0; private var closed = false
        private val surface = codec.run {
            configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface); setInteger(MediaFormat.KEY_BIT_RATE, 14_000_000); setInteger(MediaFormat.KEY_FRAME_RATE, FPS); setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); createInputSurface().also { start() }
        }
        private val soft = Paint(Paint.FILTER_BITMAP_FLAG)

        fun add(b: Bitmap) { val c = surface.lockHardwareCanvas(); try { c.drawBitmap(b, null, Rect(0, 0, w, h), soft) } finally { surface.unlockCanvasAndPost(c) }; drain(false) }
        fun end(): Int { codec.signalEndOfInputStream(); drain(true); if (track >= 0) muxer.stop(); return written }

        private fun drain(all: Boolean) {
            val until = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < until) {
                val i = codec.dequeueOutputBuffer(info, if (all) 20_000 else 0)
                if (i == MediaCodec.INFO_TRY_AGAIN_LATER) { if (all) continue else return }
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start(); continue }
                if (i < 0) continue
                val data = codec.getOutputBuffer(i)
                if (data != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && track >= 0) {
                    // the canvas stamps frames with the time they were painted at: count them instead
                    info.presentationTimeUs = written * 1_000_000L / FPS; written++; muxer.writeSampleData(track, data, info)
                }
                codec.releaseOutputBuffer(i, false); if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }
        fun close() { if (closed) return; closed = true; for (f in listOf<() -> Unit>({ codec.stop() }, { codec.release() }, { surface.release() }, { muxer.release() })) try { f() } catch (_: Exception) {} }
    }

    private fun toGallery(ctx: Context, file: File): Boolean {
        val name = "BabyBot_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION") val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "BabyBot").apply { mkdirs() }
            val to = File(dir, name); file.copyTo(to); android.media.MediaScannerConnection.scanFile(ctx, arrayOf(to.path), arrayOf("video/mp4"), null); return true
        }
        val v = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4"); put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/BabyBot"); put(MediaStore.MediaColumns.IS_PENDING, 1) }
        val r = ctx.contentResolver; val uri = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return false
        return try { (r.openOutputStream(uri) ?: error("no stream")).use { o -> file.inputStream().use { it.copyTo(o) } }; v.clear(); v.put(MediaStore.MediaColumns.IS_PENDING, 0); r.update(uri, v, null, null); true } catch (e: Exception) { r.delete(uri, null, null); throw e }
    }
}
