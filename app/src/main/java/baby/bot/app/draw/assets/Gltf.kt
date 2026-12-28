package baby.bot.draw.assets

import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.LenientJson
import baby.bot.draw.core.arr
import baby.bot.draw.core.bool
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import baby.bot.draw.math.Mat4
import baby.bot.draw.math.Quat
import baby.bot.draw.math.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================
// glTF 2.0 loader (.gltf + .bin + images, or binary .glb).
// The whole scene graph is flattened: every primitive is baked into
// world space of the model (node transforms applied, skinned meshes put
// in their rest pose), so the renderer just draws triangle lists.
// Big models (scanned trees: millions of triangles, hundreds of MB):
// the source buffers are memory-mapped files and the baked geometry is
// streamed straight into a .geo file next to them (32-byte vertices +
// uint32 indices), which the GPU upload maps again. Nothing big ever sits
// on the Java heap, and a model used before skips the bake entirely.
// Supported: triangles/strips/fans, indexed or not, float or normalised
// integer attributes, PBR metallic-roughness materials with base colour,
// metallic-roughness, normal, occlusion and emissive textures, alpha
// mask/blend (drawn as cut-outs), KHR_materials_emissive_strength.
// Not supported (ignored with a note): morph targets, sparse accessors,
// cameras, lights, animations (the model renders in its default pose).
// ============================================================

class MeshMaterial(
    val base: FloatArray,            // linear RGBA factor
    val metal: Float, val rough: Float,
    val emissive: FloatArray,        // linear RGB (strength applied)
    val alphaMode: Int,              // 0 opaque, 1 mask, 2 blend (drawn as mask)
    val cutoff: Float,
    val doubleSided: Boolean,
    val baseTex: Img?, val mrTex: Img?, val nrmTex: Img?, val occTex: Img?, val emiTex: Img?,
    val normalScale: Float, val occStrength: Float
)

// a primitive inside the model's .geo file: vertices (pos3 nrm3 uv2 floats) then uint32 indices
class MeshPrim(val vCount: Int, val iCount: Int, val vOff: Long, val iOff: Long, val mat: Int)

class MeshModel(val name: String, val prims: List<MeshPrim>, val mats: List<MeshMaterial>, val bmin: Vec3, val bmax: Vec3, val notes: List<String>, val geo: java.io.File) {
    val triangles: Long get() = prims.sumOf { it.iCount.toLong() / 3 }
    val vertices: Long get() = prims.sumOf { it.vCount.toLong() }
    val geoBytes: Long get() = geo.length()
    // levels of detail: [0] is this full mesh, the rest are simpler (MeshLod), built once
    @Volatile private var lodList: List<LodLevel>? = null
    fun lods(): List<LodLevel> = lodList ?: synchronized(this) {
        lodList ?: (try { MeshLod.build(this) } catch (e: Throwable) {
            AssetEnv.log("simplifying '$name' failed (${e.message?.take(80)}) - drawn at full detail")
            listOf(LodLevel(prims, geo, 0f))
        }).also { lodList = it }
    }
}

object Gltf {

    const val GEO_VERSION = "bdgeo2"

    fun isGlb(b: ByteBuffer) = b.limit() >= 12 && b.get(0) == 'g'.code.toByte() && b.get(1) == 'l'.code.toByte() && b.get(2) == 'T'.code.toByte() && b.get(3) == 'F'.code.toByte()

    fun le(b: ByteBuffer): ByteBuffer = b.duplicate().order(ByteOrder.LITTLE_ENDIAN)

    // a slice [off, off + len) of b, little endian
    private fun slice(b: ByteBuffer, off: Int, len: Int): ByteBuffer {
        val d = b.duplicate(); d.position(off); d.limit(off + len)
        return d.slice().order(ByteOrder.LITTLE_ENDIAN)
    }

    // test / small-file convenience
    fun load(name: String, main: ByteArray, fetch: (String) -> ByteArray, codec: ImageCodec?, geo: java.io.File, maxTex: Int = 1024, maxTris: Long = Long.MAX_VALUE): MeshModel =
        load(name, ByteBuffer.wrap(main), { ByteBuffer.wrap(fetch(it)) }, codec, geo, maxTex, maxTris)

    // fetch(uri) returns a file referenced relative to the .gltf (memory-mapped is best).
    // geo: where the baked geometry lives (reused when it is already there)
    fun load(name: String, main0: ByteBuffer, fetch: (String) -> ByteBuffer, codec: ImageCodec?, geo: java.io.File, maxTex: Int = 1024, maxTris: Long = Long.MAX_VALUE): MeshModel {
        val notes = ArrayList<String>()
        val main = le(main0)
        var json: String
        var glbBin: ByteBuffer? = null
        if (isGlb(main)) {
            val len = main.getInt(8)
            var off = 12
            json = ""
            while (off + 8 <= min(len, main.limit())) {
                val cl = main.getInt(off); val ct = main.getInt(off + 4)
                val start = off + 8
                if (start + cl > main.limit()) throw AssetException("glb chunk past end")
                if (ct == 0x4E4F534A) { val jb = ByteArray(cl); val d = main.duplicate(); d.position(start); d.get(jb); json = String(jb, Charsets.UTF_8) }
                else if (ct == 0x004E4942) glbBin = slice(main, start, cl)
                off = start + cl + ((4 - cl % 4) % 4)
            }
            if (json.isEmpty()) throw AssetException("glb has no JSON chunk")
        } else { val jb = ByteArray(main.limit()); main.duplicate().get(jb); json = String(jb, Charsets.UTF_8) }
        val root = LenientJson.parseAny(json, Diagnostics()) as? JV.Obj ?: throw AssetException("glTF JSON unreadable")
        if ((root["asset"].obj()?.get("version").str() ?: "2.0").startsWith("1")) throw AssetException("glTF 1.0 is not supported")

        fun list(k: String) = root[k].arr()?.list ?: emptyList()

        // ---- buffers / views / accessors (buffers only fetched when needed) ----
        val bufJ = list("buffers")
        val bufCache = HashMap<Int, ByteBuffer>()
        fun buffer(i: Int): ByteBuffer = bufCache.getOrPut(i) {
            val uri = bufJ.getOrNull(i)?.obj()?.get("uri").str()
            when {
                uri == null -> glbBin ?: throw AssetException("buffer $i has no data")
                uri.startsWith("data:") -> ByteBuffer.wrap(java.util.Base64.getDecoder().decode(uri.substringAfter("base64,"))).order(ByteOrder.LITTLE_ENDIAN)
                else -> le(fetch(java.net.URLDecoder.decode(uri, "UTF-8")))
            }
        }
        val views = list("bufferViews").map { it.obj() ?: JV.Obj() }
        val accs = list("accessors").map { it.obj() ?: JV.Obj() }

        fun ncomp(t: String?) = when (t) { "SCALAR" -> 1; "VEC2" -> 2; "VEC3" -> 3; "VEC4" -> 4; "MAT2" -> 4; "MAT3" -> 9; "MAT4" -> 16; else -> 1 }
        fun csize(ct: Int) = when (ct) { 5120, 5121 -> 1; 5122, 5123 -> 2; else -> 4 }

        // random access to one accessor, straight from the (mapped) buffer
        class Acc(val ai: Int) : IdxSource {
            val a = accs.getOrNull(ai) ?: throw AssetException("accessor $ai missing")
            val n = ncomp(a["type"].str()); val count = a["count"].num()?.toInt() ?: 0
            val ct = a["componentType"].num()?.toInt() ?: 5126
            val norm = a["normalized"].bool() ?: false
            val vi = a["bufferView"].num()?.toInt()
            val buf: ByteBuffer? = vi?.let { buffer(views[it]["buffer"].num()?.toInt() ?: 0) }
            val base = (vi?.let { views[it]["byteOffset"].num()?.toInt() } ?: 0) + (a["byteOffset"].num()?.toInt() ?: 0)
            val stride = vi?.let { views[it]["byteStride"].num()?.toInt()?.takeIf { s -> s > 0 } } ?: (n * csize(ct))
            init {
                if (a["sparse"] != null && notes.none { it.startsWith("sparse") }) notes.add("sparse accessors ignored")
                if (buf != null && count > 0 && base.toLong() + (count - 1).toLong() * stride + n * csize(ct) > buf.limit()) throw AssetException("accessor $ai reads past its buffer")
            }
            fun f(i: Int, c: Int): Float {
                val b = buf ?: return 0f
                val p = base + i * stride + c * csize(ct)
                return when (ct) {
                    5126 -> b.getFloat(p)
                    5121 -> (b.get(p).toInt() and 0xFF).let { if (norm) it / 255f else it.toFloat() }
                    5120 -> b.get(p).toInt().let { if (norm) max(it / 127f, -1f) else it.toFloat() }
                    5123 -> (b.getShort(p).toInt() and 0xFFFF).let { if (norm) it / 65535f else it.toFloat() }
                    5122 -> b.getShort(p).toInt().let { if (norm) max(it / 32767f, -1f) else it.toFloat() }
                    5125 -> (b.getInt(p).toLong() and 0xFFFFFFFFL).toFloat()
                    else -> 0f
                }
            }
            override fun at(j: Int): Int = i(j)
            fun i(i: Int): Int {
                val b = buf ?: return i
                val p = base + i * stride
                return when (ct) { 5121 -> b.get(p).toInt() and 0xFF; 5123 -> b.getShort(p).toInt() and 0xFFFF; else -> b.getInt(p) }
            }
        }
        fun readFloat(ai: Int): Pair<FloatArray, Int> {
            val ac = Acc(ai)
            return FloatArray(ac.count * ac.n) { k -> ac.f(k / ac.n, k % ac.n) } to ac.n
        }

        // ---- images / textures / materials ---------------------------------
        val imgCache = HashMap<Int, Img?>()
        val images = list("images").map { it.obj() ?: JV.Obj() }
        fun image(ii: Int): Img? = imgCache.getOrPut(ii) {
            if (codec == null) return@getOrPut null
            val im = images.getOrNull(ii) ?: return@getOrPut null
            try {
                val bytes = im["uri"].str()?.let { u ->
                    if (u.startsWith("data:")) java.util.Base64.getDecoder().decode(u.substringAfter("base64,"))
                    else fetch(java.net.URLDecoder.decode(u, "UTF-8")).let { bb -> val d = bb.duplicate(); d.position(0); ByteArray(d.remaining()).also { d.get(it) } }
                } ?: im["bufferView"].num()?.toInt()?.let { vi ->
                    val v = views[vi]; val buf = buffer(v["buffer"].num()?.toInt() ?: 0)
                    val o = v["byteOffset"].num()?.toInt() ?: 0; val l = v["byteLength"].num()?.toInt() ?: 0
                    val d = buf.duplicate(); d.position(o); ByteArray(min(l, buf.limit() - o)).also { d.get(it) }
                } ?: return@getOrPut null
                codec.decode(bytes, maxTex).also { if (it == null) notes.add("image $ii could not be decoded") }
            } catch (e: Exception) { notes.add("image $ii: ${e.message?.take(60)}"); null }
        }
        val textures = list("textures").map { it.obj() ?: JV.Obj() }
        fun tex(ref: JV?): Img? {
            val ti = ref.obj()?.get("index").num()?.toInt() ?: return null
            val t = textures.getOrNull(ti) ?: return null
            val src = t["source"].num()?.toInt()
                ?: t["extensions"].obj()?.map?.values?.firstNotNullOfOrNull { it.obj()?.get("source").num()?.toInt() }
                ?: return null
            return image(src)
        }
        val mats = list("materials").map { mj ->
            val m = mj.obj() ?: JV.Obj()
            val pbr = m["pbrMetallicRoughness"].obj() ?: JV.Obj()
            val bc = pbr["baseColorFactor"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size >= 3 } ?: listOf(1f, 1f, 1f, 1f)
            val ef = m["emissiveFactor"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size >= 3 } ?: listOf(0f, 0f, 0f)
            val es = m["extensions"].obj()?.get("KHR_materials_emissive_strength").obj()?.get("emissiveStrength").num()?.toFloat() ?: 1f
            val baseImg = tex(pbr["baseColorTexture"])
            // a colour map that is named but didn't load: the factor alone is usually
            // white, which renders as a pale sky-blue patch - use a neutral earth tone
            val lost = pbr["baseColorTexture"] != null && baseImg == null
            if (lost) notes.add("material '${m["name"].str() ?: "?"}': colour texture missing - drawn plain")
            val bcf = if (lost) listOf(bc[0] * 0.30f, bc[1] * 0.26f, bc[2] * 0.21f, bc.getOrElse(3) { 1f }) else bc
            MeshMaterial(
                floatArrayOf(bcf[0], bcf[1], bcf[2], bcf.getOrElse(3) { 1f }),
                (pbr["metallicFactor"].num()?.toFloat() ?: 1f).coerceIn(0f, 1f),
                (pbr["roughnessFactor"].num()?.toFloat() ?: 1f).coerceIn(0f, 1f),
                floatArrayOf(ef[0] * es, ef[1] * es, ef[2] * es),
                when (m["alphaMode"].str()) { "MASK" -> 1; "BLEND" -> 2; else -> 0 },
                (m["alphaCutoff"].num()?.toFloat() ?: 0.5f),
                m["doubleSided"].bool() ?: false,
                baseImg, tex(pbr["metallicRoughnessTexture"]), tex(m["normalTexture"]),
                tex(m["occlusionTexture"]), tex(m["emissiveTexture"]),
                m["normalTexture"].obj()?.get("scale").num()?.toFloat() ?: 1f,
                m["occlusionTexture"].obj()?.get("strength").num()?.toFloat() ?: 1f
            )
        }.toMutableList()
        val defaultMat = mats.size
        mats.add(MeshMaterial(floatArrayOf(0.8f, 0.8f, 0.8f, 1f), 0f, 0.6f, floatArrayOf(0f, 0f, 0f), 0, 0.5f, true, null, null, null, null, null, 1f, 1f))

        // ---- baked geometry from an earlier load: no .bin needed --------------
        readGeoTable(geo, mats.size)?.let { t -> return MeshModel(name, t.first, mats, t.second, t.third, notes, geo) }

        // ---- node graph ------------------------------------------------------
        val nodes = list("nodes").map { it.obj() ?: JV.Obj() }
        fun localM(n: JV.Obj): Mat4 {
            n["matrix"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size == 16 }?.let { return Mat4(it.toFloatArray()) }
            val t = n["translation"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size >= 3 }?.let { Vec3(it[0], it[1], it[2]) } ?: Vec3.ZERO
            val r = n["rotation"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size >= 4 }?.let { Quat(it[0], it[1], it[2], it[3]).normalized() } ?: Quat.IDENTITY
            val s = n["scale"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size >= 3 }?.let { Vec3(it[0], it[1], it[2]) } ?: Vec3.ONE
            return Mat4.trs(t, r, s)
        }
        val global = arrayOfNulls<Mat4>(nodes.size)
        val hasParent = BooleanArray(nodes.size)
        nodes.forEach { n -> n["children"].arr()?.list?.forEach { c -> c.num()?.toInt()?.let { if (it in nodes.indices) hasParent[it] = true } } }
        val sceneIdx = root["scene"].num()?.toInt() ?: 0
        val roots = root["scenes"].arr()?.list?.getOrNull(sceneIdx)?.obj()?.get("nodes").arr()?.list?.mapNotNull { it.num()?.toInt() }
            ?: nodes.indices.filter { !hasParent[it] }
        val order = ArrayList<Int>()
        fun visit(i: Int, parent: Mat4, depth: Int) {
            if (i !in nodes.indices || depth > 64 || global[i] != null) return
            val g = parent * localM(nodes[i])
            global[i] = g
            order.add(i)
            nodes[i]["children"].arr()?.list?.forEach { c -> c.num()?.toInt()?.let { visit(it, g, depth + 1) } }
        }
        roots.forEach { visit(it, Mat4(), 0) }

        // skins: joint matrices at the default pose
        val skins = list("skins").map { sj ->
            val s = sj.obj() ?: JV.Obj()
            val joints = s["joints"].arr()?.list?.mapNotNull { it.num()?.toInt() } ?: emptyList()
            val ibm = s["inverseBindMatrices"].num()?.toInt()?.let { readFloat(it).first }
            joints.mapIndexed { k, j ->
                val g = (global.getOrNull(j) ?: Mat4())
                val inv = ibm?.takeIf { it.size >= (k + 1) * 16 }?.let { Mat4(it.copyOfRange(k * 16, k * 16 + 16)) } ?: Mat4()
                g * inv
            }
        }

        // ---- primitives -> streamed into the .geo file --------------------------
        val meshes = list("meshes").map { it.obj() ?: JV.Obj() }
        val prims = ArrayList<MeshPrim>()
        var tris = 0L
        var lo = Vec3.all(Float.MAX_VALUE); var hi = Vec3.all(-Float.MAX_VALUE)
        val tmp = java.io.File(geo.path + ".part")
        val w = GeoWriter(tmp)
        try {
            for (ni in order) {
                val node = nodes[ni]
                val mi = node["mesh"].num()?.toInt() ?: continue
                val mesh = meshes.getOrNull(mi) ?: continue
                val skin = node["skin"].num()?.toInt()?.let { skins.getOrNull(it) }
                val g = global[ni] ?: Mat4()
                val nm = normalMatrix(g)
                for (pj in mesh["primitives"].arr()?.list ?: emptyList()) {
                    val p = pj.obj() ?: continue
                    val mode = p["mode"].num()?.toInt() ?: 4
                    if (mode !in 4..6) { if (notes.none { it.startsWith("points/lines") }) notes.add("points/lines primitives skipped"); continue }
                    if (p["targets"] != null && notes.none { it.startsWith("morph") }) notes.add("morph targets ignored")
                    val attrs = p["attributes"].obj() ?: continue
                    val pa = Acc(attrs["POSITION"].num()?.toInt() ?: continue)
                    if (pa.n != 3) continue
                    val vc = pa.count
                    val na = attrs["NORMAL"].num()?.toInt()?.let { Acc(it) }?.takeIf { it.count == vc && it.n == 3 }
                    val ua = attrs["TEXCOORD_0"].num()?.toInt()?.let { Acc(it) }?.takeIf { it.count == vc && it.n == 2 }
                    val ia = p["indices"].num()?.toInt()?.let { Acc(it) }
                    val ic0 = ia?.count ?: vc
                    val ic = when (mode) { 5, 6 -> max(0, ic0 - 2) * 3; else -> ic0 / 3 * 3 }
                    tris += ic / 3
                    if (tris > maxTris) throw AssetException("model '$name' has over ${maxTris / 1000}k triangles - too heavy for the phone, pick a lighter one")
                    val ja = if (skin != null) attrs["JOINTS_0"].num()?.toInt()?.let { Acc(it) }?.takeIf { it.count == vc && it.n == 4 } else null
                    val wa = if (skin != null) attrs["WEIGHTS_0"].num()?.toInt()?.let { Acc(it) }?.takeIf { it.count == vc && it.n == 4 } else null
                    // no normals: smooth ones from the triangles (needs a temporary array)
                    val sn: FloatArray? = if (na == null) {
                        val pos = FloatArray(vc * 3) { k -> pa.f(k / 3, k % 3) }
                        val idx = IntArray(ic) { k -> triIndex(ia, mode, k, ic0) }
                        FloatArray(vc * 3).also { smoothNormals(pos, idx, it) }
                    } else null
                    val vOff = w.pos()
                    for (v in 0 until vc) {
                        val pv = Vec3(pa.f(v, 0), pa.f(v, 1), pa.f(v, 2))
                        val nv = if (na != null) Vec3(na.f(v, 0), na.f(v, 1), na.f(v, 2)) else Vec3(sn!![v * 3], sn[v * 3 + 1], sn[v * 3 + 2])
                        var wp: Vec3; var wn: Vec3
                        if (skin != null && ja != null && wa != null) {
                            var ap = Vec3.ZERO; var an = Vec3.ZERO; var ws = 0f
                            for (k in 0 until 4) {
                                val wgt = wa.f(v, k); if (wgt <= 0f) continue
                                val jm = skin.getOrNull(ja.f(v, k).toInt()) ?: continue
                                ap += jm.point(pv) * wgt; an += jm.dir(nv) * wgt; ws += wgt
                            }
                            if (ws > 1e-6f) { wp = ap / ws; wn = an.normalized() } else { wp = g.point(pv); wn = mul3(nm, nv).normalized() }
                        } else { wp = g.point(pv); wn = if (sn != null) nv else mul3(nm, nv).normalized() }
                        w.f(wp.x); w.f(wp.y); w.f(wp.z); w.f(wn.x); w.f(wn.y); w.f(wn.z)
                        w.f(ua?.f(v, 0) ?: 0f); w.f(ua?.f(v, 1) ?: 0f)
                        lo = lo.min(wp); hi = hi.max(wp)
                    }
                    val iOff = w.pos()
                    for (k in 0 until ic) {
                        val ix = triIndex(ia, mode, k, ic0)
                        if (ix < 0 || ix >= vc) throw AssetException("bad indices in model '$name'")
                        w.i(ix)
                    }
                    val mat = p["material"].num()?.toInt()?.takeIf { it in 0 until defaultMat } ?: defaultMat
                    prims.add(MeshPrim(vc, ic, vOff, iOff, mat))
                }
            }
            w.close()
        } catch (e: Throwable) { w.close(); tmp.delete(); throw e }
        if (prims.isEmpty()) { tmp.delete(); throw AssetException("model '$name' has no triangles") }
        geo.delete()
        if (!tmp.renameTo(geo)) { tmp.copyTo(geo, true); tmp.delete() }
        writeGeoTable(geo, prims, lo, hi, mats.size)
        return MeshModel(name, prims, mats, lo, hi, notes, geo)
    }

    // k-th index of the triangle list (strips and fans converted on the fly)
    private fun triIndex(ia: IdxSource?, mode: Int, k: Int, n: Int): Int {
        fun get(j: Int): Int = ia?.at(j) ?: j
        return when (mode) {
            5 -> { val t = k / 3; val c = k % 3; if (c == 2) get(t + 2) else if (t % 2 == 0) get(t + c) else get(t + 1 - c) }
            6 -> { val t = k / 3; val c = k % 3; if (c == 0) get(0) else get(t + c) }
            else -> get(k)
        }
    }
    interface IdxSource { fun at(j: Int): Int }

    // sequential little-endian writer through a 1 MB staging buffer
    internal class GeoWriter(f: java.io.File) {
        private val ch = java.io.FileOutputStream(f).channel
        private val b = ByteBuffer.allocateDirect(1 shl 20).order(ByteOrder.LITTLE_ENDIAN)
        private var written = 0L
        fun pos(): Long = written + b.position()
        private fun room(n: Int) { if (b.remaining() < n) flush() }
        fun f(v: Float) { room(4); b.putFloat(v) }
        fun i(v: Int) { room(4); b.putInt(v) }
        fun flush() { b.flip(); while (b.hasRemaining()) written += ch.write(b); b.clear() }
        fun close() { try { flush() } catch (_: Exception) {}; try { ch.close() } catch (_: Exception) {} }
    }

    private fun writeGeoTable(geo: java.io.File, prims: List<MeshPrim>, lo: Vec3, hi: Vec3, nMats: Int) {
        val sb = StringBuilder("$GEO_VERSION ${geo.length()} $nMats\n${lo.x} ${lo.y} ${lo.z} ${hi.x} ${hi.y} ${hi.z}\n")
        prims.forEach { sb.append("${it.vCount} ${it.iCount} ${it.vOff} ${it.iOff} ${it.mat}\n") }
        java.io.File(geo.path + ".txt").writeText(sb.toString())
    }

    private fun readGeoTable(geo: java.io.File, nMats: Int): Triple<List<MeshPrim>, Vec3, Vec3>? {
        val t = java.io.File(geo.path + ".txt")
        if (!geo.exists() || !t.exists()) return null
        return try {
            val lines = t.readLines()
            val h = lines[0].split(' ')
            if (h[0] != GEO_VERSION || h[1].toLong() != geo.length() || h[2].toInt() != nMats) return null
            val b = lines[1].split(' ').map { it.toFloat() }
            val prims = lines.drop(2).filter { it.isNotBlank() }.map { l -> val q = l.split(' '); MeshPrim(q[0].toInt(), q[1].toInt(), q[2].toLong(), q[3].toLong(), q[4].toInt()) }
            if (prims.isEmpty()) null else Triple(prims, Vec3(b[0], b[1], b[2]), Vec3(b[3], b[4], b[5]))
        } catch (_: Exception) { null }
    }

    private fun normalMatrix(m: Mat4): FloatArray {
        // inverse transpose of the upper 3x3 (column major in, row major 3x3 out)
        val a = m.m
        val c00 = a[5] * a[10] - a[9] * a[6]; val c01 = -(a[1] * a[10] - a[9] * a[2]); val c02 = a[1] * a[6] - a[5] * a[2]
        val c10 = -(a[4] * a[10] - a[8] * a[6]); val c11 = a[0] * a[10] - a[8] * a[2]; val c12 = -(a[0] * a[6] - a[4] * a[2])
        val c20 = a[4] * a[9] - a[8] * a[5]; val c21 = -(a[0] * a[9] - a[8] * a[1]); val c22 = a[0] * a[5] - a[4] * a[1]
        // cofactor matrix == det * inverse transpose; the scale does not matter (normalised later).
        // stored column major for mul3
        return floatArrayOf(c00, c10, c20, c01, c11, c21, c02, c12, c22)
    }

    private fun mul3(r: FloatArray, v: Vec3) = Vec3(r[0] * v.x + r[3] * v.y + r[6] * v.z, r[1] * v.x + r[4] * v.y + r[7] * v.z, r[2] * v.x + r[5] * v.y + r[8] * v.z)

    fun smoothNormals(pos: FloatArray, idx: IntArray, out: FloatArray) {
        java.util.Arrays.fill(out, 0f)
        var t = 0
        while (t + 2 < idx.size) {
            val a = idx[t]; val b = idx[t + 1]; val c = idx[t + 2]
            val ux = pos[b * 3] - pos[a * 3]; val uy = pos[b * 3 + 1] - pos[a * 3 + 1]; val uz = pos[b * 3 + 2] - pos[a * 3 + 2]
            val vx = pos[c * 3] - pos[a * 3]; val vy = pos[c * 3 + 1] - pos[a * 3 + 1]; val vz = pos[c * 3 + 2] - pos[a * 3 + 2]
            val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
            for (k in intArrayOf(a, b, c)) { out[k * 3] += nx; out[k * 3 + 1] += ny; out[k * 3 + 2] += nz }
            t += 3
        }
        for (v in 0 until out.size / 3) {
            val l = sqrt(out[v * 3] * out[v * 3] + out[v * 3 + 1] * out[v * 3 + 1] + out[v * 3 + 2] * out[v * 3 + 2])
            if (l > 1e-12f) { out[v * 3] /= l; out[v * 3 + 1] /= l; out[v * 3 + 2] /= l } else out[v * 3 + 1] = 1f
        }
    }
}
