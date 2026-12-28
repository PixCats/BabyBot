package baby.bot.app

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application subclass - exists primarily to install the crash logger
 * before ANY other code runs, so even crashes during app startup or in
 * background services (email watcher!) get captured.
 *
 * ⚠ Requires this attribute on the <application> tag in the manifest:
 *     android:name=".BabyBotApplication"
 */
class BabyBotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        // The drawing process (DrawProcess) needs nothing of the rest, only a web view folder of its own
        if (processName().endsWith(":draw")) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) android.webkit.WebView.setDataDirectorySuffix("draw")
            return
        }
        CrashLogger.logPreviousExitReason(this)
        // BabyDraw's free-asset store (network, image decoder, storage) - ready before the
        // first chat message, so asset search / the Library / packs work right away
        try { baby.bot.draw.assets.AndroidAssets.install(this) } catch (_: Throwable) {}
        // Settings > Image creation (BabyDraw / image backend), read once
        baby.bot.app.managers.DrawSettings.init(this)
    }

    private fun processName(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) getProcessName()
        else try { File("/proc/self/cmdline").readText().substringBefore('\u0000') } catch (_: Exception) { "" }
}

/**
 * Writes every uncaught exception to Downloads/BabyBot/crash_log.txt
 * before letting the system kill the process normally.
 *
 * Why a file and not just logcat: logcat needs a connected computer at
 * the exact moment of death. A file means the developer can reproduce a
 * crash anywhere and read the trace afterwards - and the 19 beta testers
 * can attach crash_log.txt to a report instead of saying "it crashed".
 *
 * Zero overhead when nothing crashes - the handler is one extra object
 * reference until the moment of death.
 */
object CrashLogger {

    private const val TAG = "CrashLogger"
    private const val FILE_NAME = "crash_log.txt"
    private const val MAX_LOG_BYTES = 512L * 1024  // rotate at 512KB

    fun install(app: Application) {
        val systemHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeReport(app, thread, throwable)
            } catch (_: Throwable) {
                // Never let the crash logger itself crash the crash.
            }
            // Hand over to the system handler so the normal "app stopped"
            // flow (and Play Console vitals reporting) still happens.
            systemHandler?.uncaughtException(thread, throwable)
        }
        Log.d(TAG, "installed - uncaught exceptions land in Downloads/BabyBot/$FILE_NAME")
    }

    /**
     * Record WHY the previous process instance died. Uncaught JVM
     * exceptions are captured by the handler above - but the system can
     * also kill the process silently (low-memory kill while another app
     * like the camera holds the foreground, ANR, excessive resource use)
     * and those deaths produce NO exception and NO log. Android keeps a
     * record though: ApplicationExitInfo (API 30+). Logging the latest
     * entry at every startup turns "the app mysteriously restarted" into
     * an explicit reason in crash_log.txt.
     *
     * Observed need: 2026-06-12, camera capture "crash" with empty crash
     * log - process ended right after the camera intent took foreground,
     * classic LMK kill of the backgrounded app.
     */
    fun logPreviousExitReason(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            // bb itself, not its web views or the drawing process, which bb ends on purpose
            val exits = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 30)
            val last = exits.firstOrNull { it.processName == ctx.packageName } ?: return
            val reason = when (last.reason) {
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY (killed by memory pressure)"
                android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH (java)"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE (native code)"
                android.app.ApplicationExitInfo.REASON_ANR -> "ANR (not responding)"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED (signal ${last.status})"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF (normal)"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED (swiped away / force stop)"
                android.app.ApplicationExitInfo.REASON_OTHER -> "OTHER (system: ${last.description ?: "?"})"
                else -> "code=${last.reason}"
            }
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(Date(last.timestamp))
            // Only file-log the interesting deaths - normal exits would
            // spam a line on every fresh boot of the app.
            val interesting = last.reason != android.app.ApplicationExitInfo.REASON_EXIT_SELF &&
                last.reason != android.app.ApplicationExitInfo.REASON_USER_REQUESTED
            Log.d(TAG, "previous process exit: $reason at $ts")
            if (interesting) {
                val target = resolveLogFile(ctx)
                target.parentFile?.mkdirs()
                target.appendText(
                    "\n---- PREVIOUS PROCESS DEATH ----\n" +
                    "When: $ts\nReason: $reason\n" +
                    "Importance at death: ${last.importance}\n" +
                    (last.description?.let { "Description: $it\n" } ?: "")
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "couldn't read exit reasons: ${e.message}")
        }
    }

    private fun writeReport(ctx: Context, thread: Thread, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val version = try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            "${pi.versionName} (${pi.longVersionCode})"
        } catch (_: Exception) { "?" }

        val report = buildString {
            append("\n================ CRASH $ts ================\n")
            append("App: $version | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL}\n")
            append("Thread: ${thread.name}\n")
            append(sw.toString())
        }

        val target = resolveLogFile(ctx)
        // Rotate when oversized so the file never grows unbounded - the
        // previous log survives as crash_log.old.txt for one generation.
        if (target.exists() && target.length() > MAX_LOG_BYTES) {
            val old = File(target.parentFile, "crash_log.old.txt")
            old.delete()
            target.renameTo(old)
        }
        target.parentFile?.mkdirs()
        target.appendText(report)
        Log.e(TAG, "crash written to ${target.absolutePath}")
    }

    /**
     * Prefer the user-visible Downloads/BabyBot folder (works whenever
     * the app's 'All files access' is granted, which the file tools
     * already request). Fall back to the app-private external dir -
     * harder to browse but always writable, and better than losing the
     * trace entirely.
     */
    private fun resolveLogFile(ctx: Context): File {
        val downloads = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )
        val publicTarget = File(File(downloads, "BabyBot"), FILE_NAME)
        return try {
            publicTarget.parentFile?.mkdirs()
            if (publicTarget.exists() || publicTarget.createNewFile()) publicTarget
            else fallbackFile(ctx)
        } catch (_: Exception) {
            fallbackFile(ctx)
        }
    }

    /** App-private external dir - always writable, no permissions. */
    private fun fallbackFile(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, FILE_NAME)
}
