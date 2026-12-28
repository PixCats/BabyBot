package baby.bot.app.managers

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Suspend-based permission requester. Tools call [request] which suspends until
 * the user has granted or denied the permission. MainActivity observes
 * [pendingRequest] / [pendingBatchRequest] and launches the actual system permission dialog.
 */
object PermissionManager {

    data class PermissionRequest(
        val permission: String,
        private val completer: CompletableDeferred<Boolean>
    ) {
        fun grant() { completer.complete(true) }
        fun deny()  { completer.complete(false) }
    }

    data class BatchPermissionRequest(
        val permissions: List<String>,
        private val completer: CompletableDeferred<Map<String, Boolean>>
    ) {
        fun resolve(results: Map<String, Boolean>) { completer.complete(results) }
    }

    private val _pendingRequest = MutableStateFlow<PermissionRequest?>(null)
    val pendingRequest: StateFlow<PermissionRequest?> = _pendingRequest.asStateFlow()

    private val _pendingBatchRequest = MutableStateFlow<BatchPermissionRequest?>(null)
    val pendingBatchRequest: StateFlow<BatchPermissionRequest?> = _pendingBatchRequest.asStateFlow()

    /** Synchronous check - already granted? */
    fun isGranted(ctx: Context, permission: String): Boolean {
        return ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Request a single permission. Returns true if granted (or was already granted).
     */
    suspend fun request(ctx: Context, permission: String): Boolean {
        if (isGranted(ctx, permission)) return true

        val completer = CompletableDeferred<Boolean>()
        _pendingRequest.value = PermissionRequest(permission, completer)
        return completer.await()
    }

    /**
     * Request a batch of permissions at once. Returns a map of permission → granted.
     * Used by the welcome screen.
     */
    suspend fun requestBatch(ctx: Context, permissions: List<String>): Map<String, Boolean> {
        // Filter out already-granted ones
        val needed = permissions.filterNot { isGranted(ctx, it) }
        if (needed.isEmpty()) {
            return permissions.associateWith { true }
        }

        val completer = CompletableDeferred<Map<String, Boolean>>()
        _pendingBatchRequest.value = BatchPermissionRequest(needed, completer)
        val batchResult = completer.await()
        // Union with already-granted
        return permissions.associateWith { perm ->
            batchResult[perm] ?: isGranted(ctx, perm)
        }
    }

    /** Called by MainActivity after the system dialog resolves (single perm). */
    fun resolve(granted: Boolean) {
        _pendingRequest.value?.let {
            if (granted) it.grant() else it.deny()
        }
        _pendingRequest.value = null
    }

    /** Called by MainActivity after the system dialog resolves (batch). */
    fun resolveBatch(results: Map<String, Boolean>) {
        _pendingBatchRequest.value?.resolve(results)
        _pendingBatchRequest.value = null
    }
}
