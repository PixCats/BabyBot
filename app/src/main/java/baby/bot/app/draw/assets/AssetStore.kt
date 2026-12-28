package baby.bot.draw.assets

import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.LenientJson
import baby.bot.draw.core.arr
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import java.io.File
import java.security.MessageDigest

// ============================================================
// Asset store: free CC0 assets the model can pick before it builds.
//
// Sources
//   polyhaven:<id>    Poly Haven (api.polyhaven.com) HDRIs, PBR textures,
//                     glTF models. CC0; the live API asks for a unique
//                     User-Agent and a "Powered by Poly Haven" credit.
//   pack:<pack>/<id>  CC0 packs (Quaternius, Kenney, ...) the user hosts as
//                     a manifest JSON (AssetEnv.packUrls):
//                     {"name":"village","credit":"Quaternius (CC0)","assets":[
//                       {"id":"house1","type":"model","url":"House1.glb","tags":["house"]}]}
//   ambientcg:<id>    ambientCG PBR textures (CC0, no key)
//   sketchfab:<uid>   Sketchfab models, CC0 only (search is open; download needs
//                     the user's API token)
//   polypizza:<id>    Poly Pizza low-poly models, CC0 only (API key)
//   smithsonian:<id>  Smithsonian Open Access 3D scans, CC0 (api.data.gov key)
//                     (all four in AssetSources.kt)
//   a bare id is looked up in Poly Haven.
//
// Everything downloaded is cached on disk (LRU, AssetEnv.maxCacheMb); API
// listings are refreshed weekly and used stale when offline. Decoded
// models / environments are also kept in memory for re-renders.
// ============================================================

// tris: the model's triangle count from the listing (-1 = unknown / not a model)
class AssetHit(val ref: String, val type: String, val name: String, val tags: List<String>, val categories: List<String>, val dims: String?, val local: Boolean = false, val tris: Long = -1L) {
    fun line(): String = "$ref ($type) $name" + (if (local) " [on phone]" else "") + (dims?.let { " [$it]" } ?: "") + if (tags.isNotEmpty()) " - " + tags.take(8).joinToString(", ") else ""
}

class PbrSet(val albedo: Img, val normal: Img?, val rough: Img?, val ao: Img?, val metal: Img?, val tileMeters: Float, val dxNormal: Boolean)

object AssetStore {

    const val PH_CREDIT = "Powered by Poly Haven (polyhaven.com, CC0)"

    // per model (download of the .gltf + .bin + textures at 1k, triangles): no limit since 2026-12-28
    // (was 1536 MB and 20_000_000L). A single file can still not be over 2 GB: it is memory-mapped.
    // The geometry streams to disk and the GPU (never the Java heap), so big scans work;
    // past HEAVY_TRIS the model only says "use few copies".
    const val MAX_MODEL_MB = Int.MAX_VALUE
    const val MAX_MODEL_TRIS = Long.MAX_VALUE
    const val HEAVY_TRIS = 1_500_000L

    // the short form shown under the image in the chat
    fun shortCredit(c: String): String = when {
        c.startsWith("Powered by Poly Haven") -> "Powered by Poly Haven"
        c.startsWith("Terrain:") -> "Terrain: Mapzen, USGS, NOAA, Copernicus"
        c.startsWith("Place search") -> "© OpenStreetMap contributors"
        else -> c.substringBefore(" (").take(60)
    }
    private const val API = "https://api.polyhaven.com"
    private const val WEEK = 7L * 24 * 3600 * 1000

    // bytes fetched from the network for the scene being parsed (logged per scene)
    private val netBytes = ThreadLocal<LongArray>()
    fun beginNetCount() { netBytes.set(longArrayOf(0L, 0L)) }
    fun endNetCount(): LongArray = (netBytes.get() ?: longArrayOf(0L, 0L)).also { netBytes.remove() }
    private fun downloaded(n: Long, url: String, ms: Long) {
        netBytes.get()?.let { it[0] += n; it[1]++ }
        // listings and tiny files stay quiet; real downloads are logged
        if (n >= 256 * 1024) AssetEnv.log("downloaded ${url.substringAfterLast('/').take(70)}: ${"%.1f".format(n / 1048576.0)} MB in ${"%.1f".format(ms / 1000.0)} s")
    }

    // credits for the render in progress (BabyDraw collects them per drawing)
    private val credits = ThreadLocal<LinkedHashSet<String>>()
    fun beginCredits() { credits.set(LinkedHashSet()) }
    fun endCredits(): List<String> = (credits.get()?.toList() ?: emptyList()).also { credits.remove() }
    fun credit(s: String) { credits.get()?.add(s) }

    private val lock = Any()
    // decoded pixels live in native memory (Px) and the caches are capped by bytes,
    // not by count - a scanned tree's textures alone are ~100 MB. The budget comes
    // from the phone's RAM (AssetEnv.pixelBudget); the newest entry always stays.
    private val heapCap: Long get() = AssetEnv.pixelBudget
    private fun imgBytes(i: Img?): Long = if (i == null) 0L else i.argb.size * 4L
    private fun bytesOf(m: MeshModel): Long = m.mats.sumOf { imgBytes(it.baseTex) + imgBytes(it.mrTex) + imgBytes(it.nrmTex) + imgBytes(it.occTex) + imgBytes(it.emiTex) }
    private fun bytesOf(t: PbrSet): Long = imgBytes(t.albedo) + imgBytes(t.normal) + imgBytes(t.rough) + imgBytes(t.ao) + imgBytes(t.metal)
    private class ByteLru<V>(val weigh: (V) -> Long, val cap: () -> Long) : LinkedHashMap<String, V>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, V>?): Boolean {
            // drop the oldest until the rest fits (removeEldestEntry can only drop one)
            var total = values.sumOf { weigh(it) }
            val it = entries.iterator()
            while (total > cap() && size > 1 && it.hasNext()) { val x = it.next(); total -= weigh(x.value); it.remove() }
            return false
        }
    }
    private val memModels = ByteLru<MeshModel>({ bytesOf(it) }, { heapCap })
    private val memHdr = object : LinkedHashMap<String, HdrImage>(4, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, HdrImage>?) = size > 2 }
    private val memTex = ByteLru<PbrSet>({ bytesOf(it) }, { heapCap / 3 })

    // the phone is short of memory: keep only `fraction` of the budget for now
    fun trimMemory(fraction: Float) = synchronized(lock) {
        for (m in listOf<ByteLru<*>>(memModels, memTex)) {
            @Suppress("UNCHECKED_CAST") val bl = m as ByteLru<Any>
            var total = bl.values.sumOf { bl.weigh(it) }
            val keep = (heapCap * fraction.coerceIn(0f, 1f)).toLong()
            val it = bl.entries.iterator()
            while (total > keep && it.hasNext()) { val x = it.next(); total -= bl.weigh(x.value); it.remove() }
        }
        if (fraction <= 0f) memHdr.clear()
    }

    // bytes of decoded pixels held right now (shown in logs / settings)
    fun memoryBytes(): Long = synchronized(lock) { memModels.values.sumOf { bytesOf(it) } + memTex.values.sumOf { bytesOf(it) } }
    private val memHf = object : LinkedHashMap<String, Heightfield>(4, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Heightfield>?) = size > 3 }
    private val indexMem = HashMap<String, JV.Obj>()
    // the credit line of every asset in the memory caches (re-credited on a cache hit)
    private val creditOf = HashMap<String, String>()
    private fun hit(k: String) { creditOf[k]?.let { credit(it) } }

    // ---- refs ---------------------------------------------------------------
    class Ref(val source: String, val pack: String?, val id: String) {
        override fun toString() = when (source) { "pack" -> "pack:$pack/$id"; "polyhaven" -> "polyhaven:$id"; else -> "$source:$id" }
    }

    fun parseRef(s0: String): Ref? {
        val s = s0.trim()
        if (s.isEmpty()) return null
        val lower = s.lowercase()
        return when {
            lower.startsWith("polyhaven:") || lower.startsWith("ph:") || lower.startsWith("poly:") -> Ref("polyhaven", null, s.substringAfter(':').trim().lowercase())
            lower.startsWith("pack:") -> { val r = s.substringAfter(':'); val p = r.substringBefore('/', ""); Ref("pack", p.ifEmpty { null }, r.substringAfter('/')) }
            AssetSources.sourceOf(lower.substringBefore(':')) != null -> Ref(AssetSources.sourceOf(lower.substringBefore(':'))!!, null, s.substringAfter(':').trim().removePrefix("3d_package:"))
            lower.startsWith("http") -> null
            s.contains(':') -> null
            else -> Ref("polyhaven", null, lower)
        }?.takeIf { it.id.matches(Regex("[A-Za-z0-9_.\\-]{1,96}")) }
    }

    // ---- disk cache -----------------------------------------------------------
    internal fun dir(): File {
        val d = File(AssetEnv.cacheDir ?: throw AssetException("asset cache not set up"), "babydraw_assets")
        if (!d.exists()) d.mkdirs()
        return d
    }

    internal fun key(url: String): String {
        val md = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        val ext = url.substringAfterLast('/').substringAfterLast('.', "bin").substringBefore('?').take(5).lowercase().filter { it.isLetterOrDigit() }
        return md.joinToString("") { "%02x".format(it) } + "." + ext.ifEmpty { "bin" }
    }

    // big files: streamed to the disk cache, returned as the cached file
    // cacheKey: the name the file is stored under (signed download links change every time)
    fun fetchFile(url: String, maxBytes: Long = MAX_MODEL_MB * 1024L * 1024L, timeoutMs: Int = 30_000, cacheKey: String = url): File {
        val f = File(dir(), key(cacheKey))
        fileLog.get()?.add(f.name)
        if (f.exists() && f.length() > 0) { f.setLastModified(System.currentTimeMillis()); return f }
        val net = AssetEnv.net ?: throw AssetException("no network access for assets")
        val tmp = File(dir(), f.name + ".part")
        val t0 = System.currentTimeMillis()
        AssetEnv.log("downloading ${url.substringAfterLast('/').take(70)} ...")
        try { net.download(url, AssetEnv.userAgent, timeoutMs, tmp, maxBytes) } catch (e: Exception) {
            tmp.delete()
            AssetEnv.log("download FAILED ${url.substringAfterLast('/').take(70)}: ${e.message?.take(100)}")
            throw AssetException("download failed (${e.message?.take(100) ?: e.javaClass.simpleName}): ${url.substringAfterLast('/').take(60)}")
        }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        downloaded(f.length(), url, System.currentTimeMillis() - t0)
        trim()
        return f
    }

    // read-only memory map (does not count against the app's Java heap)
    fun mapped(f: File): java.nio.ByteBuffer = java.io.RandomAccessFile(f, "r").use { r -> r.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, r.length()) }

    // GET with the disk cache. maxAgeMs: refetch when older (stale copy used if the network fails)
    // headers: API keys (the cache is keyed by the URL alone)
    fun fetch(url: String, maxBytes: Int = 64 * 1024 * 1024, timeoutMs: Int = 25_000, maxAgeMs: Long = Long.MAX_VALUE, headers: Map<String, String> = emptyMap()): ByteArray {
        val f = File(dir(), key(url))
        fileLog.get()?.add(f.name)
        val now = System.currentTimeMillis()
        if (f.exists() && f.length() > 0 && now - f.lastModified() < maxAgeMs) {
            if (maxAgeMs == Long.MAX_VALUE) f.setLastModified(now)
            return f.readBytes()
        }
        val net = AssetEnv.net ?: throw AssetException("no network access for assets")
        val t0 = System.currentTimeMillis()
        val bytes = try { if (headers.isEmpty()) net.get(url, AssetEnv.userAgent, timeoutMs, maxBytes) else net.get(url, AssetEnv.userAgent, timeoutMs, maxBytes, headers) } catch (e: Exception) {
            AssetEnv.log("download FAILED ${url.substringAfterLast('/').take(70)}: ${e.message?.take(100)}")
            if (f.exists() && f.length() > 0) return f.readBytes()
            throw AssetException("download failed (${e.message?.take(100) ?: e.javaClass.simpleName}): ${url.substringAfterLast('/').take(60)}")
        }
        try {
            val tmp = File(dir(), f.name + ".part")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            trim()
        } catch (_: Exception) {}
        downloaded(bytes.size.toLong(), url, System.currentTimeMillis() - t0)
        return bytes
    }

    // over the cap (or the phone low on space): leftovers first, then assets the user didn't keep, oldest first
    private fun trim() {
        val d = dir()
        val used = cacheBytes()
        var cap = if (AssetEnv.maxCacheMb == Int.MAX_VALUE) Long.MAX_VALUE else AssetEnv.maxCacheMb.toLong() * 1024 * 1024
        val lack = AssetEnv.minFreeMb.toLong() * 1024 * 1024 - d.usableSpace
        if (lack > 0) cap = minOf(cap, (used - lack).coerceAtLeast(0))
        if (cap != Long.MAX_VALUE) AssetLibrary.trim(cap)
    }

    fun cacheBytes(): Long = try { dir().listFiles()?.sumOf { it.length() } ?: 0L } catch (_: Exception) { 0L }

    // "Clear" in Settings: everything except the assets marked keep (and their packs)
    fun clearCache() {
        AssetLibrary.deleteUnpinned()
        try { val owned = AssetLibrary.ownedFiles(); dir().listFiles()?.forEach { if (it.name != AssetLibrary.FILE && it.name != AssetSources.MEMO_FILE && it.name !in owned) it.delete() } } catch (_: Exception) {}
        synchronized(lock) { memModels.clear(); memHdr.clear(); memTex.clear(); memHf.clear(); indexMem.clear(); creditOf.clear() }
    }

    // the baked geometry of a model (belongs to the model's library entry)
    internal fun geoFile(url: String): File {
        val f = File(dir(), key(url) + ".geo")
        fileLog.get()?.let { it.add(f.name); it.add(f.name + ".txt"); it.addAll(MeshLod.fileNames(f.name)) }
        return f
    }

    // drop an asset from the memory caches (it was deleted from the library)
    fun forget(ref: String) = synchronized(lock) {
        for (m in listOf<MutableMap<String, *>>(memModels, memHdr, memTex, memHf)) m.keys.removeAll { it.startsWith("$ref@") || it == ref }
    }

    // every file fetched inside block becomes part of library entry ref
    private val fileLog = ThreadLocal<MutableSet<String>?>()
    // a file made here (unzipped from a download) belongs to the asset being loaded
    internal fun logFile(name: String) { fileLog.get()?.add(name) }
    // the cached copy stored under cacheKey, if there is one
    internal fun cached(cacheKey: String): File? = File(dir(), key(cacheKey)).takeIf { it.exists() && it.length() > 0 }?.also { logFile(it.name); it.setLastModified(System.currentTimeMillis()) }
    private fun <T> asset(ref: String, type: String, source: String, pin: Boolean = false, block: () -> T): T {
        val outer = fileLog.get()
        val log = HashSet<String>()
        fileLog.set(log)
        try {
            val r = block()
            val name = try { if (source == "polyhaven") phIndex(type + "s")[ref.substringAfter(':')].obj()?.get("name").str() else AssetSources.nameOf(ref) } catch (_: Exception) { null }
            AssetLibrary.record(ref, type, name ?: ref.substringAfterLast('/').substringAfter(':'), source, log, pin)
            return r
        } finally {
            fileLog.set(outer)
            outer?.addAll(log)
        }
    }

    private fun json(url: String, maxAgeMs: Long): JV.Obj {
        val b = fetch(url, 16 * 1024 * 1024, 20_000, maxAgeMs)
        return LenientJson.parseAny(String(b, Charsets.UTF_8), Diagnostics()) as? JV.Obj ?: throw AssetException("unreadable listing")
    }

    // ---- Poly Haven -------------------------------------------------------------
    // type: hdris | textures | models
    fun phIndex(type: String): JV.Obj = synchronized(lock) {
        indexMem[type]?.let { return it }
        val j = json("$API/assets?t=$type", WEEK)
        indexMem[type] = j
        j
    }

    fun phFiles(id: String): JV.Obj = json("$API/files/$id", 4 * WEEK)

    private fun phType(id: String): String? {
        for (t in listOf("hdris", "textures", "models")) {
            try { if (phIndex(t)[id] != null) return t } catch (_: Exception) {}
        }
        return null
    }

    // hdri | texture | model for an asset ref, null when unknown (offline, bad id)
    fun typeOf(refS: String): String? {
        val r = parseRef(refS) ?: return null
        if (r.source == "pack") return try { packAsset(r).second.type.lowercase().removeSuffix("s") } catch (_: Exception) { null }
        AssetSources.typeOf(r)?.let { return it }
        return phType(r.id)?.removeSuffix("s")
    }

    // "kloofendal_misty_morning" -> "polyhaven:kloofendal_misty_morning_puresky" when
    // Poly Haven has the sky-only version of the same photo (models drop the suffix)
    fun pureSkyOf(refS: String): String? {
        val r = parseRef(refS) ?: return null
        if (r.source != "polyhaven" || r.id.endsWith("_puresky")) return null
        val idx = try { phIndex("hdris") } catch (_: Exception) { return null }
        return listOf(r.id + "_puresky", r.id.replace(Regex("_\\d+k$"), "") + "_puresky").firstOrNull { idx[it] != null }?.let { "polyhaven:$it" }
    }

    // an HDRI that is mostly open sky (no forest / street / room around the camera).
    // null = unknown. Photos taken inside a forest look like a pasted backdrop behind
    // a scene that has its own ground and trees.
    fun hdriIsSky(refS: String): Boolean? {
        val r = parseRef(refS) ?: return null
        if (r.source != "polyhaven") return null
        val o = try { phIndex("hdris")[r.id].obj() } catch (_: Exception) { null } ?: return null
        val cats = o["categories"].arr()?.list?.mapNotNull { it.str()?.lowercase() } ?: emptyList()
        return r.id.contains("sky") || cats.any { it == "skies" || it.contains("pure") }
    }

    // ---- packs --------------------------------------------------------------------
    class PackAsset(val id: String, val type: String, val url: String, val tags: List<String>, val name: String, val include: Map<String, String>)
    class Pack(val name: String, val credit: String, val assets: List<PackAsset>)

    // why each pack URL did or didn't load (shown in search results)
    val packStatus = java.util.concurrent.ConcurrentHashMap<String, String>()

    // github.com/<u>/<r>/blob/<branch>/<path> -> the raw file
    fun rawUrl(u: String): String {
        val m = Regex("^https://github\\.com/([^/]+)/([^/]+)/blob/(.+)$").find(u.trim()) ?: return u.trim()
        return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
    }

    fun packs(): List<Pack> = AssetEnv.packUrls.mapNotNull { u0 ->
        val u = rawUrl(u0)
        try {
            val bytes = fetch(u, 16 * 1024 * 1024, 20_000, WEEK)
            val txt = String(bytes, Charsets.UTF_8).trimStart()
            if (txt.startsWith("<")) {
                packStatus[u0] = "is a web page, not a pack manifest (a JSON file with \"assets\"). Poly Haven collections need no pack - search them with polyhaven ids."
                return@mapNotNull null
            }
            val j = LenientJson.parseAny(txt, Diagnostics()) as? JV.Obj ?: run { packStatus[u0] = "is not JSON"; return@mapNotNull null }
            val base = u.substringBeforeLast('/') + "/"
            val name = j["name"].str() ?: u.substringAfterLast('/').substringBefore('.')
            Pack(name, j["credit"].str() ?: "$name (CC0)", j["assets"].arr()?.list?.mapNotNull { a ->
                val o = a.obj() ?: return@mapNotNull null
                val id = o["id"].str() ?: return@mapNotNull null
                val file = (o["url"] ?: o["file"]).str() ?: return@mapNotNull null
                fun abs(x: String) = if (x.startsWith("http")) x else base + x
                PackAsset(id, o["type"].str() ?: "model", abs(file), o["tags"].arr()?.list?.mapNotNull { it.str() } ?: emptyList(),
                    o["name"].str() ?: id, o["include"].obj()?.map?.mapNotNull { (k, v) -> v.str()?.let { k to abs(it) } }?.toMap() ?: emptyMap())
            } ?: emptyList()).also { pk ->
                packStatus[u0] = if (pk.assets.isEmpty()) "loaded but lists no assets (needs \"assets\":[{\"id\",\"type\",\"url\"}])" else "ok: '${pk.name}', ${pk.assets.size} assets"
            }
        } catch (e: Exception) { packStatus[u0] = "failed: ${e.message?.take(100)}"; null }
    }

    // pack URL -> its loaded pack (null when it didn't load; see packStatus)
    fun packFor(url: String): Pack? {
        val all = packs()
        val i = AssetEnv.packUrls.indexOf(url)
        val okBefore = AssetEnv.packUrls.take(maxOf(i, 0)).count { packStatus[it]?.startsWith("ok") == true }
        return if (i >= 0 && packStatus[url]?.startsWith("ok") == true) all.getOrNull(okBefore) else null
    }

    // download every asset of a pack and keep it (never trimmed); progress(done, total)
    fun downloadPack(url: String, progress: (Int, Int) -> Unit = { _, _ -> }): String {
        val p = packFor(url) ?: return "Pack didn't load: ${packStatus[url] ?: "unknown"}"
        var ok = 0; val failed = ArrayList<String>()
        p.assets.forEachIndexed { i, a ->
            progress(i, p.assets.size)
            val ref = "pack:${p.name}/${a.id}"
            try {
                when (a.type.removeSuffix("s")) {
                    "hdri" -> hdri(ref)
                    else -> model(ref)
                }
                AssetLibrary.setPinned(ref, true); ok++
            } catch (e: Exception) { failed.add("${a.id} (${e.message?.take(60)})") }
        }
        progress(p.assets.size, p.assets.size)
        return "'${p.name}': $ok of ${p.assets.size} downloaded and kept" + if (failed.isNotEmpty()) ". Failed: " + failed.take(5).joinToString("; ") else ""
    }

    fun deletePack(url: String): String {
        val p = packFor(url) ?: return "Pack not loaded"
        AssetLibrary.deleteSource("pack:${p.name}")
        return "'${p.name}' removed from the phone"
    }

    fun packDownloaded(url: String): Int = packFor(url)?.let { p -> p.assets.count { AssetLibrary.has("pack:${p.name}/${it.id}") } } ?: 0

    private fun packAsset(r: Ref): Pair<Pack, PackAsset> {
        for (p in packs()) {
            if (r.pack != null && !p.name.equals(r.pack, true)) continue
            p.assets.firstOrNull { it.id.equals(r.id, true) }?.let { return p to it }
        }
        throw AssetException("pack asset '${r.pack ?: "?"}/${r.id}' not found (packs: ${packs().joinToString { it.name }.ifEmpty { "none set up" }})")
    }

    // ---- search -------------------------------------------------------------------
    fun search(query: String, type: String?, limit: Int = 12): List<AssetHit> = searchScored(query, type, limit).map { it.second }

    // hits with their match score (higher = better), best first
    // core: the few words that name the thing ("pine tree") - live sources (Sketchfab,
    // Poly Pizza, Smithsonian) get only these; a whole scene sentence makes them fail
    fun searchScored(query: String, type: String?, limit: Int = 12, core: List<String>? = null): List<Pair<Int, AssetHit>> {
        val toks = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }
        val types = when (type?.lowercase()?.trim()) {
            null, "", "any", "all", "asset", "assets" -> listOf("hdris", "textures", "models")
            "hdri", "hdris", "sky", "env", "environment" -> listOf("hdris")
            "texture", "textures", "material", "materials" -> listOf("textures")
            else -> listOf("models")
        }
        val scored = ArrayList<Pair<Int, AssetHit>>()
        heavyHidden = 0
        var failed = 0; var why: String? = null
        for (t in types) {
            val idx = try { phIndex(t) } catch (e: Exception) { failed++; why = e.message; continue }
            for ((id, v) in idx.map) {
                val o = v.obj() ?: continue
                val name = o["name"].str() ?: id
                val tags = o["tags"].arr()?.list?.mapNotNull { it.str()?.lowercase() } ?: emptyList()
                val cats = o["categories"].arr()?.list?.mapNotNull { it.str()?.lowercase() } ?: emptyList()
                var s = 0
                for (tk in toks) {
                    if (id.contains(tk)) s += 3
                    if (name.lowercase().contains(tk)) s += 2
                    if (tags.any { it == tk }) s += 4 else if (tags.any { it.contains(tk) }) s += 1
                    if (cats.any { it == tk }) s += 3 else if (cats.any { it.contains(tk) }) s += 1
                }
                if (toks.isNotEmpty() && s == 0) continue
                val dims = o["dimensions"].arr()?.list?.mapNotNull { it.num() }?.takeIf { it.isNotEmpty() }?.let { d ->
                    if (t == "textures") "%.1f x %.1f m tile".format(d[0] / 1000, d.getOrElse(1) { d[0] } / 1000)
                    else "bounding box " + d.joinToString(" x ") { "%.2f".format(it / 1000) } + " m (use \"height\" to size it)"
                }
                val dl = o["download_count"].num()?.toInt() ?: 0
                // heavy models (scanned trees are often 500k+ triangles) need few copies;
                // the ones a phone can't load at all are left out of the results
                val poly = o["polycount"].num()?.toLong()
                if (t == "models" && poly != null && poly > MAX_MODEL_TRIS) { heavyHidden++; continue }
                val local0 = AssetLibrary.has("polyhaven:$id")
                // ~52 bytes a triangle on disk (pine_tree_01: 17.4M tris = 905 MB)
                val polyNote = if (poly != null && poly > HEAVY_TRIS) (if (local0) " - heavy scan, on the phone (no download)" else " - HEAVY SCAN: ~${poly * 52 / 1_000_000} MB first download (minutes) - prefer a lighter model unless the user wants this one") else ""
                val dims2 = if (poly != null && poly > 0) (dims?.let { "$it, " } ?: "") + (if (poly >= 1000) "${poly / 1000}k" else "$poly") + " tris" + polyNote else dims
                val local = AssetLibrary.has("polyhaven:$id")
                // already on the phone: no download, so it ranks a little higher
                // a huge scan not on the phone yet ranks below lighter matches
                val heavyAway = poly != null && poly > HEAVY_TRIS && !local
                scored.add(((s + (if (local) 2 else 0) - (if (heavyAway) 4 else 0)) * 100000 + dl.coerceAtMost(99999)) to AssetHit("polyhaven:$id", t.removeSuffix("s"), name, tags, cats, dims2, local, poly ?: -1L))
            }
        }
        for (p in packs()) for (a in p.assets) {
            if (types.none { it.removeSuffix("s") == a.type.removeSuffix("s") }) continue
            var s = 0
            for (tk in toks) { if (a.id.lowercase().contains(tk)) s += 3; if (a.tags.any { it.lowercase() == tk }) s += 4; if (a.name.lowercase().contains(tk)) s += 2 }
            if (toks.isNotEmpty() && s == 0) continue
            scored.add((s * 100000 + 50000) to AssetHit("pack:${p.name}/${a.id}", a.type, a.name, a.tags, emptyList(), null, AssetLibrary.has("pack:${p.name}/${a.id}")))
        }
        // the other free sources (ambientCG textures; Sketchfab / Poly Pizza / Smithsonian
        // models when their key is set). A source that is down just adds nothing.
        try { scored.addAll(AssetSources.search(toks, "textures" in types, "models" in types, (core?.map { it.lowercase() }?.filter { it.length >= 2 } ?: toks).distinct().take(3))) } catch (_: Exception) {}
        // every listing failed: say why instead of pretending nothing matched
        if (failed == types.size && scored.isEmpty()) throw AssetException("asset store unavailable: ${why?.take(120) ?: "unknown"}")
        return scored.sortedByDescending { it.first }.take(limit)
    }

    // models left out of the last search for being too heavy (thread-confined: one search at a time)
    @Volatile var heavyHidden = 0

    // best Poly Haven match for a word (terrain layers that ask for "auto")
    fun firstMatch(query: String, type: String): String? = search(query, type, 1).firstOrNull()?.ref

    // ---- HDRI ------------------------------------------------------------------------
    fun hdri(refS: String, res: String = "2k"): HdrImage {
        val r = parseRef(refS) ?: throw AssetException("bad HDRI ref '$refS' (use polyhaven:<id>)")
        if (r.source != "polyhaven" && r.source != "pack") throw AssetException("'$r' is not an HDRI - skies come from Poly Haven (polyhaven:<id>)")
        val k = "$r@$res"
        synchronized(lock) { memHdr[k]?.let { hit(k); AssetLibrary.touch(r.toString()); return it } }
        val bytes = asset(r.toString(), "hdri", if (r.source == "pack") "pack:${r.pack}" else "polyhaven") { if (r.source == "pack") {
            val (p, a) = packAsset(r); credit(p.credit); synchronized(lock) { creditOf[k] = p.credit }; fetch(a.url)
        } else {
            val files = phFiles(r.id)
            val h = files["hdri"].obj() ?: throw AssetException("'${r.id}' is not a Poly Haven HDRI")
            val url = pickRes(h, res)?.obj()?.get("hdr").obj()?.get("url").str() ?: throw AssetException("no .hdr file for '${r.id}'")
            credit(PH_CREDIT); synchronized(lock) { creditOf[k] = PH_CREDIT }
            fetch(url)
        } }
        val img = Hdr.decode(bytes)
        synchronized(lock) { memHdr[k] = img }
        return img
    }

    // ---- PBR textures ---------------------------------------------------------------
    fun texture(refS: String, res: String = "1k", codec: ImageCodec? = AssetEnv.codec): PbrSet {
        val r = parseRef(refS) ?: throw AssetException("bad texture ref '$refS'")
        val k = "$r@$res"
        synchronized(lock) { memTex[k]?.let { hit(k); AssetLibrary.touch(r.toString()); return it } }
        val c = codec ?: throw AssetException("no image decoder")
        if (r.source == "pack") throw AssetException("pack textures are not supported yet - use polyhaven:<id>")
        if (r.source == "ambientcg") return asset(r.toString(), "texture", "ambientcg") {
            val set = AssetSources.texture(r, res, c)
            credit(AssetSources.ACG_CREDIT); synchronized(lock) { creditOf[k] = AssetSources.ACG_CREDIT; memTex[k] = set }
            set
        }
        if (r.source != "polyhaven") throw AssetException("'$r' is a model, not a texture - place it as {\"model\":\"$r\"}")
        return asset(r.toString(), "texture", "polyhaven") { textureLoad(r, k, res, c) }
    }

    private fun textureLoad(r: Ref, k: String, res: String, c: ImageCodec): PbrSet {
        val files = phFiles(r.id)
        val maps = HashMap<String, JV.Obj>()
        for ((key, v) in files.map) v.obj()?.let { maps[key.lowercase()] = it }
        fun url(vararg names: String): String? {
            for (n in names) {
                val m = maps[n] ?: continue
                val rr = pickRes(m, res)?.obj() ?: continue
                (rr["jpg"] ?: rr["png"]).obj()?.get("url").str()?.let { return it }
            }
            return null
        }
        val albU = url("diffuse", "diff", "albedo", "col", "color", "basecolor") ?: throw AssetException("'${r.id}' is not a Poly Haven texture (no diffuse map)")
        val nGl = url("nor_gl")
        val nrmU = nGl ?: url("nor_dx", "normal", "nor")
        val armU = url("arm")
        val roughU = if (armU == null) url("rough", "roughness") else null
        val aoU = if (armU == null) url("ao") else null
        val metalU = if (armU == null) url("metal", "metallic", "metalness") else null
        credit(PH_CREDIT); synchronized(lock) { creditOf[k] = PH_CREDIT }
        fun img(u: String?): Img? = u?.let { c.decode(fetch(it), 1024) }
        val alb = img(albU) ?: throw AssetException("texture '${r.id}' could not be decoded")
        val arm = img(armU)
        val dims = try { phIndex("textures")[r.id].obj()?.get("dimensions").arr()?.list?.firstOrNull()?.num()?.toFloat()?.div(1000f) } catch (_: Exception) { null }
        val set = if (arm != null) {
            // split ARM (R = ao, G = rough, B = metal) so every set has the same shape
            PbrSet(alb, img(nrmU), Img(arm.w, arm.h) { val g = (arm.argb[it] ushr 8) and 0xFF; (0xFF shl 24) or (g shl 16) or (g shl 8) or g },
                Img(arm.w, arm.h) { val v = (arm.argb[it] ushr 16) and 0xFF; (0xFF shl 24) or (v shl 16) or (v shl 8) or v },
                Img(arm.w, arm.h) { val v = arm.argb[it] and 0xFF; (0xFF shl 24) or (v shl 16) or (v shl 8) or v },
                (dims ?: 2f).coerceIn(0.05f, 50f), nGl == null && nrmU != null)
        } else PbrSet(alb, img(nrmU), img(roughU), img(aoU), img(metalU), (dims ?: 2f).coerceIn(0.05f, 50f), nGl == null && nrmU != null)
        synchronized(lock) { memTex[k] = set }
        return set
    }

    // ---- models -------------------------------------------------------------------------
    fun model(refS: String, res: String = "1k", codec: ImageCodec? = AssetEnv.codec): MeshModel {
        val r = parseRef(refS) ?: throw AssetException("bad model ref '$refS'")
        val k = "$r@$res"
        synchronized(lock) { memModels[k]?.let { hit(k); AssetLibrary.touch(r.toString()); return it } }
        if (AssetSources.isModelSource(r.source)) {
            val m = asset(r.toString(), "model", r.source) {
                val (mm, cr) = AssetSources.model(r, codec)
                credit(cr); synchronized(lock) { creditOf[k] = cr }
                mm
            }
            synchronized(lock) { memModels[k] = m }
            return m
        }
        if (r.source == "ambientcg") throw AssetException("'$r' is a texture, not a model - use it as {\"material\":{\"texture\":\"$r\"}}")
        val m = asset(r.toString(), "model", if (r.source == "pack") "pack:${r.pack ?: ""}" else "polyhaven") { if (r.source == "pack") {
            val (p, a) = packAsset(r)
            credit(p.credit); synchronized(lock) { creditOf[k] = p.credit }
            val base = a.url.substringBeforeLast('/') + "/"
            Gltf.load(a.id, mapped(fetchFile(a.url)), { rel -> mapped(fetchFile(a.include[rel] ?: (base + rel))) }, codec, geoFile(a.url), maxTris = MAX_MODEL_TRIS).also { it.lods() }
        } else {
            val files = phFiles(r.id)
            val g = files["gltf"].obj() ?: throw AssetException("'${r.id}' is not a Poly Haven model (or has no glTF)")
            val gg = pickRes(g, res)?.obj()?.get("gltf").obj() ?: throw AssetException("no glTF for '${r.id}'")
            val url = gg["url"].str() ?: throw AssetException("no glTF url for '${r.id}'")
            val inc = HashMap<String, String>()
            gg["include"].obj()?.map?.forEach { (path, v) -> v.obj()?.get("url").str()?.let { inc[path] = it } }
            // check before downloading: the API lists every file's size, the index the triangles
            val bytes = (gg["size"].num() ?: 0.0) + (gg["include"].obj()?.map?.values?.sumOf { it.obj()?.get("size").num() ?: 0.0 } ?: 0.0)
            if (bytes > MAX_MODEL_MB * 1024.0 * 1024.0)
                throw AssetException("'${r.id}' is ${"%.0f".format(bytes / 1048576)} MB at $res (phone limit $MAX_MODEL_MB MB) - pick a lighter model")
            val tris = try { phIndex("models")[r.id].obj()?.get("polycount").num()?.toLong() } catch (_: Exception) { null }
            if (tris != null && tris > MAX_MODEL_TRIS)
                throw AssetException("'${r.id}' has ${tris / 1000}k triangles (phone limit ${MAX_MODEL_TRIS / 1000}k) - pick a lighter model")
            val base = url.substringBeforeLast('/') + "/"
            credit(PH_CREDIT); synchronized(lock) { creditOf[k] = PH_CREDIT }
            Gltf.load(r.id, mapped(fetchFile(url)), { rel ->
                val u = inc[rel] ?: inc.entries.firstOrNull { it.key.substringAfterLast('/') == rel.substringAfterLast('/') }?.value ?: (base + rel)
                mapped(fetchFile(u))
            }, codec, geoFile(url), maxTris = MAX_MODEL_TRIS).also { it.lods() }
        } }
        synchronized(lock) { memModels[k] = m }
        return m
    }

    // ---- real terrain -------------------------------------------------------------------
    fun heightfield(lat: Double, lon: Double, sizeM: Float, n: Int, label: String, codec: ImageCodec? = AssetEnv.codec): Heightfield {
        val k = "%.5f,%.5f,%.0f,%d".format(java.util.Locale.US, lat, lon, sizeM, n)
        val lref = "terrain:" + label.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)
        synchronized(lock) { memHf[k]?.let { hit(k); AssetLibrary.touch(lref); return it } }
        val c = codec ?: throw AssetException("no image decoder")
        val hf = asset(lref, "terrain", "terrain") { Elevation.build(lat, lon, sizeM, n, label) { z, x, y ->
            try { c.decode(fetch(Elevation.tileUrl(z, x, y), 2 * 1024 * 1024, 20_000), 0) } catch (_: Exception) { null }
        } }
        credit(Elevation.CREDIT)
        synchronized(lock) { memHf[k] = hf; creditOf[k] = Elevation.CREDIT }
        return hf
    }

    // {"1k":{...},"2k":{...}} -> the asked resolution, else the nearest smaller, else the smallest
    private fun pickRes(o: JV.Obj, res: String): JV? {
        o[res]?.let { return it }
        fun kOf(s: String) = s.lowercase().removeSuffix("k").toIntOrNull()
        val want = kOf(res) ?: 1
        val ks = o.map.keys.mapNotNull { k -> kOf(k)?.let { it to k } }.sortedBy { it.first }
        val lower = ks.lastOrNull { it.first <= want } ?: ks.firstOrNull()
        return lower?.let { o[it.second] }
    }
}
