package baby.bot.app.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import baby.bot.app.MainActivity
import baby.bot.app.R
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that keeps BabyBot's process alive while it's
 * doing work the user expects to complete - LLM round in flight, voice
 * listening, TTS playing.
 *
 * Two modes:
 *
 * 1) Per-round ref count (acquire/release).
 *    Each round of chat work increments a ref count; when the count
 *    drops to zero, the service stops. This protects against process
 *    kill mid-round.
 *
 * 2) Always-listen pin (pinAlwaysListen/unpinAlwaysListen).
 *    When the user toggles "Always Listen" ON, MainActivity pins the
 *    service. The pin holds an additional virtual reference so that
 *    when a chat round ends and ref-count returns to zero, the service
 *    DOESN'T stop - it stays alive between rounds. This is critical:
 *    Android 12+ forbids starting a foreground service from a back-
 *    grounded process, so if we let the service stop between rounds
 *    while the app is backgrounded, the next round can't restart it
 *    and STT/TTS silently fail. The pin keeps the service running
 *    continuously while always-listen is on.
 *
 * State-aware notification:
 *
 * - When refCount > 0 (active work): notification shows
 *   "BabyBot is working…" at LOW priority.
 * - When refCount == 0 but alwaysListenPinned == true (idle wait
 *   between rounds): notification shows "Voice mode active" at MIN
 *   priority. On Android 12+, the FOREGROUND_SERVICE_DEFERRED
 *   behavior delays even showing this for ~10 seconds, so brief gaps
 *   between user turns produce no visible notification at all.
 * - When neither: service is stopped entirely.
 *
 * Service type:
 *
 * Android 14+ requires foregroundServiceType to be declared and the
 * type-specific permission granted. We combine FOREGROUND_SERVICE_TYPE_
 * DATA_SYNC (chat work, akin to syncing data with a server) with
 * FOREGROUND_SERVICE_TYPE_MICROPHONE (hands-free voice mode keeps the
 * mic open in the background).
 */
class BackgroundWorkService : Service() {

    // running with the microphone type? (Android 14+)
    @Volatile
    private var withMic = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Register this instance so the companion can tell whether the
        // service is actually running. This is the truth source - if
        // instanceRef is null, the service is NOT alive (regardless of
        // any in-memory flags that might be stale after a force-kill).
        instanceRef = this
        Log.d(TAG, "onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        instanceRef = null
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        ensureChannel(this)
        // Initial notification reflects current state. If alwaysListen
        // is pinned and no work is in flight, we're in IDLE; otherwise
        // ACTIVE. The service is most often started fresh during an
        // acquire() (ref count went 0->1), so default to ACTIVE.
        val notification = buildNotification(this, computeState())
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // The microphone type is refused without RECORD_AUDIO (and
                // from the background), which used to take the whole service
                // down for people who only type. Ask for it only when it can
                // work, and fall back to plain data sync.
                val sync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                withMic = false
                if (micGranted(this)) {
                    try {
                        startForeground(NOTIFICATION_ID, notification, sync or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                        withMic = true
                    } catch (e: Exception) {
                        Log.w(TAG, "microphone type refused, using data sync only: ${e.message}")
                    }
                }
                if (!withMic) startForeground(NOTIFICATION_ID, notification, sync)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Android 12+ ForegroundServiceStartNotAllowedException, or
            // any other startForeground rejection. Most common cause:
            // service was kicked off from a non-foreground-eligible state
            // (e.g. process auto-restart while app was backgrounded). We
            // can't promote to foreground - just stop the service. The
            // calling code (LLM round, STT session) will continue to run
            // on regular process priority; may be killed under memory
            // pressure but won't crash the app.
            Log.w(TAG, "startForeground failed - abandoning service", e)
            try {
                stopSelf()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "BackgroundWorkService"
        private const val CHANNEL_ID = "babybot_background_work"
        private const val NOTIFICATION_ID = 4242

        /**
         * Service activity state, drives notification content.
         * - ACTIVE: at least one round of work in flight (refCount > 0)
         * - IDLE: no work, but alwaysListen is pinned so we're waiting
         *   for the next user turn while keeping the mic alive
         */
        private enum class State { ACTIVE, IDLE }

        // Reference count of active "keep me alive" requests across the
        // app. Atomic so concurrent acquire/release from different
        // threads don't race.
        private val refCount = AtomicInteger(0)

        // Long-lived pin set by MainActivity when always-listen toggles
        // ON. Independent of refCount; keeps the service alive between
        // rounds so the next round doesn't need to start a foreground
        // service from background state.
        @Volatile
        private var alwaysListenPinned = false

        // Liveness tracker: set non-null in onCreate, cleared in
        // onDestroy. The companion's "is the service actually alive"
        // check looks at THIS, not at alwaysListenPinned (which is
        // just user intent and can get out of sync with reality after
        // a force-kill).
        @Volatile
        private var instanceRef: BackgroundWorkService? = null

        private fun isServiceAlive(): Boolean = instanceRef != null

        private fun micGranted(ctx: Context): Boolean =
            ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

        // The mic was allowed after the service had started without it:
        // starting it again adds the microphone type.
        private fun needsMic(ctx: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                instanceRef?.withMic == false && micGranted(ctx)

        private fun computeState(): State =
            if (refCount.get() > 0) State.ACTIVE else State.IDLE

        /**
         * Mark that some work needs the service running. Idempotent in
         * the sense that the notification only appears once and stays
         * until all callers have released. Safe from any thread.
         */
        fun acquire(context: Context) {
            val newCount = refCount.incrementAndGet()
            Log.d(TAG, "acquire() -> refCount=$newCount pinned=$alwaysListenPinned alive=${isServiceAlive()}")
            // Start the service if it isn't already alive. The previous
            // logic gated on (newCount == 1 && !pinned) which assumed
            // pinned implies running - true under normal flow, but
            // false after a force-kill where pinned remains true while
            // the service is dead. Using isServiceAlive() handles both.
            if (!isServiceAlive() || needsMic(context)) {
                startService(context)
            } else {
                updateNotification(context)
            }
        }

        /**
         * Mark that the work is done. When the count drops to zero
         * AND alwaysListen is not pinned, the service stops itself.
         * If pinned, the service stays alive but the notification
         * transitions to IDLE.
         */
        fun release(context: Context) {
            val newCount = refCount.decrementAndGet()
            Log.d(TAG, "release() -> refCount=$newCount pinned=$alwaysListenPinned alive=${isServiceAlive()}")
            if (newCount < 0) {
                refCount.set(0)
            }
            if (newCount <= 0 && !alwaysListenPinned) {
                // Truly nothing keeping us alive - stop.
                stopService(context)
            } else if (isServiceAlive()) {
                // Still pinned (or refCount somehow > 0 after decrement).
                // Update notification to reflect new state.
                updateNotification(context)
            }
        }

        /**
         * Pin the service for the lifetime of always-listen mode. Call
         * when the user toggles "Always Listen" ON, and also from
         * MainActivity.onResume so a force-killed-then-relaunched app
         * re-arms hands-free correctly.
         *
         * Self-healing: pin no longer gates on the in-memory flag. We
         * always check whether the service is actually alive; if not,
         * we start it. This means calling pinAlwaysListen on a stale
         * "pinned=true" state (e.g. after force-kill) restarts the
         * service correctly instead of silently no-opping.
         */
        fun pinAlwaysListen(context: Context) {
            val wasAlreadyPinned = alwaysListenPinned
            alwaysListenPinned = true
            Log.d(TAG, "pinAlwaysListen() prevPinned=$wasAlreadyPinned alive=${isServiceAlive()}")
            if (!isServiceAlive() || needsMic(context)) {
                // Either first pin OR pin survived a force-kill but
                // the service didn't. Either way, start it.
                startService(context)
            } else if (!wasAlreadyPinned) {
                // Already-alive service (probably running for an LLM
                // round); pin just changes notification state.
                updateNotification(context)
            }
            // wasAlreadyPinned && isServiceAlive(): true no-op.
        }

        /**
         * Release the always-listen pin. Call when the toggle goes
         * OFF, or when activity is destroyed and we want hands-free
         * to stop. Idempotent.
         */
        fun unpinAlwaysListen(context: Context) {
            if (!alwaysListenPinned) {
                Log.d(TAG, "unpinAlwaysListen() not pinned, no-op")
                return
            }
            alwaysListenPinned = false
            Log.d(TAG, "unpinAlwaysListen() -> refCount=${refCount.get()} alive=${isServiceAlive()}")
            if (refCount.get() == 0) {
                // Pin was the only thing keeping us alive. Stop.
                stopService(context)
            } else if (isServiceAlive()) {
                // Still have active work. Just update notification.
                updateNotification(context)
            }
        }

        private fun startService(context: Context) {
            val intent = Intent(context, BackgroundWorkService::class.java)
            try {
                androidx.core.content.ContextCompat.startForegroundService(
                    context.applicationContext,
                    intent
                )
            } catch (e: Exception) {
                // Most likely a background-start restriction (Android
                // 12+). Log but don't crash.
                Log.w(TAG, "Failed to start foreground service", e)
            }
        }

        private fun stopService(context: Context) {
            val intent = Intent(context, BackgroundWorkService::class.java)
            try {
                context.applicationContext.stopService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stop service", e)
            }
        }

        /**
         * Push an updated notification reflecting the current state.
         * Same NOTIFICATION_ID, same channel, just different content -
         * so the foreground state is preserved (Android lets us swap
         * the notification without dropping FGS).
         */
        private fun updateNotification(context: Context) {
            val state = computeState()
            val nm = context.applicationContext
                .getSystemService(NotificationManager::class.java) ?: return
            try {
                nm.notify(NOTIFICATION_ID, buildNotification(context, state))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to update notification", e)
            }
        }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            // IMPORTANCE_LOW: shows in shade but no sound or pop-up.
            // Sets the floor for both ACTIVE and IDLE notifications.
            // We adjust per-notification priority below to MIN for
            // idle (still collapses to a tiny status bar icon).
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BabyBot background work",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shown while BabyBot is processing requests in the background."
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        private fun buildNotification(ctx: Context, state: State): Notification {
            val (text, priority) = when (state) {
                State.ACTIVE -> "BabyBot is working…" to NotificationCompat.PRIORITY_LOW
                State.IDLE -> "Voice mode active" to NotificationCompat.PRIORITY_MIN
            }

            // Tap-to-open: pending intent that launches MainActivity.
            // FLAG_IMMUTABLE required on Android 12+; FLAG_UPDATE_CURRENT
            // so multiple notifications don't pile up if we ever rebuild.
            val tapIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(ctx, 0, tapIntent, flags)

            val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("BabyBot")
                .setContentText(text)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(priority)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingIntent)

            // On Android 12+, deferring the foreground notification means
            // brief gaps (under ~10s) between rounds produce no visible
            // notification at all - close approximation of "hide during
            // idle". The notification still EXISTS (required by FGS) but
            // the system hides it from the user until it's been alive a
            // while OR work is happening.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setForegroundServiceBehavior(
                    NotificationCompat.FOREGROUND_SERVICE_DEFERRED
                )
            }

            return builder.build()
        }
    }
}
