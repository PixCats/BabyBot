package baby.bot.draw.assets

import java.io.File

// ============================================================
// BabyDraw assets: the platform plumbing the asset layer needs, as small
// interfaces so the whole layer stays pure Kotlin (JVM-tested). The app
// installs Android implementations at start-up (AndroidAssets.install):
//
//   Net         HTTPS GET with a User-Agent, a timeout and a size cap
//   ImageCodec  JPG/PNG bytes -> ARGB pixels (optionally downscaled)
//   Geocoder    place name -> latitude/longitude
//
// Nothing here runs on the UI thread: assets are fetched while a 3D scene
// is being parsed, which already happens on the render worker.
// ============================================================

// Pixels live OUTSIDE the Java heap (512 MB max per app on Android): RGBA bytes in
// a native buffer from AssetEnv.pixelAlloc (shared memory on the phone), which is
// also exactly what glTexImage wants. px[i] / px[i] = v read and write ARGB ints,
// so the code that works on pixels doesn't care where they live.
class Px(val buf: java.nio.ByteBuffer) {
    val size: Int get() = buf.capacity() / 4
    operator fun get(i: Int): Int {
        val v = buf.getInt(i * 4)                  // little endian: A B G R
        return (v and 0xFF00FF00.toInt()) or ((v and 0xFF) shl 16) or ((v ushr 16) and 0xFF)
    }
    operator fun set(i: Int, c: Int) {
        buf.putInt(i * 4, (c and 0xFF00FF00.toInt()) or ((c and 0xFF) shl 16) or ((c ushr 16) and 0xFF))
    }
    operator fun iterator(): IntIterator = object : IntIterator() {
        var i = 0
        override fun hasNext() = i < size
        override fun nextInt() = get(i++)
    }
    // the RGBA bytes from the start (a new view: safe to hand to GL)
    fun rgba(): java.nio.ByteBuffer = buf.duplicate().order(java.nio.ByteOrder.nativeOrder()).also { it.rewind() }

    companion object {
        fun alloc(n: Int): Px = Px(AssetEnv.pixelAlloc(n * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN))
        fun of(a: IntArray): Px = alloc(a.size).also { p -> for (i in a.indices) p[i] = a[i] }
    }
}

class Img(val w: Int, val h: Int, val argb: Px) {
    constructor(w: Int, h: Int, a: IntArray) : this(w, h, Px.of(a))
    // filled by f(index) without a heap array in between
    constructor(w: Int, h: Int, f: (Int) -> Int) : this(w, h, Px.alloc(w * h).also { p -> for (i in 0 until w * h) p[i] = f(i) })
    val bytes: Long get() = w.toLong() * h * 4
}

interface Net {
    // throws java.io.IOException on any failure (HTTP status >= 400 included)
    fun get(url: String, userAgent: String, timeoutMs: Int, maxBytes: Int): ByteArray
    // with request headers (API keys); they go only to the URL's own host, never along a redirect elsewhere
    fun get(url: String, userAgent: String, timeoutMs: Int, maxBytes: Int, headers: Map<String, String>): ByteArray = get(url, userAgent, timeoutMs, maxBytes)
    // big files (model geometry, hundreds of MB): stream straight to disk
    fun download(url: String, userAgent: String, timeoutMs: Int, dest: File, maxBytes: Long) {
        dest.writeBytes(get(url, userAgent, timeoutMs, maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
    }
}

interface ImageCodec {
    // null when the bytes are not a readable image. maxSide > 0 downsamples
    // (power-of-two steps are fine) so the longest side is <= maxSide.
    fun decode(bytes: ByteArray, maxSide: Int): Img?
}

interface Geocoder {
    // [lat, lon] or null
    fun find(place: String): DoubleArray?
}

class AssetException(msg: String) : Exception(msg)

object AssetEnv {
    @Volatile var net: Net? = null
    @Volatile var codec: ImageCodec? = null
    @Volatile var geocoder: Geocoder? = null
    @Volatile var cacheDir: File? = null
    // Poly Haven asks every API client for a unique User-Agent naming the software
    @Volatile var userAgent: String = "BabyBot-BabyDraw/0.3 (Android app baby.bot.app)"
    // total on-phone asset storage: no limit by default - the store only trims
    // (oldest assets that aren't kept) when the phone runs low on free space
    @Volatile var maxCacheMb: Int = Int.MAX_VALUE
    @Volatile var minFreeMb: Int = 1024
    @Volatile var enabled: Boolean = true
    // extra CC0 packs: manifest URLs (see AssetStore.Pack)
    @Volatile var packUrls: List<String> = emptyList()
    // keys for the sources that need one (Settings > Image creation): sketchfab (API token,
    // downloads only), polypizza, smithsonian (api.data.gov). ambientCG needs none.
    @Volatile var sourceKeys: Map<String, String> = emptyMap()
    // native memory for decoded pixels (the app installs shared memory; a direct
    // buffer is off-heap on a desktop JVM) and how much of it the caches may keep
    // log line sink (logcat on the phone): downloads and what each 3D scene used
    @Volatile var log: (String) -> Unit = { println("BabyDraw3D: $it") }
    @Volatile var pixelAlloc: (Int) -> java.nio.ByteBuffer = { n -> java.nio.ByteBuffer.allocateDirect(n) }
    // model triangles drawn per scene (all copies) and their geometry on the GPU.
    // No limit since 2026-12-28 (was 70/130/200 million and 1800/3200/5000 MB for under 10 / 10 / 15 GB of RAM):
    // detail is only chosen by what can be seen. Set them to get the old fitting and dropping back.
    @Volatile var triBudget: Long = Long.MAX_VALUE
    @Volatile var gpuGeoMb: Long = Long.MAX_VALUE
    @Volatile var pixelBudget: Long = (Runtime.getRuntime().maxMemory() / 5).coerceIn(48L shl 20, 256L shl 20)

    fun ready(): Boolean = enabled && net != null && codec != null && cacheDir != null
}
