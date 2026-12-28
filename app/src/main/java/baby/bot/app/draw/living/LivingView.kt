package baby.bot.draw.living

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.util.Log
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.LenientJson
import kotlin.math.abs

// ============================================================
// Shows a living drawing (GPU part: LivingGl).
// Own thread + EGL context; stops when off screen.
//
// Drag = move the sun. Inside a chat only sideways drags count, so the
// list still scrolls; `free` (full screen) takes every drag.
// ============================================================

@SuppressLint("ViewConstructor")
class LivingView(ctx: Context, private val scene: LivingScene, private val free: Boolean, private val onTap: (() -> Unit)? = null) :
    TextureView(ctx), TextureView.SurfaceTextureListener {

    @Volatile private var side = scene.sunSide
    @Volatile private var height = scene.sunHeight
    @Volatile private var touching = false
    @Volatile private var shown = true
    @Volatile private var time = 1f
    private var loop: Loop? = null

    /** Rests and keeps its last frame (the small one while the big one is open). */
    @Volatile var paused = false
    /** true = the first frame is on screen, false = it has to start again (screen turned). Main thread. */
    var onReady: ((Boolean) -> Unit)? = null

    /** Same sun, same moment as another view of this drawing. */
    fun follow(o: LivingView) { side = o.side; height = o.height; time = o.time }

    init { isOpaque = true; surfaceTextureListener = this; contentDescription = "Living drawing. Drag to move the sun." }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { stop(); loop = Loop(st, w, h).also { it.start() } }
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { onReady?.invoke(false); stop(); loop = Loop(st, w, h).also { it.start() } }
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    // the loop still owns the surface for a moment: it releases it itself
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { val l = loop ?: return true; loop = null; l.release = true; l.alive = false; return false }
    private fun stop() { loop?.let { it.alive = false; try { it.join(3000) } catch (_: InterruptedException) {} }; loop = null }
    override fun onWindowVisibilityChanged(v: Int) { super.onWindowVisibilityChanged(v); shown = v == View.VISIBLE }

    // ---- touch ---------------------------------------------------------
    private var downX = 0f; private var downY = 0f; private var lastX = 0f; private var lastY = 0f; private var dragging = false
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; dragging = false; if (free) parent?.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> {
                val mx = abs(e.x - downX); val my = abs(e.y - downY)
                if (!dragging && (if (free) maxOf(mx, my) > slop else mx > slop && mx > my)) { dragging = true; touching = true; lastX = e.x; lastY = e.y; parent?.requestDisallowInterceptTouchEvent(true) }
                if (dragging) {
                    side += (e.x - lastX) / width * 3.2f
                    height = (height - (e.y - lastY) / getHeight() * 2.2f).coerceIn(-0.55f, 1.4f)
                    lastX = e.x; lastY = e.y
                }
            }
            MotionEvent.ACTION_UP -> { if (!dragging && maxOf(abs(e.x - downX), abs(e.y - downY)) <= slop) performClick(); dragging = false; touching = false }
            MotionEvent.ACTION_CANCEL -> { dragging = false; touching = false }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); onTap?.invoke(); return true }

    // ---- GPU ---------------------------------------------------------------
    private inner class Loop(private val st: SurfaceTexture, private val w: Int, private val h: Int) : Thread("living") {
        @Volatile var alive = true
        @Volatile var release = false

        override fun run() {
            try { if (w > 8 && h > 8) draw() } catch (e: Throwable) { Log.e(TAG, "living drawing failed", e) } finally { if (release) st.release() }
        }

        private fun draw() = LivingGl.with({ dpy, cfg -> EGL14.eglCreateWindowSurface(dpy, cfg, st, intArrayOf(EGL14.EGL_NONE), 0) }) { dpy, surf ->
            val gl = LivingGl(scene, w, h, if (free) LivingGl.big(context) else LivingGl.CARD); val eng = gl.eng
            var ls = 99f; var lh = 99f; var count = 0; var workNs = 0L; var lightNs = 0L; var lights = 0; var ready = false; var last = System.nanoTime(); var logAt = last; var owed = false
            while (alive) {
                if (!shown || paused) { sleep(if (paused) 40 else 150); last = System.nanoTime(); continue }
                val start = System.nanoTime(); time += ((start - last) / 1e9f).coerceAtMost(0.1f); last = start
                val s = side; val hh = height; val drag = s != ls || hh != lh; val moved = drag || owed
                // nothing moves and nobody touches: keep the last frame, save the battery
                if (!moved && !eng.moving) { sleep(if (touching) 8 else 40); logAt += System.nanoTime() - start; continue }
                // while dragging half of the rows per frame, a full one when the finger rests
                if (moved) { val half = drag && touching && ls != 99f; gl.light(s, hh, half); owed = half; ls = s; lh = hh; lights++; lightNs += System.nanoTime() - start }
                val m0 = System.nanoTime(); eng.movingColours(gl.list, time, half = !moved && ready); workNs += System.nanoTime() - m0
                gl.show(moved)
                if (!EGL14.eglSwapBuffers(dpy, surf)) break
                if (!ready) { ready = true; post { if (alive) onReady?.invoke(true) } }
                count++
                if (start - logAt > 3_000_000_000L) {
                    Log.i(TAG, "${w}x$h prepare ${gl.prepareMs}ms, stamp ${gl.stampMs}ms on ${gl.how}, effects ${gl.fxMs}ms | ${eng.w}x${eng.h} map | ${eng.total} colours | per frame ${workNs / count / 1000}us" + (if (lights > 0) ", light ${lightNs / lights / 1000}us x$lights" else "") + " | ${count * 1_000_000_000L / (start - logAt)} fps")
                    logAt = start; count = 0; workNs = 0; lightNs = 0; lights = 0
                }
                // water looks the same at 30; follow the finger at 60
                val left = (if (touching) 16 else 33) - (System.nanoTime() - start) / 1_000_000
                if (left > 0) sleep(left)
            }
        }
    }

    companion object {
        private const val TAG = "LivingDraw"

        fun read(json: String): LivingScene? = try {
            val d = Diagnostics(); LenientJson.parseObject(json, d)?.let { LivingScene.parse(it, d) }
        } catch (e: Exception) { Log.w(TAG, "bad living scene: ${e.message}"); null }
    }
}
