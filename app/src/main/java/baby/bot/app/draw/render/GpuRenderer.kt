package baby.bot.draw.render

import androidx.annotation.RequiresApi
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.util.Log
import kotlin.math.min

// ============================================================
// Offscreen GPU rendering: RenderNode tree -> HardwareRenderer ->
// ImageReader (HardwareBuffer) -> CPU bitmap.
//
// Big outputs render in tiles (each tile translates the same root
// RenderNode) so we never need a GPU surface larger than TILE - GPU
// max texture sizes vary by phone, 4096 is safe everywhere.
// ============================================================

class RenderTimeout(msg: String) : Exception(msg)

@RequiresApi(33)
object GpuRenderer {

    private const val TILE = 4096

    fun render(root: RenderNode, w: Int, h: Int, deadlineMs: Long): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        var ty = 0
        while (ty < h) {
            var tx = 0
            val th = min(TILE, h - ty)
            while (tx < w) {
                if (System.currentTimeMillis() > deadlineMs) {
                    out.recycle()
                    throw RenderTimeout("render took too long - try a smaller size or fewer effects")
                }
                val tw = min(TILE, w - tx)
                val tile = renderTile(root, tx, ty, tw, th)
                canvas.drawBitmap(tile, tx.toFloat(), ty.toFloat(), null)
                tile.recycle()
                tx += TILE
            }
            ty += TILE
        }
        return out
    }

    private fun renderTile(root: RenderNode, tx: Int, ty: Int, tw: Int, th: Int): Bitmap {
        val reader = ImageReader.newInstance(tw, th, PixelFormat.RGBA_8888, 1,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)
        val renderer = HardwareRenderer()
        val wrapper = RenderNode("babydraw-tile")
        try {
            wrapper.setPosition(0, 0, tw, th)
            val c = wrapper.beginRecording(tw, th)
            c.translate(-tx.toFloat(), -ty.toFloat())
            c.drawRenderNode(root)
            wrapper.endRecording()

            renderer.setSurface(reader.surface)
            renderer.isOpaque = false
            renderer.setContentRoot(wrapper)
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()

            var image = reader.acquireNextImage()
            var tries = 0
            while (image == null && tries++ < 50) {
                Thread.sleep(10)
                image = reader.acquireLatestImage()
            }
            if (image == null) throw IllegalStateException("GPU produced no frame")
            image.use { img ->
                val hb = img.hardwareBuffer ?: throw IllegalStateException("no hardware buffer")
                hb.use { buf ->
                    val hw = Bitmap.wrapHardwareBuffer(buf, ColorSpace.get(ColorSpace.Named.SRGB))
                        ?: throw IllegalStateException("could not wrap GPU buffer")
                    val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
                    hw.recycle()
                    return sw
                }
            }
        } catch (e: Exception) {
            Log.e("BabyDraw", "tile render failed: ${e.message}")
            throw e
        } finally {
            try { renderer.destroy() } catch (_: Exception) {}
            try { reader.close() } catch (_: Exception) {}
            try { wrapper.discardDisplayList() } catch (_: Exception) {}
        }
    }
}
