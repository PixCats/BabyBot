package baby.bot.draw.three

import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES30 as G
import baby.bot.draw.DrawException
import baby.bot.draw.assets.EnvPrep
import baby.bot.draw.assets.Img
import baby.bot.draw.assets.MeshMaterial
import baby.bot.draw.assets.MeshModel
import baby.bot.draw.assets.PbrSet
import baby.bot.draw.math.Mat4
import baby.bot.draw.math.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

// ============================================================
// GLES 3 back end for the 3D renderer: our own EGL context + FBO on the
// calling (worker) thread, so the driver's shader compile never freezes
// the app UI. Besides the SDF program it owns everything the asset
// features need:
//   textures   HDRI (RGBA16F + mips), PBR texture arrays, real-terrain
//              height (R32F) and normal grids
//   models     vertex/index buffers per glTF primitive, per-instance
//              matrices, material textures
//   G-buffer   4 x RGBA8 + depth: each tile/sample the models are
//              rasterised first, the SDF shader reads them and shades
//              whichever surface is nearer with the same lighting
//   shadows    one 2048^2 sun shadow map of the models (PCF)
// Every allocation is released in close().
// ============================================================

// Own EGL context + FBO on the calling (worker) thread.
class GlGpu(frag: String, private val max: Int, private val sc: Scene3D, private val tmax: Float) : Gpu3 {
    override val label = "GLES"
    override val assets = true
    private val dpy: android.opengl.EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var ctx: android.opengl.EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: android.opengl.EGLSurface = EGL14.EGL_NO_SURFACE
    private var prog = 0; private var fbo = 0; private var rbo = 0; private var vao = 0
    private val locs = HashMap<String, Int>()
    private val buf: ByteBuffer = ByteBuffer.allocateDirect(max * max * 4).order(ByteOrder.nativeOrder())
    private val textures = ArrayList<Int>()
    private val buffers = ArrayList<Int>()
    private val vaos = ArrayList<Int>()
    private val fbos = ArrayList<Int>()
    private val rbos = ArrayList<Int>()
    private val programs = ArrayList<Int>()
    private var current = 0

    // sampler units of the SDF program
    private val unitEnv = 5; private val unitShadow = 4; private val unitH = 6; private val unitHN = 7
    private val unitAlb = 8; private val unitNrm = 9; private val unitArm = 10
    private val texUnits = HashMap<Int, Int>()   // unit -> texture (+ target in texTargets)
    private val texTargets = HashMap<Int, Int>()

    // models
    private var meshProg = 0; private var shadowProg = 0
    private var gFbo = 0
    private val gTex = IntArray(4)
    private var shadowTex = 0
    private var shadowVP: Mat4? = null
    private class Prim(val vao: Int, val count: Int, val mat: MeshMaterial)
    private class Group(val prims: List<Prim>, val inst: Int, val count: Int, val tint: Vec3)
    private val groups = ArrayList<Group>()
    private val shadowGroups = ArrayList<Group>()
    private val matTex = HashMap<MeshMaterial, IntArray>()
    private var white = 0; private var flatN = 0
    private var view: View3? = null

    init {
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw IllegalStateException("eglInitialize")
        val attr = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<android.opengl.EGLConfig>(1); val num = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, num, 0) || num[0] < 1) throw IllegalStateException("no ES3 config")
        ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext")
        surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { close(); throw IllegalStateException("eglMakeCurrent") }
        try {
            val ids = IntArray(1)
            G.glGenFramebuffers(1, ids, 0); fbo = ids[0]
            G.glGenRenderbuffers(1, ids, 0); rbo = ids[0]
            G.glBindRenderbuffer(G.GL_RENDERBUFFER, rbo)
            G.glRenderbufferStorage(G.GL_RENDERBUFFER, G.GL_RGBA8, max, max)
            G.glBindFramebuffer(G.GL_FRAMEBUFFER, fbo)
            G.glFramebufferRenderbuffer(G.GL_FRAMEBUFFER, G.GL_COLOR_ATTACHMENT0, G.GL_RENDERBUFFER, rbo)
            if (G.glCheckFramebufferStatus(G.GL_FRAMEBUFFER) != G.GL_FRAMEBUFFER_COMPLETE) throw IllegalStateException("FBO incomplete")
            G.glGenVertexArrays(1, ids, 0); vao = ids[0]
            G.glBindVertexArray(vao)
            prog = program(
                "#version 300 es\nvoid main() { vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2)); gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0); }\n",
                frag, "scene")
            use(prog)
            G.glDisable(G.GL_BLEND)
            G.glDisable(G.GL_DITHER)
            G.glPixelStorei(G.GL_UNPACK_ALIGNMENT, 1)
            G.glPixelStorei(G.GL_PACK_ALIGNMENT, 4)
            uploadAssets()
            checkErr("asset upload")
        } catch (e: Throwable) { close(); throw e }
    }

    // ---- programs ---------------------------------------------------------
    private fun shader(type: Int, src: String, what: String): Int {
        val sh = G.glCreateShader(type)
        G.glShaderSource(sh, src)
        G.glCompileShader(sh)
        val st = IntArray(1)
        G.glGetShaderiv(sh, G.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) {
            val log = G.glGetShaderInfoLog(sh)
            G.glDeleteShader(sh)
            throw IllegalStateException("$what compile: " + log.take(400))
        }
        return sh
    }

    private fun program(vsSrc: String, fsSrc: String, what: String): Int {
        val vs = shader(G.GL_VERTEX_SHADER, vsSrc, "$what vertex")
        val fs = try { shader(G.GL_FRAGMENT_SHADER, fsSrc, what) } catch (e: Throwable) { G.glDeleteShader(vs); throw e }
        val p = G.glCreateProgram()
        G.glAttachShader(p, vs); G.glAttachShader(p, fs)
        G.glLinkProgram(p)
        val st = IntArray(1)
        G.glGetProgramiv(p, G.GL_LINK_STATUS, st, 0)
        G.glDeleteShader(vs); G.glDeleteShader(fs)
        if (st[0] == 0) { val log = G.glGetProgramInfoLog(p); G.glDeleteProgram(p); throw IllegalStateException("$what link: " + log.take(400)) }
        programs.add(p)
        return p
    }

    private fun use(p: Int) { if (current != p) { G.glUseProgram(p); current = p } }

    private fun loc(p: Int, name: String): Int = G.glGetUniformLocation(p, name)

    private fun checkErr(where: String) {
        val e = G.glGetError()
        if (e == G.GL_OUT_OF_MEMORY) throw DrawException("not enough GPU memory for the 3D assets ($where)")
        if (e == 0x0507) throw DrawException("GPU context lost ($where)")
        if (e != 0) android.util.Log.w("BabyDraw3D", "GL error 0x${Integer.toHexString(e)} at $where")
    }

    // ---- textures -----------------------------------------------------------
    private fun genTex(): Int { val ids = IntArray(1); G.glGenTextures(1, ids, 0); textures.add(ids[0]); return ids[0] }

    // upload scratch: native memory too (allocateDirect is Java heap on Android)
    private fun scratch(n: Int): ByteBuffer = baby.bot.draw.assets.AssetEnv.pixelAlloc(n).order(ByteOrder.nativeOrder())

    private fun rgbaBytes(img: Img, size: Int, flipGreen: Boolean = false): ByteBuffer {
        if (img.w == size && img.h == size && !flipGreen) return img.argb.rgba()
        val bb = scratch(size * size * 4)
        val sx = img.w.toFloat() / size; val sy = img.h.toFloat() / size
        for (y in 0 until size) for (x in 0 until size) {
            // bilinear resample to the layer size
            val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, img.w - 1f); val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, img.h - 1f)
            val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(img.w - 1, x0 + 1); val y1 = min(img.h - 1, y0 + 1)
            val ax = fx - x0; val ay = fy - y0
            val c00 = img.argb[y0 * img.w + x0]; val c10 = img.argb[y0 * img.w + x1]; val c01 = img.argb[y1 * img.w + x0]; val c11 = img.argb[y1 * img.w + x1]
            fun ch(sh: Int): Int {
                val a = ((c00 ushr sh) and 0xFF) * (1 - ax) + ((c10 ushr sh) and 0xFF) * ax
                val b = ((c01 ushr sh) and 0xFF) * (1 - ax) + ((c11 ushr sh) and 0xFF) * ax
                return (a * (1 - ay) + b * ay + 0.5f).toInt().coerceIn(0, 255)
            }
            bb.put(ch(16).toByte())
            bb.put((if (flipGreen) 255 - ch(8) else ch(8)).toByte())
            bb.put(ch(0).toByte())
            bb.put(ch(24).toByte())
        }
        bb.rewind()
        return bb
    }

    private fun tex2d(img: Img, srgb: Boolean, maxSide: Int = 2048): Int {
        val t = genTex()
        G.glBindTexture(G.GL_TEXTURE_2D, t)
        // keep the image size (power of two not needed in ES3), capped
        val s = min(maxSide, max(img.w, img.h))
        val w = if (img.w >= img.h) s else max(1, img.w * s / img.h); val h = if (img.h >= img.w) s else max(1, img.h * s / img.w)
        // the pixels are already RGBA bytes in native memory: no copy
        val data = if (w == img.w && h == img.h) img.argb.rgba() else resample(img, w, h)
        G.glTexImage2D(G.GL_TEXTURE_2D, 0, if (srgb) G.GL_SRGB8_ALPHA8 else G.GL_RGBA8, w, h, 0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, data)
        G.glGenerateMipmap(G.GL_TEXTURE_2D)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR_MIPMAP_LINEAR)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_LINEAR)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_S, G.GL_REPEAT)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_T, G.GL_REPEAT)
        return t
    }

    private fun resample(img: Img, w: Int, h: Int): ByteBuffer {
        val bb = scratch(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = ((x + 0.5f) * img.w / w).toInt().coerceIn(0, img.w - 1); val sy = ((y + 0.5f) * img.h / h).toInt().coerceIn(0, img.h - 1)
            val c = img.argb[sy * img.w + sx]
            bb.put(((c ushr 16) and 0xFF).toByte()); bb.put(((c ushr 8) and 0xFF).toByte()); bb.put((c and 0xFF).toByte()); bb.put(((c ushr 24) and 0xFF).toByte())
        }
        bb.rewind()
        return bb
    }

    private fun solid(r: Int, g: Int, b: Int, a: Int): Int {
        val t = genTex()
        G.glBindTexture(G.GL_TEXTURE_2D, t)
        val bb = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        bb.put(r.toByte()); bb.put(g.toByte()); bb.put(b.toByte()); bb.put(a.toByte()); bb.rewind()
        G.glTexImage2D(G.GL_TEXTURE_2D, 0, G.GL_RGBA8, 1, 1, 0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, bb)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_NEAREST)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_NEAREST)
        return t
    }

    private fun bindUnit(unit: Int, target: Int, tex: Int, sampler: String) {
        texUnits[unit] = tex; texTargets[unit] = target
        use(prog)
        val l = loc(prog, sampler)
        if (l >= 0) G.glUniform1i(l, unit)
    }

    private fun uploadAssets() {
        val a = sc.assets
        // ---- HDRI: every mip level as half floats
        a.env?.let { e ->
            val t = genTex()
            G.glBindTexture(G.GL_TEXTURE_2D, t)
            e.map.levels.forEachIndexed { lv, img ->
                G.glTexImage2D(G.GL_TEXTURE_2D, lv, G.GL_RGBA16F, img.w, img.h, 0, G.GL_RGBA, G.GL_HALF_FLOAT, EnvPrep.toHalfRgba(img))
            }
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_BASE_LEVEL, 0)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAX_LEVEL, e.map.levels.size - 1)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR_MIPMAP_LINEAR)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_LINEAR)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_S, G.GL_REPEAT)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_T, G.GL_CLAMP_TO_EDGE)
            bindUnit(unitEnv, G.GL_TEXTURE_2D, t, "uEnv")
            checkErr("hdri")
        }
        // ---- PBR texture arrays
        if (a.layers.isNotEmpty()) {
            val L = Compiler.TEX_LAYER_SIZE(a.layers.size)
            val n = a.layers.size
            fun array(internal: Int, fill: (PbrSet) -> ByteBuffer): Int {
                val t = genTex()
                G.glBindTexture(G.GL_TEXTURE_2D_ARRAY, t)
                G.glTexImage3D(G.GL_TEXTURE_2D_ARRAY, 0, internal, L, L, n, 0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, null)
                a.layers.forEachIndexed { i, set -> G.glTexSubImage3D(G.GL_TEXTURE_2D_ARRAY, 0, 0, 0, i, L, L, 1, G.GL_RGBA, G.GL_UNSIGNED_BYTE, fill(set)) }
                G.glGenerateMipmap(G.GL_TEXTURE_2D_ARRAY)
                G.glTexParameteri(G.GL_TEXTURE_2D_ARRAY, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR_MIPMAP_LINEAR)
                G.glTexParameteri(G.GL_TEXTURE_2D_ARRAY, G.GL_TEXTURE_MAG_FILTER, G.GL_LINEAR)
                G.glTexParameteri(G.GL_TEXTURE_2D_ARRAY, G.GL_TEXTURE_WRAP_S, G.GL_REPEAT)
                G.glTexParameteri(G.GL_TEXTURE_2D_ARRAY, G.GL_TEXTURE_WRAP_T, G.GL_REPEAT)
                return t
            }
            val alb = array(G.GL_SRGB8_ALPHA8) { rgbaBytes(it.albedo, L) }
            val nrm = array(G.GL_RGBA8) { s -> s.normal?.let { rgbaBytes(it, L, s.dxNormal) } ?: rgbaBytes(Img(1, 1, intArrayOf(0xFF8080FF.toInt())), L) }
            val arm = array(G.GL_RGBA8) { s -> rgbaBytes(armOf(s), L) }
            bindUnit(unitAlb, G.GL_TEXTURE_2D_ARRAY, alb, "uMatAlb")
            bindUnit(unitNrm, G.GL_TEXTURE_2D_ARRAY, nrm, "uMatNrm")
            bindUnit(unitArm, G.GL_TEXTURE_2D_ARRAY, arm, "uMatArm")
            checkErr("texture arrays")
        }
        // ---- real terrain: heights (R32F, fetched exactly) + smooth normals
        sc.terrain?.hf?.let { hf ->
            val t = genTex()
            G.glBindTexture(G.GL_TEXTURE_2D, t)
            val fb = ByteBuffer.allocateDirect(hf.n * hf.n * 4).order(ByteOrder.nativeOrder())
            fb.asFloatBuffer().put(hf.h)
            fb.rewind()
            G.glTexImage2D(G.GL_TEXTURE_2D, 0, G.GL_R32F, hf.n, hf.n, 0, G.GL_RED, G.GL_FLOAT, fb)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_NEAREST)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_NEAREST)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_S, G.GL_CLAMP_TO_EDGE)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_T, G.GL_CLAMP_TO_EDGE)
            bindUnit(unitH, G.GL_TEXTURE_2D, t, "uHeight")
            val tn = genTex()
            G.glBindTexture(G.GL_TEXTURE_2D, tn)
            val nb = ByteBuffer.allocateDirect(hf.n * hf.n * 4).order(ByteOrder.nativeOrder())
            nb.put(hf.normalsRgba()); nb.rewind()
            G.glTexImage2D(G.GL_TEXTURE_2D, 0, G.GL_RGBA8, hf.n, hf.n, 0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, nb)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_LINEAR)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_S, G.GL_CLAMP_TO_EDGE)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_T, G.GL_CLAMP_TO_EDGE)
            bindUnit(unitHN, G.GL_TEXTURE_2D, tn, "uHNorm")
            checkErr("terrain")
        }
        // ---- models
        if (a.meshes.isNotEmpty()) setupMeshes()
    }

    private fun armOf(s: PbrSet): Img {
        val w = s.albedo.w; val h = s.albedo.h
        fun ch(img: Img?, x: Int, y: Int, d: Int): Int {
            if (img == null) return d
            val sx = (x * img.w / w).coerceIn(0, img.w - 1); val sy = (y * img.h / h).coerceIn(0, img.h - 1)
            return (img.argb[sy * img.w + sx] ushr 8) and 0xFF
        }
        return Img(w, h) { i ->
            val x = i % w; val y = i / w
            val ao = ch(s.ao, x, y, 255); val r = ch(s.rough, x, y, 204); val m = ch(s.metal, x, y, 0)
            (0xFF shl 24) or (ao shl 16) or (r shl 8) or m
        }
    }

    // ---- models --------------------------------------------------------------
    private fun setupMeshes() {
        meshProg = program(MESH_VS, MESH_FS, "model")
        shadowProg = program(SHADOW_VS, SHADOW_FS, "model shadow")
        white = solid(255, 255, 255, 255); flatN = solid(128, 128, 255, 255)
        // G-buffer
        val ids = IntArray(1)
        G.glGenFramebuffers(1, ids, 0); gFbo = ids[0]; fbos.add(gFbo)
        G.glBindFramebuffer(G.GL_FRAMEBUFFER, gFbo)
        for (k in 0 until 4) {
            gTex[k] = genTex()
            G.glBindTexture(G.GL_TEXTURE_2D, gTex[k])
            G.glTexImage2D(G.GL_TEXTURE_2D, 0, G.GL_RGBA8, max, max, 0, G.GL_RGBA, G.GL_UNSIGNED_BYTE, null)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_NEAREST)
            G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_NEAREST)
            G.glFramebufferTexture2D(G.GL_FRAMEBUFFER, G.GL_COLOR_ATTACHMENT0 + k, G.GL_TEXTURE_2D, gTex[k], 0)
        }
        G.glGenRenderbuffers(1, ids, 0); val drb = ids[0]; rbos.add(drb)
        G.glBindRenderbuffer(G.GL_RENDERBUFFER, drb)
        G.glRenderbufferStorage(G.GL_RENDERBUFFER, G.GL_DEPTH_COMPONENT24, max, max)
        G.glFramebufferRenderbuffer(G.GL_FRAMEBUFFER, G.GL_DEPTH_ATTACHMENT, G.GL_RENDERBUFFER, drb)
        G.glDrawBuffers(4, intArrayOf(G.GL_COLOR_ATTACHMENT0, G.GL_COLOR_ATTACHMENT1, G.GL_COLOR_ATTACHMENT2, G.GL_COLOR_ATTACHMENT3), 0)
        if (G.glCheckFramebufferStatus(G.GL_FRAMEBUFFER) != G.GL_FRAMEBUFFER_COMPLETE) throw IllegalStateException("model G-buffer incomplete")
        G.glBindFramebuffer(G.GL_FRAMEBUFFER, fbo)
        for (k in 0 until 4) bindUnit(k, G.GL_TEXTURE_2D, gTex[k], "uG$k")

        // geometry: one VAO per primitive, shared by all instances of the model
        // (each level of detail in use is its own geometry: only those are uploaded)
        val byModel = LinkedHashMap<baby.bot.draw.assets.LodLevel, List<Prim>>()
        for (mi in sc.assets.meshes) for (lv in listOf(mi.level, mi.shadowLevel)) byModel.getOrPut(lv) {
            // the baked .geo file is mapped (not read): big scans never touch the Java heap
            val geo = baby.bot.draw.assets.AssetStore.mapped(lv.file)
            lv.prims.map { p -> prim(geo, p, mi.model.mats[p.mat]) }.also { checkErr("model upload") }
        }
        // instances grouped by model level + tint
        val grouped = sc.assets.meshes.groupBy { it.level to (it.tint ?: Vec3.ONE) }
        for ((k, list) in grouped) {
            val fb = ByteBuffer.allocateDirect(list.size * 64).order(ByteOrder.nativeOrder())
            val f = fb.asFloatBuffer(); list.forEach { f.put(it.m.m) }
            fb.rewind()
            val ib = IntArray(1); G.glGenBuffers(1, ib, 0); buffers.add(ib[0])
            G.glBindBuffer(G.GL_ARRAY_BUFFER, ib[0])
            G.glBufferData(G.GL_ARRAY_BUFFER, list.size * 64, fb, G.GL_STATIC_DRAW)
            groups.add(Group(byModel[k.first]!!, ib[0], list.size, k.second))
        }
        // the shadow map draws each copy at its (coarser) shadow level
        for ((lv, list) in sc.assets.meshes.groupBy { it.shadowLevel }) {
            val fb = ByteBuffer.allocateDirect(list.size * 64).order(ByteOrder.nativeOrder())
            val f = fb.asFloatBuffer(); list.forEach { f.put(it.m.m) }
            fb.rewind()
            val ib = IntArray(1); G.glGenBuffers(1, ib, 0); buffers.add(ib[0])
            G.glBindBuffer(G.GL_ARRAY_BUFFER, ib[0])
            G.glBufferData(G.GL_ARRAY_BUFFER, list.size * 64, fb, G.GL_STATIC_DRAW)
            shadowGroups.add(Group(byModel[lv]!!, ib[0], list.size, Vec3.ONE))
        }
        G.glBindVertexArray(vao)
        checkErr("models")
        shadowPass()
    }

    private fun slice(b: ByteBuffer, off: Long, len: Long): ByteBuffer {
        val d = b.duplicate(); d.position(off.toInt()); d.limit((off + len).toInt())
        return d.slice().order(ByteOrder.nativeOrder())
    }

    private fun prim(geo: ByteBuffer, p: baby.bot.draw.assets.MeshPrim, mat: MeshMaterial): Prim {
        val vb = slice(geo, p.vOff, p.vCount * 32L)
        val ib = slice(geo, p.iOff, p.iCount * 4L)
        val ids = IntArray(2); G.glGenBuffers(2, ids, 0); buffers.add(ids[0]); buffers.add(ids[1])
        val va = IntArray(1); G.glGenVertexArrays(1, va, 0); vaos.add(va[0])
        G.glBindVertexArray(va[0])
        G.glBindBuffer(G.GL_ARRAY_BUFFER, ids[0])
        G.glBufferData(G.GL_ARRAY_BUFFER, p.vCount * 32, vb, G.GL_STATIC_DRAW)
        G.glEnableVertexAttribArray(0); G.glVertexAttribPointer(0, 3, G.GL_FLOAT, false, 32, 0)
        G.glEnableVertexAttribArray(1); G.glVertexAttribPointer(1, 3, G.GL_FLOAT, false, 32, 12)
        G.glEnableVertexAttribArray(2); G.glVertexAttribPointer(2, 2, G.GL_FLOAT, false, 32, 24)
        G.glBindBuffer(G.GL_ELEMENT_ARRAY_BUFFER, ids[1])
        G.glBufferData(G.GL_ELEMENT_ARRAY_BUFFER, p.iCount * 4, ib, G.GL_STATIC_DRAW)
        if (!matTex.containsKey(mat)) {
            matTex[mat] = intArrayOf(
                mat.baseTex?.let { tex2d(it, true) } ?: white,
                mat.mrTex?.let { tex2d(it, false) } ?: white,
                mat.nrmTex?.let { tex2d(it, false) } ?: flatN,
                mat.occTex?.let { tex2d(it, false) } ?: white,
                mat.emiTex?.let { tex2d(it, true) } ?: white)
        }
        G.glBindVertexArray(vao)
        return Prim(va[0], p.iCount, mat)
    }

    private fun bindInstances(buffer: Int) {
        G.glBindBuffer(G.GL_ARRAY_BUFFER, buffer)
        for (k in 0 until 4) {
            G.glEnableVertexAttribArray(3 + k)
            G.glVertexAttribPointer(3 + k, 4, G.GL_FLOAT, false, 64, k * 16)
            G.glVertexAttribDivisor(3 + k, 1)
        }
    }

    // sun's-eye orthographic depth map of the models
    private fun shadowPass() {
        val mb = sc.assets.meshBounds() ?: return
        val sun = sc.world.sunDir.normalized()
        val c = mb.center; val r = mb.radius().coerceAtLeast(0.5f) * 1.05f
        val eye = c + sun * (r * 2f)
        val camToWorld = Mat4.lookAtCamToWorld(eye, c, if (kotlin.math.abs(sun.y) > 0.95f) Vec3(0f, 0f, 1f) else Vec3.UP)
        val viewM = camToWorld.inverse()
        val near = 0.01f; val far = r * 4f
        val proj = Mat4(floatArrayOf(1f / r, 0f, 0f, 0f, 0f, 1f / r, 0f, 0f, 0f, 0f, -2f / (far - near), 0f, 0f, 0f, -(far + near) / (far - near), 1f))
        val vp = proj * viewM
        shadowVP = vp
        val size = 2048
        shadowTex = genTex()
        G.glBindTexture(G.GL_TEXTURE_2D, shadowTex)
        G.glTexImage2D(G.GL_TEXTURE_2D, 0, G.GL_DEPTH_COMPONENT24, size, size, 0, G.GL_DEPTH_COMPONENT, G.GL_UNSIGNED_INT, null)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MIN_FILTER, G.GL_LINEAR)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_MAG_FILTER, G.GL_LINEAR)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_S, G.GL_CLAMP_TO_EDGE)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_WRAP_T, G.GL_CLAMP_TO_EDGE)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_COMPARE_MODE, G.GL_COMPARE_REF_TO_TEXTURE)
        G.glTexParameteri(G.GL_TEXTURE_2D, G.GL_TEXTURE_COMPARE_FUNC, G.GL_LEQUAL)
        val ids = IntArray(1); G.glGenFramebuffers(1, ids, 0); val sf = ids[0]; fbos.add(sf)
        G.glBindFramebuffer(G.GL_FRAMEBUFFER, sf)
        G.glFramebufferTexture2D(G.GL_FRAMEBUFFER, G.GL_DEPTH_ATTACHMENT, G.GL_TEXTURE_2D, shadowTex, 0)
        G.glDrawBuffers(1, intArrayOf(G.GL_NONE), 0)
        G.glReadBuffer(G.GL_NONE)
        if (G.glCheckFramebufferStatus(G.GL_FRAMEBUFFER) != G.GL_FRAMEBUFFER_COMPLETE) throw IllegalStateException("shadow FBO incomplete")
        G.glViewport(0, 0, size, size)
        G.glEnable(G.GL_DEPTH_TEST); G.glDepthFunc(G.GL_LEQUAL)
        G.glClearDepthf(1f); G.glClear(G.GL_DEPTH_BUFFER_BIT)
        G.glEnable(G.GL_POLYGON_OFFSET_FILL); G.glPolygonOffset(1.5f, 2f)
        use(shadowProg)
        G.glUniformMatrix4fv(loc(shadowProg, "uVP"), 1, false, vp.m, 0)
        G.glUniform1i(loc(shadowProg, "tBase"), 0)
        for (g in shadowGroups) for (p in g.prims) {
            G.glBindVertexArray(p.vao)
            bindInstances(g.inst)
            G.glActiveTexture(G.GL_TEXTURE0)
            G.glBindTexture(G.GL_TEXTURE_2D, matTex[p.mat]!![0])
            G.glUniform4f(loc(shadowProg, "uBase"), p.mat.base[0], p.mat.base[1], p.mat.base[2], p.mat.base[3])
            G.glUniform1f(loc(shadowProg, "uCut"), if (p.mat.alphaMode != 0) p.mat.cutoff else -1f)
            G.glDrawElementsInstanced(G.GL_TRIANGLES, p.count, G.GL_UNSIGNED_INT, 0, g.count)
        }
        G.glDisable(G.GL_POLYGON_OFFSET_FILL)
        G.glDisable(G.GL_DEPTH_TEST)
        G.glBindVertexArray(vao)
        G.glBindFramebuffer(G.GL_FRAMEBUFFER, fbo)
        bindUnit(unitShadow, G.GL_TEXTURE_2D, shadowTex, "uShadow")
        use(prog)
        loc(prog, "uSunVP").let { if (it >= 0) G.glUniformMatrix4fv(it, 1, false, vp.m, 0) }
        loc(prog, "uShadowTexel").let { if (it >= 0) G.glUniform1f(it, 1f / size) }
        checkErr("shadow map")
    }

    override fun view(v: View3) { view = v }

    private fun meshPass(ww: Int, hh: Int) {
        val v = view ?: return
        G.glBindFramebuffer(G.GL_FRAMEBUFFER, gFbo)
        G.glViewport(0, 0, ww, hh)
        G.glClearColor(0f, 0f, 0f, 0f); G.glClearDepthf(1f)
        G.glClear(G.GL_COLOR_BUFFER_BIT or G.GL_DEPTH_BUFFER_BIT)
        G.glEnable(G.GL_DEPTH_TEST); G.glDepthFunc(G.GL_LESS)
        use(meshProg)
        val b = v.b
        val cp = b.pos + v.lens
        val near = 0.03f; val far = tmax * 1.05f
        fun u3(n: String, x: Vec3) = G.glUniform3f(loc(meshProg, n), x.x, x.y, x.z)
        u3("uCP", cp); u3("uCR", b.r); u3("uCU", b.u); u3("uCF", b.f)
        G.glUniform1f(loc(meshProg, "uK"), v.fullH / (2f * b.tanHalf))
        G.glUniform2f(loc(meshProg, "uFull"), v.fullW.toFloat(), v.fullH.toFloat())
        G.glUniform2f(loc(meshProg, "uOff"), v.ox + v.jx - 0.5f, v.oy + v.jy - 0.5f)
        G.glUniform2f(loc(meshProg, "uTile"), ww.toFloat(), hh.toFloat())
        G.glUniform2f(loc(meshProg, "uLensRU"), if (b.focus > 0f) (v.lens dot b.r) / b.focus else 0f, if (b.focus > 0f) (v.lens dot b.u) / b.focus else 0f)
        G.glUniform2f(loc(meshProg, "uDepthAB"), (far + near) / (far - near), -2f * far * near / (far - near))
        G.glUniform1f(loc(meshProg, "uTmax"), tmax)
        for (k in 0 until 5) G.glUniform1i(loc(meshProg, TEX_NAMES[k]), k)
        for (g in groups) {
            G.glUniform3f(loc(meshProg, "uTint"), g.tint.x, g.tint.y, g.tint.z)
            for (p in g.prims) {
                G.glBindVertexArray(p.vao)
                bindInstances(g.inst)
                val tx = matTex[p.mat]!!
                for (k in 0 until 5) { G.glActiveTexture(G.GL_TEXTURE0 + k); G.glBindTexture(G.GL_TEXTURE_2D, tx[k]) }
                val m = p.mat
                G.glUniform4f(loc(meshProg, "uBase"), m.base[0], m.base[1], m.base[2], m.base[3])
                G.glUniform3f(loc(meshProg, "uEmi"), m.emissive[0], m.emissive[1], m.emissive[2])
                G.glUniform4f(loc(meshProg, "uPbr"), m.metal, m.rough, m.normalScale, m.occStrength)
                G.glUniform2f(loc(meshProg, "uFlags"), if (m.alphaMode != 0) m.cutoff else -1f, if (m.nrmTex != null) 1f else 0f)
                G.glDrawElementsInstanced(G.GL_TRIANGLES, p.count, G.GL_UNSIGNED_INT, 0, g.count)
            }
        }
        G.glDisable(G.GL_DEPTH_TEST)
        G.glBindVertexArray(vao)
        G.glBindFramebuffer(G.GL_FRAMEBUFFER, fbo)
    }

    // ---- Gpu3 ------------------------------------------------------------------
    override fun u(name: String, vararg v: Float) {
        use(prog)
        val l = locs.getOrPut(name) { loc(prog, name) }
        if (l < 0) return
        when (v.size) {
            1 -> G.glUniform1f(l, v[0])
            2 -> G.glUniform2f(l, v[0], v[1])
            3 -> G.glUniform3f(l, v[0], v[1], v[2])
            else -> G.glUniform4f(l, v[0], v[1], v[2], v.getOrElse(3) { 0f })
        }
    }

    override fun draw(w: Int, h: Int): IntArray {
        val ww = minOf(w, max); val hh = minOf(h, max)
        if (groups.isNotEmpty()) meshPass(ww, hh)
        use(prog)
        for ((unit, t) in texUnits) { G.glActiveTexture(G.GL_TEXTURE0 + unit); G.glBindTexture(texTargets[unit]!!, t) }
        G.glViewport(0, 0, ww, hh)
        G.glDrawArrays(G.GL_TRIANGLES, 0, 3)
        buf.clear()
        G.glReadPixels(0, 0, ww, hh, G.GL_RGBA, G.GL_UNSIGNED_BYTE, buf)
        val err = G.glGetError()
        if (err == G.GL_OUT_OF_MEMORY || err == 0x0507 /* context lost */) throw DrawException("GPU error $err during the 3D render")
        val out = IntArray(ww * hh)
        for (i in 0 until ww * hh) {
            val r = buf.get(i * 4).toInt() and 0xFF; val g = buf.get(i * 4 + 1).toInt() and 0xFF
            val b = buf.get(i * 4 + 2).toInt() and 0xFF; val a = buf.get(i * 4 + 3).toInt() and 0xFF
            // the shader writes premultiplied colour
            out[i] = if (a == 0) 0 else if (a == 255) (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                else (a shl 24) or ((r * 255 / a).coerceAtMost(255) shl 16) or ((g * 255 / a).coerceAtMost(255) shl 8) or (b * 255 / a).coerceAtMost(255)
        }
        return out
    }

    override fun close() {
        try {
            programs.forEach { G.glDeleteProgram(it) }
            if (textures.isNotEmpty()) G.glDeleteTextures(textures.size, textures.toIntArray(), 0)
            if (buffers.isNotEmpty()) G.glDeleteBuffers(buffers.size, buffers.toIntArray(), 0)
            if (vaos.isNotEmpty()) G.glDeleteVertexArrays(vaos.size, vaos.toIntArray(), 0)
            if (fbos.isNotEmpty()) G.glDeleteFramebuffers(fbos.size, fbos.toIntArray(), 0)
            if (rbos.isNotEmpty()) G.glDeleteRenderbuffers(rbos.size, rbos.toIntArray(), 0)
            if (fbo != 0) G.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            if (rbo != 0) G.glDeleteRenderbuffers(1, intArrayOf(rbo), 0)
            if (vao != 0) G.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        } catch (_: Throwable) {}
        programs.clear(); textures.clear(); buffers.clear(); vaos.clear(); fbos.clear(); rbos.clear()
        prog = 0; fbo = 0; rbo = 0; vao = 0
        try {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglReleaseThread()
        } catch (_: Throwable) {}
        surf = EGL14.EGL_NO_SURFACE; ctx = EGL14.EGL_NO_CONTEXT
    }

    companion object {
        private val TEX_NAMES = arrayOf("tBase", "tMR", "tNrm", "tOcc", "tEmi")

        // world -> the SDF camera's image, cropped to the tile, at this frame's
        // sample position (see Tracer / MAIN_JITTER_MESH). The rows run top-down
        // like the ray marcher's, so the triangles' winding flips (no culling).
        private const val MESH_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNrm;
layout(location = 2) in vec2 aUv;
layout(location = 3) in vec4 aM0;
layout(location = 4) in vec4 aM1;
layout(location = 5) in vec4 aM2;
layout(location = 6) in vec4 aM3;
uniform vec3 uCP; uniform vec3 uCR; uniform vec3 uCU; uniform vec3 uCF;
uniform float uK; uniform vec2 uFull; uniform vec2 uOff; uniform vec2 uTile;
uniform vec2 uLensRU; uniform vec2 uDepthAB;
out vec3 vW; out vec3 vN; out vec2 vUv; out float vZ;
void main() {
    mat4 M = mat4(aM0, aM1, aM2, aM3);
    vec4 wp = M * vec4(aPos, 1.0);
    vW = wp.xyz;
    vN = mat3(M) * aNrm;
    vUv = aUv;
    vec3 rel = wp.xyz - uCP;
    float zc = dot(rel, uCF);
    float xr = dot(rel, uCR) + uLensRU.x * zc;
    float yu = dot(rel, uCU) + uLensRU.y * zc;
    vZ = zc;
    float sx = uK * xr + 0.5 * uFull.x * zc - uOff.x * zc;
    float sy = -uK * yu + 0.5 * uFull.y * zc - uOff.y * zc;
    gl_Position = vec4(2.0 * sx / uTile.x - zc, 2.0 * sy / uTile.y - zc, uDepthAB.x * zc + uDepthAB.y, zc);
}
"""
        private const val MESH_FS = """#version 300 es
precision highp float;
precision highp int;
in vec3 vW; in vec3 vN; in vec2 vUv; in float vZ;
uniform sampler2D tBase; uniform sampler2D tMR; uniform sampler2D tNrm; uniform sampler2D tOcc; uniform sampler2D tEmi;
uniform vec4 uBase; uniform vec3 uEmi; uniform vec4 uPbr; uniform vec2 uFlags; uniform vec3 uTint;
uniform vec3 uCP; uniform float uTmax;
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
layout(location = 2) out vec4 o2;
layout(location = 3) out vec4 o3;
vec3 octEnc(vec3 n) {
    n /= (abs(n.x) + abs(n.y) + abs(n.z));
    vec2 p = n.z >= 0.0 ? n.xy : (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    uvec2 q = uvec2(round(clamp(p * 0.5 + 0.5, 0.0, 1.0) * 4095.0));
    return vec3(float(q.x >> 4u), float(((q.x & 15u) << 4u) | (q.y >> 8u)), float(q.y & 255u)) / 255.0;
}
// cut-out leaves lose their alpha in the small mip levels (averaged below the cut-off)
// and far trees turned see-through: alpha grows with the mip level so coverage holds
float mipOf(vec2 uv) {
    vec2 sz = vec2(textureSize(tBase, 0));
    vec2 dx = dFdx(uv * sz); vec2 dy = dFdy(uv * sz);
    return max(0.0, 0.5 * log2(max(dot(dx, dx), dot(dy, dy))));
}
void main() {
    vec4 bc = uBase * texture(tBase, vUv);
    float am = bc.a * (1.0 + mipOf(vUv) * 0.25);
    if (uFlags.x >= 0.0 && am < uFlags.x) { discard; }
    vec3 N = normalize(vN);
    vec3 V = normalize(uCP - vW);
    if (dot(N, V) < 0.0) { N = -N; }
    if (uFlags.y > 0.5) {
        vec3 dp1 = dFdx(vW); vec3 dp2 = dFdy(vW);
        vec2 du1 = dFdx(vUv); vec2 du2 = dFdy(vUv);
        vec3 dp2p = cross(dp2, N); vec3 dp1p = cross(N, dp1);
        float det = dot(dp1, dp2p);
        vec3 T = dp2p * du1.x + dp1p * du2.x;
        vec3 B = dp2p * du1.y + dp1p * du2.y;
        float s = (det >= 0.0 ? 1.0 : -1.0) * inversesqrt(max(max(dot(T, T), dot(B, B)), 1e-20));
        vec3 tn = texture(tNrm, vUv).xyz * 2.0 - 1.0;
        // glTF UVs start top-left: the map's +Y is -v
        tn.xy *= vec2(uPbr.z, -uPbr.z);
        vec3 Np = normalize(T * s * tn.x + B * s * tn.y + N * tn.z);
        if (dot(Np, Np) > 0.5) { N = Np; }
    }
    vec3 mr = texture(tMR, vUv).rgb;
    float rough = clamp(uPbr.y * mr.g, 0.03, 1.0);
    float metal = clamp(uPbr.x * mr.b, 0.0, 1.0);
    float ao = mix(1.0, texture(tOcc, vUv).r, uPbr.w);
    vec3 emi = uEmi * texture(tEmi, vUv).rgb;
    vec3 alb = clamp(bc.rgb * uTint, 0.0, 1.0);
    float d = clamp(vZ / uTmax, 0.0, 0.999);
    vec3 enc = fract(d * vec3(1.0, 255.0, 65025.0));
    enc -= enc.yzz * vec3(1.0 / 255.0, 1.0 / 255.0, 0.0);
    o0 = vec4(enc, 1.0);
    o1 = vec4(sqrt(alb), rough);
    o2 = vec4(octEnc(N), ao);
    o3 = vec4(emi / (1.0 + emi), metal);
}
"""
        private const val SHADOW_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 2) in vec2 aUv;
layout(location = 3) in vec4 aM0;
layout(location = 4) in vec4 aM1;
layout(location = 5) in vec4 aM2;
layout(location = 6) in vec4 aM3;
uniform mat4 uVP;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = uVP * (mat4(aM0, aM1, aM2, aM3) * vec4(aPos, 1.0));
}
"""
        private const val SHADOW_FS = """#version 300 es
precision mediump float;
in vec2 vUv;
uniform sampler2D tBase; uniform vec4 uBase; uniform float uCut;
out vec4 o;
float mipOf(vec2 uv) {
    vec2 sz = vec2(textureSize(tBase, 0));
    vec2 dx = dFdx(uv * sz); vec2 dy = dFdy(uv * sz);
    return max(0.0, 0.5 * log2(max(dot(dx, dx), dot(dy, dy))));
}
void main() {
    float a = uBase.a * texture(tBase, vUv).a * (1.0 + mipOf(vUv) * 0.25);
    if (uCut >= 0.0 && a < uCut) { discard; }
    o = vec4(1.0);
}
"""
    }
}
