package baby.bot.draw.code

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer

private const val TAG = "CodeDraw"

/**
 * New drawing programs are tried in a process of their own (":draw"). A web view builds its shaders inside the
 * process of the app, and the build cannot be stopped: on 2026-12-28 the graphics driver went on with a huge one
 * after bb had given up on it, ran out of memory and took all of bb with it. Here only this process dies, and a
 * build that takes too long really ends, because the process is ended. So the models may try heavy things.
 */
internal object DrawProcess {
    const val NAME = ":draw"
    private const val IDLE = 60_000L
    private val turn = Mutex(); private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var link: Link? = null; private var rest: Job? = null

    private class Link(val ctx: Context) : ServiceConnection {
        val ready = CompletableDeferred<Messenger?>(); val died = CompletableDeferred<Unit>()
        override fun onServiceConnected(name: ComponentName, b: IBinder) { ready.complete(Messenger(b)) }
        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()
        private fun lost() { ready.complete(null); died.complete(Unit) }
    }

    /** What [CodeCheck.here] says, or why the process did not get that far. */
    suspend fun check(ctx: Context, code: String, still: Int, look: Boolean, ref: Bitmap?, was: Bitmap?): CodeCheck.Result = turn.withLock {
        rest?.cancel(); val app = ctx.applicationContext; val dir = File(app.cacheDir, "draw_check"); var keep = false
        try {
            withContext(Dispatchers.IO) { dir.deleteRecursively(); dir.mkdirs(); DrawFiles.job(dir, code, still, look, ref, was) }
            withContext(Dispatchers.Main) {
                val l = link?.takeIf { !it.died.isCompleted } ?: open(app)
                val to = select<Messenger?> { l.ready.onAwait { it }; onTimeout(15_000) { null } } ?: return@withContext failed("the phone could not start the drawing process, try once more")
                val done = CompletableDeferred<Unit>(); val start = SystemClock.uptimeMillis()
                try { to.send(Message.obtain(null, 1).apply { replyTo = Messenger(Handler(Looper.getMainLooper()) { done.complete(Unit); true }) }) } catch (e: Exception) { return@withContext failed("the drawing process was gone, try once more") }
                val end = select<Int> { done.onAwait { 0 }; l.died.onAwait { 1 }; onTimeout(if (still > 0) 150_000 else 60_000) { 2 } }
                val r = if (end == 0) withContext(Dispatchers.IO) { DrawFiles.result(dir) } else null
                Log.i(TAG, "drawing process: ${listOf("answered", "died", "too long")[end]} after ${SystemClock.uptimeMillis() - start}ms")
                // too slow to build means that the driver may still be at it
                keep = r != null && r.error != CodePage.tooLong(code)
                r ?: failed(if (end == 1) "it used too much memory. " + CodePage.tooLong(code) else CodePage.tooLong(code))
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { if (keep) rest = scope.launch { delay(IDLE); close() } else close() }
            dir.deleteRecursively()
        }
    }

    private fun failed(why: String) = CodeCheck.Result(why, 0, 0, false, false, null)

    private fun open(app: Context): Link {
        close(); val l = Link(app); link = l
        val ok = try { app.bindService(Intent(app, DrawService::class.java), l, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT) } catch (e: Exception) { Log.w(TAG, "no drawing process: ${e.message}"); false }
        if (!ok) l.ready.complete(null); return l
    }

    /** Ends the process, and with it everything its driver is still doing. */
    private fun close() {
        val l = link ?: return; link = null
        try { l.ctx.unbindService(l) } catch (_: Exception) {}
        pid(l.ctx)?.let { Process.killProcess(it) }
    }
    fun pid(ctx: Context): Int? = (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).runningAppProcesses?.firstOrNull { it.processName == ctx.packageName + NAME }?.pid
}

/** Lives in ":draw" and does one check at a time. */
class DrawService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val inbox = Messenger(Handler(Looper.getMainLooper()) { m ->
        val back = m.replyTo; val dir = File(cacheDir, "draw_check")
        scope.launch {
            val r = try { val j = withContext(Dispatchers.IO) { DrawFiles.job(dir) }; CodeCheck.here(this@DrawService, j.code, j.still, j.look, j.ref, j.was) } catch (e: Exception) { Log.w(TAG, "check failed", e); CodeCheck.Result("the phone could not draw it (${e.javaClass.simpleName})", 0, 0, false, false, null) }
            try { withContext(Dispatchers.IO) { DrawFiles.result(dir, r) }; back?.send(Message.obtain(null, 2)) } catch (e: Exception) { Log.w(TAG, "nobody is waiting: ${e.message}") }
        }; true
    })
    override fun onBind(intent: Intent?): IBinder = inbox.binder
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

/** Pictures are too big for a message between processes, so both sides use files, pixels as they are. */
internal object DrawFiles {
    class Job(val code: String, val still: Int, val look: Boolean, val ref: Bitmap?, val was: Bitmap?)

    fun job(dir: File, code: String, still: Int, look: Boolean, ref: Bitmap?, was: Bitmap?) {
        File(dir, "code.js").writeText(code); File(dir, "job.json").writeText(JsonObject().apply { addProperty("still", still); addProperty("look", look) }.toString()); save(File(dir, "ref"), ref); save(File(dir, "was"), was)
    }
    fun job(dir: File): Job { val o = JsonParser.parseString(File(dir, "job.json").readText()).asJsonObject; return Job(File(dir, "code.js").readText(), o.get("still").asInt, o.get("look").asBoolean, load(File(dir, "ref")), load(File(dir, "was"))) }

    fun result(dir: File, r: CodeCheck.Result) { save(File(dir, "picture"), r.picture); save(File(dir, "sheet"), r.sheet); File(dir, "result.json").writeText(text(r)) }
    fun result(dir: File): CodeCheck.Result? = try { read(File(dir, "result.json").readText(), load(File(dir, "picture")), load(File(dir, "sheet"))) } catch (e: Exception) { Log.w(TAG, "no result: ${e.message}"); null }

    internal fun text(r: CodeCheck.Result) = JsonObject().apply {
        addProperty("error", r.error); addProperty("line", r.line); addProperty("ms", r.ms); addProperty("blank", r.blank); addProperty("moves", r.moves); addProperty("sharp", r.sharp); addProperty("shaders", r.shaders)
    }.toString()
    internal fun read(s: String, picture: Bitmap?, sheet: Bitmap?): CodeCheck.Result = JsonParser.parseString(s).asJsonObject.let { o ->
        CodeCheck.Result(o.get("error")?.takeIf { !it.isJsonNull }?.asString, o.get("line").asInt, o.get("ms").asInt, o.get("blank").asBoolean, o.get("moves").asBoolean, picture, sheet, o.get("sharp").asInt, o.get("shaders").asInt)
    }

    private fun save(f: File, b: Bitmap?) {
        if (b == null) return; val p = if (b.config == Bitmap.Config.ARGB_8888) b else b.copy(Bitmap.Config.ARGB_8888, false)
        val px = ByteBuffer.allocate(p.width * p.height * 4); Bitmap.createBitmap(p, 0, 0, p.width, p.height).copyPixelsToBuffer(px)
        DataOutputStream(f.outputStream().buffered()).use { it.writeInt(p.width); it.writeInt(p.height); it.write(px.array(), 0, px.position()) }
    }
    private fun load(f: File): Bitmap? = if (!f.exists()) null else DataInputStream(f.inputStream().buffered()).use {
        val w = it.readInt(); val h = it.readInt(); val px = ByteArray(w * h * 4); it.readFully(px); Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(ByteBuffer.wrap(px)) }
    }
}
