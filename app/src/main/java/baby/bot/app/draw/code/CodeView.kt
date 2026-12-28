package baby.bot.draw.code

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

private const val TAG = "CodeDraw"

/** A web view that can do nothing but run one [CodePage]: no network, no files, no bridge to the app, no dialogs. */
@SuppressLint("SetJavaScriptEnabled")
internal class SealedPage(ctx: Context, private val gone: () -> Unit) {
    val web = WebView(ctx); private var alive = true
    /** So long a picture may take. */
    var patience = 7000L

    init {
        web.settings.apply {
            javaScriptEnabled = true; blockNetworkLoads = true; allowFileAccess = false; allowContentAccess = false; domStorageEnabled = false; databaseEnabled = false
            javaScriptCanOpenWindowsAutomatically = false; setGeolocationEnabled(false); cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        }
        web.setBackgroundColor(0); web.isVerticalScrollBarEnabled = false; web.isHorizontalScrollBarEnabled = false; web.isFocusable = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.url.scheme in setOf("blob", "data", "about")) null else WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
            // out of memory or crashed: only this drawing ends, not the app
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean { Log.w(TAG, "drawing process gone"); close(); gone(); return true }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean { result.cancel(); return true }
            override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean { result.cancel(); return true }
        }
    }

    fun load(html: String) { if (alive) web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) }
    fun run(js: String) { if (alive) web.evaluateJavascript(js, null) }
    suspend fun ask(js: String): String? = if (!alive) null else suspendCancellableCoroutine { c ->
        web.evaluateJavascript(js) { r -> if (c.isActive) c.resume(try { JsonParser.parseString(r).takeIf { it.isJsonPrimitive }?.asString } catch (_: Exception) { null }) }
    }
    suspend fun state(): JsonObject? = ask("typeof state==='function'?state():''")?.takeIf { it.startsWith("{") }?.let { try { JsonParser.parseString(it).asJsonObject } catch (_: Exception) { null } }
    suspend fun picture(px: Int, t: Float = 2.5f, every: Long = 50): Bitmap? {
        run("ask($px,$t)"); val until = SystemClock.uptimeMillis() + patience
        while (alive && SystemClock.uptimeMillis() < until) {
            delay(every); val s = ask("take()") ?: continue; if (!s.startsWith("data:image/jpeg")) continue
            return withContext(Dispatchers.Default) { val b = Base64.decode(s.substringAfter(','), Base64.DEFAULT); BitmapFactory.decodeByteArray(b, 0, b.size) }
        }
        return null
    }
    fun close() { if (!alive) return; alive = false; (web.parent as? android.view.ViewGroup)?.removeView(web); web.destroy() }
}

/** Shows a drawing program, moving. The view has to have the shape of [CodePage.size]. */
class CodeView(ctx: Context, private val code: String, private val from: Float = 0f) : FrameLayout(ctx) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main); private var page: SealedPage? = null; private val born = SystemClock.uptimeMillis()
    var onReady: () -> Unit = {}; var onError: (String) -> Unit = {}
    val time: Float get() = from + (SystemClock.uptimeMillis() - born) / 1000f
    var paused = false; set(v) { if (field != v) { field = v; page?.run("rest($v)") } }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh); if (w < 8 || h < 8 || page != null) return
        val p = try { SealedPage(context) { onError("it used too much memory") } } catch (e: Exception) { Log.w(TAG, "no web view: ${e.message}"); onError("this phone has no web view"); return }
        page = p; post { addView(p.web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
        p.load(CodePage.html(code, w.coerceIn(320, 1800), true, from))
        scope.launch {
            var ready = false; var logged = 0; val start = SystemClock.uptimeMillis()
            while (true) {
                delay(if (ready) 1500 else 60); val s = p.state() ?: continue; val e = s.get("err")?.asString.orEmpty()
                if (e.isNotEmpty()) { Log.w(TAG, "stopped: $e"); onError(e); break }
                if (!ready && (s.get("frames")?.asInt ?: 0) > 0) { ready = true; Log.i(TAG, "first frame after ${SystemClock.uptimeMillis() - start}ms, view ${w}x$h"); onReady() }
                val f = s.get("fps")?.asInt ?: 0; if (f > 0 && logged++ % 8 == 0) Log.i(TAG, "$f fps, ${s.get("px")} wide")
            }
        }
    }
    fun picture(px: Int, then: (Bitmap?) -> Unit) { val p = page; if (p == null) then(null) else scope.launch { then(p.picture(px)) } }
    fun close() { scope.cancel(); page?.close(); page = null }
}

/** Runs a new program once, out of sight, before the user gets to see it. */
object CodeCheck {
    /** [picture]: the still that was asked for. [sheet]: what the model gets to see, see [sheet]. */
    class Result(val error: String?, val line: Int, val ms: Int, val blank: Boolean, val moves: Boolean, val picture: Bitmap?, val sheet: Bitmap? = null, /** How sharp its shaders can move on this phone, in percent. */ val sharp: Int = 100, val shaders: Int = 0)

    /** One big moment in the size the program thinks in, so that places match. Under it (tall drawings: beside it) three small other ones, or two: [was] = the version before the edits, the reference (same shape), one other moment. */
    private suspend fun sheet(p: SealedPage, ref: Bitmap?, z: CodePage.Size, was: Bitmap?): Bitmap? {
        val big = p.picture(z.w) ?: return null; val n = if (ref != null || was != null) 2 else 3; val w = z.w / n; val h = z.h / n; val tall = z.h > z.w
        val small = if (was != null) listOf(was, ref ?: p.picture(w, 5.3f)) else if (ref != null) listOf(ref, p.picture(w, 5.3f)) else listOf(0.4f, 4.1f, 6.7f).map { p.picture(w, it) }
        return withContext(Dispatchers.Default) {
            val out = Bitmap.createBitmap(if (tall) z.w + w else z.w, if (tall) z.h else z.h + h, Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(out); c.drawColor(android.graphics.Color.BLACK)
            val soft = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG); c.drawBitmap(big, 0f, 0f, null)
            small.forEachIndexed { i, b -> val x = if (tall) z.w else i * w; val y = if (tall) i * h else z.h; if (b != null) c.drawBitmap(b, null, android.graphics.Rect(x, y, x + w, y + h), soft) }; out
        }
    }

    /** Tries the program in the drawing process: whatever it does there, bb goes on. */
    suspend fun run(ctx: Context, code: String, still: Int = 0, look: Boolean = false, ref: Bitmap? = null, was: Bitmap? = null): Result = DrawProcess.check(ctx, code, still, look, ref, was)

    /** The check itself, in the process it is called in. */
    internal suspend fun here(ctx: Context, code: String, still: Int, look: Boolean, ref: Bitmap?, was: Bitmap?): Result = withContext(Dispatchers.Main) {
        var gone = false
        val p = try { SealedPage(ctx.applicationContext) { gone = true } } catch (e: Exception) { return@withContext Result("this phone has no web view (${e.message})", 0, 0, false, false, null) }
        try {
            p.load(CodePage.html(code, 800, false, calm = still > 0)); if (still > 0) p.patience = 30_000; val until = SystemClock.uptimeMillis() + if (still > 0) 90_000 else 30_000
            while (SystemClock.uptimeMillis() < until && !gone) {
                delay(80); val s = p.state() ?: continue; val e = s.get("err")?.asString.orEmpty()
                if (e.isNotEmpty()) return@withContext Result(e, s.get("line")?.asInt ?: 0, 0, false, false, null)
                if ((s.get("done")?.asInt ?: 0) == 1) {
                    val blank = s.get("blank").asBoolean
                    return@withContext Result(null, 0, s.get("ms").asInt, blank, s.get("moves").asBoolean, if (still > 0) p.picture(still) else null, if (look && !blank) sheet(p, ref, CodePage.size(code), was) else null, s.get("sharp")?.asInt ?: 100, s.get("shaders")?.asInt ?: 0)
                }
            }
            Result(if (gone) "it used too much memory" else CodePage.tooLong(code), 0, 0, false, false, null)
        } finally { p.close() }
    }
}
