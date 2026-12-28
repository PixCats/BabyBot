package baby.bot.draw.registry

import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.arr
import baby.bot.draw.core.bool
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import kotlin.math.abs
import kotlin.math.min

// ============================================================
// Registry backbone. Everything the model can name (particle
// behaviours, emitters, appearances, 3D primitives, generators, PBR
// materials, presets, 2D effects/materials) is an entry with typed
// params. The SAME specs give:
//   - validation (clamping, unknown keys, did-you-mean)
//   - the docs the model reads (draw tool lists names, draw_catalog
//     returns the full specs)
// Nothing is special-cased in the core: a new behaviour = one entry
// + one implementation.
// ============================================================

sealed class ParamSpec(val name: String, val doc: String) {
    class Num(name: String, doc: String, val min: Float, val max: Float, val def: Float) : ParamSpec(name, doc)
    // a number or a [lo,hi] range picked per item
    class Range(name: String, doc: String, val min: Float, val max: Float, val lo: Float, val hi: Float) : ParamSpec(name, doc)
    class Color(name: String, doc: String, val def: String) : ParamSpec(name, doc)
    // alias: other words for a value ("fir" -> "pine"), accepted without a warning
    class Choice(name: String, doc: String, val values: List<String>, val def: String, val alias: Map<String, String> = emptyMap()) : ParamSpec(name, doc)
    class Vec(name: String, doc: String, val n: Int, val def: FloatArray) : ParamSpec(name, doc)
    class Flag(name: String, doc: String, val def: Boolean) : ParamSpec(name, doc)
    class Text(name: String, doc: String, val def: String) : ParamSpec(name, doc)
    class Ref(name: String, doc: String, val kind: String) : ParamSpec(name, doc)
    class Any(name: String, doc: String) : ParamSpec(name, doc)

    fun describe(): String = when (this) {
        is Num -> "$name: number ${fmt(min)}..${fmt(max)} (default ${fmt(def)})"
        is Range -> "$name: number or [lo,hi] in ${fmt(min)}..${fmt(max)} (default ${if (lo == hi) fmt(lo) else "[${fmt(lo)},${fmt(hi)}]"})"
        is Color -> "$name: colour (default $def)"
        is Choice -> "$name: ${values.joinToString("|")} (default $def)"
        is Vec -> "$name: [${(0 until n).joinToString(",") { "n" }}] (default [${def.joinToString(",") { fmt(it) }}])"
        is Flag -> "$name: true|false (default $def)"
        is Text -> "$name: text" + if (def.isNotEmpty()) " (default '$def')" else ""
        is Ref -> "$name: name of a $kind"
        is Any -> name
    } + if (doc.isNotEmpty()) " - $doc" else ""

    companion object {
        fun fmt(f: Float): String = if (f == f.toInt().toFloat() && abs(f) < 1e7) f.toInt().toString() else "%.3g".format(java.util.Locale.US, f)
    }
}

class RegistryEntry(
    val name: String,
    val kind: String,
    val summary: String,
    val params: List<ParamSpec>,
    val example: String? = null,
    val aliases: List<String> = emptyList()
) {
    fun param(k: String): ParamSpec? = params.firstOrNull { it.name == k }

    fun docs(): String {
        val sb = StringBuilder()
        sb.append("$kind '$name': $summary")
        if (aliases.isNotEmpty()) sb.append(" (also: ${aliases.joinToString()})")
        for (p in params) sb.append("\n  - ").append(p.describe())
        example?.let { sb.append("\n  e.g. ").append(it) }
        return sb.toString()
    }
}

object Registry {

    private val byKind = LinkedHashMap<String, LinkedHashMap<String, RegistryEntry>>()
    private val aliasIndex = HashMap<String, HashMap<String, String>>()
    @Volatile private var loaded = false

    // Kinds the model can browse with draw_catalog.
    val KINDS = listOf("emitter", "behaviour", "appearance", "collision", "primitive", "operator", "generator",
        "material3d", "material2d", "effect", "post", "preset", "anchor", "style3d")

    fun register(e: RegistryEntry) {
        byKind.getOrPut(e.kind) { LinkedHashMap() }[e.name] = e
        val al = aliasIndex.getOrPut(e.kind) { HashMap() }
        al[norm(e.name)] = e.name
        e.aliases.forEach { al[norm(it)] = e.name }
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        BuiltinEntries.registerAll()
    }

    fun names(kind: String): List<String> { ensureLoaded(); return byKind[kind]?.keys?.toList() ?: emptyList() }
    fun entries(kind: String): List<RegistryEntry> { ensureLoaded(); return byKind[kind]?.values?.toList() ?: emptyList() }

    fun find(kind: String, name: String?): RegistryEntry? {
        ensureLoaded()
        if (name == null) return null
        val real = aliasIndex[kind]?.get(norm(name)) ?: return null
        return byKind[kind]?.get(real)
    }

    // Lookup with a diagnostic + did-you-mean when unknown.
    fun lookup(kind: String, name: String?, path: String, diag: Diagnostics, fallback: String? = null): RegistryEntry? {
        if (name == null) return fallback?.let { find(kind, it) }
        find(kind, name)?.let { return it }
        val sug = suggest(kind, name)
        val fb = fallback?.let { find(kind, it) }
        diag.warn(path, "unknown_$kind", "Unknown $kind '$name'" + (if (fb != null) " - used '${fb.name}'." else " - skipped.") +
            (if (sug != null) " Did you mean '$sug'?" else ""),
            "one of ${names(kind).take(30).joinToString()}")
        return fb
    }

    fun findAny(name: String): List<RegistryEntry> {
        ensureLoaded()
        val out = ArrayList<RegistryEntry>()
        for ((kind, al) in aliasIndex) al[norm(name)]?.let { real -> byKind[kind]?.get(real)?.let { out.add(it) } }
        return out
    }

    fun suggest(kind: String, name: String): String? {
        val n = norm(name)
        var best: String? = null; var bestD = Int.MAX_VALUE
        for ((alias, real) in aliasIndex[kind] ?: return null) {
            val d = levenshtein(n, alias)
            if (d < bestD) { bestD = d; best = real }
        }
        val limit = maxOf(2, n.length / 3)
        return if (bestD <= limit) best else null
    }

    fun suggestAll(name: String): String? {
        var best: String? = null; var bestD = Int.MAX_VALUE
        val n = norm(name)
        for ((_, al) in aliasIndex) for ((alias, real) in al) {
            val d = levenshtein(n, alias)
            if (d < bestD) { bestD = d; best = real }
        }
        return if (bestD <= maxOf(2, n.length / 3)) best else null
    }

    fun norm(s: String) = s.trim().lowercase().replace('_', '-').replace(' ', '-')

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val c = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + c)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    // ---- docs for the model -----------------------------------------

    // short "names only" list per kind, for tool descriptions
    fun namesLine(kind: String): String = names(kind).joinToString("|")

    fun catalog(names: List<String>, kind: String?): String {
        ensureLoaded()
        val sb = StringBuilder()
        if (kind != null) {
            val k = KINDS.firstOrNull { norm(it) == norm(kind) || norm(it) == norm(kind).removeSuffix("s") }
            if (k == null) return "Unknown kind '$kind'. Kinds: ${KINDS.joinToString()}."
            val list = entries(k)
            if (list.isEmpty()) return "No $k entries."
            // names given too ("car" + kind generator): only those - the whole list was cut off before the car
            if (names.isEmpty()) list.forEach { sb.append(it.docs()).append("\n\n") }
        }
        for (n in names) {
            val hits = findAny(n)
            if (hits.isEmpty()) {
                val s = suggestAll(n)
                sb.append("'$n': not found").append(if (s != null) " - did you mean '$s'?" else "").append("\n\n")
            } else hits.forEach { sb.append(it.docs()).append("\n\n") }
        }
        if (sb.isEmpty()) {
            sb.append("Kinds: ").append(KINDS.joinToString()).append("\n")
            for (k in KINDS) { val ns = names(k); if (ns.isNotEmpty()) sb.append("$k: ").append(ns.joinToString(", ")).append("\n") }
        }
        return sb.toString().trim()
    }
}

// ============================================================
// Param reader: validates an object against an entry. Unknown keys get a
// did-you-mean warning, numbers are clamped with the range in the message.
// ============================================================

class Params(
    val entry: RegistryEntry?,
    val obj: JV.Obj,
    private val path: String,
    private val diag: Diagnostics,
    extraKeys: Set<String> = emptySet()
) {
    init {
        if (entry != null) {
            val known = entry.params.map { it.name }.toSet() + extraKeys + COMMON
            for (k in obj.map.keys) {
                if (k in known) continue
                val sug = known.minByOrNull { Registry.levenshtein(Registry.norm(it), Registry.norm(k)) }
                val ok = sug != null && Registry.levenshtein(Registry.norm(sug), Registry.norm(k)) <= maxOf(2, k.length / 3)
                diag.info("$path.$k", "unknown_param", "'$k' is not a parameter of ${entry.kind} '${entry.name}' - ignored." +
                    if (ok) " Did you mean '$sug'?" else "")
            }
        }
    }

    fun has(k: String) = obj.map.containsKey(k)

    fun num(k: String): Float {
        val spec = entry?.param(k) as? ParamSpec.Num
        val d = spec?.def ?: 0f
        val v = obj[k].num()?.toFloat() ?: obj[k].arr()?.list?.firstOrNull().num()?.toFloat() ?: return d
        if (!v.isFinite()) return d
        if (spec != null && (v < spec.min || v > spec.max)) {
            val c = v.coerceIn(spec.min, spec.max)
            diag.info("$path.$k", "clamped", "$k=${ParamSpec.fmt(v)} is outside ${ParamSpec.fmt(spec.min)}..${ParamSpec.fmt(spec.max)} - used ${ParamSpec.fmt(c)}.")
            return c
        }
        return v
    }

    fun numOr(k: String, d: Float): Float = if (has(k)) num(k) else d

    // [lo, hi]
    fun range(k: String): FloatArray {
        val spec = entry?.param(k) as? ParamSpec.Range
        val lo = spec?.lo ?: 0f; val hi = spec?.hi ?: lo
        val mn = spec?.min ?: -Float.MAX_VALUE; val mx = spec?.max ?: Float.MAX_VALUE
        val v = obj[k]
        val out = when {
            v is JV.Arr && v.list.size >= 2 -> floatArrayOf(v.list[0].num()?.toFloat() ?: lo, v.list[1].num()?.toFloat() ?: hi)
            v.num() != null -> { val f = v.num()!!.toFloat(); floatArrayOf(f, f) }
            else -> floatArrayOf(lo, hi)
        }
        out[0] = out[0].coerceIn(mn, mx); out[1] = out[1].coerceIn(mn, mx)
        if (out[1] < out[0]) { val t = out[0]; out[0] = out[1]; out[1] = t }
        return out
    }

    fun color(k: String): Int {
        val spec = entry?.param(k) as? ParamSpec.Color
        val s = obj[k].str()
        if (s != null) Colors.parse(s)?.let { return it } ?: diag.warn("$path.$k", "bad_color", "'$s' is not a colour.", "use #RRGGBB")
        return Colors.parse(spec?.def ?: "#ffffff") ?: Colors.WHITE
    }

    fun colorOrNull(k: String): Int? = obj[k].str()?.let { Colors.parse(it) }

    fun choice(k: String): String {
        val spec = entry?.param(k) as? ParamSpec.Choice
        val s = obj[k].str()?.let { Registry.norm(it) } ?: return spec?.def ?: ""
        if (spec == null) return s
        if (s in spec.values) return s
        spec.alias[s]?.let { return it }
        val sug = spec.values.minByOrNull { Registry.levenshtein(it, s) }
        val ok = sug != null && Registry.levenshtein(sug, s) <= maxOf(2, s.length / 3)
        diag.warn("$path.$k", "bad_choice", "$k='$s' is not one of ${spec.values.joinToString("|")} - used '${if (ok) sug else spec.def}'.")
        return if (ok) sug!! else spec.def
    }

    fun vec(k: String): FloatArray {
        val spec = entry?.param(k) as? ParamSpec.Vec
        val def = spec?.def ?: floatArrayOf(0f, 0f, 0f)
        val v = obj[k]
        return when (v) {
            is JV.Arr -> FloatArray(def.size) { i -> v.list.getOrNull(i).num()?.toFloat()?.takeIf { it.isFinite() } ?: def[i] }
            is JV.Obj -> FloatArray(def.size) { i -> v[listOf("x", "y", "z", "w")[i.coerceAtMost(3)]].num()?.toFloat() ?: def[i] }
            is JV.Num -> FloatArray(def.size) { v.v.toFloat() }
            else -> def.copyOf()
        }
    }

    fun vecOrNull(k: String, n: Int): FloatArray? {
        val v = obj[k] ?: return null
        return when (v) {
            is JV.Arr -> if (v.list.size >= n) FloatArray(n) { i -> v.list[i].num()?.toFloat() ?: 0f } else null
            is JV.Obj -> FloatArray(n) { i -> v[listOf("x", "y", "z", "w")[i.coerceAtMost(3)]].num()?.toFloat() ?: 0f }
            else -> null
        }
    }

    fun flag(k: String): Boolean {
        val spec = entry?.param(k) as? ParamSpec.Flag
        val v = obj[k]
        return v.bool() ?: v.num()?.let { it > 0 } ?: v.str()?.lowercase()?.let { it == "true" || it == "yes" || it == "on" } ?: (spec?.def ?: false)
    }

    // true/false or 0..1 amount
    fun amount(k: String, def: Float = 0f): Float {
        val v = obj[k] ?: return def
        v.bool()?.let { return if (it) 1f else 0f }
        v.num()?.let { return it.toFloat().coerceIn(0f, 1f) }
        return def
    }

    fun text(k: String): String = obj[k].str() ?: (entry?.param(k) as? ParamSpec.Text)?.def ?: ""

    fun sub(k: String): JV.Obj? = obj[k].obj()

    companion object {
        // keys every object may carry
        val COMMON = setOf("type", "id", "name", "preset", "seed", "note", "comment")
    }
}
