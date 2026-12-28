package baby.bot.app.managers

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

internal object HttpClientHolder {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)    // no read timeout for streaming
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Separate client for short-lived image fetches (WebImageMatcher,
     * thumbnail downloads, etc). Unlike the main [client] which keeps
     * read-timeout=0 for streaming LLM responses, this one has a hard
     * 10-second per-call cap.
     *
     * Why a separate client: the matcher fans out 6 parallel image fetches
     * per batch and waits for ALL of them via Deferred.await(). One stalled
     * server (slow CDN, broken cert handshake mid-response, etc) blocks the
     * whole batch forever because await() never gets a timeout signal. We
     * saw this in production: 50-candidate match started at 22:11, still
     * running at 22:22 (11+ minutes) because one URL hung mid-download.
     *
     * Configuration:
     *   - connectTimeout 8s: most working CDNs answer in <500ms; 8s catches
     *     the slow-DNS-then-good-server case while killing the dead ones.
     *   - readTimeout 8s: a tile/thumbnail under 200KB should arrive in
     *     under 2s even on a 3G connection. 8s is generous.
     *   - callTimeout 15s: HARD CAP on the whole request (connect + read +
     *     redirects). Even if individual phase timeouts somehow miss, this
     *     catches it. okhttp's overall escape hatch.
     */
    val shortClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * Turn exceptions into human-readable messages for the UI.
 */
internal fun humanMessage(e: Throwable): String = when {
    !e.message.isNullOrBlank() -> e.message!!
    e is java.net.ConnectException -> "Cannot reach server"
    e is java.net.SocketTimeoutException -> "Connection timed out"
    e is java.net.UnknownHostException -> "Unknown host"
    else -> "${e.javaClass.simpleName} (no details)"
}
