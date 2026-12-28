package baby.bot.draw.edit

import baby.bot.draw.core.get
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.LenientJson
import baby.bot.draw.core.Normalizer
import baby.bot.draw.core.arr
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import java.io.File

// ============================================================
// Edit ops on the canonical scene JSON, by node id.
// Best-effort: valid ops apply in order, failed ops are reported
// with the reason (an unknown id lists the ids that exist).
// ============================================================

class EditResult(val scene: JV.Obj, val applied: Int, val failed: Int, val revertTo: Int?)

object Edits {

    fun apply(scene: JV.Obj, opsRaw: String, diag: Diagnostics): EditResult {
        val parsed = LenientJson.parseAny(opsRaw, diag)
        val ops: List<JV> = when (parsed) {
            is JV.Arr -> parsed.list
            is JV.Obj -> parsed["ops"].arr()?.list ?: listOf(parsed)
            else -> { diag.error("ops", "bad_ops", "ops must be a JSON list of operations.", "[{\"op\":\"set\",\"id\":\"title\",\"text\":\"Hi\"}]"); emptyList() }
        }
        return applyList(scene, ops, diag)
    }

    fun applyList(scene0: JV.Obj, ops: List<JV>, diag: Diagnostics): EditResult {
        val scene = scene0.deepCopy() as JV.Obj
        var applied = 0; var failed = 0
        var revert: Int? = null
        ops.forEachIndexed { i, opv ->
            val path = "ops[$i]"
            val op = opv.obj()
            if (op == null) { diag.warn(path, "bad_op", "Op must be an object."); failed++; return@forEachIndexed }
            val kind = (op["op"] ?: op["action"] ?: op["type"]).str()?.lowercase()
            val ok = when (kind) {
                "set", "update", "style", "modify", "change" -> set(scene, op, path, diag)
                "move", "nudge" -> move(scene, op, path, diag)
                "add", "insert", "append" -> add(scene, op, path, diag)
                "remove", "delete" -> remove(scene, op, path, diag)
                "order", "reorder", "z", "raise", "lower" -> order(scene, op, path, diag, kind)
                "dup", "duplicate", "copy", "clone" -> dup(scene, op, path, diag)
                "canvas" -> merge(scene, "canvas", op)
                "palette" -> merge(scene, "palette", op)
                "styles" -> merge(scene, "styles", op)
                "post" -> { scene.map["post"] = (op["effects"] ?: op["post"] ?: JV.Arr()).deepCopy(); true }
                "replace" -> replace(scene, op, path, diag)
                "save_preset", "savepreset", "save-preset", "preset" -> savePreset(scene, op, path, diag)
                "revert", "undo" -> {
                    revert = op["version"].num()?.toInt() ?: -1
                    true
                }
                null -> { diag.warn(path, "no_op", "Missing 'op'.", "set, move, add, remove, order, dup, canvas, palette, post, replace, revert"); false }
                else -> { diag.warn(path, "unknown_op", "Unknown op '$kind'.", "set, move, add, remove, order, dup, canvas, palette, post, replace, revert, save_preset"); false }
            }
            if (ok) applied++ else failed++
        }
        // re-normalise so added nodes get ids/aliases fixed
        val norm = Normalizer.normalize(scene, diag)
        return EditResult(norm, applied, failed, revert)
    }

    // stores a model-built recipe for reuse: particles node -> "particles"
    // preset, a scene3d node's world -> "world3d" preset
    private fun savePreset(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Boolean {
        val name = op["name"].str()?.trim()?.takeIf { it.isNotEmpty() } ?: run { diag.warn(path, "no_name", "save_preset needs a 'name'."); return false }
        val src = op["id"].str() ?: op["from"].str()
        val recipe: JV.Obj
        val kind: String
        if (op["recipe"] is JV.Obj) {
            recipe = op["recipe"]!!.deepCopy() as JV.Obj
            kind = op["kind"].str() ?: "particles"
        } else {
            val loc = src?.let { find(scene, it) } ?: run { diag.warn(path, "no_source", "save_preset needs 'id' of a particles or scene3d node (or a 'recipe')."); return false }
            val n = loc.node
            when (n["type"].str()) {
                "particles" -> { kind = "particles"; recipe = n.deepCopy() as JV.Obj; listOf("id", "type", "x", "y", "w", "h", "place", "dx", "dy").forEach { recipe.map.remove(it) } }
                "scene3d" -> { kind = "world3d"; recipe = (n["world"].obj()?.deepCopy() as? JV.Obj) ?: run { diag.warn(path, "no_world", "That scene3d has no 'world' object to save."); return false } }
                else -> { diag.warn(path, "bad_source", "Only particles nodes and scene3d worlds can be saved as presets."); return false }
            }
        }
        val err = baby.bot.draw.registry.Presets.save(kind, name, recipe)
        if (err != null) { diag.warn(path, "preset_not_saved", "Preset '$name' not saved: $err"); return false }
        diag.info(path, "preset_saved", "Saved $kind preset '$name' - use \"preset\":\"$name\".")
        return true
    }

    // ---- tree helpers --------------------------------------------

    private class Loc(val list: JV.Arr, val index: Int) { val node get() = list.list[index] as JV.Obj }

    private fun find(scene: JV.Obj, id: String): Loc? {
        fun walk(a: JV.Arr): Loc? {
            a.list.forEachIndexed { i, n ->
                val o = n as? JV.Obj ?: return@forEachIndexed
                if (o["id"].str() == id) return Loc(a, i)
                o["children"].arr()?.let { c -> walk(c)?.let { return it } }
                // objects inside a 3D scene are editable by id too
                o["objects"].arr()?.let { c -> walk(c)?.let { return it } }
            }
            return null
        }
        return scene["nodes"].arr()?.let { walk(it) }
    }

    fun ids(scene: JV.Obj): List<String> {
        val out = ArrayList<String>()
        fun walk(a: JV.Arr) {
            a.list.forEach { n -> (n as? JV.Obj)?.let { o -> o["id"].str()?.let { out.add(it) }; o["children"].arr()?.let { walk(it) }; o["objects"].arr()?.let { walk(it) } } }
        }
        scene["nodes"].arr()?.let { walk(it) }
        return out
    }

    private fun need(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Loc? {
        val id = (op["id"] ?: op["target"] ?: op["node"]).str()
        if (id == null) { diag.warn(path, "no_id", "Op needs an 'id'."); return null }
        return find(scene, id) ?: run {
            val known = ids(scene)
            diag.warn(path, "unknown_id", "No node with id '$id'.", "existing ids: ${known.take(40).joinToString()}")
            null
        }
    }

    private val CONTROL = setOf("op", "action", "id", "target", "node", "props", "set", "parent", "index", "newId", "to", "version", "type_op")

    private fun set(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Boolean {
        val loc = need(scene, op, path, diag) ?: return false
        val target = loc.node
        val props = op["props"].obj() ?: op["set"].obj() ?: JV.Obj(LinkedHashMap(op.map.filterKeys { it !in CONTROL }))
        if (props.map.isEmpty()) { diag.warn(path, "nothing_to_set", "No properties to set."); return false }
        for ((k, v) in props.map) {
            if (k == "id") continue
            if (v == JV.Null) target.map.remove(k) else target.map[k] = v.deepCopy()
        }
        return true
    }

    private fun move(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Boolean {
        val loc = need(scene, op, path, diag) ?: return false
        val n = loc.node
        val dx = op["dx"].num() ?: 0.0
        val dy = op["dy"].num() ?: 0.0
        // a 3D object: move its pos (metres) - dx, dy (up), dz
        val pos = n["pos"].arr()
        if (pos != null && (op["dz"] != null || n["gen"] != null || n["shape"] != null)) {
            op["pos"]?.let { n.map["pos"] = it.deepCopy(); return true }
            val l = pos.list.map { it.num() ?: 0.0 }.toMutableList()
            if (l.size == 2) { l.add(1, 0.0) }
            while (l.size < 3) l.add(0.0)
            l[0] += dx; l[1] += dy; l[2] += op["dz"].num() ?: 0.0
            n.map["pos"] = JV.Arr(l.mapTo(mutableListOf<JV>()) { JV.Num(it) })
            return true
        }
        // absolute move: x/y given
        op["x"]?.let { n.map["x"] = it.deepCopy(); n.map.remove("place") }
        op["y"]?.let { n.map["y"] = it.deepCopy(); n.map.remove("place") }
        op["place"]?.let { n.map["place"] = it.deepCopy() }
        if (dx != 0.0) n.map["dx"] = JV.Num((n["dx"].num() ?: 0.0) + dx)
        if (dy != 0.0) n.map["dy"] = JV.Num((n["dy"].num() ?: 0.0) + dy)
        return true
    }

    private fun add(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Boolean {
        val node = op["node"].obj() ?: op["props"].obj() ?: run {
            diag.warn(path, "no_node", "add needs a 'node' object."); return false
        }
        val parentId = op["parent"].str() ?: "root"
        val list = if (parentId == "root") scene["nodes"].arr() ?: JV.Arr().also { scene.map["nodes"] = it }
        else {
            val p = find(scene, parentId) ?: run {
                diag.warn(path, "unknown_parent", "No group with id '$parentId'.", "existing ids: ${ids(scene).take(40).joinToString()}")
                return false
            }
            val po = p.node
            if (po["type"].str() != "group") { diag.warn(path, "not_group", "'$parentId' is not a group."); return false }
            po["children"].arr() ?: JV.Arr().also { po.map["children"] = it }
        }
        val idx = op["index"].num()?.toInt()?.let { if (it < 0) list.list.size + 1 + it else it }?.coerceIn(0, list.list.size) ?: list.list.size
        list.list.add(idx, node.deepCopy())
        return true
    }

    private fun remove(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Boolean {
        val loc = need(scene, op, path, diag) ?: return false
        loc.list.list.removeAt(loc.index)
        return true
    }

    private fun order(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics, kind: String): Boolean {
        val loc = need(scene, op, path, diag) ?: return false
        val to = op["to"].str()?.lowercase() ?: when (kind) { "raise" -> "forward"; "lower" -> "backward"; else -> "front" }
        val n = loc.list.list.removeAt(loc.index)
        val size = loc.list.list.size
        val ni = when (to) {
            "front", "top" -> size
            "back", "bottom" -> 0
            "forward", "up" -> (loc.index + 1).coerceAtMost(size)
            "backward", "down" -> (loc.index - 1).coerceAtLeast(0)
            else -> to.toIntOrNull()?.coerceIn(0, size) ?: run {
                loc.list.list.add(loc.index, n)
                diag.warn(path, "bad_order", "order 'to' must be front, back, forward, backward or an index."); return false
            }
        }
        loc.list.list.add(ni, n)
        return true
    }

    private fun dup(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Boolean {
        val loc = need(scene, op, path, diag) ?: return false
        val copy = loc.node.deepCopy() as JV.Obj
        val newId = op["newId"].str() ?: (copy["id"].str() + "_copy")
        if (find(scene, newId) != null) { diag.warn(path, "id_taken", "id '$newId' already exists."); return false }
        // strip ids of descendants so normalisation assigns fresh ones
        fun strip(o: JV.Obj) { o["children"].arr()?.list?.forEach { c -> (c as? JV.Obj)?.let { it.map.remove("id"); strip(it) } } }
        strip(copy)
        copy.map["id"] = JV.Str(newId)
        op["dx"].num()?.let { copy.map["dx"] = JV.Num((copy["dx"].num() ?: 0.0) + it) }
        op["dy"].num()?.let { copy.map["dy"] = JV.Num((copy["dy"].num() ?: 0.0) + it) }
        op["props"].obj()?.map?.forEach { (k, v) -> if (k != "id") copy.map[k] = v.deepCopy() }
        loc.list.list.add(loc.index + 1, copy)
        return true
    }

    private fun replace(scene: JV.Obj, op: JV.Obj, path: String, diag: Diagnostics): Boolean {
        val loc = need(scene, op, path, diag) ?: return false
        val node = op["with"].obj() ?: op["props"].obj() ?: run { diag.warn(path, "no_node", "replace needs 'with': {node}."); return false }
        val copy = node.deepCopy() as JV.Obj
        if (copy["id"] == null) copy.map["id"] = loc.node["id"]!!
        loc.list.list[loc.index] = copy
        return true
    }

    private fun merge(scene: JV.Obj, key: String, op: JV.Obj): Boolean {
        val target = scene[key].obj() ?: JV.Obj().also { scene.map[key] = it }
        val props = op["props"].obj() ?: JV.Obj(LinkedHashMap(op.map.filterKeys { it !in CONTROL }))
        for ((k, v) in props.map) if (v == JV.Null) target.map.remove(k) else target.map[k] = v.deepCopy()
        return true
    }
}

// ============================================================
// Versioned store. One folder per drawing, one JSON per version,
// plus meta.json (title, last render settings). Pure java.io.
// ============================================================

interface SceneStore {
    fun newId(): String
    fun save(id: String, scene: JV.Obj, meta: Map<String, String> = emptyMap()): Int
    fun load(id: String, version: Int? = null): JV.Obj?
    fun latestVersion(id: String): Int?
    fun meta(id: String): Map<String, String>
    fun setMeta(id: String, meta: Map<String, String>)
    fun last(): String?
    fun list(): List<String>
}

class FileSceneStore(private val dir: File, private val keepVersions: Int = 20) : SceneStore {

    init { dir.mkdirs() }

    override fun newId(): String {
        val rnd = java.security.SecureRandom()
        while (true) {
            val id = "d" + (0 until 6).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
            if (!File(dir, id).exists()) return id
        }
    }

    private fun safe(id: String) = id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(40)

    override fun save(id: String, scene: JV.Obj, meta: Map<String, String>): Int {
        val d = File(dir, safe(id)).apply { mkdirs() }
        val v = (latestVersion(id) ?: 0) + 1
        File(d, "v$v.json").writeText(scene.toJson(false))
        if (meta.isNotEmpty()) setMeta(id, this.meta(id) + meta)
        File(dir, "last").writeText(safe(id))
        // prune old versions
        val versions = d.listFiles { f -> f.name.matches(Regex("v\\d+\\.json")) }?.mapNotNull { it.name.drop(1).dropLast(5).toIntOrNull() }?.sorted() ?: emptyList()
        if (versions.size > keepVersions) versions.take(versions.size - keepVersions).forEach { File(d, "v$it.json").delete() }
        return v
    }

    override fun load(id: String, version: Int?): JV.Obj? {
        val d = File(dir, safe(id))
        val v = version ?: latestVersion(id) ?: return null
        val f = File(d, "v$v.json")
        if (!f.exists()) return null
        return LenientJson.parseObject(f.readText(), Diagnostics())
    }

    override fun latestVersion(id: String): Int? =
        File(dir, safe(id)).listFiles { f -> f.name.matches(Regex("v\\d+\\.json")) }
            ?.mapNotNull { it.name.drop(1).dropLast(5).toIntOrNull() }?.maxOrNull()

    override fun meta(id: String): Map<String, String> {
        val f = File(File(dir, safe(id)), "meta.json")
        if (!f.exists()) return emptyMap()
        val o = LenientJson.parseObject(f.readText(), Diagnostics()) ?: return emptyMap()
        return o.map.mapNotNull { (k, v) -> v.str()?.let { k to it } }.toMap()
    }

    override fun setMeta(id: String, meta: Map<String, String>) {
        val d = File(dir, safe(id)).apply { mkdirs() }
        val o = JV.Obj(LinkedHashMap(meta.mapValues { JV.Str(it.value) }))
        File(d, "meta.json").writeText(o.toJson(false))
    }

    override fun last(): String? = File(dir, "last").takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() && File(dir, it).exists() }

    override fun list(): List<String> = dir.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() }?.map { it.name } ?: emptyList()
}
