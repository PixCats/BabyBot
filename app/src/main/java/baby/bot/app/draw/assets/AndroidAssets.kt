package baby.bot.draw.assets

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

// ============================================================
// Android implementations of the asset plumbing (see AssetIo.kt):
//   HTTPS via HttpURLConnection (no extra dependency, redirects followed,
//   size-capped), images via BitmapFactory (unpremultiplied, so cut-out
//   leaves keep their colour), places via the platform Geocoder with
//   OpenStreetMap Nominatim as the fallback when the phone has none.
// Called once from BabyDraw's constructor.
// ============================================================

object AndroidAssets {

    @Volatile private var installed = false

    fun install(ctx: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val app = ctx.applicationContext
            // app private files (not the cache dir): Android may wipe caches, and kept assets must stay
            AssetEnv.cacheDir = app.filesDir
            val ver = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }
            // Poly Haven: "a unique User-Agent that matches your software name"
            AssetEnv.userAgent = "BabyBot/$ver (Android; ${app.packageName}) BabyDraw/0.3"
            AssetEnv.net = HttpNet
            AssetEnv.codec = BitmapCodec
            AssetEnv.geocoder = PlaceFinder(app)
            AssetEnv.log = { android.util.Log.i("BabyDraw3D", it) }
            installMemory(app)
            installed = true
        }
    }

    // Decoded pixels go to shared memory, outside the 512 MB Java heap: the phone's
    // own RAM (12-24 GB on current phones) holds the textures. The caches may keep
    // ~15% of total RAM (max 4 GB); when Android asks for memory back they shrink.
    private fun installMemory(app: Context) {
        AssetEnv.pixelAlloc = { n ->
            try {
                val sm = android.os.SharedMemory.create("babydraw-px", n.coerceAtLeast(4))
                // the mapping (and its memory accounting) stays until the buffer is
                // garbage collected; the file descriptor isn't needed after mapping
                try { sm.mapReadWrite() } finally { sm.close() }
            } catch (e: Exception) {
                android.util.Log.w("BabyDraw3D", "shared memory failed (${e.message}) - using the Java heap")
                java.nio.ByteBuffer.allocateDirect(n)
            }
        }
        try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            AssetEnv.pixelBudget = (mi.totalMem * 15 / 100).coerceIn(256L shl 20, 4096L shl 20)
            android.util.Log.i("BabyDraw3D", "texture cache ${AssetEnv.pixelBudget shr 20} MB of ${mi.totalMem shr 20} MB RAM (outside the Java heap), no limit for model triangles")
        } catch (_: Exception) {}
        app.registerComponentCallbacks(object : android.content.ComponentCallbacks2 {
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                // only real memory pressure; "UI hidden" alone keeps the caches
                val keep = when {
                    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> 0f
                    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE -> 0.25f
                    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> 0.5f
                    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> 0.25f
                    level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> 0.5f
                    else -> return
                }
                AssetStore.trimMemory(keep)
                android.util.Log.i("BabyDraw3D", "memory trim level $level: assets kept ${AssetStore.memoryBytes() shr 20} MB")
            }
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {}
            @Suppress("DEPRECATION")
            override fun onLowMemory() { AssetStore.trimMemory(0f) }
        })
    }

    object HttpNet : Net {
        override fun download(url: String, userAgent: String, timeoutMs: Int, dest: File, maxBytes: Long) = stream(url, userAgent, timeoutMs, dest, maxBytes)

        override fun get(url: String, userAgent: String, timeoutMs: Int, maxBytes: Int): ByteArray = get(url, userAgent, timeoutMs, maxBytes, emptyMap())

        override fun get(url: String, userAgent: String, timeoutMs: Int, maxBytes: Int, headers: Map<String, String>): ByteArray {
            var u = URL(url)
            val host = u.host
            var hops = 0
            while (true) {
                val c = u.openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = timeoutMs.coerceAtMost(15_000)
                    c.readTimeout = timeoutMs
                    c.instanceFollowRedirects = false
                    c.setRequestProperty("User-Agent", userAgent)
                    c.setRequestProperty("Accept-Encoding", "identity")
                    // keys only to the host they belong to (a redirect to a CDN gets none)
                    if (u.host == host) headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                    val code = c.responseCode
                    if (code in 300..399) {
                        val loc = c.getHeaderField("Location") ?: throw IOException("redirect without location")
                        if (++hops > 5) throw IOException("too many redirects")
                        u = URL(u, loc)
                        if (u.protocol != "https") throw IOException("refusing non-https redirect")
                        continue
                    }
                    if (code >= 400) throw IOException("HTTP $code")
                    val len = c.contentLengthLong
                    if (len > maxBytes) throw IOException("file too large (${len / 1024 / 1024} MB)")
                    c.inputStream.use { ins ->
                        val out = ByteArrayOutputStream(if (len in 1..maxBytes.toLong()) len.toInt() else 64 * 1024)
                        val buf = ByteArray(64 * 1024)
                        var total = 0
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) throw IOException("file too large")
                            out.write(buf, 0, n)
                        }
                        return out.toByteArray()
                    }
                } finally {
                    c.disconnect()
                }
            }
        }
    }

    // HttpNet.get with the body streamed to a file (no size in memory)
    private fun HttpNet.stream(url: String, userAgent: String, timeoutMs: Int, dest: File, maxBytes: Long) {
        var u = URL(url)
        var hops = 0
        while (true) {
            val c = u.openConnection() as HttpURLConnection
            try {
                c.connectTimeout = timeoutMs.coerceAtMost(15_000)
                c.readTimeout = timeoutMs
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", userAgent)
                c.setRequestProperty("Accept-Encoding", "identity")
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: throw IOException("redirect without location")
                    if (++hops > 5) throw IOException("too many redirects")
                    u = URL(u, loc)
                    if (u.protocol != "https") throw IOException("refusing non-https redirect")
                    continue
                }
                if (code >= 400) throw IOException("HTTP $code")
                val len = c.contentLengthLong
                if (len > maxBytes) throw IOException("file too large (${len / 1024 / 1024} MB)")
                // don't fill the phone: keep the configured free space
                val free = dest.parentFile?.usableSpace ?: Long.MAX_VALUE
                if (len > 0 && free - len < AssetEnv.minFreeMb.toLong() * 1024 * 1024) throw IOException("not enough free space for ${len / 1024 / 1024} MB")
                c.inputStream.use { ins ->
                    java.io.FileOutputStream(dest).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var total = 0L
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) throw IOException("file too large")
                            out.write(buf, 0, n)
                        }
                    }
                }
                return
            } finally {
                c.disconnect()
            }
        }
    }

    object BitmapCodec : ImageCodec {
        override fun decode(bytes: ByteArray, maxSide: Int): Img? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxSide > 0 && maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
            val o = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPremultiplied = false
                inScaled = false
            }
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return null
            return try {
                // straight from the bitmap's (native) memory into the native pixel
                // buffer: ARGB_8888 is stored as R,G,B,A bytes, unpremultiplied here
                val px = Px.alloc(b.width * b.height)
                if (b.config == Bitmap.Config.ARGB_8888 && b.rowBytes == b.width * 4) b.copyPixelsToBuffer(px.buf.duplicate().also { it.rewind() })
                else {
                    // padded rows / other configs: 16 rows at a time through a small array
                    val rows = 16; val tmp = IntArray(b.width * rows)
                    var y = 0
                    while (y < b.height) {
                        val n = minOf(rows, b.height - y)
                        b.getPixels(tmp, 0, b.width, 0, y, b.width, n)
                        for (k in 0 until b.width * n) px[y * b.width + k] = tmp[k]
                        y += n
                    }
                }
                Img(b.width, b.height, px)
            } finally {
                b.recycle()
            }
        }
    }

    class PlaceFinder(private val ctx: Context) : Geocoder {
        override fun find(place: String): DoubleArray? {
            try {
                if (android.location.Geocoder.isPresent()) {
                    @Suppress("DEPRECATION")
                    val r = android.location.Geocoder(ctx, Locale.US).getFromLocationName(place, 1)
                    r?.firstOrNull()?.let { return doubleArrayOf(it.latitude, it.longitude) }
                }
            } catch (_: Exception) {}
            // fallback: OpenStreetMap Nominatim (one lookup per drawing, cached)
            return try {
                val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&q=" + URLEncoder.encode(place, "UTF-8")
                val s = String(AssetStore.fetch(url, 256 * 1024, 15_000), Charsets.UTF_8)
                val lat = Regex("\"lat\"\\s*:\\s*\"(-?[0-9.]+)\"").find(s)?.groupValues?.get(1)?.toDoubleOrNull()
                val lon = Regex("\"lon\"\\s*:\\s*\"(-?[0-9.]+)\"").find(s)?.groupValues?.get(1)?.toDoubleOrNull()
                if (lat != null && lon != null) { AssetStore.credit("Place search © OpenStreetMap contributors"); doubleArrayOf(lat, lon) } else null
            } catch (_: Exception) { null }
        }
    }
}
