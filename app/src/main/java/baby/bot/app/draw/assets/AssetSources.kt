package baby.bot.draw.assets

import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.LenientJson
import baby.bot.draw.core.arr
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import java.io.File
import java.net.URLEncoder

// ============================================================
// More free asset sources next to Poly Haven (AssetStore asks this file):
//
//   ambientcg:<Id>     ambientCG (ambientcg.com) - ~2,000 photo PBR materials, CC0,
//                      no key. The whole list is fetched once a week and searched on
//                      the phone like Poly Haven; a material is one zip of JPG maps.
//   sketchfab:<uid>    Sketchfab - the big realistic model library (furniture, cars,
//                      plants, rooms). Only CC0 models are ever listed. Searching is
//                      open, downloading needs the user's own API token, so hits are
//                      only shown once the token is set.
//   polypizza:<id>     (removed: their API answered HTTP 500 to every key - ids already
//                      on the phone still load, nothing is searched there any more)
//   smithsonian:<id>   Smithsonian Open Access 3D scans (fossils, statues, objects),
//                      CC0 only, api.data.gov key.
//
// Model searches go out live (cached a week per query) with short timeouts; a
// source that is down or has no key adds nothing. Download links that expire
// (Sketchfab) are stored under the asset's own name, not the link. What a search
// learned about an asset (its file link, name, author) is kept in MEMO_FILE so a
// later drawing can download it without searching again.
// ============================================================

object AssetSources {

    const val ACG_CREDIT = "ambientCG (ambientcg.com, CC0)"
    const val MEMO_FILE = "remote_assets.json"
    private const val WEEK = 7L * 24 * 3600 * 1000
    private const val SEARCH_TIMEOUT = 12_000

    private val ALIASES = mapOf(
        "ambientcg" to "ambientcg", "acg" to "ambientcg",
        "sketchfab" to "sketchfab", "sf" to "sketchfab",
        "polypizza" to "polypizza", "pp" to "polypizza", "poly.pizza" to "polypizza",
        "smithsonian" to "smithsonian", "si" to "smithsonian")
    private val MODEL_SOURCES = setOf("sketchfab", "polypizza", "smithsonian")

    // "sf" / "sketchfab" -> "sketchfab"; null for anything else
    fun sourceOf(prefix: String): String? = ALIASES[prefix.trim().lowercase()]
    fun isModelSource(s: String) = s in MODEL_SOURCES
    fun typeOf(r: AssetStore.Ref): String? = when (r.source) { "ambientcg" -> "texture"; in MODEL_SOURCES -> "model"; else -> null }

    fun keyOf(source: String): String? = AssetEnv.sourceKeys[source]?.trim()?.takeIf { it.isNotEmpty() }

    // one line for the catalog: which sources are on, which need a key
    fun status(): String {
        val on = mutableListOf("Poly Haven", "ambientCG")
        val off = mutableListOf<String>()
        val bad = mutableListOf<String>()
        for ((src, label) in listOf("sketchfab" to "Sketchfab (CC0)", "smithsonian" to "Smithsonian 3D")) when {
            keyOf(src) == null -> off.add(label.substringBefore(" ("))
            paused(src) -> bad.add("${label.substringBefore(" (")} (${lastError[src] ?: "failing"} - check its key in Settings)")
            else -> on.add(label)
        }
        return "Sources: " + on.joinToString(", ") +
            (if (bad.isEmpty()) "" else ". Paused for now: " + bad.joinToString(", ")) +
            if (off.isEmpty()) "" else ". Off until the user adds a free key in Settings > Image creation: " + off.joinToString(", ") + "."
    }

    // ---- memo -----------------------------------------------------------------
    class Info(val ref: String, val name: String, val url: String?, val credit: String, val extra: String? = null)
    private val memo = HashMap<String, Info>()
    private var memoLoaded = false
    private val lock = Any()

    private fun memoFile() = File(AssetStore.dir(), MEMO_FILE)

    private fun loadMemo() {
        if (memoLoaded) return
        memoLoaded = true
        try {
            val f = memoFile()
            if (!f.exists()) return
            val j = LenientJson.parseAny(f.readText(), Diagnostics()).obj() ?: return
            for ((k, v) in j.map) {
                val o = v.obj() ?: continue
                memo[k] = Info(k, o.map["name"].str() ?: k, o.map["url"].str(), o.map["credit"].str() ?: k, o.map["extra"].str())
            }
        } catch (_: Exception) {}
    }

    private fun remember(i: Info) = synchronized(lock) {
        loadMemo()
        val old = memo[i.ref]
        if (old != null && old.url == i.url && old.name == i.name) return
        memo[i.ref] = i
        try {
            val sb = StringBuilder("{")
            memo.values.toList().takeLast(4000).forEachIndexed { n, m ->
                if (n > 0) sb.append(',')
                sb.append(q(m.ref)).append(":{\"name\":").append(q(m.name)).append(",\"credit\":").append(q(m.credit))
                m.url?.let { sb.append(",\"url\":").append(q(it)) }
                m.extra?.let { sb.append(",\"extra\":").append(q(it)) }
                sb.append('}')
            }
            sb.append('}')
            val tmp = File(AssetStore.dir(), "$MEMO_FILE.part")
            tmp.writeText(sb.toString())
            if (!tmp.renameTo(memoFile())) { memoFile().delete(); tmp.renameTo(memoFile()) }
        } catch (_: Exception) {}
    }

    private fun info(ref: String): Info? = synchronized(lock) { loadMemo(); memo[ref] }
    fun nameOf(ref: String): String? = info(ref)?.name

    private fun q(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c < ' ' -> sb.append(' ')
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    // ---- helpers ----------------------------------------------------------------
    private fun JV?.at(k: String): JV? = (this as? JV.Obj)?.map?.get(k)
    private fun JV?.list(): List<JV> = (this as? JV.Arr)?.list ?: emptyList()
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun json(url: String, maxAgeMs: Long, headers: Map<String, String> = emptyMap(), timeoutMs: Int = SEARCH_TIMEOUT): JV? {
        val b = AssetStore.fetch(url, 24 * 1024 * 1024, timeoutMs, maxAgeMs, headers)
        return LenientJson.parseAny(String(b, Charsets.UTF_8), Diagnostics())
    }

    // fresh JSON, never cached (Sketchfab download links expire)
    private fun liveJson(url: String, headers: Map<String, String>): JV? {
        val net = AssetEnv.net ?: throw AssetException("no network access for assets")
        val b = try { net.get(url, AssetEnv.userAgent, 20_000, 4 * 1024 * 1024, headers) } catch (e: Exception) {
            throw AssetException("download link failed (${e.message?.take(80)})" + if (e.message?.contains("401") == true || e.message?.contains("403") == true) " - check the Sketchfab token in Settings > Image creation" else "")
        }
        return LenientJson.parseAny(String(b, Charsets.UTF_8), Diagnostics())
    }

    private fun score(toks: List<String>, id: String, name: String, tags: List<String>, cats: List<String>): Int {
        var s = 0
        val n = name.lowercase(); val i = id.lowercase()
        for (tk in toks) {
            if (i.contains(tk)) s += 3
            if (Regex("(^|[^a-z])" + Regex.escape(tk) + "s?($|[^a-z])").containsMatchIn(n)) s += 4 else if (n.contains(tk)) s += 2
            if (tags.any { it == tk }) s += 4 else if (tags.any { it.contains(tk) }) s += 1
            if (cats.any { it == tk }) s += 3 else if (cats.any { it.contains(tk) }) s += 1
        }
        return s
    }

    // ---- search -----------------------------------------------------------------
    // hits with scores on AssetStore's scale (Poly Haven: score * 100000 + downloads)
    // a source that keeps failing (bad key, down, too slow) pauses for 20 minutes instead
    // of costing every search its timeout; the catalog says which one and why
    private val fails = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val pausedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastError = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun paused(src: String) = (pausedUntil[src] ?: 0L) > System.currentTimeMillis()
    private fun <T> guarded(src: String, block: () -> List<T>): List<T> {
        if (keyOf(src) == null || paused(src)) return emptyList()
        return try { block().also { fails[src] = 0 } } catch (e: Exception) {
            val msg = e.message?.take(80) ?: e.javaClass.simpleName
            lastError[src] = msg
            val n = (fails[src] ?: 0) + 1
            fails[src] = n
            // a timeout pauses at once (each one costs the user seconds); errors after two
            if (n >= 2 || msg.contains("timeout", true)) { pausedUntil[src] = System.currentTimeMillis() + 20 * 60_000L; fails[src] = 0 }
            AssetEnv.log("$src search failed: $msg" + if (paused(src)) " - paused for 20 min" else "")
            emptyList()
        }
    }

    // toks score the hits; core (1-3 words naming the thing) is what goes to the live APIs
    fun search(toks: List<String>, textures: Boolean, models: Boolean, core: List<String> = toks.take(3)): List<Pair<Int, AssetHit>> {
        if (toks.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Int, AssetHit>>()
        val c = core.ifEmpty { toks.take(2) }
        if (textures) try { out.addAll(searchAcg(toks)) } catch (_: Exception) {}
        if (models) {
            out.addAll(guarded("sketchfab") { searchSketchfab(c) })
            out.addAll(guarded("smithsonian") { searchSmithsonian(c) })
        }
        return out
    }

    // ambientCG: the material list (weekly), searched here
    private class AcgItem(val id: String, val name: String, val tags: List<String>, val cat: String, val tile: Float?)
    @Volatile private var acgList: List<AcgItem>? = null

    private fun acgIndex(): List<AcgItem> {
        acgList?.let { return it }
        val j = json("https://ambientcg.com/api/v2/full_json?type=Material&include=tagData,displayData,dimensionsData&limit=2500&sort=Popular", WEEK, timeoutMs = 20_000)
        val arr = (j.at("foundAssets") ?: j.at("assets")).list()
        val items = arr.mapNotNull { a ->
            val id = (a.at("assetId") ?: a.at("id")).str() ?: return@mapNotNull null
            val tags = a.at("tags").list().mapNotNull { (it.str() ?: it.at("name").str())?.lowercase() }
            // dimensions are centimetres in the v2 listing
            val dx = (a.at("dimensionX") ?: a.at("dimensions").at("x")).num()?.toFloat()
            AcgItem(id, (a.at("displayName") ?: a.at("title")).str() ?: id, tags, ((a.at("displayCategory") ?: a.at("category")).str() ?: "").lowercase(),
                dx?.takeIf { it > 0f }?.let { if (it >= 10f) it / 100f else it }?.coerceIn(0.05f, 50f))
        }
        acgList = items
        return items
    }

    private fun searchAcg(toks: List<String>): List<Pair<Int, AssetHit>> = acgIndex().mapNotNull { a ->
        // "Grass004" -> "grass 004" so the id matches words
        val idWords = a.id.replace(Regex("([a-z])([A-Z0-9])"), "$1 $2").lowercase()
        val s = score(toks, idWords, a.name, a.tags, listOf(a.cat))
        if (s == 0) return@mapNotNull null
        val ref = "ambientcg:${a.id}"
        (s * 100000 + 40000) to AssetHit(ref, "texture", a.name, a.tags, listOf(a.cat).filter { it.isNotEmpty() },
            "%.1f m tile".format(a.tile ?: 2f), AssetLibrary.has(ref))
    }

    private fun tileOf(id: String): Float = try { acgIndex().firstOrNull { it.id.equals(id, true) }?.tile } catch (_: Exception) { null } ?: 2f

    private fun searchSketchfab(toks: List<String>): List<Pair<Int, AssetHit>> {
        // plain search (the max_face_count filter is left out: requests with it never answered from the phone)
        val url = "https://api.sketchfab.com/v3/search?type=models&downloadable=true&license=cc0&count=24&q=" + enc(toks.joinToString(" "))
        val j = json(url, WEEK, timeoutMs = 20_000)
        return j.at("results").list().mapNotNull { m ->
            val uid = m.at("uid").str() ?: return@mapNotNull null
            // CC0 only, even if the filter is ever ignored
            val lic = (m.at("license").at("slug") ?: m.at("license").at("label") ?: m.at("license")).str()?.lowercase()
            if (lic != null && !lic.contains("cc0") && !lic.contains("public domain")) return@mapNotNull null
            val name = m.at("name").str() ?: uid
            val tags = m.at("tags").list().mapNotNull { (it.at("name") ?: it.at("slug")).str()?.lowercase() }
            val cats = m.at("categories").list().mapNotNull { (it.at("name") ?: it.at("slug")).str()?.lowercase() }
            val tris = (m.at("faceCount") ?: m.at("archives").at("gltf").at("faceCount")).num()?.toLong() ?: -1L
            val user = m.at("user").at("username").str() ?: "unknown"
            val mb = (m.at("archives").at("glb").at("size") ?: m.at("archives").at("gltf").at("size")).num()?.div(1048576.0)
            val s = score(toks, "", name, tags, cats)
            if (s == 0) return@mapNotNull null
            val ref = "sketchfab:$uid"
            remember(Info(ref, name, null, "Sketchfab: $name by $user (CC0)"))
            val dims = listOfNotNull(if (tris > 0) (if (tris >= 1000) "${tris / 1000}k tris" else "$tris tris") else null, mb?.let { "%.0f MB".format(it) }).joinToString(", ").ifEmpty { null }
            // things Poly Haven barely has (furniture, vehicles, animals, props): Sketchfab first
            val natureCat = cats.any { it.contains("nature") || it.contains("plant") }
            (s * 100000 + (if (natureCat) 30000 else 150000) + (m.at("likeCount").num()?.toInt() ?: 0).coerceAtMost(9999)) to AssetHit(ref, "model", name, tags, cats, dims, AssetLibrary.has(ref), tris)
        }.also { AssetEnv.log("sketchfab: ${it.size} CC0 models for '${toks.joinToString(" ")}'") }
    }

    private fun ppHeaders() = mapOf("X-Auth-Token" to (keyOf("polypizza") ?: ""))

    private fun searchPolyPizza(toks: List<String>): List<Pair<Int, AssetHit>> {
        // one keyword: the search path takes a single term (a phrase gave HTTP 500)
        val term = enc(toks.first())
        // base is /v1/ (the "v1.1" in their docs' title is not a path - it gave HTTP 500)
        val j = json("https://api.poly.pizza/v1/search/$term?limit=32", WEEK, ppHeaders())
        return (j.at("results") ?: j.at("Results")).list().mapNotNull { m ->
            val id = (m.at("ID") ?: m.at("Id") ?: m.at("id")).str() ?: return@mapNotNull null
            val lic = (m.at("Licence") ?: m.at("License") ?: m.at("licence")).str()?.lowercase() ?: ""
            if (!lic.contains("cc0")) return@mapNotNull null
            val dl = (m.at("Download") ?: m.at("download")).str() ?: return@mapNotNull null
            val name = (m.at("Title") ?: m.at("title")).str() ?: id
            val tags = (m.at("Tags") ?: m.at("tags")).list().mapNotNull { it.str()?.lowercase() }
            val cat = (m.at("Category") ?: m.at("category")).str()?.lowercase()
            val tris = (m.at("TriangleCount") ?: m.at("Tri Count") ?: m.at("triCount")).num()?.toLong() ?: -1L
            val user = (m.at("Creator").at("Username") ?: m.at("creator").at("username")).str() ?: "unknown"
            val s = score(toks, "", name, tags, listOfNotNull(cat))
            if (s == 0) return@mapNotNull null
            val ref = "polypizza:$id"
            remember(Info(ref, name, dl, "Poly Pizza: $name by $user (CC0)"))
            (s * 100000 + 10000) to AssetHit(ref, "model", name, tags, listOfNotNull(cat), "low-poly style" + if (tris > 0) ", $tris tris" else "", AssetLibrary.has(ref), tris)
        }
    }

    private fun searchSmithsonian(toks: List<String>): List<Pair<Int, AssetHit>> {
        val key = keyOf("smithsonian") ?: return emptyList()
        val words = toks.joinToString(" ")
        fun rows(q: String, n: Int) = json("https://api.si.edu/openaccess/api/v1.0/search?q=${enc(q)}&rows=$n&api_key=${enc(key)}", WEEK).at("response").at("rows").list()
        // first only records with 3D media; if that finds nothing, any record (filtered here)
        val rs = rows("$words AND online_media_type:\"3D Images\"", 40).ifEmpty { rows(words, 100) }
        val out = ArrayList<Pair<Int, AssetHit>>()
        for (row in rs) {
            val title = row.at("title").str() ?: continue
            val media = row.at("content").at("descriptiveNonRepeating").at("online_media").at("media").list()
            for (md in media) {
                val type = md.at("type").str()?.lowercase() ?: continue
                if (!type.contains("3d")) continue
                if (md.at("usage").at("access").str()?.uppercase() != "CC0") continue
                // a plain .glb (draco-compressed meshes can't be read here), the smallest workable one
                val glbs = md.at("resources").list().mapNotNull { rr -> rr.at("url").str()?.takeIf { it.lowercase().endsWith(".glb") && !it.lowercase().contains("draco") } }
                if (glbs.isEmpty()) continue
                fun faces(u: String) = Regex("-(\\d+)k-").find(u)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) ?: 500_000L
                val glb = glbs.filter { faces(it) <= 2_000_000L }.minByOrNull { faces(it) } ?: glbs.minByOrNull { faces(it) }!!
                val id = (md.at("id").str() ?: continue).removePrefix("3d_package:")
                if (!id.matches(Regex("[A-Za-z0-9_.\\-]{1,96}"))) continue
                val s = score(toks, "", title, emptyList(), emptyList())
                if (s == 0) continue
                val ref = "smithsonian:$id"
                remember(Info(ref, title, glb, "Smithsonian Open Access: $title (CC0)"))
                out.add((s * 100000 + 20000) to AssetHit(ref, "model", title, listOf("scan", "museum"), emptyList(), "${faces(glb) / 1000}k tris scan, real size in m", AssetLibrary.has(ref), faces(glb)))
                break
            }
        }
        return out
    }

    // ---- textures (ambientCG) ---------------------------------------------------------
    fun texture(r: AssetStore.Ref, res: String, codec: ImageCodec): PbrSet {
        val r0 = if (res.lowercase() in setOf("1k", "2k", "4k")) res.uppercase() else "1K"
        val base = "ambientcg:${r.id}_$r0"
        val names = unzipOnce(base) { AssetStore.fetchFile("https://ambientcg.com/get?file=${enc(r.id)}_$r0-JPG.zip", 256L * 1024 * 1024, 60_000, cacheKey = "$base.zip") }
        fun pick(vararg ends: String): ByteArray? {
            for (e in ends) names.firstOrNull { it.lowercase().substringBeforeLast('.').endsWith(e.lowercase()) && (it.lowercase().endsWith(".jpg") || it.lowercase().endsWith(".png")) }
                ?.let { n -> return entry(base, n).readBytes() }
            return null
        }
        fun img(b: ByteArray?) = b?.let { codec.decode(it, 1024) }
        val alb = img(pick("_Color", "_Albedo", "_BaseColor")) ?: throw AssetException("'${r.id}' has no colour map (is it an ambientCG material?)")
        val nGl = pick("_NormalGL")
        val nrm = img(nGl ?: pick("_NormalDX", "_Normal"))
        remember(Info(r.toString(), r.id, null, ACG_CREDIT))
        return PbrSet(alb, nrm, img(pick("_Roughness")), img(pick("_AmbientOcclusion", "_AO")), img(pick("_Metalness", "_Metallic")), tileOf(r.id), nGl == null && nrm != null)
    }

    // ---- models -----------------------------------------------------------------------
    // the model and its credit line
    fun model(r: AssetStore.Ref, codec: ImageCodec?): Pair<MeshModel, String> {
        val ref = r.toString()
        val credit = info(ref)?.credit ?: when (r.source) {
            "sketchfab" -> "Sketchfab (CC0)"; "polypizza" -> "Poly Pizza (CC0)"; else -> "Smithsonian Open Access (CC0)"
        }
        val m = when (r.source) {
            "sketchfab" -> sketchfab(r, codec)
            else -> {
                // one self-contained .glb
                val ck = "$ref.glb"
                val f = AssetStore.cached(ck) ?: run {
                    val url = info(ref)?.url ?: if (r.source == "polypizza") ppUrl(r.id) else throw AssetException("'$ref' is unknown here - search for it first (draw_catalog kind=asset)")
                    AssetStore.fetchFile(url, AssetStore.MAX_MODEL_MB * 1024L * 1024L, 60_000, cacheKey = ck)
                }
                Gltf.load(r.id, AssetStore.mapped(f), { rel -> throw AssetException("'$ref' needs an outside file '$rel'") }, codec, AssetStore.geoFile(ck), maxTris = AssetStore.MAX_MODEL_TRIS)
            }
        }
        m.lods()
        return m to credit
    }

    private fun ppUrl(id: String): String {
        val j = json("https://api.poly.pizza/v1/model/${enc(id)}", WEEK, ppHeaders())
        val lic = (j.at("Licence") ?: j.at("License")).str()?.lowercase() ?: ""
        if (!lic.contains("cc0")) throw AssetException("Poly Pizza model '$id' is not CC0 - only CC0 models are used")
        return (j.at("Download") ?: j.at("download")).str() ?: throw AssetException("Poly Pizza model '$id' has no download")
    }

    private fun sketchfab(r: AssetStore.Ref, codec: ImageCodec?): MeshModel {
        val ref = r.toString()
        AssetStore.cached("$ref.glb")?.let { f ->
            return Gltf.load(r.id, AssetStore.mapped(f), { rel -> throw AssetException("'$ref' needs an outside file '$rel'") }, codec, AssetStore.geoFile("$ref.glb"), maxTris = AssetStore.MAX_MODEL_TRIS)
        }
        var glb: File? = null
        val names = unzipOnce(ref) {
            val token = keyOf("sketchfab") ?: throw AssetException("Sketchfab downloads need the user's free API token (Settings > Image creation)")
            val j = liveJson("https://api.sketchfab.com/v3/models/${r.id}/download", mapOf("Authorization" to "Token $token"))
            val gUrl = j.at("glb").at("url").str()
            val zUrl = j.at("gltf").at("url").str()
            val size = (j.at("glb").at("size") ?: j.at("gltf").at("size")).num() ?: 0.0
            if (size > AssetStore.MAX_MODEL_MB * 1048576.0) throw AssetException("'$ref' is ${"%.0f".format(size / 1048576)} MB (phone limit ${AssetStore.MAX_MODEL_MB} MB) - pick a lighter model")
            if (gUrl != null) {
                glb = AssetStore.fetchFile(gUrl, AssetStore.MAX_MODEL_MB * 1024L * 1024L, 120_000, cacheKey = "$ref.glb")
                null
            } else AssetStore.fetchFile(zUrl ?: throw AssetException("'$ref' has no glTF download"), AssetStore.MAX_MODEL_MB * 1024L * 1024L, 120_000, cacheKey = "$ref.zip")
        }
        glb?.let { f -> return Gltf.load(r.id, AssetStore.mapped(f), { rel -> throw AssetException("'$ref' needs an outside file '$rel'") }, codec, AssetStore.geoFile("$ref.glb"), maxTris = AssetStore.MAX_MODEL_TRIS) }
        val main = names.firstOrNull { it.lowercase().endsWith(".gltf") } ?: names.firstOrNull { it.lowercase().endsWith(".glb") }
            ?: throw AssetException("'$ref': no glTF in the download")
        val dirOf = main.substringBeforeLast('/', "")
        return Gltf.load(r.id, AssetStore.mapped(entry(ref, main)), { rel ->
            val p = norm(if (dirOf.isEmpty()) decode(rel) else "$dirOf/${decode(rel)}")
            val n = names.firstOrNull { it == p } ?: names.firstOrNull { it.substringAfterLast('/') == p.substringAfterLast('/') }
                ?: throw AssetException("'$ref': file '$rel' missing from the download")
            AssetStore.mapped(entry(ref, n))
        }, codec, AssetStore.geoFile("$ref.gltf"), maxTris = AssetStore.MAX_MODEL_TRIS)
    }

    private fun decode(s: String) = try { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }
    private fun norm(p: String): String {
        val out = ArrayList<String>()
        for (part in p.replace('\\', '/').split('/')) when (part) { "", "." -> {}; ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1); else -> out.add(part) }
        return out.joinToString("/")
    }

    // ---- zips ---------------------------------------------------------------------------
    // the files of a downloaded zip, unpacked once into the cache (each under its own
    // hashed name - the names inside the zip are never used as paths) with a list file;
    // the zip itself is deleted after. download() returns the zip, or null when it
    // produced something else (a .glb).
    private fun entry(base: String, name: String): File = File(AssetStore.dir(), AssetStore.key("$base/$name")).also { AssetStore.logFile(it.name) }

    private fun unzipOnce(base: String, download: () -> File?): List<String> {
        val listF = File(AssetStore.dir(), AssetStore.key("$base/.files"))
        if (listF.exists()) {
            val names = listF.readLines().filter { it.isNotBlank() }
            if (names.isNotEmpty() && names.all { entry(base, it).exists() }) { AssetStore.logFile(listF.name); return names }
        }
        val zip = download() ?: return emptyList()
        val names = ArrayList<String>()
        var total = 0L
        try {
            java.util.zip.ZipFile(zip).use { zf ->
                for (e in zf.entries()) {
                    if (e.isDirectory) continue
                    val n = e.name.replace('\\', '/')
                    // textures and geometry only (no docs, previews of other formats)
                    val ext = n.substringAfterLast('.', "").lowercase()
                    if (ext !in setOf("gltf", "glb", "bin", "jpg", "jpeg", "png", "webp", "ktx2")) continue
                    val out = entry(base, n)
                    zf.getInputStream(e).use { ins -> out.outputStream().use { os ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val k = ins.read(buf)
                            if (k < 0) break
                            total += k
                            if (total > AssetStore.MAX_MODEL_MB * 1024L * 1024L) throw AssetException("'$base' unpacks to more than ${AssetStore.MAX_MODEL_MB} MB")
                            os.write(buf, 0, k)
                        }
                    } }
                    names.add(n)
                }
            }
        } catch (e: AssetException) { throw e } catch (e: Exception) {
            zip.delete()
            throw AssetException("'$base': the download is not a readable zip (${e.message?.take(60)})")
        }
        listF.writeText(names.joinToString("\n"))
        AssetStore.logFile(listF.name)
        zip.delete()
        return names
    }
}
