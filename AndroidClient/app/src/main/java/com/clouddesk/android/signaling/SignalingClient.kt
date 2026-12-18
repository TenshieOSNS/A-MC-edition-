package com.clouddesk.android.signaling

import com.clouddesk.android.core.Backoff
import com.clouddesk.android.core.Permissions
import com.clouddesk.android.core.SignalIn
import com.clouddesk.android.core.SignalMessages
import com.clouddesk.android.core.SignalOut
import com.clouddesk.android.core.Uuids
import com.clouddesk.android.core.parseIsoMillis
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

enum class SignalingState {
    DISCONNECTED, CONNECTING, CONNECTED,
    /** Closed 4409: another connection replaced this one. Never auto-reconnect. */
    REPLACED,
    /** Closed 4403 / refresh failed: the user must sign in again. */
    AUTH_FAILED,
}

/**
 * Viewer signaling socket (PROTOCOL.md section 2).
 *
 * - Authenticates with access token + viewer device id, refreshes via REST before
 *   expiry and sends auth_refresh so the socket survives token rotation.
 * - Reconnects with Backoff (1s -> 30s jitter) on network loss, except 4409
 *   (replaced - reconnecting would fight the newer connection) and 4403.
 * - On 4401 it tries one REST refresh, then reconnects; if refresh fails it
 *   reports AUTH_FAILED so the UI can send the user back to login.
 */
class SignalingClient(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
) {
    private val _state = MutableStateFlow(SignalingState.DISCONNECTED)
    val state: StateFlow<SignalingState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<SignalIn>(extraBufferCapacity = 256)
    val events: SharedFlow<SignalIn> = _events.asSharedFlow()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var stopped = true
    @Volatile private var wsUrl: String = ""
    @Volatile private var deviceId: String = ""
    @Volatile private var accessToken: String = ""
    @Volatile private var accessExpiresAtMs: Long = 0L

    /** Returns a fresh access token (and its expiry ISO) after a REST refresh, or null if refresh failed. */
    @Volatile private var refreshTokens: (suspend () -> Pair<String, String>?)? = null

    private val backoff = Backoff()
    private var refreshJob: Job? = null
    private var reconnectJob: Job? = null

    /** transfer_start waiters keyed by the client-chosen ref id. */
    private val transferWaiters = ConcurrentHashMap<String, CompletableDeferred<SignalIn.TransferStarted>>()

    fun start(
        wsUrl: String,
        accessToken: String,
        accessTokenExpiresAt: String,
        viewerDeviceId: String,
        refreshTokens: suspend () -> Pair<String, String>?,
    ) {
        stopInternal()
        stopped = false
        this.wsUrl = wsUrl
        this.accessToken = accessToken
        this.accessExpiresAtMs = parseIsoMillis(accessTokenExpiresAt) ?: 0L
        this.deviceId = viewerDeviceId
        this.refreshTokens = refreshTokens
        backoff.reset()
        connect()
    }

    fun stop() {
        stopInternal()
        _state.value = SignalingState.DISCONNECTED
    }

    private fun stopInternal() {
        stopped = true
        refreshJob?.cancel(); refreshJob = null
        reconnectJob?.cancel(); reconnectJob = null
        socket?.close(1000, "client closing")
        socket = null
        transferWaiters.values.forEach { it.cancel() }
        transferWaiters.clear()
    }

    /** Update the token after an out-of-band refresh (e.g. device list call refreshed it). */
    fun updateToken(accessToken: String, accessTokenExpiresAt: String) {
        this.accessToken = accessToken
        accessExpiresAtMs = parseIsoMillis(accessTokenExpiresAt) ?: 0L
        scheduleRefresh()
    }

    fun send(text: String): Boolean {
        if (text.toByteArray(Charsets.UTF_8).size > SignalOut.MAX_MESSAGE_BYTES) return false
        return socket?.send(text) == true
    }

    // ------------------------------------------------------------------ typed sends

    fun connectRequest(hostDeviceId: String, permissions: Permissions): String {
        val id = Uuids.random()
        send(SignalOut.connectRequest(hostDeviceId, permissions, id))
        return id
    }

    fun sendOffer(sessionId: String, sdp: String): Boolean = send(SignalOut.offer(sessionId, sdp))

    fun sendIce(sessionId: String, candidate: String, sdpMid: String?, sdpMLineIndex: Int): Boolean =
        send(SignalOut.ice(sessionId, candidate, sdpMid, sdpMLineIndex))

    fun sessionUpdate(sessionId: String, state: String? = null, transport: String? = null) {
        send(SignalOut.sessionUpdate(sessionId, state, transport))
    }

    fun endSession(sessionId: String, reason: String = "user") {
        send(SignalOut.endSession(sessionId, reason))
    }

    fun resumeSession(sessionId: String) {
        send(SignalOut.resumeSession(sessionId))
    }

    /**
     * Sends transfer_start and waits for transfer_started; the returned transferId
     * becomes the xid for the peer file protocol. Throws on server error / timeout.
     */
    suspend fun transferStart(
        sessionId: String,
        direction: String,
        name: String,
        size: Long,
    ): SignalIn.TransferStarted {
        val ref = Uuids.random()
        val waiter = CompletableDeferred<SignalIn.TransferStarted>()
        transferWaiters[ref] = waiter
        try {
            if (!send(SignalOut.transferStart(sessionId, direction, name, size, ref))) {
                throw IllegalStateException("Not connected to the server.")
            }
            return withTimeout(30_000) { waiter.await() }
        } catch (e: TimeoutCancellationException) {
            throw IllegalStateException("The server did not start the transfer in time.")
        } finally {
            transferWaiters.remove(ref)
        }
    }

    fun transferProgress(transferId: String, bytes: Long) {
        send(SignalOut.transferProgress(transferId, bytes))
    }

    fun transferReport(transferId: String, sha256: String, bytes: Long) {
        send(SignalOut.transferReport(transferId, sha256, bytes))
    }

    fun transferCancel(transferId: String) {
        send(SignalOut.transferCancel(transferId))
    }

    // ------------------------------------------------------------------ socket lifecycle

    private fun connect() {
        if (stopped) return
        _state.value = SignalingState.CONNECTING
        val request = Request.Builder().url(wsUrl).build()
        socket = http.newWebSocket(request, listener)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (stopped) {
                webSocket.close(1000, "stopped")
                return
            }
            webSocket.send(SignalOut.auth(accessToken, deviceId))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = SignalMessages.parse(text) ?: return
            when (msg) {
                is SignalIn.AuthOk -> {
                    backoff.reset()
                    _state.value = SignalingState.CONNECTED
                    parseIsoMillis(msg.tokenExpiresAt)?.let { accessExpiresAtMs = it }
                    scheduleRefresh()
                }
                is SignalIn.AuthRefreshed -> {
                    parseIsoMillis(msg.tokenExpiresAt)?.let { accessExpiresAtMs = it }
                    scheduleRefresh()
                }
                is SignalIn.TransferStarted -> {
                    msg.ref?.let { transferWaiters.remove(it)?.complete(msg) }
                }
                is SignalIn.Error -> {
                    msg.ref?.let { ref ->
                        transferWaiters.remove(ref)?.completeExceptionally(
                            IllegalStateException(msg.code),
                        )
                    }
                }
                else -> Unit
            }
            _events.tryEmit(msg)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleClose(code)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // OkHttp reports the HTTP status for a rejected upgrade; the WS close
            // code (4401 etc.) only arrives via onClosed for accepted sockets.
            handleClose(response?.code ?: 1006)
        }
    }

    private fun handleClose(code: Int) {
        socket = null
        refreshJob?.cancel(); refreshJob = null
        if (stopped) return
        when (code) {
            4409 -> _state.value = SignalingState.REPLACED
            4403 -> _state.value = SignalingState.AUTH_FAILED
            4401, 401 -> scope.launch {
                // Token expired/rejected: one REST refresh, then reconnect.
                if (doRefresh()) {
                    backoff.reset()
                    connect()
                } else {
                    _state.value = SignalingState.AUTH_FAILED
                }
            }
            4429 -> scheduleReconnect(backoff.nextMsAtLeast(5_000))
            else -> scheduleReconnect(backoff.nextMs())
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (stopped) return
        _state.value = SignalingState.CONNECTING
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!stopped) connect()
        }
    }

    /** Refresh ~60 s before expiry and push auth_refresh so the socket is not closed 4401. */
    private fun scheduleRefresh() {
        refreshJob?.cancel()
        if (stopped || accessExpiresAtMs <= 0L) return
        val waitMs = accessExpiresAtMs - System.currentTimeMillis() - 60_000
        refreshJob = scope.launch {
            if (waitMs > 0) delay(waitMs)
            if (stopped) return@launch
            if (doRefresh()) {
                send(SignalOut.authRefresh(accessToken))
                // auth_refreshed reply reschedules; schedule anyway as a safety net.
                scheduleRefresh()
            } else {
                _state.value = SignalingState.AUTH_FAILED
            }
        }
    }

    private suspend fun doRefresh(): Boolean {
        val refresher = refreshTokens ?: return false
        val fresh = try {
            refresher()
        } catch (e: Exception) {
            null
        } ?: return false
        accessToken = fresh.first
        accessExpiresAtMs = parseIsoMillis(fresh.second) ?: 0L
        return true
    }
}
