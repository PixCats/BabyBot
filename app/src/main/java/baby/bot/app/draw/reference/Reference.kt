package baby.bot.draw.reference

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Reference pipeline, pure Kotlin on ARGB pixel arrays (no ML lib).
//   measure  silhouette + proportions as NUMBERS (works for models
//            without vision): bbox, aspect, top/bottom profiles,
//            wheels (Hough circles), symmetry, simplified outline
//   compare  our render vs the reference: IoU + where they differ
//   trace    the user's OWN photo -> posterised vector regions
// ============================================================

class Img(val w: Int, val h: Int, val px: IntArray) {
    fun r(i: Int) = (px[i] shr 16) and 0xFF
    fun g(i: Int) = (px[i] shr 8) and 0xFF
    fun b(i: Int) = px[i] and 0xFF
    fun a(i: Int) = (px[i] ushr 24) and 0xFF
}

class Silhouette(
    val mask: BooleanArray, val w: Int, val h: Int,
    val x0: Int, val y0: Int, val x1: Int, val y1: Int,
    val quality: Float, val qualityNote: String
) {
    val bw get() = (x1 - x0 + 1).coerceAtLeast(1)
    val bh get() = (y1 - y0 + 1).coerceAtLeast(1)
}

class Measurement(
    val sil: Silhouette,
    val aspect: Float,
    val top: FloatArray,        // silhouette top height (0 bottom .. 1 top of bbox) at N columns
    val bottom: FloatArray,
    val circles: List<FloatArray>, // cx, cy, r normalised to the bbox
    val centroid: FloatArray,
    val symmetry: Float,
    val outline: String,        // SVG path in a 0..100 box
    val fill: Float             // fraction of the bbox covered
) {
    fun report(label: String): String {
        val sb = StringBuilder()
        sb.append("$label: bbox ${sil.bw}x${sil.bh}px, aspect (w/h) ${f2(aspect)}, fill ${pct(fill)}, symmetry ${pct(symmetry)}, quality ${pct(sil.quality)}")
        if (sil.qualityNote.isNotEmpty()) sb.append(" (${sil.qualityNote})")
        sb.append("\ntop profile (0..1 height at 32 columns, left->right): ").append(top.joinToString(",") { f2(it) })
        sb.append("\nbottom profile: ").append(bottom.joinToString(",") { f2(it) })
        if (circles.isNotEmpty()) sb.append("\ncircles (wheels?) cx,cy,r of bbox: ").append(circles.joinToString("; ") { c -> "${f2(c[0])},${f2(c[1])},${f2(c[2])}" })
        sb.append("\ncentroid ${f2(centroid[0])},${f2(centroid[1])}")
        sb.append("\noutline (0..100 box): ").append(outline.take(900))
        // ready-made car profile for gen:"car" (x 0..1, y 0..1)
        val prof = carProfile()
        sb.append("\ncar profile (for gen car \"profile\"): ").append(prof)
        return sb.toString()
    }

    // side silhouette as [[x,y],...] for the car generator: top line then a flat underside
    fun carProfile(): String {
        val n = top.size
        val pts = ArrayList<String>()
        pts.add("[0,${f2(bottom[0].coerceAtMost(0.3f))}]")
        for (i in 0 until n step 2) pts.add("[${f2(i / (n - 1f))},${f2(top[i])}]")
        pts.add("[1,${f2(top[n - 1])}]")
        pts.add("[1,${f2(bottom[n - 1].coerceAtMost(0.3f))}]")
        return "[" + pts.joinToString(",") + "]"
    }

    companion object {
        fun f2(v: Float) = String.format(java.util.Locale.US, "%.2f", v)
        fun pct(v: Float) = "${(v * 100).roundToInt()}%"
    }
}

object Reference {

    const val COLUMNS = 32

    // ---- segmentation ---------------------------------------------------
    fun silhouette(img: Img): Silhouette {
        val w = img.w; val h = img.h; val n = w * h
        // 1. background colour from the border (mean + spread)
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var cnt = 0
        val border = ArrayList<Int>()
        for (x in 0 until w) { border.add(x); border.add((h - 1) * w + x) }
        for (y in 0 until h) { border.add(y * w); border.add(y * w + w - 1) }
        for (i in border) { sr += img.r(i); sg += img.g(i); sb += img.b(i); cnt++ }
        val mr = sr / cnt; val mg = sg / cnt; val mb = sb / cnt
        var varSum = 0.0
        for (i in border) { val d = sq(img.r(i) - mr) + sq(img.g(i) - mg) + sq(img.b(i) - mb); varSum += d }
        val spread = sqrt(varSum / cnt)
        val transparentBg = border.count { img.a(it) < 20 } > border.size * 0.8
        // 2. colour distance + edges
        val thr = (spread * 1.6 + 28).coerceIn(24.0, 110.0)
        val diff = BooleanArray(n)
        val lum = FloatArray(n) { (0.299f * img.r(it) + 0.587f * img.g(it) + 0.114f * img.b(it)) }
        for (i in 0 until n) {
            diff[i] = if (transparentBg) img.a(i) > 40
            else sqrt(sq(img.r(i) - mr) + sq(img.g(i) - mg) + sq(img.b(i) - mb)) > thr
        }
        if (!transparentBg) for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = -lum[i - w - 1] - 2 * lum[i - 1] - lum[i + w - 1] + lum[i - w + 1] + 2 * lum[i + 1] + lum[i + w + 1]
            val gy = -lum[i - w - 1] - 2 * lum[i - w] - lum[i - w + 1] + lum[i + w - 1] + 2 * lum[i + w] + lum[i + w + 1]
            if (hypot(gx, gy) > 160f) diff[i] = true
        }
        // 3. flood the background from the border through non-diff pixels
        val bg = BooleanArray(n)
        val stack = IntArray(n)
        var sp = 0
        for (i in border) if (!diff[i] && !bg[i]) { bg[i] = true; stack[sp++] = i }
        while (sp > 0) {
            val i = stack[--sp]; val x = i % w; val y = i / w
            if (x > 0) { val j = i - 1; if (!bg[j] && !diff[j]) { bg[j] = true; stack[sp++] = j } }
            if (x < w - 1) { val j = i + 1; if (!bg[j] && !diff[j]) { bg[j] = true; stack[sp++] = j } }
            if (y > 0) { val j = i - w; if (!bg[j] && !diff[j]) { bg[j] = true; stack[sp++] = j } }
            if (y < h - 1) { val j = i + w; if (!bg[j] && !diff[j]) { bg[j] = true; stack[sp++] = j } }
        }
        // 4. largest connected foreground component (holes are filled: they're not bg)
        val label = IntArray(n)
        var best = 0; var bestSize = 0; var lab = 0; var comps = 0
        for (s in 0 until n) {
            if (bg[s] || label[s] != 0) continue
            lab++; comps++
            var size = 0; sp = 0; stack[sp++] = s; label[s] = lab
            while (sp > 0) {
                val i = stack[--sp]; size++
                val x = i % w; val y = i / w
                if (x > 0) { val j = i - 1; if (!bg[j] && label[j] == 0) { label[j] = lab; stack[sp++] = j } }
                if (x < w - 1) { val j = i + 1; if (!bg[j] && label[j] == 0) { label[j] = lab; stack[sp++] = j } }
                if (y > 0) { val j = i - w; if (!bg[j] && label[j] == 0) { label[j] = lab; stack[sp++] = j } }
                if (y < h - 1) { val j = i + w; if (!bg[j] && label[j] == 0) { label[j] = lab; stack[sp++] = j } }
            }
            if (size > bestSize) { bestSize = size; best = lab }
        }
        val mask = BooleanArray(n) { label[it] == best && best != 0 }
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        for (y in 0 until h) for (x in 0 until w) if (mask[y * w + x]) { x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y) }
        if (x1 < 0) { x0 = 0; y0 = 0; x1 = 0; y1 = 0 }
        // quality: clean border, one dominant object, not touching everything
        val fgFrac = bestSize.toFloat() / n
        var q = 1f
        val notes = ArrayList<String>()
        if (spread > 40) { q -= 0.35f; notes.add("busy background") }
        if (fgFrac < 0.03f) { q -= 0.4f; notes.add("object very small") }
        if (fgFrac > 0.85f) { q -= 0.45f; notes.add("object fills the whole image / background not separable") }
        if (x0 == 0 || x1 == w - 1) { q -= 0.15f; notes.add("object cut at the image edge") }
        if (comps > 40) { q -= 0.15f; notes.add("many separate pieces") }
        if (q < 0.5f) notes.add("pick a cleaner picture: plain background, whole object, side view")
        return Silhouette(mask, w, h, x0, y0, x1, y1, q.coerceIn(0f, 1f), notes.joinToString(", "))
    }

    fun measure(img: Img): Measurement {
        val s = silhouette(img)
        val w = s.w
        val top = FloatArray(COLUMNS); val bot = FloatArray(COLUMNS)
        for (c in 0 until COLUMNS) {
            val x = s.x0 + ((c + 0.5f) / COLUMNS * s.bw).toInt().coerceIn(0, s.bw - 1)
            var ty = -1; var by = -1
            for (y in s.y0..s.y1) if (s.mask[y * w + x]) { if (ty < 0) ty = y; by = y }
            top[c] = if (ty < 0) 0f else (s.y1 - ty).toFloat() / s.bh
            bot[c] = if (by < 0) 0f else (s.y1 - by).toFloat() / s.bh
        }
        var cx = 0.0; var cy = 0.0; var area = 0
        for (y in s.y0..s.y1) for (x in s.x0..s.x1) if (s.mask[y * w + x]) { cx += x; cy += y; area++ }
        val cen = if (area > 0) floatArrayOf(((cx / area - s.x0) / s.bw).toFloat(), ((cy / area - s.y0) / s.bh).toFloat()) else floatArrayOf(0.5f, 0.5f)
        // left/right mirror agreement inside the bbox
        var same = 0; var tot = 0
        for (y in s.y0..s.y1) for (k in 0 until s.bw / 2) {
            val a = s.mask[y * w + s.x0 + k]; val b = s.mask[y * w + s.x1 - k]
            if (a || b) { tot++; if (a == b) same++ }
        }
        val sym = if (tot > 0) same.toFloat() / tot else 1f
        val outline = outline(s)
        val circles = wheels(img, s)
        return Measurement(s, s.bw.toFloat() / s.bh, top, bot, circles, cen, sym, outline, area.toFloat() / (s.bw * s.bh))
    }

    // Moore-neighbour contour + Ramer-Douglas-Peucker, as a path in a 0..100 box
    fun outline(s: Silhouette, epsFrac: Float = 0.012f): String {
        val pts = contour(s.mask, s.w, s.h) ?: return ""
        val simp = rdp(pts, hypot(s.bw.toFloat(), s.bh.toFloat()) * epsFrac)
        val sb = StringBuilder()
        simp.forEachIndexed { i, p ->
            val x = (p[0] - s.x0) / s.bw * 100f; val y = (p[1] - s.y0) / s.bh * 100f
            sb.append(if (i == 0) "M" else " L").append(x.roundToInt()).append(' ').append(y.roundToInt())
        }
        if (simp.isNotEmpty()) sb.append(" Z")
        return sb.toString()
    }

    fun contour(mask: BooleanArray, w: Int, h: Int): List<FloatArray>? {
        var start = -1
        for (i in mask.indices) if (mask[i]) { start = i; break }
        if (start < 0) return null
        fun at(x: Int, y: Int) = x in 0 until w && y in 0 until h && mask[y * w + x]
        val dx = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1); val dy = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
        val out = ArrayList<FloatArray>()
        var x = start % w; var y = start / w
        val sx = x; val sy = y
        var dir = 7
        var guard = 0
        do {
            out.add(floatArrayOf(x.toFloat(), y.toFloat()))
            var found = false
            for (k in 0 until 8) {
                val d = (dir + 6 + k) % 8
                val nx = x + dx[d]; val ny = y + dy[d]
                if (at(nx, ny)) { x = nx; y = ny; dir = d; found = true; break }
            }
            if (!found) break
            guard++
        } while ((x != sx || y != sy) && guard < w * h * 2)
        return out
    }

    fun rdp(p: List<FloatArray>, eps: Float): List<FloatArray> {
        if (p.size < 3) return p
        val keep = BooleanArray(p.size); keep[0] = true; keep[p.size - 1] = true
        val st = ArrayList<IntArray>(); st.add(intArrayOf(0, p.size - 1))
        while (st.isNotEmpty()) {
            val (a, b) = st.removeAt(st.size - 1).let { it[0] to it[1] }
            var md = 0f; var mi = -1
            val ax = p[a][0]; val ay = p[a][1]; val bx = p[b][0]; val by = p[b][1]
            val len = hypot(bx - ax, by - ay).coerceAtLeast(1e-6f)
            for (i in a + 1 until b) {
                val d = abs((by - ay) * p[i][0] - (bx - ax) * p[i][1] + bx * ay - by * ax) / len
                if (d > md) { md = d; mi = i }
            }
            if (md > eps && mi > 0) { keep[mi] = true; st.add(intArrayOf(a, mi)); st.add(intArrayOf(mi, b)) }
        }
        return p.filterIndexed { i, _ -> keep[i] }
    }

    // Hough circles on edges in the lower half of the silhouette (wheels)
    fun wheels(img: Img, s: Silhouette): List<FloatArray> {
        val w = s.w
        val rMin = max(3, (s.bw * 0.07f).toInt()); val rMax = max(rMin + 1, (s.bw * 0.16f).toInt())
        if (s.bw < 40 || s.bh < 20) return emptyList()
        val yStart = s.y0 + s.bh / 2
        val acc = HashMap<Long, Int>()
        val lum = { i: Int -> 0.299f * img.r(i) + 0.587f * img.g(i) + 0.114f * img.b(i) }
        val steps = 24
        for (y in yStart until s.y1) for (x in s.x0 + 1 until s.x1) {
            val i = y * w + x
            val e = abs(lum(i + 1) - lum(i - 1)) + abs(lum(min(i + w, img.px.size - 1)) - lum(i - w))
            if (e < 70f) continue
            var r = rMin
            while (r <= rMax) {
                for (k in 0 until steps) {
                    val a = k * 2 * PI / steps
                    val cx = (x - r * cos(a)).roundToInt(); val cy = (y - r * sin(a)).roundToInt()
                    if (cx < s.x0 || cx > s.x1 || cy < yStart - r || cy > s.y1) continue
                    val key = (cx.toLong() shl 40) or (cy.toLong() shl 20) or r.toLong()
                    acc[key] = (acc[key] ?: 0) + 1
                }
                r += max(1, (rMax - rMin) / 6)
            }
        }
        val sorted = acc.entries.sortedByDescending { it.value }
        val out = ArrayList<FloatArray>()
        for (e in sorted) {
            if (out.size >= 2) break
            val cx = (e.key shr 40).toInt(); val cy = ((e.key shr 20) and 0xFFFFF).toInt(); val r = (e.key and 0xFFFFF).toInt()
            if (e.value < steps * 0.45f) break
            if (out.any { abs(it[0] * s.bw + s.x0 - cx) < s.bw * 0.25f }) continue
            out.add(floatArrayOf((cx - s.x0).toFloat() / s.bw, (cy - s.y0).toFloat() / s.bh, r.toFloat() / s.bw))
        }
        return out.sortedBy { it[0] }
    }

    // ---- compare ------------------------------------------------------------
    fun compare(ours: Measurement, ref: Measurement): String {
        val n = 64
        fun grid(m: Measurement): BooleanArray {
            val s = m.sil
            return BooleanArray(n * n) { i ->
                val gx = i % n; val gy = i / n
                val x = s.x0 + ((gx + 0.5f) / n * s.bw).toInt().coerceIn(0, s.bw - 1)
                val y = s.y0 + ((gy + 0.5f) / n * s.bh).toInt().coerceIn(0, s.bh - 1)
                s.mask[y * s.w + x]
            }
        }
        val a = grid(ours); val b = grid(ref)
        var inter = 0; var uni = 0
        for (i in a.indices) { if (a[i] && b[i]) inter++; if (a[i] || b[i]) uni++ }
        val iou = if (uni > 0) inter.toFloat() / uni else 0f
        val sb = StringBuilder()
        sb.append("match ${Measurement.pct(iou)} (silhouette IoU after aligning boxes); aspect ours ${Measurement.f2(ours.aspect)} vs ref ${Measurement.f2(ref.aspect)}")
        if (abs(ours.aspect - ref.aspect) / ref.aspect > 0.06f) sb.append(if (ours.aspect > ref.aspect) " - ours is too long/low" else " - ours is too short/tall")
        // the biggest top-profile differences by 10% bands
        val diffs = ArrayList<Pair<Float, String>>()
        for (band in 0 until 10) {
            val c0 = band * COLUMNS / 10; val c1 = (band + 1) * COLUMNS / 10
            var d = 0f
            for (c in c0 until c1) d += ours.top[c] - ref.top[c]
            d /= (c1 - c0)
            if (abs(d) > 0.04f) diffs.add(abs(d) to "top ${Measurement.pct(abs(d))} too ${if (d > 0) "high" else "low"} at ${band * 10}-${band * 10 + 10}% length")
        }
        diffs.sortedByDescending { it.first }.take(4).forEach { sb.append("\n- ").append(it.second) }
        if (ours.circles.size == 2 && ref.circles.size == 2) {
            val wbO = ours.circles[1][0] - ours.circles[0][0]; val wbR = ref.circles[1][0] - ref.circles[0][0]
            if (abs(wbO - wbR) > 0.04f) sb.append("\n- wheelbase ${if (wbO > wbR) "too long" else "too short"} by ${Measurement.pct(abs(wbO - wbR))} of the length")
            val rO = ours.circles.map { it[2] }.average(); val rR = ref.circles.map { it[2] }.average()
            if (abs(rO - rR) > 0.01) sb.append("\n- wheels ${if (rO > rR) "too big" else "too small"}")
        }
        if (iou > 0.85f) sb.append("\nClose enough - stop adjusting.")
        return sb.toString()
    }

    // ---- trace (user's own photo -> vector regions) -----------------------------
    class Region(val color: Int, val path: String, val area: Int, val points: List<FloatArray> = emptyList())

    fun trace(img: Img, k: Int, minAreaFrac: Float = 0.0015f, seed: Long = 1): List<Region> {
        val n = img.w * img.h
        val kk = k.coerceIn(2, 16)
        // k-means in RGB (deterministic init along luminance)
        val cent = Array(kk) { FloatArray(3) }
        val order = (0 until n).sortedBy { 0.299f * img.r(it) + 0.587f * img.g(it) + 0.114f * img.b(it) }
        for (c in 0 until kk) { val i = order[((c + 0.5f) / kk * (n - 1)).toInt()]; cent[c][0] = img.r(i).toFloat(); cent[c][1] = img.g(i).toFloat(); cent[c][2] = img.b(i).toFloat() }
        val lab = IntArray(n)
        repeat(8) {
            val sum = Array(kk) { DoubleArray(4) }
            for (i in 0 until n) {
                var bi = 0; var bd = Float.MAX_VALUE
                for (c in 0 until kk) { val d = sq(img.r(i) - cent[c][0].toDouble()) + sq(img.g(i) - cent[c][1].toDouble()) + sq(img.b(i) - cent[c][2].toDouble()); if (d < bd) { bd = d.toFloat(); bi = c } }
                lab[i] = bi; sum[bi][0] += img.r(i).toDouble(); sum[bi][1] += img.g(i).toDouble(); sum[bi][2] += img.b(i).toDouble(); sum[bi][3] += 1.0
            }
            for (c in 0 until kk) if (sum[c][3] > 0) for (j in 0 until 3) cent[c][j] = (sum[c][j] / sum[c][3]).toFloat()
        }
        // majority filter to remove speckles
        val clean = lab.copyOf()
        for (y in 1 until img.h - 1) for (x in 1 until img.w - 1) {
            val i = y * img.w + x
            val cnt = IntArray(kk)
            for (oy in -1..1) for (ox in -1..1) cnt[lab[i + oy * img.w + ox]]++
            val m = cnt.indices.maxByOrNull { cnt[it] }!!
            if (cnt[m] >= 5) clean[i] = m
        }
        // connected regions per colour -> contours
        val seen = BooleanArray(n)
        val regions = ArrayList<Region>()
        val minArea = (n * minAreaFrac).toInt().coerceAtLeast(12)
        val stack = IntArray(n)
        for (s0 in 0 until n) {
            if (seen[s0]) continue
            val c = clean[s0]
            val mask = BooleanArray(n)
            var sp = 0; stack[sp++] = s0; seen[s0] = true
            var area = 0
            while (sp > 0) {
                val i = stack[--sp]; mask[i] = true; area++
                val x = i % img.w; val y = i / img.w
                if (x > 0 && !seen[i - 1] && clean[i - 1] == c) { seen[i - 1] = true; stack[sp++] = i - 1 }
                if (x < img.w - 1 && !seen[i + 1] && clean[i + 1] == c) { seen[i + 1] = true; stack[sp++] = i + 1 }
                if (y > 0 && !seen[i - img.w] && clean[i - img.w] == c) { seen[i - img.w] = true; stack[sp++] = i - img.w }
                if (y < img.h - 1 && !seen[i + img.w] && clean[i + img.w] == c) { seen[i + img.w] = true; stack[sp++] = i + img.w }
            }
            if (area < minArea) continue
            val pts = contour(mask, img.w, img.h) ?: continue
            val simp = rdp(pts, 1.2f)
            if (simp.size < 3) continue
            val col = (0xFF shl 24) or (cent[c][0].roundToInt().coerceIn(0, 255) shl 16) or (cent[c][1].roundToInt().coerceIn(0, 255) shl 8) or cent[c][2].roundToInt().coerceIn(0, 255)
            regions.add(Region(col, smoothPath(simp), area, simp))
            if (regions.size >= 400) break
        }
        // big regions first (painter's order)
        return regions.sortedByDescending { it.area }
    }

    // closed Catmull-Rom through the points -> cubic beziers
    fun smoothPath(p: List<FloatArray>): String {
        val n = p.size
        val sb = StringBuilder()
        fun f(v: Float) = String.format(java.util.Locale.US, "%.1f", v)
        sb.append("M${f(p[0][0])} ${f(p[0][1])}")
        for (i in 0 until n) {
            val p0 = p[(i - 1 + n) % n]; val p1 = p[i]; val p2 = p[(i + 1) % n]; val p3 = p[(i + 2) % n]
            val c1x = p1[0] + (p2[0] - p0[0]) / 6f; val c1y = p1[1] + (p2[1] - p0[1]) / 6f
            val c2x = p2[0] - (p3[0] - p1[0]) / 6f; val c2y = p2[1] - (p3[1] - p1[1]) / 6f
            sb.append(" C${f(c1x)} ${f(c1y)} ${f(c2x)} ${f(c2y)} ${f(p2[0])} ${f(p2[1])}")
        }
        sb.append(" Z")
        return sb.toString()
    }

    private fun sq(v: Double) = v * v
    private fun sq(v: Int) = (v * v).toDouble()
}
