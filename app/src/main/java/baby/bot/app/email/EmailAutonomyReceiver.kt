package baby.bot.app.email

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles taps on the autonomous-reply approval notification.
 *
 *  - SEND:    send the stashed reply once. Sender stays on approval.
 *  - ALWAYS:  send AND add the sender to the account's autoSendSenders
 *             list - future replies to them go out without asking.
 *             This is the trust-escalation step.
 *  - DISMISS: drop the stashed reply (notification swiped away).
 *
 * Network I/O from a receiver uses goAsync() + a worker coroutine;
 * the ~10s async window is plenty for one SMTP send with our 15s
 * connect timeout.
 *
 * Failed sends KEEP the stashed pending and the visible notification -
 * user can retry by tapping Send again. A Toast surfaces the failure
 * so they aren't left wondering. Clearing the stash on failure would
 * lose the draft AND leave `replied:` set from the pre-send claim,
 * making the message unreachable.
 */
class EmailAutonomyReceiver : BroadcastReceiver() {

    private fun toast(ctx: Context, msg: String) {
        // BroadcastReceiver coroutines run on Dispatchers.IO; Toast
        // must be posted from the main looper.
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show()
        }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        val pendingId = intent.getIntExtra(EXTRA_PENDING_ID, -1)
        if (pendingId < 0) return
        val action = intent.action ?: return

        val pending = EmailAutonomyEngine.loadPending(ctx, pendingId)
        if (pending == null) {
            Log.w(TAG, "no stashed reply for pendingId=$pendingId (already handled?)")
            cancelNotification(ctx, pendingId)
            return
        }

        when (action) {
            ACTION_DISMISS -> {
                EmailAutonomyEngine.dropPending(ctx, pendingId)
                Log.d(TAG, "dismissed pendingId=$pendingId")
            }
            ACTION_EDIT_SEND -> {
                val edited = android.app.RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_EDITED_REPLY)?.toString()?.trim().orEmpty()
                if (edited.isBlank()) {
                    // Empty submit = user changed their mind mid-edit.
                    // Drop it like a dismiss (also clears the spinner
                    // the system shows on the notification after a
                    // RemoteInput submit).
                    EmailAutonomyEngine.dropPending(ctx, pendingId)
                    cancelNotification(ctx, pendingId)
                    Log.d(TAG, "edit submitted empty - dropped pendingId=$pendingId")
                    return
                }
                val result = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = EmailAutonomyEngine.sendPending(ctx, pending, overrideText = edited)
                        Log.d(TAG, "edited send pendingId=$pendingId ok=$ok")
                        if (ok) {
                            EmailAutonomyEngine.clearPending(ctx, pendingId)
                            cancelNotification(ctx, pendingId)
                        } else {
                            // Keep stash + notification so user can tap Send again.
                            toast(ctx, "Send failed — tap Send in the notification to retry")
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, "edited send failed: ${e.javaClass.simpleName} ${e.message}")
                        toast(ctx, "Send failed: ${e.javaClass.simpleName}")
                    } finally {
                        result.finish()
                    }
                }
            }
            ACTION_SEND, ACTION_ALWAYS -> {
                val result = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = EmailAutonomyEngine.sendPending(ctx, pending)
                        Log.d(TAG, "approval send pendingId=$pendingId ok=$ok")
                        if (ok) {
                            if (action == ACTION_ALWAYS) {
                                EmailAutonomyEngine.grantAlwaysAllow(
                                    ctx, pending.accountId, pending.sender
                                )
                            }
                            EmailAutonomyEngine.clearPending(ctx, pendingId)
                            cancelNotification(ctx, pendingId)
                        } else {
                            // Keep stash + notification so user can tap Send again.
                            // ALWAYS grant is deliberately NOT granted here - trust
                            // escalation only fires on a confirmed successful send.
                            toast(ctx, "Send failed — tap Send in the notification to retry")
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, "approval send failed: ${e.javaClass.simpleName} ${e.message}")
                        toast(ctx, "Send failed: ${e.javaClass.simpleName}")
                    } finally {
                        result.finish()
                    }
                }
            }
        }
        if (action == ACTION_DISMISS) cancelNotification(ctx, pendingId)
    }

    private fun cancelNotification(ctx: Context, id: Int) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
    }

    companion object {
        private const val TAG = "EmailAutonomyReceiver"
        const val EXTRA_PENDING_ID = "pending_id"
        const val ACTION_SEND = "baby.bot.app.email.APPROVE_SEND"
        const val ACTION_ALWAYS = "baby.bot.app.email.APPROVE_ALWAYS"
        const val ACTION_DISMISS = "baby.bot.app.email.APPROVE_DISMISS"
        const val ACTION_EDIT_SEND = "baby.bot.app.email.APPROVE_EDIT_SEND"
        /** RemoteInput result key carrying the user-edited reply text. */
        const val KEY_EDITED_REPLY = "edited_reply"
    }
}
