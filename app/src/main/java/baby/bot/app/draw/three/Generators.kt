package baby.bot.draw.three

import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.arr
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.math.Quat
import baby.bot.draw.math.Rng
import baby.bot.draw.math.Vec3
import baby.bot.draw.registry.Params
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
// Generators: named things (house, tree, car, figure...) expanded
// into SDF trees + materials + lights. All local: origin at the BASE
// centre, +Y up, FRONT facing +Z. Seeded variation, so the same seed
// always gives the same house.
// ============================================================

class LocalLight(val pos: Vec3, val color: Vec3, val power: Float, val radius: Float)

class GenOut(val sdf: Sdf, val lights: List<LocalLight> = emptyList(), val halfX: Float = 1f, val halfZ: Float = 1f, val height: Float = 1f)

class GenCtx(
    val mats: MaterialTable,
    val diag: Diagnostics,
    val snow: Float,
    val wet: Float,
    val lit: Float,
    val night: Boolean
) {
    fun m(name: String, snow: Float = 0f, lit: Float? = null, wet: Float = 0f): Int {
        val base = Materials3D.find(name) ?: Materials3D.find("paint")!!
        return mats.id(base.copy(snow = maxOf(base.snow, snow), lit = lit ?: base.lit, wet = maxOf(base.wet, wet)))
    }
    fun m(def: MatDef, snow: Float = 0f): Int = mats.id(def.copy(snow = maxOf(def.snow, snow)))
}

private fun box(w: Float, h: Float, d: Float, r: Float = 0f) = Sdf.Box(Vec3(w / 2, h / 2, d / 2), r)
private fun boxAt(x: Float, y: Float, z: Float, w: Float, h: Float, d: Float, mat: Int, r: Float = 0f): Sdf = box(w, h, d, r).at(x, y, z).mat(mat)
private fun cylZ(r: Float, len: Float, round: Float = 0f): Sdf = Sdf.CylinderY(r, len / 2, round).rot(Quat.axisAngle(Vec3(1f, 0f, 0f), 90f))
private fun cylX(r: Float, len: Float, round: Float = 0f): Sdf = Sdf.CylinderY(r, len / 2, round).rot(Quat.axisAngle(Vec3(0f, 0f, 1f), 90f))
private fun v(x: Float, y: Float, z: Float) = Vec3(x, y, z)
private fun pitchQ(deg: Float) = Quat.axisAngle(Vec3(1f, 0f, 0f), deg)
private fun rollQ(deg: Float) = Quat.axisAngle(Vec3(0f, 0f, 1f), deg)
private fun yawQ(deg: Float) = Quat.axisAngle(Vec3.UP, deg)
private fun tri(base: Float, h: Float) = listOf(floatArrayOf(-base / 2, 0f), floatArrayOf(base / 2, 0f), floatArrayOf(0f, h))
// prism with triangle profile in (z,y), ridge along X, base on y=0
private fun gablePrism(width: Float, depth: Float, rise: Float): Sdf = Sdf.Extrude(tri(depth, rise), width / 2).rot(yawQ(90f))

object Generators {

    val NAMES = listOf("house", "church", "tower", "wall", "fence", "bridge", "street", "tree", "rock", "lamp", "car", "figure", "building", "terrain", "water")

    fun build(name: String, p: Params, g: GenCtx, seed: Long, path: String): GenOut? = when (name) {
        "house" -> house(p, g, seed)
        "church" -> church(p, g, seed)
        "tower" -> tower(p, g, seed)
        "wall" -> wall(p, g)
        "fence" -> fence(p, g)
        "bridge" -> bridge(p, g)
        "tree" -> tree(p, g, seed)
        "rock" -> rock(p, g, seed)
        "lamp" -> lamp(p, g)
        "car" -> car(p, g, seed)
        "figure" -> figure(p, g, seed)
        "building" -> building(p, g, seed)
        else -> null
    }

    private fun snowOf(p: Params, g: GenCtx): Float = if (p.has("snow")) p.amount("snow", g.snow) else g.snow

    // =========================================================
    // HOUSE
    // =========================================================
    fun house(p: Params, g: GenCtx, seed: Long): GenOut {
        val r = Rng(seed * 31 + 7)
        val style = p.choice("style")
        val snow = snowOf(p, g)
        data class Sty(val floors: Int, val w: Float, val d: Float, val fh: Float, val wall: String, val roof: String, val roofMat: String, val win: Float, val pitch: Float)
        val sty = when (style) {
            "stone-cottage" -> Sty(1, 7f, 5.5f, 2.6f, "stone", "gable", "slate", 1.0f, 40f)
            "cabin" -> Sty(1, 6f, 5f, 2.6f, "wood", "gable", "shingles", 0.9f, 35f)
            "townhouse" -> Sty(3, 5.5f, 8f, 3.0f, "plaster", "gable", "slate", 1.4f, 50f)
            "modern" -> Sty(2, 9f, 7f, 3.0f, "plaster", "flat", "concrete", 1.8f, 0f)
            "farmhouse" -> Sty(2, 9f, 6.5f, 2.7f, "plaster", "gable", "roof-tiles", 1.1f, 38f)
            else -> Sty(2, 6.5f, 5.5f, 2.7f, "plaster", "gable", "roof-tiles", 1.1f, 45f)   // medieval-timber
        }
        val floors = p.numOr("floors", sty.floors.toFloat()).roundToInt().coerceIn(1, 6)
        val w = p.numOr("width", sty.w * r.range(0.9f, 1.12f)).coerceIn(3f, 30f)
        val d = p.numOr("depth", sty.d * r.range(0.92f, 1.08f)).coerceIn(3f, 30f)
        val fh = sty.fh
        val plinth = 0.35f
        val H = plinth + floors * fh
        var roofType = p.choice("roof").takeIf { p.has("roof") } ?: sty.roof
        var roofMatName = sty.roofMat
        when (roofType) {
            "thatch" -> { roofMatName = "thatch"; roofType = "gable-thatch" }
            "slate" -> { roofMatName = "slate"; roofType = "gable" }
            "tiles" -> { roofMatName = "roof-tiles"; roofType = "gable" }
            "shingles" -> { roofMatName = "shingles"; roofType = "gable" }
        }
        val pitch = p.numOr("pitch", if (roofType == "flat") 0f else sty.pitch).coerceIn(15f, 65f)

        val wallDef = p.sub("wallMaterial")?.let { Materials3D.parse(it, "wall", g.diag) }
            ?: p.colorOrNull("color")?.let { Materials3D.find(sty.wall)!!.copy(color = it) }
            ?: run {
                // plaster houses get seeded pastel variety
                val base = Materials3D.find(sty.wall)!!
                if (sty.wall == "plaster" && !p.has("color")) {
                    val pal = listOf("#e9dfc8", "#efe3c3", "#e6d2b5", "#dfe3d6", "#f1e6d6", "#e8cfc0", "#d9d2c0", "#efeae0")
                    base.copy(color = baby.bot.draw.core.Colors.parse(pal[(r.nextFloat() * pal.size).toInt().coerceIn(0, pal.size - 1)])!!)
                } else base
            }
        val wallM = g.m(wallDef, snow * 0.3f)
        val roofDef = p.colorOrNull("roofColor")?.let { Materials3D.find(roofMatName)!!.copy(color = it) } ?: Materials3D.find(roofMatName)!!
        val roofM = g.m(roofDef, snow)
        val stoneM = g.m("stone", snow * 0.5f)
        val timberM = g.m("timber", snow * 0.3f)
        val lit = if (p.has("lit")) p.amount("lit", g.lit) else g.lit
        val paneM = g.m("window-auto", 0f, lit)
        val woodM = g.m("wood")
        val parts = ArrayList<Sdf>()

        // foundation
        parts.add(boxAt(0f, plinth / 2, 0f, w + 0.14f, plinth, d + 0.14f, stoneM))

        // walls (medieval jetty: upper floors overhang front/back)
        val jetty = if (style == "medieval-timber") 0.22f else 0f
        val wallParts = ArrayList<Sdf>()
        if (style == "cabin") {
            val logR = 0.15f
            val n = ((H - plinth) / (logR * 1.85f)).toInt().coerceAtLeast(3)
            val logs = Sdf.Repeat(Sdf.Capsule(v(-w / 2 - 0.25f, 0f, 0f), v(w / 2 + 0.25f, 0f, 0f), logR), v(0f, logR * 1.85f, 0f), 1, n, 1)
            val logsZ = Sdf.Repeat(Sdf.Capsule(v(0f, 0f, -d / 2 - 0.25f), v(0f, 0f, d / 2 + 0.25f), logR), v(0f, logR * 1.85f, 0f), 1, n, 1)
            val y0 = plinth + logR + (n - 1) * logR * 1.85f / 2
            wallParts.add(Sdf.Mirror(logs.at(0f, y0, d / 2 - logR), 2))
            wallParts.add(Sdf.Mirror(logsZ.at(w / 2 - logR, y0 + logR * 0.92f, 0f), 0))
            wallParts.add(box(w - 0.2f, H - plinth, d - 0.2f).at(0f, plinth + (H - plinth) / 2, 0f))
        } else {
            for (f in 0 until floors) {
                val jz = if (f > 0) jetty * f else 0f
                wallParts.add(box(w + jz * 0.5f, fh, d + jz * 2).at(0f, plinth + fh * f + fh / 2, 0f))
            }
        }
        var walls: Sdf = Sdf.Mat(unionOf(wallParts), wallM)

        // ---- openings ----
        val winW = if (style == "modern") 1.8f else if (style == "townhouse") 0.95f else 0.85f
        val winH = sty.win
        val nWin = p.numOr("windows", floor((w - 1.2f) / (winW + 0.9f)).coerceIn(1f, 8f)).roundToInt().coerceIn(1, 10)
        val spacing = (w - 0.6f) / nWin
        val sill = if (style == "modern") 0.5f else 0.9f
        val doorW = if (style == "modern") 1.4f else 1.0f
        val doorH = 2.1f
        val doorX = if (nWin % 2 == 1 && nWin > 1) spacing / 2 else 0f
        val cutters = ArrayList<Sdf>()
        val panes = ArrayList<Sdf>()
        val sills = ArrayList<Sdf>()
        for (f in 0 until floors) {
            val jz = if (f > 0) jetty * f else 0f
            val zf = d / 2 + jz
            val yc = plinth + f * fh + sill + winH / 2
            for (i in 0 until nWin) {
                val x = (i - (nWin - 1) / 2f) * spacing
                for (side in listOf(1f, -1f)) {
                    if (f == 0 && side > 0f && kotlin.math.abs(x - doorX) < (winW + doorW) / 2 + 0.15f) continue
                    cutters.add(box(winW, winH, 0.5f).at(x, yc, side * zf))
                    panes.add(box(winW + 0.02f, winH + 0.02f, 0.05f).at(x, yc, side * (zf - 0.16f)))
                    if (style != "modern") sills.add(box(winW + 0.16f, 0.07f, 0.14f).at(x, yc - winH / 2 - 0.035f, side * (zf + 0.04f)))
                }
            }
            // gable-side windows
            if (d > 4.5f && style != "cabin") for (side in listOf(1f, -1f)) {
                cutters.add(box(0.5f, winH, winW).at(side * (w / 2 + jz * 0.25f), yc, 0f))
                panes.add(box(0.05f, winH + 0.02f, winW + 0.02f).at(side * (w / 2 + jz * 0.25f - 0.16f), yc, 0f))
            }
        }
        // door
        val doorCut = box(doorW, doorH, 0.6f).at(doorX, plinth + doorH / 2, d / 2)
        cutters.add(doorCut)
        walls = Sdf.Subtract(walls, unionOf(cutters))
        parts.add(walls)
        parts.add(Sdf.Mat(unionOf(panes), paneM))
        if (sills.isNotEmpty()) parts.add(Sdf.Mat(unionOf(sills), if (style == "medieval-timber" || style == "cabin") timberM else stoneM))
        parts.add(boxAt(doorX, plinth + doorH / 2, d / 2 - 0.14f, doorW + 0.02f, doorH + 0.02f, 0.06f, woodM))
        parts.add(boxAt(doorX, plinth * 0.5f, d / 2 + 0.3f, doorW + 0.6f, plinth, 0.6f, stoneM))   // step

        // ---- timber framing ----
        if (style == "medieval-timber") {
            val beams = ArrayList<Sdf>()
            for (f in 0..floors) {
                val jz = if (f > 0) jetty * min(f, floors - 1) else 0f
                val y = plinth + f * fh
                beams.add(Sdf.Mirror(box(w + 0.1f, 0.16f, 0.1f).at(0f, y, d / 2 + jz + 0.02f), 2))
                beams.add(Sdf.Mirror(box(0.1f, 0.16f, d + jz * 2 + 0.1f).at(w / 2 + 0.02f, y, 0f), 0))
            }
            for (f in 0 until floors) {
                val jz = if (f > 0) jetty * f else 0f
                val yc = plinth + f * fh + fh / 2
                // posts between windows and at the corners
                beams.add(Sdf.Mirror(Sdf.Repeat(box(0.13f, fh, 0.1f), v(spacing, 0f, 0f), nWin + 1, 1, 1).at(0f, yc, d / 2 + jz + 0.02f), 2))
                // braces at the ends of each floor
                val bl = sqrt(spacing * spacing * 0.25f + fh * fh) * 0.82f
                val ang = Math.toDegrees(atan2(fh.toDouble(), (spacing * 0.5f).toDouble())).toFloat()
                val xb = w / 2 - spacing * 0.25f
                beams.add(Sdf.Mirror(Sdf.Mirror(box(bl, 0.11f, 0.08f).rot(rollQ(ang)).at(xb, yc, d / 2 + jz + 0.02f), 0), 2))
            }
            parts.add(Sdf.Mat(unionOf(beams), timberM))
        }
        if (style == "townhouse") {
            // cornice + floor bands
            parts.add(boxAt(0f, H - 0.12f, 0f, w + 0.3f, 0.24f, d + 0.3f, stoneM))
            for (f in 1 until floors) parts.add(boxAt(0f, plinth + f * fh, 0f, w + 0.08f, 0.12f, d + 0.08f, stoneM))
        }

        // ---- roof ----
        val topJ = jetty * (floors - 1)
        val dd = d + topJ * 2
        val ww = w + topJ * 0.5f
        val lights = ArrayList<LocalLight>()
        var roofTop = H
        when (roofType) {
            "flat" -> {
                parts.add(boxAt(0f, H + 0.12f, 0f, ww + 0.3f, 0.24f, dd + 0.3f, roofM))
                parts.add(Sdf.Mat(Sdf.Subtract(box(ww + 0.3f, 0.55f, dd + 0.3f), box(ww, 0.8f, dd)).at(0f, H + 0.4f, 0f), g.m(wallDef, snow)))
                roofTop = H + 0.7f
            }
            "hip" -> {
                val rise = (dd / 2) * tan(Math.toRadians(pitch.toDouble())).toFloat()
                val oh = 0.4f
                val a = gablePrism(ww + oh * 2 + 4f, dd + oh * 2, rise + oh * tan(Math.toRadians(pitch.toDouble())).toFloat())
                val b = Sdf.Extrude(tri(ww + oh * 2, rise + oh * tan(Math.toRadians(pitch.toDouble())).toFloat()), dd / 2 + oh)
                parts.add(Sdf.Mat(Sdf.Intersect(a, b).at(0f, H - oh * tan(Math.toRadians(pitch.toDouble())).toFloat(), 0f), roofM))
                roofTop = H + rise
            }
            else -> {
                // gable (ridge along X) with real slabs over a gable attic
                val thatch = roofType == "gable-thatch"
                val rise = (dd / 2) * tan(Math.toRadians(pitch.toDouble())).toFloat()
                parts.add(Sdf.Mat(gablePrism(ww, dd, rise).at(0f, H, 0f), if (style == "medieval-timber") wallM else wallM))
                val oh = if (thatch) 0.55f else 0.45f
                val th = if (thatch) 0.55f else 0.18f
                val ang = Math.toDegrees(atan((rise / (dd / 2)).toDouble())).toFloat()
                val run = dd / 2 + oh
                val slope = run / cos(Math.toRadians(ang.toDouble())).toFloat()
                val side = if (thatch) 0.35f else 0.3f
                val slabLocal: Sdf = if (thatch) Sdf.Displace(box(ww + side * 2, th, slope, 0.2f), 0.05f, 3f, seed.toFloat() % 97f) else box(ww + side * 2, th, slope)
                // centre of each slab: halfway down the slope, lifted by half the thickness along the normal
                val angR = Math.toRadians(ang.toDouble()).toFloat()
                val cz = run / 2
                val cy = H + rise - (run / 2) * tan(angR)
                val nzOff = sin(angR) * th / 2; val nyOff = cos(angR) * th / 2
                val front = slabLocal.rot(pitchQ(ang)).at(0f, cy + nyOff, cz + nzOff)
                val roofS = Sdf.Mirror(front, 2)
                parts.add(Sdf.Mat(roofS, roofM))
                // ridge
                parts.add(Sdf.Mat(cylX(if (thatch) 0.3f else 0.11f, ww + side * 2).at(0f, H + rise + th * 0.5f, 0f), roofM))
                roofTop = H + rise + th
                // chimney
                if (p.flag("chimney") || (!p.has("chimney") && r.nextFloat() < 0.7f)) {
                    val cx = (w / 2 - 0.9f) * (if (r.nextFloat() < 0.5f) 1f else -1f)
                    val chH = rise + 1.0f
                    val chM = g.m(if (style == "townhouse" || style == "farmhouse") "brick" else "stone", snow)
                    parts.add(boxAt(cx, H + chH / 2, -dd * 0.18f, 0.62f, chH, 0.62f, chM))
                    parts.add(boxAt(cx, H + chH + 0.06f, -dd * 0.18f, 0.78f, 0.12f, 0.78f, chM))
                }
            }
        }
        // door lamp at night
        if (g.night && (p.flag("porchLight") || !p.has("porchLight"))) {
            val lp = v(doorX + doorW / 2 + 0.35f, plinth + doorH + 0.15f, d / 2 + 0.18f)
            parts.add(boxAt(lp.x, lp.y, lp.z, 0.14f, 0.2f, 0.14f, g.m("lantern-glass")))
            lights.add(LocalLight(lp + v(0f, 0f, 0.25f), Vec3(1f, 0.62f, 0.3f), 2.5f, 0.06f))
        }
        return GenOut(unionOf(parts), lights, ww / 2 + 0.5f, dd / 2 + 0.6f, roofTop)
    }

    // =========================================================
    // CHURCH
    // =========================================================
    fun church(p: Params, g: GenCtx, seed: Long): GenOut {
        val snow = snowOf(p, g)
        val styleStone = p.choice("style") != "wood"
        val wallM = g.m(if (styleStone) "stone" else "planks", snow * 0.3f)
        val roofM = g.m("slate", snow)
        val lit = if (p.has("lit")) p.amount("lit", g.lit) else g.lit
        val winM = g.m("window-auto", 0f, maxOf(lit, if (g.night) 0.9f else 0f))
        val w = p.numOr("width", 8f).coerceIn(4f, 30f)
        val d = p.numOr("depth", 16f).coerceIn(6f, 60f)
        val hWall = p.numOr("height", 7f).coerceIn(3f, 30f)
        val towerH = p.numOr("towerHeight", hWall * 2.4f).coerceIn(hWall, 80f)
        val parts = ArrayList<Sdf>()
        // nave with arched windows along both sides
        val n = ((d - 4f) / 3f).toInt().coerceIn(2, 10)
        val archW = 1.1f; val archH = 3.2f
        val arch = unionOf(box(0.6f, archH - archW / 2, archW).at(0f, -archW / 4, 0f), cylX(archW / 2, 0.6f).at(0f, archH / 2 - archW / 2, 0f))
        val archRow = Sdf.Mirror(Sdf.Repeat(arch, v(0f, 0f, 3f), 1, 1, n).at(w / 2, hWall * 0.52f, -1f), 0)
        val nave = Sdf.Subtract(Sdf.Mat(box(w, hWall, d).at(0f, hWall / 2, 0f), wallM), archRow)
        parts.add(nave)
        parts.add(Sdf.Mat(Sdf.Mirror(Sdf.Repeat(box(0.05f, archH - archW / 2, archW), v(0f, 0f, 3f), 1, 1, n).at(w / 2 - 0.2f, hWall * 0.52f - archW / 4, -1f), 0), winM))
        // roof
        val rise = w * 0.55f
        parts.add(Sdf.Mat(gablePrism(d, w, rise).rot(yawQ(90f)).at(0f, hWall, 0f), wallM))
        val ang = Math.toDegrees(atan((rise / (w / 2)).toDouble())).toFloat()
        val run = w / 2 + 0.4f
        val slope = run / cos(Math.toRadians(ang.toDouble())).toFloat()
        val angR = Math.toRadians(ang.toDouble()).toFloat()
        val slab = box(d + 0.6f, 0.22f, slope).rot(pitchQ(ang)).at(0f, hWall + rise - (run / 2) * tan(angR) + cos(angR) * 0.11f, run / 2 + sin(angR) * 0.11f)
        parts.add(Sdf.Mat(Sdf.Mirror(slab, 2).rot(yawQ(90f)), roofM))
        // tower at the front (+Z)
        val tw = minOf(w * 0.5f, 4f)
        val tz = d / 2 + tw / 2 - 0.3f
        val belfry = Sdf.Mirror(Sdf.Mirror(unionOf(box(1f, 1.8f, 0.8f).at(0f, -0.4f, 0f), cylZ(0.5f, 0.8f).at(0f, 0.5f, 0f)).at(0f, 0f, tw / 2), 2).rot(yawQ(0f)), 0)
        val belfry2 = Sdf.Mirror(unionOf(box(0.8f, 1.8f, 1f).at(0f, -0.4f, 0f), cylX(0.5f, 0.8f).at(0f, 0.5f, 0f)).at(tw / 2, 0f, 0f), 0)
        val towerBody = Sdf.Subtract(Sdf.Mat(box(tw, towerH, tw).at(0f, towerH / 2, 0f), wallM), unionOf(belfry.at(0f, towerH - 1.6f, 0f), belfry2.at(0f, towerH - 1.6f, 0f)))
        val doorCut = unionOf(box(1.6f, 2.2f, 1f).at(0f, 1.1f, tw / 2), cylZ(0.8f, 1f).at(0f, 2.2f, tw / 2))
        parts.add(Sdf.Subtract(towerBody, doorCut).at(0f, 0f, tz))
        parts.add(boxAt(0f, 1.5f, tz + tw / 2 - 0.25f, 1.62f, 3f, 0.06f, g.m("wood")))
        // spire + cross
        val spireH = p.numOr("spire", tw * 2.2f).coerceIn(0f, 40f)
        if (spireH > 0f) {
            parts.add(Sdf.Mat(Sdf.Pyramid(spireH, tw / 2 + 0.25f).at(0f, towerH, tz), roofM))
            val gold = g.m("gold")
            parts.add(boxAt(0f, towerH + spireH + 0.5f, tz, 0.1f, 1.1f, 0.1f, gold))
            parts.add(boxAt(0f, towerH + spireH + 0.7f, tz, 0.6f, 0.1f, 0.1f, gold))
        }
        // clock
        if (p.flag("clock") || !p.has("clock")) {
            val cm = if (g.night) g.m(Materials3D.find("window-lit")!!.copy(color = baby.bot.draw.core.Colors.parse("#fff4d8")!!, emissiveStrength = 2f)) else g.m("ceramic")
            parts.add(Sdf.Mat(cylZ(tw * 0.28f, 0.1f).at(0f, towerH - 3.6f, tz + tw / 2 + 0.03f), cm))
            parts.add(Sdf.Mat(Sdf.Torus(tw * 0.28f, 0.06f).rot(pitchQ(90f)).at(0f, towerH - 3.6f, tz + tw / 2 + 0.06f), g.m("gold")))
        }
        val lights = if (g.night && lit > 0f) listOf(LocalLight(v(0f, 2.5f, tz + tw / 2 + 1.2f), Vec3(1f, 0.7f, 0.4f), 3f, 0.1f)) else emptyList()
        return GenOut(unionOf(parts), lights, w / 2 + 0.5f, d / 2 + tw + 0.5f, towerH + spireH)
    }

    // =========================================================
    // TOWER / WALL / FENCE / BRIDGE
    // =========================================================
    fun tower(p: Params, g: GenCtx, seed: Long): GenOut {
        val snow = snowOf(p, g)
        val m = g.m(Materials3D.find(p.text("material").ifEmpty { "stone" }) ?: Materials3D.find("stone")!!, snow * 0.4f)
        val h = p.numOr("height", 12f).coerceIn(2f, 120f)
        val rad = p.numOr("radius", 2.5f).coerceIn(0.5f, 30f)
        val round = p.choice("shape") != "square"
        val parts = ArrayList<Sdf>()
        val slit = box(0.25f, 1.1f, 2f)
        val slits = if (round) Sdf.Repeat(slit, v(0f, h / 4, 0f), 1, 3, 1).at(0f, h / 2, rad) else Sdf.Mirror(Sdf.Repeat(slit, v(0f, h / 4, 0f), 1, 3, 1).at(0f, h / 2, rad), 2)
        val body: Sdf = if (round) Sdf.CylinderY(rad, h / 2).at(0f, h / 2, 0f) else box(rad * 2, h, rad * 2).at(0f, h / 2, 0f)
        parts.add(Sdf.Subtract(Sdf.Mat(body, m), slits))
        if (p.choice("roof") == "battlements" || !round) {
            val mer = box(0.6f, 0.8f, 0.6f)
            val ring = if (round) Sdf.Subtract(Sdf.CylinderY(rad + 0.25f, 0.6f), Sdf.CylinderY(rad - 0.35f, 1f)).at(0f, h + 0.3f, 0f)
                       else Sdf.Subtract(box(rad * 2 + 0.5f, 1.2f, rad * 2 + 0.5f), box(rad * 2 - 0.7f, 2f, rad * 2 - 0.7f)).at(0f, h + 0.3f, 0f)
            val gaps = Sdf.Mirror(Sdf.Repeat(mer, v(1.2f, 0f, 0f), ((rad * 2) / 1.2f).toInt().coerceAtLeast(2), 1, 1).at(0.6f, h + 0.9f, rad), 2)
            val gaps2 = Sdf.Mirror(Sdf.Repeat(mer, v(0f, 0f, 1.2f), 1, 1, ((rad * 2) / 1.2f).toInt().coerceAtLeast(2)).at(rad, h + 0.9f, 0.6f), 0)
            parts.add(Sdf.Subtract(Sdf.Mat(ring, m), unionOf(gaps, gaps2)))
        } else {
            parts.add(Sdf.Mat(Sdf.ConeY(rad + 0.5f, 0.05f, rad * 0.9f).at(0f, h + rad * 0.9f, 0f), g.m("slate", snow)))
        }
        return GenOut(unionOf(parts), emptyList(), rad + 0.6f, rad + 0.6f, h + rad * 2)
    }

    fun wall(p: Params, g: GenCtx): GenOut {
        val snow = snowOf(p, g)
        val m = g.m(Materials3D.find(p.text("material").ifEmpty { "stone" }) ?: Materials3D.find("stone")!!, snow * 0.5f)
        val len = p.numOr("length", 10f).coerceIn(0.5f, 300f)
        val h = p.numOr("height", 2f).coerceIn(0.2f, 40f)
        val t = p.numOr("thickness", 0.6f).coerceIn(0.05f, 10f)
        var s: Sdf = Sdf.Mat(box(len, h, t).at(0f, h / 2, 0f), m)
        if (p.flag("battlements")) {
            val n = (len / 1.2f).toInt().coerceIn(1, 200)
            s = unionOf(s, Sdf.Mat(Sdf.Repeat(box(0.6f, 0.6f, t), v(1.2f, 0f, 0f), n, 1, 1).at(0f, h + 0.3f, 0f), m))
        }
        return GenOut(s, emptyList(), len / 2, t / 2, h)
    }

    fun fence(p: Params, g: GenCtx): GenOut {
        val snow = snowOf(p, g)
        val m = g.m(Materials3D.find(p.text("material").ifEmpty { "wood" }) ?: Materials3D.find("wood")!!, snow * 0.4f)
        val len = p.numOr("length", 8f).coerceIn(0.5f, 300f)
        val h = p.numOr("height", 1.1f).coerceIn(0.2f, 5f)
        val picket = p.choice("style") == "picket"
        val parts = ArrayList<Sdf>()
        if (picket) {
            val n = (len / 0.16f).toInt().coerceIn(2, 2000)
            val pk = unionOf(box(0.09f, h - 0.1f, 0.03f).at(0f, (h - 0.1f) / 2, 0f), Sdf.Pyramid(0.1f, 0.045f).at(0f, h - 0.1f, 0f))
            parts.add(Sdf.Repeat(pk, v(len / n, 0f, 0f), n, 1, 1))
        } else {
            val n = (len / 1.6f).toInt().coerceIn(1, 400) + 1
            parts.add(Sdf.Repeat(box(0.1f, h, 0.1f).at(0f, h / 2, 0f), v(len / (n - 1), 0f, 0f), n, 1, 1))
        }
        parts.add(box(len, 0.08f, 0.05f).at(0f, h * 0.35f, -0.05f))
        parts.add(box(len, 0.08f, 0.05f).at(0f, h * 0.78f, -0.05f))
        return GenOut(Sdf.Mat(unionOf(parts), m), emptyList(), len / 2, 0.2f, h)
    }

    fun bridge(p: Params, g: GenCtx): GenOut {
        val snow = snowOf(p, g)
        val m = g.m(Materials3D.find(p.text("material").ifEmpty { "stone" }) ?: Materials3D.find("stone")!!, snow * 0.5f)
        val span = p.numOr("length", 12f).coerceIn(2f, 200f)
        val w = p.numOr("width", 3f).coerceIn(1f, 30f)
        val h = p.numOr("height", 3f).coerceIn(0.5f, 50f)
        val body = box(span, h + 0.6f, w).at(0f, (h + 0.6f) / 2 - 0.3f, 0f)
        val archR = span * 0.42f
        val arch = cylZ(archR, w + 1f).at(0f, h - archR * 1.05f - 0.3f + archR * 0.0f, 0f)
        val parts = ArrayList<Sdf>()
        parts.add(Sdf.Subtract(Sdf.Mat(body, m), unionOf(arch, box(span * 0.84f, h, w + 1f).at(0f, -h / 2 + 0.1f, 0f))))
        parts.add(Sdf.Mat(Sdf.Mirror(box(span, 0.7f, 0.3f).at(0f, h + 0.35f + 0.3f, w / 2 - 0.15f), 2), m))
        return GenOut(unionOf(parts), emptyList(), span / 2, w / 2, h + 1f)
    }

    // =========================================================
    // TREES / ROCKS
    // =========================================================
    fun tree(p: Params, g: GenCtx, seed: Long): GenOut {
        val r = Rng(seed * 131 + 3)
        val species = p.choice("species")
        val snow = snowOf(p, g)
        val defH = when (species) { "pine" -> 8f; "birch" -> 9f; "palm" -> 8f; "dead" -> 6f; "bush" -> 1.3f; else -> 7f }
        val H = p.numOr("height", defH * r.range(0.82f, 1.18f)).coerceIn(0.3f, 60f)
        val s = H / defH
        val barkM = g.m(if (species == "birch") "birch-bark" else "bark", snow * 0.3f)
        val parts = ArrayList<Sdf>()
        var halfW = 1.5f * s
        when (species) {
            "pine" -> {
                val leafM = g.m("pine-needles", snow)
                parts.add(Sdf.Mat(Sdf.ConeY(0.2f * s, 0.05f * s, H * 0.48f).at(0f, H * 0.48f, 0f), barkM))
                val tiers = 5
                val foliage = ArrayList<Sdf>()
                for (i in 0 until tiers) {
                    val f = i / (tiers - 1f)
                    val rad = (1.75f - 1.25f * f) * s * r.range(0.9f, 1.1f)
                    val th = H * (0.34f - 0.1f * f)
                    val y = H * 0.16f + f * H * 0.66f
                    foliage.add(Sdf.ConeY(rad, 0.03f * s, th / 2).yaw(r.nextFloat() * 360f).at(0f, y + th / 2, 0f))
                }
                parts.add(Sdf.Mat(Sdf.Displace(Sdf.Union(foliage, 0.12f * s), 0.09f * s, 2.8f / s, (seed % 89).toFloat()), leafM))
                halfW = 1.9f * s
            }
            "palm" -> {
                val leafM = g.m("palm-leaves", snow)
                val lean = r.range(-14f, 14f)
                var pos = Vec3.ZERO
                val segs = 5
                for (i in 0 until segs) {
                    val a = Math.toRadians((lean * (i + 1) / segs).toDouble())
                    val nxt = pos + v(sin(a).toFloat() * H / segs, cos(a).toFloat() * H / segs, 0f)
                    parts.add(Sdf.Mat(Sdf.RoundCone(pos, nxt, 0.22f * s * (1f - i * 0.1f), 0.2f * s * (1f - (i + 1) * 0.1f)), barkM))
                    pos = nxt
                }
                val fronds = ArrayList<Sdf>()
                val nf = 8
                for (i in 0 until nf) {
                    val yaw = i * 360f / nf + r.range(-10f, 10f)
                    fronds.add(Sdf.Ellipsoid(v(0.32f * s, 0.05f * s, 1.9f * s)).at(0f, 0f, 1.6f * s).rot(pitchQ(r.range(18f, 35f))).rot(yawQ(yaw)))
                }
                parts.add(Sdf.Mat(Sdf.Union(fronds, 0.08f * s).at(pos), leafM))
                halfW = 3.4f * s
            }
            "dead" -> {
                parts.add(Sdf.Mat(Sdf.RoundCone(Vec3.ZERO, v(0f, H * 0.85f, 0f), 0.24f * s, 0.07f * s), barkM))
                repeat(6) { i ->
                    val y = H * r.range(0.35f, 0.8f)
                    val a = r.nextFloat() * 360f
                    val len = H * r.range(0.25f, 0.45f)
                    val up = r.range(25f, 60f)
                    val dir = yawQ(a).rotate(v(cos(Math.toRadians(up.toDouble())).toFloat(), sin(Math.toRadians(up.toDouble())).toFloat(), 0f))
                    parts.add(Sdf.Mat(Sdf.RoundCone(v(0f, y, 0f), v(0f, y, 0f) + dir * len, 0.08f * s, 0.02f * s), barkM))
                }
            }
            "bush" -> {
                val leafM = g.m("leaves", snow)
                val bl = ArrayList<Sdf>()
                repeat(5) { bl.add(Sdf.Sphere(r.range(0.45f, 0.7f) * s).at(r.range(-0.5f, 0.5f) * s, r.range(0.45f, 0.75f) * s, r.range(-0.5f, 0.5f) * s)) }
                parts.add(Sdf.Mat(Sdf.Displace(Sdf.Union(bl, 0.25f * s), 0.08f * s, 4f / s, (seed % 71).toFloat()), leafM))
                halfW = 1.2f * s
            }
            else -> { // oak, birch, autumn
                val leafM = g.m(if (species == "autumn") "autumn-leaves" else "leaves", snow)
                val trunkTop = if (species == "birch") H * 0.75f else H * 0.55f
                val tr = if (species == "birch") 0.14f else 0.3f
                parts.add(Sdf.Mat(Sdf.RoundCone(Vec3.ZERO, v(0f, trunkTop, 0f), tr * s, tr * 0.55f * s), barkM))
                val crownC = v(0f, if (species == "birch") H * 0.72f else H * 0.66f, 0f)
                val crownR = if (species == "birch") H * 0.2f else H * 0.33f
                val blobs = ArrayList<Sdf>()
                val nb = if (species == "birch") 5 else 7
                for (i in 0 until nb) {
                    val a = i * 2f * PI.toFloat() / nb + r.range(-0.3f, 0.3f)
                    val off = v(cos(a) * crownR * 0.55f, r.range(-0.25f, 0.35f) * crownR, sin(a) * crownR * 0.55f)
                    blobs.add(Sdf.Ellipsoid(v(crownR * 0.62f, crownR * 0.55f, crownR * 0.62f) * r.range(0.8f, 1.15f)).at(crownC + off))
                    // branch to the blob
                    if (species != "birch" && i % 2 == 0) parts.add(Sdf.Mat(Sdf.RoundCone(v(0f, trunkTop * 0.8f, 0f), crownC + off * 0.8f, 0.12f * s, 0.05f * s), barkM))
                }
                blobs.add(Sdf.Ellipsoid(v(crownR * 0.7f, crownR * 0.6f, crownR * 0.7f)).at(crownC + v(0f, crownR * 0.35f, 0f)))
                parts.add(Sdf.Mat(Sdf.Displace(Sdf.Union(blobs, crownR * 0.25f), crownR * 0.12f, 2.6f / crownR, (seed % 97).toFloat()), leafM))
                halfW = crownR * 1.3f
            }
        }
        return GenOut(unionOf(parts), emptyList(), halfW, halfW, H)
    }

    fun rock(p: Params, g: GenCtx, seed: Long): GenOut {
        val r = Rng(seed * 17 + 5)
        val size = p.numOr("size", 1.2f * r.range(0.7f, 1.4f)).coerceIn(0.05f, 50f)
        val snow = snowOf(p, g)
        val rough = p.numOr("roughness", 0.5f).coerceIn(0f, 1f)
        val m = p.obj["material"]?.takeIf { it != JV.Null }?.let { mj -> g.m(Materials3D.parse(mj, "rock.material", g.diag, "rock"), snow) } ?: g.m("rock", snow)
        val e = Sdf.Ellipsoid(v(size, size * r.range(0.5f, 0.75f), size * r.range(0.7f, 0.95f))).yaw(r.nextFloat() * 360f)
        val d1 = Sdf.Displace(e, size * 0.22f * (0.4f + rough), 1.4f / size, (seed % 61).toFloat())
        val d2 = Sdf.Displace(d1, size * 0.07f * (0.4f + rough), 4.5f / size, (seed % 53).toFloat() + 9f)
        return GenOut(Sdf.Mat(d2.at(0f, size * 0.3f, 0f), m), emptyList(), size * 1.3f, size * 1.3f, size)
    }

    // =========================================================
    // LAMPS
    // =========================================================
    fun lamp(p: Params, g: GenCtx): GenOut {
        val style = p.choice("style")
        val iron = g.m("iron", g.snow * 0.5f)
        val col = p.colorOrNull("color")
        val lightCol = Materials3D.linear(col ?: baby.bot.draw.core.Colors.parse("#ffb565")!!)
        val on = if (p.has("on")) p.flag("on") else true
        val power = p.numOr("power", when (style) { "street-light" -> 30f; "torch" -> 4f; "neon-sign" -> 8f; else -> 5f })
        val glass = g.m(Materials3D.find(if (style == "neon-sign") "neon" else "lantern-glass")!!.let { b ->
            val c2 = col ?: b.emissive
            b.copy(color = c2, emissive = c2, emissiveStrength = if (on) b.emissiveStrength else 0f)
        })
        val parts = ArrayList<Sdf>()
        val lights = ArrayList<LocalLight>()
        var h = 2f
        when (style) {
            "street-light" -> {
                h = p.numOr("height", 6f).coerceIn(2f, 20f)
                parts.add(Sdf.Mat(Sdf.ConeY(0.12f, 0.07f, h / 2).at(0f, h / 2, 0f), iron))
                parts.add(Sdf.Mat(Sdf.Capsule(v(0f, h, 0f), v(0f, h + 0.25f, 1.2f), 0.05f), iron))
                parts.add(Sdf.Mat(box(0.35f, 0.12f, 0.6f, 0.04f).at(0f, h + 0.2f, 1.35f), iron))
                parts.add(boxAt(0f, h + 0.12f, 1.35f, 0.28f, 0.04f, 0.5f, glass))
                if (on) lights.add(LocalLight(v(0f, h - 0.1f, 1.35f), lightCol, power, 0.15f))
            }
            "torch" -> {
                h = 1.6f
                parts.add(Sdf.Mat(Sdf.ConeY(0.04f, 0.06f, 0.8f).at(0f, 0.8f, 0f), g.m("wood")))
                parts.add(Sdf.Mat(Sdf.Ellipsoid(v(0.09f, 0.18f, 0.09f)).at(0f, 1.75f, 0f), glass))
                if (on) lights.add(LocalLight(v(0f, 1.8f, 0f), lightCol, power, 0.08f))
            }
            "neon-sign" -> {
                val w = p.numOr("width", 2f).coerceIn(0.2f, 20f); val hh = p.numOr("height", 0.6f).coerceIn(0.1f, 10f)
                val elev = p.numOr("elevation", 3f)
                parts.add(boxAt(0f, elev, 0f, w, hh, 0.08f, glass, 0.03f))
                parts.add(boxAt(0f, elev, -0.06f, w + 0.12f, hh + 0.12f, 0.04f, iron))
                if (on) lights.add(LocalLight(v(0f, elev, 0.5f), lightCol, power, 0.3f))
                h = elev + hh
            }
            else -> { // lantern-post
                h = p.numOr("height", 2.2f).coerceIn(0.8f, 6f)
                parts.add(Sdf.Mat(Sdf.CylinderY(0.12f, 0.12f).at(0f, 0.12f, 0f), iron))
                parts.add(Sdf.Mat(Sdf.CylinderY(0.045f, h / 2).at(0f, h / 2, 0f), iron))
                parts.add(boxAt(0f, h + 0.18f, 0f, 0.24f, 0.32f, 0.24f, glass))
                parts.add(Sdf.Mat(Sdf.Mirror(Sdf.Mirror(box(0.03f, 0.34f, 0.03f).at(0.12f, h + 0.18f, 0.12f), 0), 2), iron))
                parts.add(Sdf.Mat(Sdf.Pyramid(0.2f, 0.19f).at(0f, h + 0.34f, 0f), iron))
                if (on) lights.add(LocalLight(v(0f, h + 0.18f, 0f), lightCol, power, 0.08f))
            }
        }
        return GenOut(unionOf(parts), lights, 0.5f, 0.5f, h)
    }

    // =========================================================
    // CAR (extrude ∩ extrude ∩ extrude)
    // =========================================================
    // normalised profiles: x 0 = front bumper .. 1 = rear, y 0 = underside .. 1 = roof
    private val SIDE = mapOf(
        "saloon" to listOf(0f to 0.12f, 0f to 0.45f, 0.02f to 0.53f, 0.27f to 0.6f, 0.43f to 0.97f, 0.66f to 1f, 0.84f to 0.68f, 0.98f to 0.64f, 1f to 0.5f, 1f to 0.14f),
        "hatch" to listOf(0f to 0.12f, 0f to 0.45f, 0.02f to 0.53f, 0.24f to 0.6f, 0.42f to 0.98f, 0.82f to 1f, 0.97f to 0.86f, 1f to 0.55f, 1f to 0.14f),
        "suv" to listOf(0f to 0.16f, 0f to 0.5f, 0.02f to 0.6f, 0.22f to 0.66f, 0.36f to 0.98f, 0.9f to 1f, 0.99f to 0.9f, 1f to 0.55f, 1f to 0.16f),
        "coupe" to listOf(0f to 0.12f, 0f to 0.42f, 0.03f to 0.5f, 0.3f to 0.58f, 0.48f to 0.97f, 0.62f to 1f, 0.9f to 0.66f, 1f to 0.6f, 1f to 0.14f),
        "gt" to listOf(0f to 0.12f, 0f to 0.38f, 0.04f to 0.46f, 0.38f to 0.58f, 0.55f to 0.96f, 0.7f to 0.98f, 0.92f to 0.64f, 1f to 0.58f, 1f to 0.14f),
        "van" to listOf(0f to 0.14f, 0f to 0.5f, 0.03f to 0.62f, 0.15f to 0.7f, 0.25f to 0.99f, 0.98f to 1f, 1f to 0.96f, 1f to 0.14f),
        "pickup" to listOf(0f to 0.15f, 0f to 0.5f, 0.02f to 0.6f, 0.22f to 0.66f, 0.34f to 0.98f, 0.55f to 1f, 0.57f to 0.66f, 1f to 0.66f, 1f to 0.15f)
    )

    fun car(p: Params, g: GenCtx, seed: Long): GenOut {
        val body = p.choice("body")
        val L = p.numOr("length", when (body) { "van" -> 4.9f; "pickup" -> 5.3f; "suv" -> 4.6f; "hatch" -> 4.1f; "gt" -> 4.8f; else -> 4.6f })
        val W = p.numOr("width", if (body == "van" || body == "suv" || body == "pickup") 1.95f else 1.85f)
        val Hh = p.numOr("height", when (body) { "van" -> 1.95f; "suv" -> 1.7f; "pickup" -> 1.85f; "gt", "coupe" -> 1.3f; else -> 1.45f })
        val wheelR = p.numOr("wheel", if (body == "suv" || body == "pickup" || body == "van") 0.38f else 0.33f)
        val wb = p.numOr("wheelbase", L * 0.6f)
        val clearance = if (body == "suv" || body == "pickup") 0.22f else 0.13f
        val snow = snowOf(p, g)
        val paint = p.sub("paint")?.let { Materials3D.parse(it, "paint", g.diag) }
            ?: Materials3D.find("car-paint")!!.let { b -> p.colorOrNull("color")?.let { b.copy(color = it, color2 = it) } ?: b }
        val paintM = g.m(paint, snow)
        val glassM = g.m(Materials3D.find("window")!!.copy(rough = 0.03f, clearcoat = 0.8f))
        val tireM = g.m("tire"); val rimM = g.m("chrome")
        val lightsOn = p.flag("lights") || (!p.has("lights") && g.night)
        val headM = g.m(Materials3D.find("headlight")!!.copy(emissiveStrength = if (lightsOn) 8f else 0f))
        val tailM = g.m(Materials3D.find("taillight")!!.copy(emissiveStrength = if (lightsOn) 3f else 0.3f))
        val darkM = g.m(Materials3D.find("plastic")!!.copy(color = baby.bot.draw.core.Colors.parse("#141516")!!, rough = 0.5f))

        // side profile (XY, front at +X), from the registry or measured from a reference
        val sideN: List<Pair<Float, Float>> = p.obj["profile"].arr()?.list?.mapNotNull { e -> e.arr()?.list?.let { (it.getOrNull(0).num() ?: return@mapNotNull null).toFloat() to (it.getOrNull(1).num() ?: return@mapNotNull null).toFloat() } }
            ?.takeIf { it.size >= 4 } ?: SIDE[body] ?: SIDE["saloon"]!!
        val side = sideN.map { (x, y) -> floatArrayOf(L / 2 - x * L, clearance + y * (Hh - clearance)) }
        val sidePoly = if (signedArea(side) < 0) side.reversed() else side
        // plan: tapered nose and tail
        val plan = listOf(0f to 0.84f, 0.06f to 0.97f, 0.2f to 1f, 0.85f to 1f, 0.97f to 0.95f, 1f to 0.86f)
        val planPts = ArrayList<FloatArray>()
        for ((x, hw) in plan) planPts.add(floatArrayOf(L / 2 - x * L, hw * W / 2))
        for ((x, hw) in plan.reversed()) planPts.add(floatArrayOf(L / 2 - x * L, -hw * W / 2))
        // front view: tumblehome above the belt line
        val belt = clearance + (Hh - clearance) * (if (body == "van") 0.52f else 0.58f)
        val front = listOf(floatArrayOf(-W / 2, clearance), floatArrayOf(W / 2, clearance), floatArrayOf(W / 2, belt), floatArrayOf(W / 2 * 0.8f, Hh + 0.02f), floatArrayOf(-W / 2 * 0.8f, Hh + 0.02f), floatArrayOf(-W / 2, belt))

        val sideX = Sdf.Extrude(ensureCcw(sidePoly), W / 2 + 0.05f)
        val planX = Sdf.Extrude(ensureCcw(planPts), Hh).rot(pitchQ(90f)).at(0f, Hh / 2, 0f)
        val frontX = Sdf.Extrude(ensureCcw(front), L / 2 + 0.05f).rot(yawQ(90f))
        var shell: Sdf = Sdf.Intersect(Sdf.Intersect(sideX, planX, 0.06f), frontX, 0.05f)
        shell = Sdf.Round(shell, 0.02f)
        // wheel arches
        val fx = L / 2 - (L - wb) / 2 + (if (body == "van") -0.1f else 0f)
        val rx = fx - wb
        val arch = cylZ(wheelR + 0.07f, W + 0.4f)
        shell = Sdf.Subtract(shell, unionOf(arch.at(fx, wheelR, 0f), arch.at(rx, wheelR, 0f)), 0.03f)
        if (body == "pickup") shell = Sdf.Subtract(shell, box(L * 0.4f, 0.6f, W - 0.2f).at(-L / 2 + L * 0.2f, Hh * 0.66f + 0.3f, 0f))
        // paint regions: glass greenhouse, lights, grille
        var bodyS: Sdf = Sdf.Mat(shell, paintM)
        val roofY = Hh - 0.06f
        // glass starts above the hood/boot lines so they stay painted
        val hoodN = sideN.filter { it.first <= 0.3f }.maxOfOrNull { it.second } ?: 0.6f
        val glassLow = maxOf(belt, clearance + (hoodN + 0.04f) * (Hh - clearance))
        bodyS = Sdf.MatBox(bodyS, v(0f, (glassLow + roofY) / 2, 0f), v(L / 2 + 0.1f, maxOf(0.02f, (roofY - glassLow) / 2), W / 2 + 0.1f), glassM)
        val lightY = clearance + (belt - clearance) * 0.72f
        for (zs in listOf(1f, -1f)) {
            bodyS = Sdf.MatBox(bodyS, v(L / 2, lightY, zs * (W / 2 - 0.28f)), v(0.12f, 0.06f, 0.2f), headM)
            bodyS = Sdf.MatBox(bodyS, v(-L / 2, lightY + 0.05f, zs * (W / 2 - 0.24f)), v(0.12f, 0.06f, 0.18f), tailM)
        }
        bodyS = Sdf.MatBox(bodyS, v(L / 2, clearance + (lightY - clearance) * 0.55f, 0f), v(0.12f, 0.09f, W / 2 - 0.5f), darkM)
        val parts = ArrayList<Sdf>()
        parts.add(bodyS)
        // wheels
        val tire = Sdf.Mat(cylZ(wheelR, 0.24f, 0.08f), tireM)
        val rim = Sdf.Mat(Sdf.Subtract(cylZ(wheelR * 0.62f, 0.26f, 0.02f), Sdf.Sphere(wheelR * 0.3f).at(0f, 0f, 0.3f)), rimM)
        val wheel = unionOf(tire, rim)
        val wz = W / 2 - 0.16f
        parts.add(Sdf.Mirror(unionOf(wheel.at(fx, wheelR, wz), wheel.at(rx, wheelR, wz)), 2))
        // mirrors
        parts.add(Sdf.Mat(Sdf.Mirror(box(0.12f, 0.1f, 0.18f, 0.03f).at(fx - wb * 0.18f, belt + 0.05f, W / 2 + 0.06f), 2), paintM))
        val lights = ArrayList<LocalLight>()
        if (lightsOn) for (zs in listOf(1f, -1f)) lights.add(LocalLight(v(L / 2 + 0.25f, lightY, zs * (W / 2 - 0.28f)), Vec3(1f, 0.96f, 0.88f), 6f, 0.05f))
        return GenOut(unionOf(parts), lights, L / 2 + 0.1f, W / 2 + 0.2f, Hh)
    }

    private fun signedArea(p: List<FloatArray>): Float {
        var a = 0f
        for (i in p.indices) { val q = p[i]; val r2 = p[(i + 1) % p.size]; a += q[0] * r2[1] - r2[0] * q[1] }
        return a / 2
    }
    private fun ensureCcw(p: List<FloatArray>) = if (signedArea(p) < 0) p.reversed() else p

    // =========================================================
    // FIGURE (stylised person, posable)
    // =========================================================
    fun figure(p: Params, g: GenCtx, seed: Long): GenOut {
        val r = Rng(seed * 53 + 11)
        val H = p.numOr("height", 1.75f * r.range(0.94f, 1.05f)).coerceIn(0.3f, 4f)
        val k = H / 1.75f
        val build = p.numOr("build", 1f).coerceIn(0.6f, 1.6f)
        val pose = p.choice("pose")
        val snow = snowOf(p, g)
        val skinCols = listOf("#f1c7a8", "#e0ac85", "#c68c63", "#9a6744", "#6e4a31")
        val skin = p.colorOrNull("skin") ?: baby.bot.draw.core.Colors.parse(skinCols[(r.nextFloat() * skinCols.size).toInt().coerceIn(0, 4)])!!
        val hairCols = listOf("#1c140e", "#3a2618", "#6b4a2b", "#b88a4f", "#d8c08a", "#8c8c8c")
        val hairC = p.colorOrNull("hairColor") ?: baby.bot.draw.core.Colors.parse(hairCols[(r.nextFloat() * hairCols.size).toInt().coerceIn(0, 5)])!!
        val topC = p.colorOrNull("top") ?: baby.bot.draw.core.Colors.parse(listOf("#2f4f7f", "#7a2e2e", "#3c5e3a", "#d9d2c0", "#2b2b2b", "#8a6a3a")[(r.nextFloat() * 6).toInt().coerceIn(0, 5)])!!
        val botC = p.colorOrNull("bottom") ?: baby.bot.draw.core.Colors.parse(listOf("#2e3a52", "#2b2b2b", "#5a4a3a", "#3b3f45")[(r.nextFloat() * 4).toInt().coerceIn(0, 3)])!!
        val skinM = g.m(Materials3D.find("skin")!!.copy(color = skin, color2 = skin))
        val hairM = g.m(Materials3D.find("hair")!!.copy(color = hairC, color2 = baby.bot.draw.core.Colors.mix(hairC, 0xFF000000.toInt(), 0.4f)), snow * 0.5f)
        val topM = g.m(Materials3D.find("fabric")!!.copy(color = topC, color2 = topC), snow * 0.4f)
        val botM = g.m(Materials3D.find("denim")!!.copy(color = botC, color2 = botC))
        val shoeM = g.m(Materials3D.find("leather")!!.copy(color = baby.bot.draw.core.Colors.parse("#1e1814")!!))
        val eyeW = g.m(Materials3D.find("ceramic")!!.copy(color = baby.bot.draw.core.Colors.parse("#f4f1ea")!!))
        val eyeD = g.m(Materials3D.find("plastic")!!.copy(color = baby.bot.draw.core.Colors.parse("#1a120c")!!, rough = 0.1f))
        val lipM = g.m(Materials3D.find("skin")!!.copy(color = baby.bot.draw.core.Colors.mix(skin, baby.bot.draw.core.Colors.parse("#9c3b3b")!!, 0.45f)))

        // joint angles (degrees): + = forward
        var shL = 4f; var shR = 4f; var elL = 8f; var elR = 8f; var hipL = 0f; var hipR = 0f; var knL = 2f; var knR = 2f
        var spread = 9f; var armSideL = 0f; var armSideR = 0f
        when (pose) {
            "walk" -> { shL = 24f; shR = -22f; elL = 20f; elR = 12f; hipL = -18f; hipR = 20f; knL = 6f; knR = 22f }
            "run" -> { shL = 50f; shR = -40f; elL = 85f; elR = 80f; hipL = -30f; hipR = 45f; knL = 25f; knR = 70f }
            "wave" -> { armSideR = 140f; elR = 40f; shR = 10f }
            "arms-up" -> { armSideL = 160f; armSideR = 160f }
            "sit" -> { hipL = 85f; hipR = 85f; knL = 85f; knR = 85f; shL = 15f; shR = 15f; elL = 40f; elR = 40f }
            "hands-on-hips" -> { armSideL = 35f; armSideR = 35f; elL = 100f; elR = 100f; shL = -10f; shR = -10f }
            else -> {}
        }
        val sit = pose == "sit"
        val pelvisY = if (sit) 0.48f else 0.98f
        val parts = ArrayList<Sdf>()
        fun pt(x: Float, y: Float, z: Float) = v(x * k, y * k, z * k)
        // torso
        val pelvis = pt(0f, pelvisY, 0f)
        val chest = pt(0f, pelvisY + 0.4f, 0.01f)
        val torso = Sdf.Union(listOf(
            Sdf.Ellipsoid(v(0.17f * build, 0.12f, 0.11f * build) * k).at(pelvis + pt(0f, 0.04f, 0f)),
            Sdf.RoundCone(pelvis + pt(0f, 0.06f, 0f), chest, 0.13f * build * k, 0.15f * build * k),
            Sdf.Ellipsoid(v(0.2f * build, 0.15f, 0.12f * build) * k).at(chest + pt(0f, 0.02f, 0f))
        ), 0.06f * k)
        parts.add(Sdf.Mat(torso, topM))
        if (p.flag("coat")) parts.add(Sdf.Mat(Sdf.ConeY(0.26f * build * k, 0.19f * build * k, 0.36f * k).at(pelvis + pt(0f, -0.12f, 0f)), topM))
        // neck + head
        val neckTop = chest + pt(0f, 0.2f, 0f)
        parts.add(Sdf.Mat(Sdf.Capsule(chest + pt(0f, 0.08f, 0f), neckTop, 0.05f * k), skinM))
        val headC = neckTop + pt(0f, 0.1f, 0.01f)
        val head = Sdf.Union(listOf(
            Sdf.Ellipsoid(v(0.085f, 0.112f, 0.1f) * k).at(headC),
            Sdf.Ellipsoid(v(0.062f, 0.05f, 0.055f) * k).at(headC + pt(0f, -0.065f, 0.035f))   // jaw
        ), 0.03f * k)
        parts.add(Sdf.Mat(head, skinM))
        parts.add(Sdf.Mat(Sdf.Ellipsoid(v(0.016f, 0.026f, 0.024f) * k).at(headC + pt(0f, -0.012f, 0.1f)), skinM))       // nose
        parts.add(Sdf.Mat(Sdf.Mirror(Sdf.Ellipsoid(v(0.014f, 0.026f, 0.02f) * k).at(headC + pt(0.084f, 0f, 0f)), 0), skinM))   // ears
        parts.add(Sdf.Mat(Sdf.Mirror(Sdf.Sphere(0.016f * k).at(headC + pt(0.033f, 0.018f, 0.078f)), 0), eyeW))
        parts.add(Sdf.Mat(Sdf.Mirror(Sdf.Sphere(0.008f * k).at(headC + pt(0.033f, 0.018f, 0.092f)), 0), eyeD))
        parts.add(Sdf.Mat(Sdf.Mirror(Sdf.Capsule(headC + pt(0.018f, 0.045f, 0.088f), headC + pt(0.05f, 0.048f, 0.08f), 0.006f * k), 0), hairM))
        parts.add(Sdf.Mat(Sdf.Capsule(headC + pt(-0.02f, -0.052f, 0.086f), headC + pt(0.02f, -0.052f, 0.086f), 0.007f * k), lipM))
        // hair
        val hair = p.choice("hair")
        if (hair != "bald") {
            val cap = Sdf.Subtract(Sdf.Ellipsoid(v(0.094f, 0.12f, 0.108f) * k).at(headC + pt(0f, 0.012f, -0.008f)),
                box(0.4f, 0.2f, 0.3f).rot(pitchQ(-28f)).at(headC + pt(0f, -0.1f, 0.12f)), 0.01f * k)
            parts.add(Sdf.Mat(Sdf.Displace(cap, 0.004f * k, 60f / k, (seed % 41).toFloat()), hairM))
            when (hair) {
                "long" -> parts.add(Sdf.Mat(Sdf.Ellipsoid(v(0.1f, 0.17f, 0.06f) * k).at(headC + pt(0f, -0.1f, -0.06f)), hairM))
                "bun" -> parts.add(Sdf.Mat(Sdf.Sphere(0.05f * k).at(headC + pt(0f, 0.08f, -0.09f)), hairM))
                "ponytail" -> parts.add(Sdf.Mat(Sdf.RoundCone(headC + pt(0f, 0.03f, -0.1f), headC + pt(0f, -0.16f, -0.14f), 0.035f * k, 0.018f * k), hairM))
                else -> {}
            }
        }
        if (p.flag("hat")) {
            val hatM = g.m(Materials3D.find("cloth")!!.copy(color = baby.bot.draw.core.Colors.parse("#2a2a2a")!!), snow)
            parts.add(Sdf.Mat(Sdf.CylinderY(0.17f * k, 0.008f * k).at(headC + pt(0f, 0.075f, 0f)), hatM))
            parts.add(Sdf.Mat(Sdf.CylinderY(0.1f * k, 0.07f * k, 0.01f * k).at(headC + pt(0f, 0.14f, 0f)), hatM))
        }
        // limbs: forward kinematics in the sagittal plane plus a side angle
        fun limb(origin: Vec3, swingFwd: Float, side: Float, sideSign: Float, l1: Float, l2: Float, bend: Float, r1: Float, r2: Float, r3: Float, m1: Int, m2: Int, down: Boolean, bendForward: Boolean): Vec3 {
            // direction: start pointing down, rotate forward by swing (about X), then out to the side (about Z)
            val q1 = rollQ(sideSign * side) * pitchQ(-swingFwd)
            val d1 = q1.rotate(v(0f, -1f, 0f))
            val j = origin + d1 * (l1 * k)
            val q2 = q1 * pitchQ(if (bendForward) -bend else bend)
            val d2 = q2.rotate(v(0f, -1f, 0f))
            val e = j + d2 * (l2 * k)
            parts.add(Sdf.Mat(Sdf.RoundCone(origin, j, r1 * k * build, r2 * k * build), m1))
            parts.add(Sdf.Mat(Sdf.RoundCone(j, e, r2 * k * build, r3 * k * build), m2))
            return e
        }
        val shoulderY = chest.y + 0.09f * k
        val shX = 0.2f * build * k
        val sleeve = if (p.has("sleeves") && p.choice("sleeves") == "short") skinM else topM
        val handL = limb(v(shX, shoulderY, 0f), shL, spread + armSideL, 1f, 0.29f, 0.27f, elL, 0.052f, 0.043f, 0.034f, topM, sleeve, true, true)
        val handR = limb(v(-shX, shoulderY, 0f), shR, spread + armSideR, -1f, 0.29f, 0.27f, elR, 0.052f, 0.043f, 0.034f, topM, sleeve, true, true)
        parts.add(Sdf.Mat(Sdf.Ellipsoid(v(0.03f, 0.05f, 0.022f) * k).at(handL), skinM))
        parts.add(Sdf.Mat(Sdf.Ellipsoid(v(0.03f, 0.05f, 0.022f) * k).at(handR), skinM))
        val hipX = 0.095f * build * k
        val footL = limb(v(hipX, pelvis.y - 0.04f * k, 0f), hipL, 2f, 1f, 0.45f, 0.44f, knL, 0.08f, 0.056f, 0.042f, botM, botM, true, false)
        val footR = limb(v(-hipX, pelvis.y - 0.04f * k, 0f), hipR, 2f, -1f, 0.45f, 0.44f, knR, 0.08f, 0.056f, 0.042f, botM, botM, true, false)
        val shoe = Sdf.Ellipsoid(v(0.048f, 0.04f, 0.12f) * k)
        parts.add(Sdf.Mat(shoe.at(footL + pt(0f, -0.02f, 0.05f)), shoeM))
        parts.add(Sdf.Mat(shoe.at(footR + pt(0f, -0.02f, 0.05f)), shoeM))
        if (p.flag("skirt")) parts.add(Sdf.Mat(Sdf.ConeY(0.3f * build * k, 0.17f * build * k, 0.22f * k).at(pelvis + pt(0f, -0.16f, 0f)), botM))
        // stand on the ground: lowest foot point at y=0
        val minY = minOf(footL.y, footR.y) - 0.06f * k
        val root = unionOf(parts)
        val lift = if (sit) 0f else -minY
        return GenOut(Sdf.Xform(root, v(0f, lift, 0f), Quat.IDENTITY, 1f), emptyList(), 0.35f * k, 0.3f * k, H)
    }

    // =========================================================
    // BUILDING (city blocks, neon)
    // =========================================================
    fun building(p: Params, g: GenCtx, seed: Long): GenOut {
        val r = Rng(seed * 97 + 13)
        val w = p.numOr("width", r.range(10f, 18f)).coerceIn(3f, 120f)
        val d = p.numOr("depth", r.range(10f, 16f)).coerceIn(3f, 120f)
        val h = p.numOr("height", r.range(20f, 60f)).coerceIn(4f, 600f)
        val lit = if (p.has("lit")) p.amount("lit", g.lit) else if (g.night) 0.55f else 0.1f
        val col = p.colorOrNull("color")
        val facadeDef = Materials3D.find("facade")!!.let { if (col != null) it.copy(color = col) else it }.copy(lit = lit)
        val fm = g.m(facadeDef, g.snow * 0.5f)
        val parts = ArrayList<Sdf>()
        val baseH = h * r.range(0.55f, 0.75f)
        parts.add(boxAt(0f, baseH / 2, 0f, w, baseH, d, fm))
        val topW = w * r.range(0.6f, 0.85f); val topD = d * r.range(0.6f, 0.85f)
        parts.add(boxAt(0f, baseH + (h - baseH) / 2, 0f, topW, h - baseH, topD, fm))
        val roofM = g.m("concrete", g.snow)
        parts.add(boxAt(0f, h + 0.3f, 0f, topW + 0.4f, 0.6f, topD + 0.4f, roofM))
        parts.add(Sdf.Mat(Sdf.CylinderY(1.2f, 1.2f).at(topW * 0.25f, h + 1.8f, -topD * 0.2f), g.m("rusty-metal")))
        parts.add(Sdf.Mat(Sdf.CylinderY(0.08f, 4f).at(-topW * 0.3f, h + 4.5f, topD * 0.2f), g.m("steel")))
        val lights = ArrayList<LocalLight>()
        val nNeon = if (p.has("neon")) p.numOr("neon", 1f).toInt().coerceIn(0, 6) else if (g.night) 2 else 0
        val neonCols = listOf("#ff2e88", "#20e3ff", "#b44dff", "#ffd23f", "#3dff8a", "#ff6b2e")
        for (i in 0 until nNeon) {
            val c = baby.bot.draw.core.Colors.parse(neonCols[(r.nextFloat() * neonCols.size).toInt().coerceIn(0, 5)])!!
            val nm = g.m(Materials3D.find("neon")!!.copy(color = c, emissive = c, emissiveStrength = 7f))
            val sx = r.range(-w * 0.35f, w * 0.35f)
            val sy = r.range(4f, baseH * 0.6f)
            val vertical = r.nextFloat() < 0.6f
            val sw = if (vertical) 0.8f else r.range(3f, 6f); val sh = if (vertical) r.range(4f, 9f) else 1.2f
            parts.add(boxAt(sx, sy, d / 2 + 0.6f, sw, sh, 0.25f, nm, 0.08f))
            parts.add(boxAt(sx, sy, d / 2 + 0.3f, 0.15f, 0.15f, 0.6f, g.m("steel")))
            lights.add(LocalLight(v(sx, sy, d / 2 + 2f), Materials3D.linear(c), 14f, 0.4f))
        }
        return GenOut(unionOf(parts), lights, w / 2, d / 2, h + 6f)
    }
}
