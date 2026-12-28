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
import java.io.File

// ============================================================
// The on-phone asset library: every asset a drawing downloaded (HDRI,
// texture, model, real-terrain area, pack item) is one entry here, with
// the cache files it is made of, its size, when it was last used, and a
// "keep" flag. Kept assets are never trimmed; the rest go oldest-first
// when the store passes its cap (AssetEnv.maxCacheMb, default 1.5 GB).
// The user browses / keeps / deletes them in Settings, and draw_catalog
// marks them "[on phone]" so the model prefers what is already here.
// Stored as library.json next to the files (app private storage).
// ============================================================

class LibItem(val ref: String, val type: String, val name: String, val bytes: Long, val pinned: Boolean, val lastUsed: Long, val source: String)

object AssetLibrary {

    private class Entry(val ref: String, var type: String, var name: String, val files: MutableSet<String>, var bytes: Long, var lastUsed: Long, var pinned: Boolean, var source: String)

    private val lock = Any()
    private var entries: LinkedHashMap<String, Entry>? = null
    const val FILE = "library.json"

    private fun dir(): File? = AssetEnv.cacheDir?.let { File(it, "babydraw_assets") }

    private fun load(): LinkedHashMap<String, Entry> {
        entries?.let { return it }
        val m = LinkedHashMap<String, Entry>()
        try {
            val f = File(dir() ?: return m.also { entries = it }, FILE)
            if (f.exists()) {
                val j = LenientJson.parseAny(f.readText(), Diagnostics()) as? JV.Obj
                j?.get("assets").arr()?.list?.forEach { a ->
                    val o = a.obj() ?: return@forEach
                    val ref = o["ref"].str() ?: return@forEach
                    m[ref] = Entry(ref, o["type"].str() ?: "model", o["name"].str() ?: ref,
                        (o["files"].arr()?.list?.mapNotNull { it.str() } ?: emptyList()).toMutableSet(),
                        o["bytes"].num()?.toLong() ?: 0L, o["lastUsed"].num()?.toLong() ?: 0L,
                        o["pinned"].bool() ?: false, o["source"].str() ?: "polyhaven")
                }
            }
        } catch (_: Exception) {}
        entries = m
        return m
    }

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun save() {
        val d = dir() ?: return
        val m = entries ?: return
        val sb = StringBuilder("{\"assets\":[\n")
        m.values.forEachIndexed { i, e ->
            if (i > 0) sb.append(",\n")
            sb.append("{\"ref\":").append(q(e.ref)).append(",\"type\":").append(q(e.type)).append(",\"name\":").append(q(e.name))
                .append(",\"files\":[").append(e.files.joinToString(",") { q(it) }).append("]")
                .append(",\"bytes\":").append(e.bytes).append(",\"lastUsed\":").append(e.lastUsed)
                .append(",\"pinned\":").append(e.pinned).append(",\"source\":").append(q(e.source)).append("}")
        }
        sb.append("\n]}\n")
        try {
            d.mkdirs()
            val tmp = File(d, "$FILE.part")
            tmp.writeText(sb.toString())
            val f = File(d, FILE)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: Exception) {}
    }

    private fun sizeOf(files: Collection<String>): Long { val d = dir() ?: return 0; return files.sumOf { File(d, it).length() } }

    // an asset finished loading: its files (cache names) belong to it
    fun record(ref: String, type: String, name: String, source: String, files: Collection<String>, pin: Boolean = false) = synchronized(lock) {
        val m = load()
        val e = m.getOrPut(ref) { Entry(ref, type, name, HashSet(), 0, 0, false, source) }
        e.files.addAll(files); e.name = name; e.type = type; e.source = source
        e.bytes = sizeOf(e.files); e.lastUsed = System.currentTimeMillis()
        if (pin) e.pinned = true
        save()
    }

    fun touch(ref: String) = synchronized(lock) { load()[ref]?.let { it.lastUsed = System.currentTimeMillis(); save() } }

    fun has(ref: String): Boolean = synchronized(lock) { load().containsKey(ref) }

    fun list(): List<LibItem> = synchronized(lock) {
        load().values.sortedByDescending { it.lastUsed }.map { LibItem(it.ref, it.type, it.name, it.bytes, it.pinned, it.lastUsed, it.source) }
    }

    fun totalBytes(): Long = synchronized(lock) { load().values.sumOf { it.bytes } }

    fun setPinned(ref: String, on: Boolean) = synchronized(lock) { load()[ref]?.let { it.pinned = on; save() } }

    // remove an asset and the files no other asset uses
    fun delete(ref: String) = synchronized(lock) {
        val m = load()
        val e = m.remove(ref) ?: return@synchronized
        val used = m.values.flatMap { it.files }.toSet()
        val d = dir()
        if (d != null) e.files.filter { it !in used }.forEach { File(d, it).delete() }
        AssetStore.forget(ref)
        save()
    }

    fun deleteSource(source: String) = synchronized(lock) { load().values.filter { it.source == source }.map { it.ref } }.forEach { delete(it) }

    fun deleteUnpinned() = synchronized(lock) { load().values.filter { !it.pinned }.map { it.ref } }.forEach { delete(it) }

    // every file that belongs to an asset (the rest are listings / leftovers)
    fun ownedFiles(): Set<String> = synchronized(lock) { load().values.flatMap { it.files }.toSet() }

    // trim to the cap: leftovers first, then unkept assets oldest-first
    fun trim(capBytes: Long) {
        val d = dir() ?: return
        val all = d.listFiles()?.filter { it.isFile && it.name != FILE && !it.name.endsWith(".part") } ?: return
        var total = all.sumOf { it.length() }
        if (total <= capBytes) return
        val target = (capBytes * 0.85).toLong()
        val owned = ownedFiles()
        for (f in all.filter { it.name !in owned }.sortedBy { it.lastModified() }) {
            if (total <= target) return
            total -= f.length(); f.delete()
        }
        val victims = synchronized(lock) { load().values.filter { !it.pinned }.sortedBy { it.lastUsed }.map { it.ref to it.bytes } }
        for ((ref, b) in victims) {
            if (total <= target) return
            delete(ref); total -= b
        }
    }

    fun reset() = synchronized(lock) { entries = LinkedHashMap(); save() }
}
