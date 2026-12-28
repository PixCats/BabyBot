package baby.bot.draw.assets

import baby.bot.draw.math.Vec3
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================
// Levels of detail for heavy models (scanned trees: 7-17M triangles).
//
// Games draw a far tree with a few hundred triangles; a film scan draws
// every needle wherever it stands, so five pines used up a whole scene.
// Each model gets up to six simpler versions (gentle steps), baked once (at
// download or first use) into files next to its .geo, and every copy in a scene
// picks the finest version the scene's triangle budget allows - the near ones
// stay full (AssetCollector.fitLods). Each level also records how much of the
// crown's leaf cards it kept, so thinning foliage counts as an error: the old
// four steep levels made far pines see-through and saplings grey specks.
//
// Two simplifiers, both streaming over the memory-mapped geometry with
// their work tables outside the Java heap:
//   solid parts (trunks, branches, rocks): vertex clustering - vertices in
//     the same grid cell merge, triangles that collapse are dropped.
//   leaf cards (alpha cut-out materials made of many small islands): a
//     share of the cards is removed and the rest grow, so the crown keeps
//     its fullness instead of going bare.
// ============================================================

// keep: share of the full model's leaf cards still in this level (1 = no cards / all)
class LodLevel(val prims: List<MeshPrim>, val file: File, val cell: Float, val keep: Float = 1f) {
    val triangles: Long = prims.sumOf { it.iCount.toLong() / 3 }
    val bytes: Long = prims.sumOf { it.vCount * 32L + it.iCount * 4L }
}

object MeshLod {

    const val VERSION = "bdlod3"
    // grid cell of each level as a share of the model's diagonal (25 m tree: 1.2, 2.4, 4.9, 10, 20, 52 cm)
    private val RATIOS = floatArrayOf(1f / 2048f, 1f / 1024f, 1f / 512f, 1f / 256f, 1f / 128f, 1f / 48f)
    // leaf cards kept per level (of the level before); the kept ones grow by 1/sqrt
    private const val CARD_KEEP = 0.7f
    // models below this are drawn as they are
    const val MIN_TRIS = 20_000L
    // islands with more triangles than this (on average) are solid geometry, not cards
    private const val CARD_MAX_TRIS = 48
    const val LEVELS = 6

    // file names of a model's LOD set (for the asset library: deleted with the model)
    fun fileNames(geoName: String): List<String> = listOf("$geoName.lod.txt") + (1..LEVELS).map { "$geoName.lod$it" }

    private fun le(b: ByteBuffer): ByteBuffer = b.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    private fun bytes(n: Long): ByteBuffer {
        if (n > Int.MAX_VALUE - 16) throw AssetException("model too big to simplify")
        return AssetEnv.pixelAlloc(max(8, n.toInt())).order(ByteOrder.nativeOrder())
    }
    private fun ints(n: Int): IntBuffer = bytes(n * 4L).asIntBuffer()
    private fun floats(n: Long): FloatBuffer = bytes(n * 4L).asFloatBuffer()

    // open-addressing hash map long -> int outside the Java heap (value 0 = empty slot)
    private class LongIntMap(expect: Int) {
        private var bits = run { var b = 12; while ((1 shl b) < expect * 2 && b < 26) b++; b }
        private var keys = bytes(8L shl bits).asLongBuffer()
        private var vals = ints(1 shl bits)
        var size = 0
        private fun slot(k: Long): Int = ((k * -7046029254386353131L) ushr (64 - bits)).toInt()
        // the value stored for k, or `next` after storing it (values are >= 0)
        fun getOrPut(k: Long, next: Int): Int {
            val mask = (1 shl bits) - 1
            var s = slot(k)
            while (true) {
                val v = vals.get(s)
                if (v == 0) {
                    keys.put(s, k); vals.put(s, next + 1); size++
                    if (size * 2 > (1 shl bits) && bits < 28) grow()
                    return next
                }
                if (keys.get(s) == k) return v - 1
                s = (s + 1) and mask
            }
        }
        private fun grow() {
            val ok = keys; val ov = vals; val on = 1 shl bits
            bits++
            keys = bytes(8L shl bits).asLongBuffer(); vals = ints(1 shl bits)
            val mask = (1 shl bits) - 1
            for (i in 0 until on) {
                val v = ov.get(i); if (v == 0) continue
                val k = ok.get(i)
                var s = slot(k)
                while (vals.get(s) != 0) s = (s + 1) and mask
                keys.put(s, k); vals.put(s, v)
            }
        }
    }

    // surface area of a primitive (thin grass blades / twigs collapse under clustering:
    // their lost area is how the level picker sees it)
    private fun area(buf: ByteBuffer, p: MeshPrim): Double {
        val vb = p.vOff.toInt(); val ib = p.iOff.toInt()
        var a = 0.0
        var k = 0
        while (k + 2 < p.iCount) {
            val i0 = vb + buf.getInt(ib + k * 4) * 32; val i1 = vb + buf.getInt(ib + k * 4 + 4) * 32; val i2 = vb + buf.getInt(ib + k * 4 + 8) * 32
            val ux = buf.getFloat(i1) - buf.getFloat(i0); val uy = buf.getFloat(i1 + 4) - buf.getFloat(i0 + 4); val uz = buf.getFloat(i1 + 8) - buf.getFloat(i0 + 8)
            val vx = buf.getFloat(i2) - buf.getFloat(i0); val vy = buf.getFloat(i2 + 4) - buf.getFloat(i0 + 4); val vz = buf.getFloat(i2 + 8) - buf.getFloat(i0 + 8)
            val cx = uy * vz - uz * vy; val cy = uz * vx - ux * vz; val cz = ux * vy - uy * vx
            a += 0.5 * sqrt((cx * cx + cy * cy + cz * cz).toDouble())
            k += 3
        }
        return a
    }

    // ---- solid geometry: vertex clustering -------------------------------------
    private fun cluster(src: ByteBuffer, p: MeshPrim, cell: Float, lo: Vec3, w: Gltf.GeoWriter): MeshPrim? {
        val inv = 1f / cell
        val vb = p.vOff.toInt(); val ib = p.iOff.toInt()
        val remap = ints(p.vCount)
        val map = LongIntMap(min(p.vCount, 1 shl 20))
        var n = 0
        for (v in 0 until p.vCount) {
            val o = vb + v * 32
            val x = floor((src.getFloat(o) - lo.x) * inv).toLong().coerceIn(0L, 262143L)
            val y = floor((src.getFloat(o + 4) - lo.y) * inv).toLong().coerceIn(0L, 262143L)
            val z = floor((src.getFloat(o + 8) - lo.z) * inv).toLong().coerceIn(0L, 262143L)
            // vertices across a texture seam sit at one point with far-apart uv: kept apart,
            // or the texture would smear over the triangles next to the seam
            val u = floor(src.getFloat(o + 24) * 4f).toLong() and 31L
            val t = floor(src.getFloat(o + 28) * 4f).toLong() and 31L
            val key = x or (y shl 18) or (z shl 36) or (u shl 54) or (t shl 59)
            val id = map.getOrPut(key, n)
            if (id == n) n++
            remap.put(v, id)
        }
        if (n < 3) return null
        // per merged vertex: position sum 3, normal sum 3, uv of the first 2, count 1
        val acc = floats(n * 9L)
        for (v in 0 until p.vCount) {
            val o = vb + v * 32; val a = remap.get(v) * 9
            for (k in 0 until 6) acc.put(a + k, acc.get(a + k) + src.getFloat(o + k * 4))
            if (acc.get(a + 8) == 0f) { acc.put(a + 6, src.getFloat(o + 24)); acc.put(a + 7, src.getFloat(o + 28)) }
            acc.put(a + 8, acc.get(a + 8) + 1f)
        }
        val vOff = w.pos()
        for (i in 0 until n) {
            val a = i * 9; val c = 1f / acc.get(a + 8)
            w.f(acc.get(a) * c); w.f(acc.get(a + 1) * c); w.f(acc.get(a + 2) * c)
            val nx = acc.get(a + 3); val ny = acc.get(a + 4); val nz = acc.get(a + 5)
            val l = sqrt(nx * nx + ny * ny + nz * nz)
            if (l > 1e-12f) { w.f(nx / l); w.f(ny / l); w.f(nz / l) } else { w.f(0f); w.f(1f); w.f(0f) }
            w.f(acc.get(a + 6)); w.f(acc.get(a + 7))
        }
        // triangles: collapsed ones go, and so do copies of one already written
        // (many source triangles land on the same three merged vertices)
        val seen = if (n < (1 shl 21)) LongIntMap(min(p.iCount / 3, 1 shl 20)) else null
        val iOff = w.pos()
        var ic = 0
        var k = 0
        while (k + 2 < p.iCount) {
            var a = remap.get(src.getInt(ib + k * 4)); var b = remap.get(src.getInt(ib + k * 4 + 4)); var c = remap.get(src.getInt(ib + k * 4 + 8))
            k += 3
            if (a == b || b == c || a == c) continue
            if (seen != null) {
                // smallest index first, winding kept
                if (b < a && b < c) { val t = a; a = b; b = c; c = t } else if (c < a && c < b) { val t = c; c = b; b = a; a = t }
                val key = a.toLong() or (b.toLong() shl 21) or (c.toLong() shl 42)
                val before = seen.size
                seen.getOrPut(key, 0)
                if (seen.size == before) continue
            }
            w.i(a); w.i(b); w.i(c); ic += 3
        }
        if (ic == 0) return null
        return MeshPrim(n, ic, vOff, iOff, p.mat)
    }

    // ---- leaf cards: drop a share, grow the rest ---------------------------------
    // null = this primitive isn't made of small cards (use clustering instead)
    private fun cards(src: ByteBuffer, p: MeshPrim, keep: Float, w: Gltf.GeoWriter): MeshPrim? {
        val vb = p.vOff.toInt(); val ib = p.iOff.toInt()
        val par = ints(p.vCount)
        for (v in 0 until p.vCount) par.put(v, v)
        fun find(x0: Int): Int {
            var x = x0
            while (true) { val q = par.get(x); if (q == x) return x; val g = par.get(q); par.put(x, g); x = g }
        }
        var k = 0
        while (k + 2 < p.iCount) {
            val a = find(src.getInt(ib + k * 4)); val b = find(src.getInt(ib + k * 4 + 4)); val c = find(src.getInt(ib + k * 4 + 8))
            if (a != b) par.put(max(a, b), min(a, b))
            val ab = min(a, b)
            if (c != ab) par.put(max(c, ab), min(c, ab))
            k += 3
        }
        // islands numbered in vertex order
        val comp = ints(p.vCount)
        var nc = 0
        for (v in 0 until p.vCount) if (find(v) == v) comp.put(v, nc++)
        if (nc == 0 || (p.iCount / 3) / nc > CARD_MAX_TRIS) return null
        val cen = floats(nc * 4L)
        for (v in 0 until p.vCount) {
            val c = comp.get(find(v)); if (find(v) != v) comp.put(v, c)
            val o = vb + v * 32
            for (j in 0 until 3) cen.put(c * 4 + j, cen.get(c * 4 + j) + src.getFloat(o + j * 4))
            cen.put(c * 4 + 3, cen.get(c * 4 + 3) + 1f)
        }
        // evenly spread choice of the islands that stay (golden-ratio sequence)
        fun stays(c: Int): Boolean { val f = c * 0.6180339887498949; return f - floor(f) < keep }
        val grow = 1f / sqrt(keep)
        val vOff = w.pos()
        var n = 0
        for (v in 0 until p.vCount) {
            val c = comp.get(v)
            if (!stays(c)) { par.put(v, -1); continue }
            par.put(v, n++)
            val o = vb + v * 32; val cnt = cen.get(c * 4 + 3)
            for (j in 0 until 3) { val m = cen.get(c * 4 + j) / cnt; w.f(m + (src.getFloat(o + j * 4) - m) * grow) }
            for (j in 3 until 8) w.f(src.getFloat(o + j * 4))
        }
        if (n < 3) return MeshPrim(0, 0, vOff, w.pos(), p.mat)
        val iOff = w.pos()
        var ic = 0
        k = 0
        while (k + 2 < p.iCount) {
            val a = par.get(src.getInt(ib + k * 4))
            if (a >= 0) { w.i(a); w.i(par.get(src.getInt(ib + k * 4 + 4))); w.i(par.get(src.getInt(ib + k * 4 + 8))); ic += 3 }
            k += 3
        }
        return MeshPrim(n, ic, vOff, iOff, p.mat)
    }

    // all levels of a model: [0] is the full mesh. Built once, then read from the table.
    fun build(m: MeshModel): List<LodLevel> {
        val full = LodLevel(m.prims, m.geo, 0f)
        if (m.triangles < MIN_TRIS) return listOf(full)
        val table = File(m.geo.path + ".lod.txt")
        read(m, table)?.let { return listOf(full) + it }
        val t0 = System.currentTimeMillis()
        val diag = (m.bmax - m.bmin).length().coerceAtLeast(1e-4f)
        val out = ArrayList<LodLevel>()
        var src = full
        var keepLeft = 1f
        var cum = 1f            // cards kept so far (of the full model)
        var anyCards = false
        // surface area of the full model, and of each level as written
        val area0 = try { val b0 = le(AssetStore.mapped(full.file)); full.prims.sumOf { area(b0, it) } } catch (_: Exception) { 0.0 }
        for ((li, ratio) in RATIOS.withIndex()) {
            val cell = diag * ratio
            val f = File(m.geo.path + ".lod${li + 1}")
            val w = Gltf.GeoWriter(f)
            val prims = ArrayList<MeshPrim>()
            // cards skipped at a level that was thrown away are caught up here
            keepLeft *= CARD_KEEP
            try {
                val buf = le(AssetStore.mapped(src.file))
                for (p in src.prims) {
                    if (p.iCount < 3) continue
                    val cq = if (m.mats[p.mat].alphaMode != 0) cards(buf, p, keepLeft, w) else null
                    if (cq != null) anyCards = true
                    val q = cq ?: cluster(buf, p, cell, m.bmin, w)
                    if (q != null && q.iCount >= 3) prims.add(q)
                }
                w.close()
            } catch (e: Throwable) { w.close(); f.delete(); throw e }
            // share of the surface still there (cards grow back to their area, so this is
            // mostly thin solid parts disappearing), combined with the cards kept
            val areaKeep = if (area0 > 0.0) try { val bl = le(AssetStore.mapped(f)); (prims.sumOf { area(bl, it) } / area0).toFloat().coerceIn(0f, 1f) } catch (_: Exception) { 1f } else 1f
            val lvl = LodLevel(prims, f, cell, min(if (anyCards) cum * keepLeft else 1f, areaKeep))
            // a level has to be clearly lighter than the one before, or it isn't worth a file
            if (prims.isEmpty() || lvl.triangles > src.triangles * 4 / 5) { f.delete(); continue }
            // a level that lost most of the model (grass blades gone) is no level at all
            if (areaKeep < 0.15f) { f.delete(); break }
            // nor one with almost nothing left (a grass clump went to "0k" and vanished)
            if (lvl.triangles < full.triangles / 50) { f.delete(); break }
            out.add(lvl); src = lvl; cum = if (anyCards) cum * keepLeft else 1f; keepLeft = 1f
            if (lvl.triangles < 1500) break
        }
        write(m, table, out)
        AssetEnv.log("simplified '${m.name}' (${m.triangles / 1000}k tris) -> ${out.joinToString(", ") { "${it.triangles / 1000}k" }.ifEmpty { "no lighter version" }} in ${"%.1f".format((System.currentTimeMillis() - t0) / 1000.0)} s")
        return listOf(full) + out
    }

    private fun write(m: MeshModel, table: File, levels: List<LodLevel>) {
        val sb = StringBuilder("$VERSION ${m.geo.length()} ${levels.size}\n")
        for (l in levels) {
            sb.append("L ${l.file.name} ${l.file.length()} ${l.cell} ${l.prims.size} ${l.keep}\n")
            l.prims.forEach { sb.append("${it.vCount} ${it.iCount} ${it.vOff} ${it.iOff} ${it.mat}\n") }
        }
        table.writeText(sb.toString())
    }

    private fun read(m: MeshModel, table: File): List<LodLevel>? {
        if (!table.exists()) return null
        return try {
            val lines = table.readLines().filter { it.isNotBlank() }
            val h = lines[0].split(' ')
            if (h[0] != VERSION || h[1].toLong() != m.geo.length()) return null
            val out = ArrayList<LodLevel>()
            var i = 1
            while (i < lines.size) {
                val q = lines[i].split(' ')
                if (q[0] != "L") return null
                val f = File(m.geo.parentFile, q[1])
                if (!f.exists() || f.length() != q[2].toLong()) return null
                val n = q[4].toInt()
                val prims = (1..n).map { j -> val s = lines[i + j].split(' '); MeshPrim(s[0].toInt(), s[1].toInt(), s[2].toLong(), s[3].toLong(), s[4].toInt()) }
                if (prims.any { it.mat !in m.mats.indices }) return null
                out.add(LodLevel(prims, f, q[3].toFloat(), q.getOrNull(5)?.toFloatOrNull() ?: 1f))
                i += n + 1
            }
            if (out.size != h[2].toInt()) null else out
        } catch (_: Exception) { null }
    }
}
