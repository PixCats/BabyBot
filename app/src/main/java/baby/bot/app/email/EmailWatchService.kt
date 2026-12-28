package baby.bot.app.email

import android.app.Notification
import android.app.NotificationChannel
import android.os.Build
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.sun.mail.imap.IMAPFolder
import java.util.Properties
import javax.mail.Authenticator
import javax.mail.Folder
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Store
import javax.mail.UIDFolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that watches inboxes in (near) real time using
 * IMAP IDLE (RFC 2177) - the email equivalent of a WebSocket. The
 * server holds the connection open and pushes a notification the
 * moment new mail lands; no polling, no 15-minute WorkManager delays.
 *
 * One watch coroutine per receive-capable account whose replyPolicy
 * is not OFF. Each loop: connect -> open INBOX -> idle() -> on new
 * mail, hand UIDs to [EmailAutonomyEngine.processIncoming] -> re-idle.
 * Gmail drops IDLE connections around the 29-minute mark, so we
 * refresh proactively every 25 minutes; transient failures reconnect
 * with capped exponential backoff.
 *
 * Lifecycle: [ensureRunning] starts the service when at least one
 * account is eligible and stops it when none are. Call it after
 * account changes and on app start. The service holds a low-priority
 * persistent notification (Android requirement for long-lived
 * sockets - this is the price of real-time push without FCM).
 */
class EmailWatchService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watchJobs = mutableMapOf<String, Job>()

    // Live IMAP connections by account id. Needed because Job.cancel()
    // only sets a flag - it CANNOT interrupt a thread blocked inside
    // inbox.idle() on a socket read. Closing the store from outside
    // makes the blocked idle() throw immediately, so toggling watching
    // off (or deleting the account) tears the connection down NOW
    // instead of lingering until the next keepalive tick.
    private val openStores = java.util.concurrent.ConcurrentHashMap<String, Store>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(FG_NOTIFICATION_ID, buildForegroundNotification())
        syncWatchers()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.coroutineContext.cancelChildren()
        watchJobs.clear()
        // Plain thread: the coroutine scope above is being torn down,
        // and Store.close() must not run on the main thread.
        val stores = openStores.values.toList()
        openStores.clear()
        if (stores.isNotEmpty()) {
            Thread {
                stores.forEach { runCatching { it.close() } }
            }.start()
        }
        super.onDestroy()
        Log.d(TAG, "onDestroy - all watchers stopped")
    }

    /**
     * Reconcile running watch coroutines against the current account
     * list: start missing ones, cancel ones whose account got removed
     * or disabled, stop the whole service when nothing is eligible.
     */
    private fun syncWatchers() {
        EmailAccountManager.init(applicationContext)
        val eligible = EmailAccountManager.accounts.value.filter { it.isWatchEligible() }

        // Cancel watchers for accounts no longer eligible
        val eligibleIds = eligible.map { it.id }.toSet()
        watchJobs.keys.filter { it !in eligibleIds }.forEach { id ->
            watchJobs.remove(id)?.cancel()
            // Force-close the connection to break a blocking idle().
            // On IO: Store.close() is network work and syncWatchers
            // runs on the main thread.
            openStores.remove(id)?.let { store ->
                scope.launch { runCatching { store.close() } }
            }
            Log.d(TAG, "watcher cancelled for account $id")
        }

        if (eligible.isEmpty()) {
            Log.d(TAG, "no eligible accounts - stopping service")
            stopSelf()
            return
        }

        // Start watchers for newly eligible accounts
        eligible.forEach { account ->
            if (watchJobs[account.id]?.isActive != true) {
                watchJobs[account.id] = scope.launch { watchLoop(account.id) }
                Log.d(TAG, "watcher started for '${account.name}'")
            }
        }
    }

    /**
     * The per-account IDLE loop. Reloads the account from the manager
     * on every (re)connect so credential/policy edits apply without a
     * service restart.
     */
    private suspend fun watchLoop(accountId: String) {
        var backoffMs = INITIAL_BACKOFF_MS
        while (scope.isActive) {
            val account = EmailAccountManager.getById(accountId)
            if (account == null || !account.isWatchEligible()) {
                Log.d(TAG, "watchLoop($accountId): account gone or ineligible, exiting")
                openStores.remove(accountId)
                return
            }

            var store: Store? = null
            try {
                store = connect(account)
                openStores[accountId] = store
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                Log.d(TAG, "IDLE connected for '${account.name}'")
                backoffMs = INITIAL_BACKOFF_MS  // healthy connection resets backoff

                // New-mail detection by MESSAGE COUNT DELTA, checked on
                // THIS thread right after idle() returns.
                //
                // Why not a MessageCountListener: Jakarta Mail dispatches
                // listener events on its own "Jakarta-Mail-EventQueue"
                // thread, ASYNCHRONOUSLY after idle() returns. A queue
                // filled by the listener is therefore empty at the moment
                // the watch loop checks it - the classic race we shipped
                // first: mail detected, UID enqueued 200ms too late,
                // never drained. Count-delta has no second thread, no
                // race, and getUID runs here with the folder lock free.
                val uidFolder = inbox as UIDFolder
                var knownCount = inbox.messageCount
                Log.d(TAG, "watch session start for '${account.name}': count=$knownCount")

                // KEEPALIVE WATCHDOG - the part that makes IDLE survive
                // the real world. WiFi routers and carrier NATs silently
                // drop long-lived idle TCP connections: the socket looks
                // open, Gmail thinks it pushed the new-mail EXISTS, but
                // the packet dies at the NAT and idle() blocks forever
                // on a corpse (no read timeout by design - IDLE must
                // block). This watchdog touches the folder every 60s
                // from another thread, which per the IMAPFolder.idle()
                // docs ABORTS the idle: the connection gets real traffic
                // (NAT mapping stays alive), a dead socket throws (main
                // loop reconnects), and the count-delta check below runs
                // at least once a minute - so even with push fully
                // broken, mail is detected within 60s.
                val keepalive = scope.launch {
                    while (isActive) {
                        delay(KEEPALIVE_MS)
                        try {
                            inbox.messageCount  // DONE + NOOP under the hood
                        } catch (_: Exception) {
                            // Dead socket - idle() in the main loop will
                            // throw momentarily; reconnect handles it.
                        }
                    }
                }

                try {
                    val sessionStart = System.currentTimeMillis()
                    while (scope.isActive &&
                        System.currentTimeMillis() - sessionStart < IDLE_SESSION_MAX_MS
                    ) {
                        // Blocks until the server pushes an event, the
                        // watchdog aborts it, or the connection breaks.
                        inbox.idle()

                        val nowCount = inbox.messageCount
                        if (nowCount != knownCount) {
                            Log.d(
                                TAG,
                                "idle cycle '${account.name}': count $knownCount -> $nowCount"
                            )
                        }
                        if (nowCount > knownCount) {
                            val newMessages = inbox.getMessages(knownCount + 1, nowCount)
                            for (msg in newMessages) {
                                val uid = try {
                                    uidFolder.getUID(msg)
                                } catch (e: Exception) {
                                    Log.w(TAG, "getUID failed: ${e.javaClass.simpleName}")
                                    continue
                                }
                                Log.d(TAG, "new mail uid=$uid on '${account.name}'")
                                // Re-fetch the account FRESH for processing.
                                // The 'account' captured at session start is
                                // a stale snapshot - an always-allow grant
                                // or prompt edit made mid-session would
                                // otherwise be invisible until reconnect
                                // (real bug: user tapped Always allow, next
                                // email still demanded approval).
                                val fresh = EmailAccountManager.getById(account.id) ?: account
                                // Fresh single-use connection for the full read
                                // keeps this folder undisturbed.
                                when (val full = ImapEmailClient(fresh).readEmail(uid)) {
                                    is ImapResult.Success ->
                                        EmailAutonomyEngine.processIncoming(
                                            applicationContext, fresh, full.value
                                        )
                                    is ImapResult.Failure ->
                                        Log.w(TAG, "fetch uid=$uid failed: ${full.reason}")
                                }
                            }
                        }
                        // Track downward too (expunges) so a delete followed
                        // by new mail still computes the right range.
                        knownCount = inbox.messageCount

                        // Retry ComposeResult.Failed messages that are due.
                        // The account watch loop already has an open IMAP
                        // connection - piggyback here rather than open a
                        // separate periodic tick. Refetch resolves fresh
                        // via ImapEmailClient inside the engine so this
                        // folder session stays undisturbed.
                        val freshForRetry = EmailAccountManager.getById(account.id) ?: account
                        EmailAutonomyEngine.retryDuePending(applicationContext, freshForRetry)
                        // Self-throttled to once per PRUNE_INTERVAL_MS -
                        // safe to call unconditionally on every wake.
                        EmailAutonomyEngine.pruneStaleState(applicationContext)
                    }
                } finally {
                    keepalive.cancel()
                }
                // Session refresh - close cleanly and reconnect. Gmail
                // kills IDLE at ~29min; we leave at 25 to stay ahead.
                // (If the inbox is silent the whole window, idle() may
                // block past this until Gmail drops the line - the catch
                // below reconnects us. Either path lands in a fresh
                // session.)
                try { inbox.close(false) } catch (_: Exception) {}
                Log.d(TAG, "IDLE session refresh for '${account.name}'")
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "watchLoop('${accountId}') error: ${e.javaClass.simpleName} ${e.message} " +
                        "- reconnecting in ${backoffMs}ms"
                )
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            } finally {
                try { store?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun connect(account: EmailAccount): Store {
        val ssl = account.imapTlsMode.resolveImap(account.imapPort) == TlsMode.SSL
        val proto = if (ssl) "imaps" else "imap"
        val props = Properties().apply {
            put("mail.$proto.host", account.imapHost)
            put("mail.$proto.port", account.imapPort.toString())
            put("mail.$proto.connectiontimeout", "15000")
            // No read timeout: IDLE intentionally blocks for minutes.
            put("mail.$proto.timeout", "0")
            if (!ssl && account.imapTlsMode.resolveImap(account.imapPort) == TlsMode.STARTTLS) {
                put("mail.imap.starttls.enable", "true")
                put("mail.imap.starttls.required", "true")
            }
        }
        val session = Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() =
                PasswordAuthentication(account.username, account.password)
        })
        val store = session.getStore(proto)
        store.connect(account.imapHost, account.imapPort, account.username, account.password)
        return store
    }

    private fun buildForegroundNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Notification channels exist from API 26; minSdk is 24, so
        // both the channel and the channel-aware Builder need guards.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            nm.getNotificationChannel(FG_CHANNEL_ID) == null
        ) {
            nm.createNotificationChannel(
                NotificationChannel(
                    FG_CHANNEL_ID,
                    "Inbox watch",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = "Keeps the real-time inbox connection alive"
                    setShowBadge(false)
                }
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, FG_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("BabyBot is watching your inbox")
            .setContentText("Auto-reply is on. New mail is handled per your account settings.")
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "EmailWatchService"
        private const val FG_CHANNEL_ID = "email_watch"
        private const val FG_NOTIFICATION_ID = 0x0E0A11
        private const val INITIAL_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 5 * 60_000L
        private const val IDLE_SESSION_MAX_MS = 25 * 60_000L
        /** Watchdog poke interval - keeps NAT mappings alive and caps
         *  worst-case mail detection latency when IDLE push is eaten
         *  by network equipment. */
        private const val KEEPALIVE_MS = 60_000L

        /**
         * Start the service if any account wants watching; ask it to
         * re-sync if it's already up. Safe to call from anywhere, any
         * number of times - after account saves, on app start, etc.
         */
        fun ensureRunning(ctx: Context) {
            EmailAccountManager.init(ctx)
            val any = EmailAccountManager.accounts.value.any { it.isWatchEligible() }
            if (any) {
                try {
                    ctx.startForegroundService(Intent(ctx, EmailWatchService::class.java))
                } catch (e: Exception) {
                    // Background-start restrictions can throw when called
                    // from contexts Android doesn't like. Non-fatal: the
                    // next foreground app open re-triggers ensureRunning.
                    Log.w(TAG, "ensureRunning: ${e.javaClass.simpleName} ${e.message}")
                }
            } else {
                // Must STOP explicitly. The previous "the service will
                // notice on its next syncWatchers()" was wishful
                // thinking: syncWatchers only runs from onStartCommand,
                // and nothing starts the service once zero accounts are
                // eligible - so disabling the LAST account left the
                // watcher running forever. stopService -> onDestroy ->
                // force-close of all IMAP stores, killing blocked
                // idle() threads immediately. No-op if not running.
                try {
                    ctx.stopService(Intent(ctx, EmailWatchService::class.java))
                } catch (e: Exception) {
                    Log.w(TAG, "ensureRunning(stop): ${e.javaClass.simpleName} ${e.message}")
                }
            }
        }
    }
}

/** Watch eligibility: can receive AND has autonomy enabled. */
internal fun EmailAccount.isWatchEligible(): Boolean =
    imapWatchEnabled && imapHost.isNotBlank() &&
        replyPolicy != ReplyPolicy.OFF && isValid()
