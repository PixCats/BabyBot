package baby.bot.draw.living

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

// ============================================================
// GPU side of a living drawing. The program that shows it never changes
// and knows nothing about the scene: read k x k numbers, look up their colours,
// average. Memory: 4 bytes per number + 1 MB list; `budget` = most numbers
// it may use, so small screens get up to 4x4 per pixel and big ones fewer (2x2 always, if it fits a texture).
// Use on one thread, inside LivingGl.with { }.
// ============================================================

internal class LivingGl(scene: LivingScene, private val w: Int, private val h: Int, budget: Int = CARD) {
    private val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    val eng: LivingEngine
    private val crew: List<LivingEngine>
    val list = IntArray(LivingEngine.LIST)
    var stampMs = 0L; private set
    var prepareMs = 0L; private set      // finding the visible surface of the AI's own designs (once per scene)
    var fxMs = 0L; private set           // stamping the effects
    var how = "GPU"; private set
    private val cb = ByteBuffer.allocateDirect(LivingFx.LIST * 4).order(ByteOrder.nativeOrder())
    private val lb = ByteBuffer.allocateDirect(LivingEngine.LIST * 4).order(ByteOrder.nativeOrder()); private val li = lb.asIntBuffer()

    init {
        val most = IntArray(1); GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, most, 0)
        val k = (4 downTo 2).firstOrNull { max(w, h) * it <= most[0] && (it == 2 || w.toLong() * h * it * it <= budget) } ?: 1      // numbers per pixel, each way
        val t9 = System.nanoTime(); eng = LivingEngine(scene, w * k, h * k, k); prepareMs = (System.nanoTime() - t9) / 1_000_000
        crew = List(cores.coerceAtMost(4)) { if (it == 0) eng else LivingEngine(scene, w * k, h * k, k, eng) }
        val prog = program(FRAG)
        val tex = IntArray(4); GLES30.glGenTextures(4, tex, 0)
        for (i in 0..3) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + i); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[i])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST); GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE); GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        val t0 = System.nanoTime()
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R32UI, eng.w, eng.h, 0, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_INT, null)
        try { LivingStamp.draw(eng, tex[0]) { program(it) } } catch (e: Exception) {
            Log.w(TAG, "stamping on the CPU instead: ${e.message}"); how = "CPU"
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* clear */ }
            val map = eng.stamp(cores); val mb = ByteBuffer.allocateDirect(map.size * 4).order(ByteOrder.nativeOrder()); mb.asIntBuffer().put(map)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, eng.w, eng.h, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_INT, mb)
        }
        stampMs = (System.nanoTime() - t0) / 1_000_000
        if (Log.isLoggable(TAG, Log.VERBOSE)) selfCheck(eng, tex[0])
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, LivingEngine.SIDE, LivingEngine.SIDE, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        // the map that adds light (LivingFx): 4 bytes per screen pixel; without effects a single empty one
        val fx = eng.fx; val t1 = System.nanoTime()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[2])       // again: LivingStamp used this slot for the AI's own designs
        val fb = ByteBuffer.allocateDirect(if (fx == null) 4 else w * h * 4).order(ByteOrder.nativeOrder()); if (fx != null) fb.asShortBuffer().put(fx.map)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG16UI, if (fx == null) 1 else w, if (fx == null) 1 else h, 0, GLES30.GL_RG_INTEGER, GLES30.GL_UNSIGNED_SHORT, fb); fxMs = (System.nanoTime() - t1) / 1_000_000
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3); GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 512, 64, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null); GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "texture setup failed" }

        GLES30.glViewport(0, 0, w, h); GLES30.glUseProgram(prog)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uMap"), 0); GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uList"), 1); GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uH"), h); GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uFx"), if (fx == null) 0 else 1); GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uAdd"), 2); GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uGlow"), 3); GLES30.glUniform3i(GLES30.glGetUniformLocation(prog, "uSky"), eng.oGnd, eng.oStar, eng.oWater); GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uK"), k)
    }

    private var turn = 0

    /**
     * Sun moved: new colours for everything that stands still, on several cores.
     * `half` = interlaced: every other row now, the rest next time (while the finger moves;
     * neighbouring rows are mixed by the dither, so it does not show). Finish with a full one.
     */
    fun light(side: Float, height: Float, half: Boolean = false) {
        crew.forEach { it.setSun(side, height) }
        val step = if (half) 2 else 1; val first = if (half) turn++ and 1 else 0; val parts = crew.size * step
        val ts = crew.drop(1).mapIndexed { i, e -> Thread { e.lightColours(list, (i + 1) * step + first, parts) }.also { it.start() } }
        eng.lightColours(list, first, parts); ts.forEach { it.join() }
    }

    /** Sends the colour list (all of it, or only the moving part) and draws one frame. */
    fun show(all: Boolean) {
        eng.fx?.let { fx ->
            cb.asIntBuffer().put(fx.colours, 0, fx.used); GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 512, (fx.used + 511) / 512, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, cb); GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        }
        val n = LivingEngine.SIDE; val row = if (all || eng.fx != null) 0 else eng.movingFrom / n; val end = (eng.total + n - 1) / n
        li.position(row * n); li.put(list, row * n, (end - row) * n)
        lb.position(row * n * 4)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, row, n, end - row, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lb)
        lb.position(0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }


    // adb shell setprop log.tag.LivingDraw VERBOSE: do GPU and CPU stamps agree?
    private fun selfCheck(eng: LivingEngine, tex: Int) {
        val t0 = System.nanoTime(); val cpu = eng.stamp(cores, 8); val ms = (System.nanoTime() - t0) / 1_000_000
        val fb = IntArray(1); GLES30.glGenFramebuffers(1, fb, 0); GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        val row = ByteBuffer.allocateDirect(eng.w * 16).order(ByteOrder.nativeOrder()); val ints = row.asIntBuffer(); var same = 0
        for (y in 0 until eng.h step 8) {
            GLES30.glReadPixels(0, y, eng.w, 1, GLES30.GL_RGBA_INTEGER, GLES30.GL_UNSIGNED_INT, row)
            for (x in 0 until eng.w) if (ints.get(x * 4) == cpu[y * eng.w + x]) same++
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0); GLES30.glDeleteFramebuffers(1, fb, 0)
        Log.v(TAG, "self check: ${same * 100f / ((eng.h + 7) / 8 * eng.w)}% of ${(eng.h + 7) / 8 * eng.w} numbers equal (every 8th row), CPU ${ms}ms")
    }

    private fun program(frag: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type); GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
            val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0); check(ok[0] != 0) { GLES30.glGetShaderInfoLog(s) }; return s
        }
        val p = GLES30.glCreateProgram(); GLES30.glAttachShader(p, sh(GLES30.GL_VERTEX_SHADER, VERT)); GLES30.glAttachShader(p, sh(GLES30.GL_FRAGMENT_SHADER, frag)); GLES30.glLinkProgram(p)
        val ok = IntArray(1); GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0); check(ok[0] != 0) { GLES30.glGetProgramInfoLog(p) }; return p
    }

    companion object {
        private const val TAG = "LivingDraw"
        const val STILL = 2.6f               // the moment a still shows: some fireworks are open, lightning strikes
        const val CARD = 12_000_000          // in the chat: there can be several
        private const val EIGHT_K = 7680 * 4320

        /** Full screen and stills: an 8K map on phones with 8 GB or more, else 4K. */
        fun big(ctx: Context): Int {
            val m = ActivityManager.MemoryInfo(); (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(m)
            return if (m.totalMem > 7_000_000_000L) EIGHT_K else EIGHT_K / 4
        }
        private const val VERT = "#version 300 es\nvoid main(){vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2.0-1.0,0.0,1.0);}"
        private const val FRAG = "#version 300 es\nprecision highp float;precision highp int;precision highp usampler2D;\n" +
            "uniform usampler2D uMap,uAdd;uniform sampler2D uList,uGlow;uniform int uH,uK,uFx;uniform ivec3 uSky;out vec4 o;\n" +
            "void main(){ivec2 q=ivec2(int(gl_FragCoord.x),uH-1-int(gl_FragCoord.y)),p=q*uK;vec3 s=vec3(0);float open=0.0,n=float(uK*uK);\n" +
            "for(int y=0;y<uK;y++)for(int x=0;x<uK;x++){int i=int(texelFetch(uMap,p+ivec2(x,y),0).r);s+=texelFetch(uList,ivec2(i&511,i>>9),0).rgb;if(i<uSky.x||(i>=uSky.y&&i<uSky.z))open+=1.0;}s/=n;\n" +
            "if(uFx>0){uvec2 t=texelFetch(uAdd,q,0).rg;for(int j=1;j>=0;j--){int a=int(j>0?t.g:t.r);if(a==0)continue;float m=a>=32768?open/n:1.0;a&=32767;s+=texelFetch(uGlow,ivec2(a&511,a>>9),0).rgb*m*(1.0-s);}}\n" +
            "o=vec4(s,1.0);}"

        fun with(surface: (EGLDisplay, EGLConfig?) -> EGLSurface, body: (EGLDisplay, EGLSurface) -> Unit) {
            val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY); val ver = IntArray(2)
            check(EGL14.eglInitialize(dpy, ver, 0, ver, 1)) { "no EGL" }
            val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
            val ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            val surf = surface(dpy, cfgs[0])
            try {
                check(EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { "eglMakeCurrent 0x${Integer.toHexString(EGL14.eglGetError())}" }
                body(dpy, surf)
            } finally {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(dpy, surf); EGL14.eglDestroyContext(dpy, ctx)
            }
        }

        /** One finished picture, off screen. Call from a background thread. */
        fun still(scene: LivingScene, w: Int, h: Int, budget: Int): Bitmap {
            val t0 = System.nanoTime(); var out: Bitmap? = null
            with({ dpy, cfg -> EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE), 0) }) { _, _ ->
                val gl = LivingGl(scene, w, h, budget)
                gl.light(scene.sunSide, scene.sunHeight); gl.eng.movingColours(gl.list, STILL); gl.show(true)
                val px = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
                val up = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); up.copyPixelsFromBuffer(px)
                // GL counts rows from the bottom
                out = Bitmap.createBitmap(up, 0, 0, w, h, android.graphics.Matrix().apply { setScale(1f, -1f) }, false); up.recycle()
            }
            Log.i(TAG, "still ${w}x$h in ${(System.nanoTime() - t0) / 1_000_000}ms")
            return out!!
        }
    }
}
