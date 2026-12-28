package baby.bot.draw.registry

import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.LenientJson
import baby.bot.draw.core.get
import baby.bot.draw.core.str
import java.io.File

// ============================================================
// Presets are DATA: JSON recipes the model names ("preset":"snow")
// and overrides. Built-ins live here; saved presets (edit op
// save_preset) are JSON files in app storage. Both go through the
// same lookup - the core never special-cases a preset.
//
// Merge rule: objects merge key by key (the model's value wins),
// anything else (arrays, numbers, strings) is replaced.
// ============================================================

object Presets {

    @Volatile var dir: File? = null      // set by the host (app-private), null = built-ins only

    // kind -> name -> recipe (JSON text, parsed lazily)
    private val builtins: Map<String, Map<String, String>> = mapOf(
        "particles" to mapOf(
            "snow" to """{"emitter":{"type":"area","region":"sky","count":1800,"speed":[0.02,0.06],"dir":[0,1]},
                "behaviours":[{"type":"gravity","g":0.18,"terminal":0.11},{"type":"wind","dir":[1,0],"speed":0.03,"gust":0.6},
                  {"type":"turbulence","strength":0.06,"scale":0.12},{"type":"spin","speed":[20,90]}],
                "appearance":{"type":"flake","size":[1.6,5.5],"alpha":[0.55,1],"color":"#ffffff","softness":0.6},
                "life":[30,30],"depth":true,"exposure":0.012,"warmup":4}""",
            "heavy-snow" to """{"preset":"snow","emitter":{"count":5000,"speed":[0.04,0.09]},
                "appearance":{"type":"flake","size":[2,7.5]},"exposure":0.02}""",
            "blizzard" to """{"preset":"snow","emitter":{"count":7000},
                "behaviours":[{"type":"gravity","g":0.2,"terminal":0.16},{"type":"wind","dir":[1,0.15],"speed":0.55,"gust":0.9,"coupling":2.5},
                  {"type":"turbulence","strength":0.35,"scale":0.08}],"appearance":{"type":"streak","size":[1.2,3.5],"alpha":[0.4,0.9]},"exposure":0.03}""",
            "rain" to """{"emitter":{"type":"area","region":"sky","count":2500,"speed":[0.9,1.3],"dir":[0.08,1]},
                "behaviours":[{"type":"gravity","g":1.6,"terminal":1.9},{"type":"wind","dir":[1,0],"speed":0.12,"gust":0.3}],
                "appearance":{"type":"streak","size":[0.8,1.8],"alpha":[0.25,0.6],"color":"#cfd8e6"},
                "life":[3,3],"depth":true,"exposure":0.03,"warmup":1.5}""",
            "drizzle" to """{"preset":"rain","emitter":{"count":1200,"speed":[0.5,0.8]},"appearance":{"size":[0.5,1.1],"alpha":[0.15,0.4]},"exposure":0.018}""",
            "storm" to """{"preset":"rain","emitter":{"count":6000,"dir":[0.35,1]},"behaviours":[{"type":"gravity","g":2.2,"terminal":2.6},{"type":"wind","dir":[1,0],"speed":0.6,"gust":0.8,"coupling":3}],"exposure":0.035}""",
            "sparks" to """{"emitter":{"type":"burst","count":400,"speed":[0.15,0.75]},
                "behaviours":[{"type":"gravity","g":0.6},{"type":"drag","k":1.2}],
                "appearance":{"type":"spark","size":[1,2.6],"alpha":[0.7,1],"colors":["#fff2b0","#ffb347","#ff6a00"],"glow":0.8},
                "life":[0.6,1.6],"exposure":0.06,"warmup":0.45,"colorOverLife":["#fff6c8","#ffb347","#ff4500"]}""",
            "fireworks" to """{"preset":"sparks","emitter":{"type":"burst","count":900,"speed":[0.2,0.45]},
                "appearance":{"type":"spark","colors":["#ff4d6d","#ffd166","#4cc9f0","#b388ff"],"glow":1},"warmup":0.8,"exposure":0.12}""",
            "fireflies" to """{"emitter":{"type":"area","region":"bottom","count":120,"speed":[0,0.01]},
                "behaviours":[{"type":"turbulence","strength":0.05,"scale":0.2},{"type":"drag","k":0.8}],
                "appearance":{"type":"dot","size":[1.5,3.5],"alpha":[0.4,1],"color":"#d8ff7a","glow":1},"life":[20,20],"depth":true,"warmup":3}""",
            "dust" to """{"emitter":{"type":"area","region":"full","count":600,"speed":[0,0.005]},
                "behaviours":[{"type":"turbulence","strength":0.01,"scale":0.3},{"type":"drag","k":0.5}],
                "appearance":{"type":"dot","size":[0.6,2],"alpha":[0.15,0.5],"color":"#fff4dc","softness":1},"life":[40,40],"depth":true,"warmup":2}""",
            "bubbles" to """{"emitter":{"type":"area","region":"bottom","count":160,"speed":[0.05,0.12],"dir":[0,-1]},
                "behaviours":[{"type":"turbulence","strength":0.04,"scale":0.15}],
                "appearance":{"type":"ring","size":[3,12],"alpha":[0.4,0.85],"color":"#e8f7ff"},"life":[12,12],"depth":true,"warmup":4}""",
            "confetti" to """{"emitter":{"type":"area","region":"sky","count":500,"speed":[0.05,0.15],"dir":[0,1]},
                "behaviours":[{"type":"gravity","g":0.25,"terminal":0.18},{"type":"turbulence","strength":0.12,"scale":0.1},{"type":"spin","speed":[90,400]}],
                "appearance":{"type":"shape","shape":"rect","size":[4,9],"colors":["#ff595e","#ffca3a","#8ac926","#1982c4","#6a4c93"]},"life":[20,20],"warmup":3}""",
            "petals" to """{"emitter":{"type":"area","region":"sky","count":220,"speed":[0.03,0.08],"dir":[0.3,1]},
                "behaviours":[{"type":"gravity","g":0.08,"terminal":0.08},{"type":"wind","dir":[1,0],"speed":0.1,"gust":0.7},{"type":"turbulence","strength":0.08,"scale":0.12},{"type":"spin","speed":[30,160]}],
                "appearance":{"type":"shape","shape":"heart","size":[5,10],"colors":["#ffc6d9","#ffd8e4","#ffb3c8"]},"life":[30,30],"depth":true,"warmup":4}""",
            "embers" to """{"emitter":{"type":"area","region":"bottom","count":300,"speed":[0.05,0.2],"dir":[0,-1]},
                "behaviours":[{"type":"turbulence","strength":0.1,"scale":0.1},{"type":"drag","k":0.3}],
                "appearance":{"type":"spark","size":[1,2.5],"colors":["#ffb347","#ff6a00"],"glow":1},"life":[2,5],"exposure":0.05,"warmup":3}""",
            "smoke" to """{"emitter":{"type":"point","count":120,"speed":[0.02,0.06],"dir":[0,-1],"spread":30},
                "behaviours":[{"type":"turbulence","strength":0.05,"scale":0.15},{"type":"drag","k":0.4},{"type":"grow","to":5}],
                "appearance":{"type":"dot","size":[8,18],"alpha":[0.05,0.15],"color":"#9aa0a6","softness":1},"life":[3,6],"warmup":4,"continuous":true}""",
            "stars" to """{"emitter":{"type":"area","region":"full","count":700,"speed":[0,0]},
                "appearance":{"type":"dot","size":[0.4,1.8],"alpha":[0.3,1],"colors":["#ffffff","#dfe9ff","#fff1d6"],"glow":0.4},"life":[999,999],"depth":true,"warmup":0.02}"""
        ),
        "world3d" to mapOf(
            "day" to """{"sky":{"type":"day"},"time":"afternoon","ambient":1,"fog":{"density":0.0008}}""",
            "sunset" to """{"sky":{"type":"day","clouds":0.4},"time":"sunset","fog":{"density":0.0015}}""",
            "overcast" to """{"sky":{"type":"overcast","clouds":0.9},"time":"noon","ambient":1.2,"fog":{"density":0.006}}""",
            "night" to """{"sky":{"type":"night","stars":0.7},"time":"night","ambient":0.25,"fog":{"density":0.02,"color":"#1b2236"}}""",
            "night-village" to """{"sky":{"type":"night","stars":0.6},"time":"night","ambient":0.4,"snow":0.85,"fog":{"density":0.035,"color":"#2a3550"},"windowsLit":0.75}""",
            "winter-day" to """{"sky":{"type":"day","clouds":0.5},"time":"morning","snow":0.9,"fog":{"density":0.003,"color":"#dfe7f1"}}""",
            "neon-street" to """{"sky":{"type":"night","stars":0},"time":"night","ambient":0.2,"wet":0.8,"fog":{"density":0.05,"color":"#1a1030"},"windowsLit":0.6}""",
            "studio" to """{"sky":{"type":"studio","color":"#e9ecef"},"time":"noon","ambient":1.3,"ground":{"material":"studio-floor"}}""",
            "golden-hour" to """{"sky":{"type":"day","clouds":0.25},"time":"golden","fog":{"density":0.0015,"color":"#f2c38b"}}"""
        )
    )

    private val cache = HashMap<String, JV.Obj>()

    fun names(kind: String): List<String> {
        val out = ArrayList(builtins[kind]?.keys ?: emptySet())
        dir?.let { d -> File(d, kind).listFiles()?.filter { it.name.endsWith(".json") }?.forEach { f -> out.add(f.name.removeSuffix(".json")) } }
        return out
    }

    fun get(kind: String, name: String, diag: Diagnostics? = null): JV.Obj? {
        val key = "$kind/${Registry.norm(name)}"
        synchronized(cache) { cache[key]?.let { return it.deepCopy() as JV.Obj } }
        val text = builtins[kind]?.get(Registry.norm(name)) ?: dir?.let { d ->
            val f = File(File(d, kind), "${safeName(name)}.json")
            if (f.exists()) f.readText() else null
        } ?: return null
        val obj = LenientJson.parseObject(text, diag ?: Diagnostics()) ?: return null
        synchronized(cache) { cache[key] = obj }
        return obj.deepCopy() as JV.Obj
    }

    // preset (recursively resolved, max depth 4) merged under the overrides
    fun resolve(kind: String, name: String?, overrides: JV.Obj, path: String, diag: Diagnostics, depth: Int = 0): JV.Obj {
        if (name == null || depth > 4) return overrides
        val base = get(kind, name, diag)
        if (base == null) {
            val all = names(kind)
            val sug = all.minByOrNull { Registry.levenshtein(it, Registry.norm(name)) }
            val ok = sug != null && Registry.levenshtein(sug, Registry.norm(name)) <= maxOf(2, name.length / 3)
            diag.warn(path, "unknown_preset", "Unknown $kind preset '$name'" + (if (ok) " - did you mean '$sug'?" else "."), "one of ${all.joinToString()}")
            return overrides
        }
        val resolvedBase = base["preset"].str()?.let { inner -> base.map.remove("preset"); resolve(kind, inner, base, path, diag, depth + 1) } ?: base
        val out = merge(resolvedBase, overrides)
        out.map.remove("preset")
        return out
    }

    fun merge(base: JV.Obj, over: JV.Obj): JV.Obj {
        val out = base.deepCopy() as JV.Obj
        for ((k, v) in over.map) {
            val b = out.map[k]
            out.map[k] = if (b is JV.Obj && v is JV.Obj) merge(b, v) else v.deepCopy()
        }
        return out
    }

    // edit op save_preset
    fun save(kind: String, name: String, recipe: JV.Obj): String? {
        val d = dir ?: return "presets can't be saved here"
        if (Registry.norm(name) in (builtins[kind]?.keys ?: emptySet())) return "'$name' is a built-in preset - pick another name"
        return try {
            val k = File(d, kind); k.mkdirs()
            File(k, "${safeName(name)}.json").writeText(recipe.toJson(true))
            synchronized(cache) { cache.remove("$kind/${Registry.norm(name)}") }
            null
        } catch (e: Exception) { e.message ?: "write failed" }
    }

    private fun safeName(n: String) = Registry.norm(n).replace(Regex("[^a-z0-9-]"), "_").take(48)
}
