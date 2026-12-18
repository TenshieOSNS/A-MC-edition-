package com.clouddesk.android.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.clouddesk.android.BuildConfig
import com.clouddesk.android.core.AuthResult
import com.clouddesk.android.core.BitrateChoice
import com.clouddesk.android.core.CloudDeskConfig
import com.clouddesk.android.core.ControlOut
import com.clouddesk.android.core.DeviceDto
import com.clouddesk.android.core.ErrorText
import com.clouddesk.android.core.FpsChoice
import com.clouddesk.android.core.FsEntry
import com.clouddesk.android.core.FsRoot
import com.clouddesk.android.core.HostMessages
import com.clouddesk.android.core.HostMsg
import com.clouddesk.android.core.InputMode
import com.clouddesk.android.core.KeyMap
import com.clouddesk.android.core.MeasuredStats
import com.clouddesk.android.core.Modifier
import com.clouddesk.android.core.ModifierLatch
import com.clouddesk.android.core.MonitorInfo
import com.clouddesk.android.core.MouseButton
import com.clouddesk.android.core.PairingCode
import com.clouddesk.android.core.Permissions
import com.clouddesk.android.core.QualityChoice
import com.clouddesk.android.core.QualityPickers
import com.clouddesk.android.core.QualityPreset
import com.clouddesk.android.core.ResolutionChoice
import com.clouddesk.android.core.ServerUrl
import com.clouddesk.android.core.SignalIn
import com.clouddesk.android.core.StreamInfo
import com.clouddesk.android.core.WakeOnLan
import com.clouddesk.android.core.parseIsoMillis
import com.clouddesk.android.data.ApiClient
import com.clouddesk.android.data.ApiException
import com.clouddesk.android.data.SessionStore
import com.clouddesk.android.files.FileTransferClient
import com.clouddesk.android.files.TransferItem
import com.clouddesk.android.files.TransferService
import com.clouddesk.android.files.TransferStatus
import com.clouddesk.android.files.WakeOnLanSender
import com.clouddesk.android.signaling.SignalingClient
import com.clouddesk.android.signaling.SignalingState
import com.clouddesk.android.webrtc.ViewerPeer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Screen { LOGIN, DEVICES, VIEWER, FILES, SETTINGS }

/** A sign-in waiting on the user accepting the unencrypted public-http warning. */
data class PublicHttpWarning(
    val serverInput: String,
    val email: String,
    val password: String,
    val createAccount: Boolean,
    val displayName: String,
)

data class UiState(
    val screen: Screen = Screen.LOGIN,
    val busy: Boolean = false,
    val busyText: String = "",
    val error: String? = null,
    val info: String? = null,
    val serverUrl: String = CloudDeskConfig.DEFAULT_SERVER_URL,
    val userEmail: String = "",
    val devices: List<DeviceDto> = emptyList(),
    val signalingState: SignalingState = SignalingState.DISCONNECTED,
    val pendingHostName: String? = null,
    val sessionId: String? = null,
    val connectedHostId: String? = null,
    val connectedHostName: String = "",
    val permissions: Permissions = Permissions.NONE,
    val monitors: List<MonitorInfo> = emptyList(),
    val activeMonitor: Int = 0,
    val streamInfo: StreamInfo? = null,
    val hostStats: HostMsg.Stats? = null,
    val measured: MeasuredStats = MeasuredStats(),
    val transport: String? = null,
    val connectionState: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val inputMode: InputMode = InputMode.DIRECT,
    val resolution: ResolutionChoice = ResolutionChoice.P1080,
    val fps: FpsChoice = FpsChoice.FPS30,
    val bitrate: BitrateChoice = BitrateChoice.AUTO,
    val adaptive: Boolean = true,
    val filesPath: String? = null,
    val filesRoots: List<FsRoot> = emptyList(),
    val filesEntries: List<FsEntry> = emptyList(),
    val filesTruncated: Boolean = false,
    val filesAvailable: FileTransferClient.FilesAvailable? = null,
    val queuedShareCount: Int = 0,
    val latchVersion: Int = 0,
    val clipboardSharing: Boolean = false,
    val filesOnlySession: Boolean = false,
    /** Non-null: show the public-http warning dialog for this pending sign-in. */
    val publicHttpWarning: PublicHttpWarning? = null,
) {
    val inSession: Boolean get() = sessionId != null
    val hosts: List<DeviceDto> get() = devices.filter { it.kind == "host" }
}

/**
 * Single state holder for the whole app (no navigation library). Owns the REST
 * client, signaling socket, WebRTC peer and file-transfer client, and translates
 * their callbacks into [UiState] for Compose.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val store = SessionStore(application)
    private val http = ApiClient.sharedHttp()
    private val signaling = SignalingClient(viewModelScope, http)

    private var api: ApiClient? = null
    private var auth: AuthResult? = null
    private var wsUrl: String = ""
    private var viewerDeviceId: String? = null
    private var pendingConnectRef: String? = null
    private var pendingHost: DeviceDto? = null
    private var helloReceived = false
    private var userDisconnecting = false
    private var backgrounded = false
    private var lastClipboardSent: String? = null
    private var lastClipboardReceived: String? = null
    private var lastTransportSent: String? = null
    private var filesOnlyIdleJob: Job? = null
    private val refreshMutex = Mutex()
    private val queuedShares = ArrayList<Uri>()
    val modifierLatch = ModifierLatch()

    private val _state = MutableStateFlow(
        UiState(
            serverUrl = store.serverUrl(),
            inputMode = store.inputMode(),
            resolution = store.resolution(),
            fps = store.fps(),
            bitrate = store.bitrate(),
            adaptive = store.adaptive(),
        ),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    val viewerPeer: ViewerPeer = ViewerPeer(
        context = application,
        scope = viewModelScope,
        onControlText = { text -> try { onControlText(text) } catch (e: Exception) { _state.update { it.copy(error = "Control message error: ${e.message}") } } },
        onFilesBytes = { bytes -> try { fileClient.handleFilesBytes(bytes) } catch (e: Exception) { _state.update { it.copy(error = "File transfer error: ${e.message}") } } },
        onLocalIce = { candidate, mid, index ->
            _state.value.sessionId?.let { signaling.sendIce(it, candidate, mid, index) }
        },
        onConnectionState = { connState -> onPeerConnectionState(connState) },
        onStats = { measured, transport -> onPeerStats(measured, transport) },
        onVideoSize = { w, h ->
            if (_state.value.videoWidth != w || _state.value.videoHeight != h) {
                _state.update { it.copy(videoWidth = w, videoHeight = h) }
            }
        },
        onChannelOpen = { label ->
            if (label == "cd-control" && helloReceived) {
                sendQuality()
                if (_state.value.filesOnlySession || backgrounded) {
                    viewerPeer.sendControl(ControlOut.videoPause(true))
                }
            }
        },
    )

    private val fileClient = FileTransferClient(
        context = application,
        sendControl = { text -> viewerPeer.sendControl(text) },
        sendFiles = { frame -> viewerPeer.sendFiles(frame) },
        awaitFilesDrained = { viewerPeer.awaitFilesDrained() },
        sessionId = { _state.value.sessionId },
        transferStart = { direction, name, size ->
            val sid = _state.value.sessionId
                ?: throw IllegalStateException("Not connected to the computer.")
            try {
                signaling.transferStart(sid, direction, name, size).transferId
            } catch (e: IllegalStateException) {
                // Server error codes arrive as the exception message.
                throw IllegalStateException(ErrorText.signal(e.message))
            }
        },
        transferProgress = { id, bytes -> signaling.transferProgress(id, bytes) },
        transferReport = { id, sha, bytes -> signaling.transferReport(id, sha, bytes) },
        transferCancel = { id -> signaling.transferCancel(id) },
        onProgress = { item -> updateTransferNotification(item) },
    )

    val transfers: StateFlow<List<TransferItem>> = fileClient.transfers

    init {
        try {
            val prefs = application.getSharedPreferences("crash", android.content.Context.MODE_PRIVATE)
            prefs.getString("last", null)?.let { trace ->
                prefs.edit().remove("last").apply()
                _state.update { it.copy(error = "Last crash: " + trace.lineSequence().firstOrNull().orEmpty()) }
            }
        } catch (e: Exception) { /* ignore */ }
        TransferService.onCancelRequested = { fileClient.cancelAll() }
        viewModelScope.launch {
            signaling.events.collect { msg -> onSignal(msg) }
        }
        viewModelScope.launch {
            signaling.state.collect { sigState ->
                _state.update { it.copy(signalingState = sigState) }
                when (sigState) {
                    SignalingState.REPLACED -> _state.update {
                        it.copy(info = "Another connection replaced this one, so this phone stopped reconnecting.")
                    }
                    SignalingState.AUTH_FAILED -> {
                        if (auth != null) {
                            forceSignOut("You were signed out. Please sign in again.")
                        }
                    }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            fileClient.transfers.collect { items ->
                val running = items.firstOrNull { it.status == TransferStatus.RUNNING }
                if (running == null) {
                    try { TransferService.stop(getApplication<Application>()) } catch (e: Exception) { /* ignore */ }
                    scheduleFilesOnlyIdleEnd()
                }
            }
        }
        restoreSession()
    }

    override fun onCleared() {
        viewerPeer.dispose()
        signaling.stop()
        TransferService.onCancelRequested = null
        super.onCleared()
    }

    // ------------------------------------------------------------------ session restore / auth

    private fun restoreSession() {
        val stored = store.session() ?: return
        api = ApiClient(stored.serverUrl, http)
        wsUrl = stored.wsUrl
        viewerDeviceId = stored.viewerDeviceId
        auth = AuthResult(
            user = stored.user,
            sessionId = stored.sessionId,
            accessToken = stored.accessToken,
            accessTokenExpiresAt = stored.accessTokenExpiresAt,
            refreshToken = stored.refreshToken,
            refreshTokenExpiresAt = stored.refreshTokenExpiresAt,
        )
        _state.update {
            it.copy(
                screen = Screen.DEVICES,
                serverUrl = stored.serverUrl,
                userEmail = stored.user.email,
                busy = true,
                busyText = "Reconnecting…",
            )
        }
        viewModelScope.launch {
            try {
                val expiresAt = parseIsoMillis(stored.accessTokenExpiresAt) ?: 0L
                if (expiresAt - System.currentTimeMillis() < 120_000) {
                    if (refreshAuth() == null) {
                        forceSignOut("Your sign-in expired. Please sign in again.")
                        return@launch
                    }
                }
                afterAuth(registerDevice = true)
            } catch (e: Exception) {
                _state.update {
                    it.copy(busy = false, error = friendly(e))
                }
            }
        }
    }

    fun login(serverInput: String, email: String, password: String, createAccount: Boolean, displayName: String) {
        // Blank = the built-in default server (same-account sign-in); only the
        // Advanced field / pairing code ever passes a custom address.
        val server = CloudDeskConfig.resolveServerUrl(serverInput)
        if (ServerUrl.isPublicHttp(server)) {
            // Own cloud PC over plain http: explicit warning first, never silent.
            _state.update {
                it.copy(
                    error = null,
                    publicHttpWarning = PublicHttpWarning(server, email, password, createAccount, displayName),
                )
            }
            return
        }
        loginInternal(server, email, password, createAccount, displayName, allowPublicHttp = false)
    }

    /** User accepted the public-http warning dialog: proceed with that exact sign-in. */
    fun confirmPublicHttp() {
        val pending = _state.value.publicHttpWarning ?: return
        _state.update { it.copy(publicHttpWarning = null) }
        loginInternal(
            pending.serverInput, pending.email, pending.password,
            pending.createAccount, pending.displayName, allowPublicHttp = true,
        )
    }

    fun dismissPublicHttp() {
        _state.update { it.copy(publicHttpWarning = null) }
    }

    /** Pairing code / QR from the PC: fills server + account, then signs in (warning if public http). */
    fun loginWithPairingCode(code: String) {
        when (val r = PairingCode.decode(code)) {
            is PairingCode.Result.Invalid -> _state.update { it.copy(error = r.message) }
            is PairingCode.Result.Ok -> login(
                r.decoded.url, r.decoded.email, r.decoded.password,
                createAccount = false, displayName = "",
            )
        }
    }

    private fun loginInternal(
        serverInput: String, email: String, password: String,
        createAccount: Boolean, displayName: String, allowPublicHttp: Boolean,
    ) {
        val normalized = when (val r = ServerUrl.normalize(serverInput, BuildConfig.ALLOW_LOOPBACK_HTTP, allowPublicHttp)) {
            is ServerUrl.Result.Ok -> r
            is ServerUrl.Result.Invalid -> {
                _state.update { it.copy(error = r.message) }
                return
            }
        }
        _state.update { it.copy(busy = true, busyText = "Signing in…", error = null, info = null) }
        viewModelScope.launch {
            try {
                val client = ApiClient(normalized.baseUrl, http)
                val result = if (createAccount) {
                    client.register(email, password, displayName.ifBlank { null })
                } else {
                    client.login(email, password)
                }
                api = client
                wsUrl = normalized.wsUrl
                auth = result
                store.saveServer(normalized.baseUrl, normalized.wsUrl)
                store.saveAuth(result)
                _state.update {
                    it.copy(serverUrl = normalized.baseUrl, userEmail = result.user.email)
                }
                afterAuth(registerDevice = true)
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, error = friendly(e)) }
            }
        }
    }

    fun forgotPassword(serverInput: String, email: String) {
        val server = CloudDeskConfig.resolveServerUrl(serverInput)
        val normalized = when (val r = ServerUrl.normalize(server, BuildConfig.ALLOW_LOOPBACK_HTTP)) {
            is ServerUrl.Result.Ok -> r
            is ServerUrl.Result.Invalid -> {
                _state.update { it.copy(error = r.message) }
                return
            }
        }
        viewModelScope.launch {
            try {
                ApiClient(normalized.baseUrl, http).forgotPassword(email)
                _state.update {
                    it.copy(
                        error = null,
                        info = "If that email has an account, a reset code was sent. " +
                            "Use it on the server's reset page, then sign in with the new password.",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = friendly(e)) }
            }
        }
    }

    /** After auth is in [auth]/[api]: register this phone, load devices, open signaling. */
    private suspend fun afterAuth(registerDevice: Boolean) {
        val client = api ?: return
        val current = auth ?: return
        if (registerDevice) {
            val registered = client.registerViewerDevice(current.accessToken, store.installId())
            viewerDeviceId = registered.device.id
            store.saveViewerDeviceId(registered.device.id)
        }
        val devices = client.devices(current.accessToken)
        _state.update {
            it.copy(
                screen = Screen.DEVICES,
                busy = false,
                devices = devices,
                userEmail = current.user.email,
            )
        }
        val deviceId = viewerDeviceId
        if (deviceId != null) {
            signaling.start(
                wsUrl = wsUrl,
                accessToken = current.accessToken,
                accessTokenExpiresAt = current.accessTokenExpiresAt,
                viewerDeviceId = deviceId,
                refreshTokens = { refreshAuth() },
            )
        }
        if (queuedShares.isNotEmpty()) {
            _state.update {
                it.copy(info = "${queuedShares.size} shared file(s) queued. Connect to a computer to send them.")
            }
        }
    }

    /** REST refresh; persists rotated tokens. Returns (accessToken, expiryIso) for signaling. */
    private suspend fun refreshAuth(): Pair<String, String>? = refreshMutex.withLock {
        val client = api ?: return null
        val current = auth ?: return null
        return try {
            val fresh = client.refresh(current.refreshToken)
            auth = fresh
            store.saveAuth(fresh)
            fresh.accessToken to fresh.accessTokenExpiresAt
        } catch (e: Exception) {
            null
        }
    }

    fun logout() {
        val client = api
        val token = auth?.accessToken
        viewModelScope.launch {
            if (client != null && token != null) {
                try { client.logout(token) } catch (e: Exception) { /* local sign-out still happens */ }
            }
            forceSignOut(null)
        }
    }

    private fun forceSignOut(message: String?) {
        _state.value.sessionId?.let { signaling.endSession(it, "user") }
        signaling.stop()
        viewerPeer.closePeer()
        fileClient.cancelAll()
        auth = null
        viewerDeviceId = null
        store.clearAuth()
        _state.update {
            UiState(
                screen = Screen.LOGIN,
                serverUrl = store.serverUrl(),
                inputMode = it.inputMode,
                resolution = it.resolution,
                fps = it.fps,
                bitrate = it.bitrate,
                adaptive = it.adaptive,
                error = message,
                queuedShareCount = queuedShares.size,
            )
        }
    }

    fun refreshDevices() {
        val client = api ?: return
        val current = auth ?: return
        viewModelScope.launch {
            try {
                val devices = client.devices(current.accessToken)
                _state.update { it.copy(devices = devices, error = null) }
            } catch (e: ApiException) {
                if (e.isUnauthorized && refreshAuth() != null) {
                    refreshDevices()
                } else {
                    _state.update { it.copy(error = friendly(e)) }
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = friendly(e)) }
            }
        }
    }

    // ------------------------------------------------------------------ connect / disconnect

    fun connect(host: DeviceDto, filesOnly: Boolean = false) {
        if (_state.value.sessionId != null || _state.value.pendingHostName != null) return
        if (signaling.state.value != SignalingState.CONNECTED) {
            _state.update {
                it.copy(error = "Not connected to the server yet. Wait a moment or check the server address.")
            }
            return
        }
        pendingHost = host
        userDisconnecting = false
        helloReceived = false
        _state.update {
            it.copy(
                busy = true,
                busyText = "Asking ${host.name} for permission…",
                pendingHostName = host.name,
                filesOnlySession = filesOnly,
                error = null,
                info = null,
            )
        }
        val permissions = if (filesOnly) {
            Permissions(input = false, clipboard = false, files = true)
        } else {
            Permissions(input = true, clipboard = true, files = true)
        }
        pendingConnectRef = signaling.connectRequest(host.id, permissions)
    }

    fun cancelPending() {
        _state.value.sessionId?.let { signaling.endSession(it, "cancelled_by_viewer") }
        pendingHost = null
        pendingConnectRef = null
        _state.update { it.copy(busy = false, pendingHostName = null) }
    }

    fun disconnect() {
        userDisconnecting = true
        _state.value.sessionId?.let { signaling.endSession(it, "user") }
        endLocalSession()
        _state.update { it.copy(screen = Screen.DEVICES, info = "Disconnected.") }
    }

    private fun endLocalSession() {
        filesOnlyIdleJob?.cancel()
        fileClient.cancelAll()
        viewerPeer.closePeer()
        modifierLatch.clear()
        helloReceived = false
        lastTransportSent = null
        _state.update {
            it.copy(
                busy = false,
                pendingHostName = null,
                sessionId = null,
                connectedHostId = null,
                connectedHostName = "",
                permissions = Permissions.NONE,
                monitors = emptyList(),
                streamInfo = null,
                hostStats = null,
                measured = MeasuredStats(),
                transport = null,
                connectionState = "",
                videoWidth = 0,
                videoHeight = 0,
                filesPath = null,
                filesEntries = emptyList(),
                filesAvailable = null,
                filesOnlySession = false,
                latchVersion = it.latchVersion + 1,
            )
        }
    }

    fun go(screen: Screen) {
        _state.update { it.copy(screen = screen, error = null) }
        if (screen == Screen.FILES && _state.value.inSession && _state.value.filesPath == null) {
            loadFiles(null)
        }
        if (screen == Screen.DEVICES) refreshDevices()
    }

    fun clearMessages() {
        _state.update { it.copy(error = null, info = null) }
    }

    // ------------------------------------------------------------------ signaling events

    private fun onSignal(msg: SignalIn) {
        when (msg) {
            is SignalIn.Presence -> {
                val byId = msg.hosts.associateBy { it.deviceId }
                _state.update { s ->
                    s.copy(devices = s.devices.map { d ->
                        byId[d.id]?.let { d.copy(online = it.online, lastSeen = it.lastSeen ?: d.lastSeen) } ?: d
                    })
                }
            }
            is SignalIn.DeviceStatus -> _state.update { s ->
                s.copy(devices = s.devices.map { d ->
                    if (d.id == msg.deviceId) d.copy(online = msg.online, lastSeen = msg.lastSeen ?: d.lastSeen) else d
                })
            }
            is SignalIn.DevicePolicyChanged -> _state.update { s ->
                s.copy(devices = s.devices.map { d ->
                    if (d.id == msg.deviceId) d.copy(policy = msg.policy) else d
                })
            }
            is SignalIn.SessionPending -> {
                // sessionId is known now; cancelling uses it.
                _state.update { it.copy(sessionId = msg.sessionId) }
            }
            is SignalIn.SessionAccepted -> onSessionAccepted(msg)
            is SignalIn.SessionDenied -> {
                endLocalSession()
                _state.update { it.copy(screen = Screen.DEVICES, error = ErrorText.denied(msg.reason)) }
            }
            is SignalIn.SessionExpired -> {
                endLocalSession()
                _state.update { it.copy(screen = Screen.DEVICES, error = ErrorText.expired(msg.reason)) }
            }
            is SignalIn.SessionEnded -> {
                val wasOurs = _state.value.sessionId == msg.sessionId
                if (wasOurs) {
                    endLocalSession()
                    if (!userDisconnecting) {
                        _state.update {
                            it.copy(screen = Screen.DEVICES, info = ErrorText.ended(msg.reason, msg.by))
                        }
                    }
                    userDisconnecting = false
                }
            }
            is SignalIn.Answer -> {
                if (msg.sessionId == _state.value.sessionId) {
                    viewModelScope.launch {
                        try {
                            viewerPeer.setRemoteAnswer(msg.sdp)
                        } catch (e: Exception) {
                            _state.update { it.copy(error = "Could not start the video stream: ${e.message}") }
                        }
                    }
                }
            }
            is SignalIn.Ice -> {
                if (msg.sessionId == _state.value.sessionId) {
                    viewerPeer.addIceCandidate(msg.candidate, msg.sdpMid, msg.sdpMLineIndex)
                }
            }
            is SignalIn.PeerLost -> {
                _state.update {
                    it.copy(info = "Connection to the computer was lost. Waiting for it to come back…")
                }
            }
            is SignalIn.PeerResumed -> {
                _state.update { it.copy(info = "The computer is back.") }
            }
            is SignalIn.SessionResumed -> {
                _state.update { it.copy(permissions = msg.permissions) }
                if (msg.peerOnline && viewerPeer.isOpen) {
                    viewModelScope.launch {
                        try {
                            val sdp = viewerPeer.createOffer(iceRestart = true)
                            signaling.sendOffer(msg.sessionId, sdp)
                        } catch (e: Exception) {
                            _state.update { it.copy(error = "Could not resume the stream: ${e.message}") }
                        }
                    }
                }
            }
            is SignalIn.Error -> {
                if (msg.ref != null && msg.ref == pendingConnectRef) {
                    pendingConnectRef = null
                    endLocalSession()
                    _state.update { it.copy(screen = Screen.DEVICES, error = ErrorText.signal(msg.code)) }
                }
                // Other ref'd errors are delivered to their waiter (e.g. transfer_start).
            }
            else -> Unit
        }
    }

    private fun onSessionAccepted(msg: SignalIn.SessionAccepted) {
        pendingConnectRef = null
        val host = pendingHost
        _state.update {
            it.copy(
                busy = false,
                pendingHostName = null,
                sessionId = msg.sessionId,
                connectedHostId = msg.hostDeviceId ?: host?.id,
                connectedHostName = host?.name ?: "Computer",
                permissions = msg.permissions,
                screen = if (it.filesOnlySession) Screen.FILES else Screen.VIEWER,
                info = if (msg.ice.isEmpty) {
                    "No STUN/TURN server is configured, so this only works on the same network as the computer."
                } else {
                    null
                },
            )
        }
        viewModelScope.launch {
            try {
                viewerPeer.start(msg.ice)
                val sdp = viewerPeer.createOffer()
                if (!signaling.sendOffer(msg.sessionId, sdp)) {
                    _state.update { it.copy(error = "Lost the server connection while connecting.") }
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = "Could not start the connection: ${e.message}") }
            }
        }
    }

    private fun onPeerConnectionState(connState: String) {
        _state.update { it.copy(connectionState = connState) }
        val sid = _state.value.sessionId ?: return
        when (connState) {
            "connected" -> signaling.sessionUpdate(sid, state = "connected")
            "failed" -> _state.update {
                it.copy(
                    error = "The direct connection failed. If the phone and computer are on different " +
                        "networks, the server may need a TURN relay configured.",
                )
            }
            else -> Unit
        }
    }

    private fun onPeerStats(measured: MeasuredStats, transport: String?) {
        _state.update { it.copy(measured = measured, transport = transport ?: it.transport) }
        val sid = _state.value.sessionId ?: return
        if (transport != null && transport != lastTransportSent) {
            lastTransportSent = transport
            signaling.sessionUpdate(sid, transport = transport)
        }
    }

    // ------------------------------------------------------------------ control channel

    private fun onControlText(text: String) {
        FileTransferClient.parseFilesAvailable(text)?.let { available ->
            _state.update { it.copy(filesAvailable = available) }
            TransferService.notifyFilesAvailable(
                getApplication<Application>(), available.count, available.names.firstOrNull(),
            )
            return
        }
        val msg = HostMessages.parse(text) ?: return
        when (msg) {
            is HostMsg.Hello -> {
                if (msg.version > HostMessages.PROTOCOL_VERSION) {
                    viewerPeer.sendControl(ControlOut.bye("version"))
                    _state.update {
                        it.copy(error = "This app and the computer use incompatible protocol versions.")
                    }
                    disconnect()
                    return
                }
                helloReceived = true
                _state.update {
                    it.copy(
                        monitors = msg.monitors,
                        activeMonitor = msg.activeMonitor,
                        streamInfo = msg.stream,
                        permissions = msg.permissions,
                        clipboardSharing = msg.clipboardSharing,
                        connectedHostName = msg.hostName.ifBlank { it.connectedHostName },
                    )
                }
                sendQuality()
                if (_state.value.filesOnlySession || backgrounded) {
                    viewerPeer.sendControl(ControlOut.videoPause(true))
                }
                flushQueuedShares()
                if (_state.value.screen == Screen.FILES) loadFiles(null)
            }
            is HostMsg.Stream -> _state.update {
                it.copy(
                    streamInfo = msg.info,
                    activeMonitor = msg.monitor ?: it.activeMonitor,
                )
            }
            is HostMsg.Stats -> _state.update { it.copy(hostStats = msg) }
            is HostMsg.Clipboard -> {
                if (_state.value.permissions.clipboard && msg.text != lastClipboardSent &&
                    msg.text != lastClipboardReceived
                ) {
                    lastClipboardReceived = msg.text
                    setSystemClipboard(msg.text)
                    _state.update { it.copy(info = "Clipboard received from the computer.") }
                }
            }
            is HostMsg.Perm -> _state.update { it.copy(permissions = msg.permissions) }
            is HostMsg.Bye -> _state.update {
                it.copy(info = ErrorText.ended(msg.reason, "host"))
            }
            else -> fileClient.handleHostMsg(msg)
        }
    }

    private fun setSystemClipboard(text: String) {
        val manager = getApplication<Application>()
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("CloudDesk", text))
    }

    fun sendClipboard(text: String) {
        if (text.isEmpty()) {
            _state.update { it.copy(info = "This phone's clipboard is empty.") }
            return
        }
        if (!_state.value.permissions.clipboard) {
            _state.update { it.copy(info = "Clipboard sharing is not permitted in this session.") }
            return
        }
        val message = ControlOut.clipboard(text)
        if (message == null) {
            _state.update { it.copy(info = "That clipboard text is too large to send.") }
            return
        }
        lastClipboardSent = text
        viewerPeer.sendControl(message)
        _state.update { it.copy(info = "Clipboard sent to the computer.") }
    }

    // ------------------------------------------------------------------ input

    fun setInputMode(mode: InputMode) {
        store.saveInputMode(mode)
        _state.update { it.copy(inputMode = mode) }
    }

    fun pointerMoveAbsolute(nx: Double, ny: Double) {
        if (!_state.value.permissions.input) return
        viewerPeer.sendMove(ControlOut.mouseMove(_state.value.activeMonitor, nx, ny))
    }

    fun pointerMoveRelative(dx: Int, dy: Int) {
        if (!_state.value.permissions.input) return
        viewerPeer.sendMove(ControlOut.mouseRelative(dx, dy))
    }

    fun pointerButton(button: MouseButton, down: Boolean) {
        if (!_state.value.permissions.input) return
        if (down) {
            // Latched modifiers wrap the click (Ctrl+click etc.).
            modifierLatch.begin().forEach { sendKey(it.code, true) }
            viewerPeer.sendControl(ControlOut.button(button, true))
        } else {
            viewerPeer.sendControl(ControlOut.button(button, false))
            modifierLatch.end().forEach { sendKey(it.code, false) }
            bumpLatch()
        }
    }

    fun pointerWheel(dx: Int, dy: Int) {
        if (!_state.value.permissions.input) return
        viewerPeer.sendControl(ControlOut.wheel(dx, dy))
    }

    private fun sendKey(code: String, down: Boolean) {
        ControlOut.key(code, down)?.let { viewerPeer.sendControl(it) }
    }

    /** Special-keys bar: full chord with any latched modifiers. */
    fun sendSpecialKey(code: String) {
        if (!_state.value.permissions.input) return
        modifierLatch.chord(code).forEach { sendKey(it.code, it.down) }
        bumpLatch()
    }

    fun tapModifier(modifier: Modifier) {
        modifierLatch.tap(modifier)
        bumpLatch()
    }

    private fun bumpLatch() {
        _state.update { it.copy(latchVersion = it.latchVersion + 1) }
    }

    /**
     * Soft-keyboard text. With Ctrl/Alt/Win latched, characters become real key
     * chords (Ctrl+C); otherwise they go as Unicode `text` messages.
     */
    fun sendTextInput(text: String) {
        if (!_state.value.permissions.input || text.isEmpty()) return
        val latched = modifierLatch.active()
        val needsChord = latched.any { it != Modifier.SHIFT }
        if (needsChord) {
            for (c in text) {
                val chord = KeyMap.chordForChar(c)
                if (chord != null) {
                    modifierLatch.chord(chord.code, chord.shift).forEach { sendKey(it.code, it.down) }
                }
            }
            bumpLatch()
        } else {
            ControlOut.textMessages(text).forEach { viewerPeer.sendControl(it) }
        }
    }

    fun sendBackspace(count: Int) {
        if (!_state.value.permissions.input) return
        repeat(count.coerceIn(0, 64)) { sendSpecialKey("Backspace") }
    }

    // ------------------------------------------------------------------ quality / monitor

    fun applyQualityPickers(
        resolution: ResolutionChoice,
        fps: FpsChoice,
        bitrate: BitrateChoice,
        adaptive: Boolean,
    ) {
        store.saveQuality(resolution, fps, bitrate, adaptive)
        _state.update {
            it.copy(resolution = resolution, fps = fps, bitrate = bitrate, adaptive = adaptive)
        }
        sendQuality()
    }

    fun applyPreset(preset: QualityPreset) {
        if (_state.value.inSession) {
            viewerPeer.sendControl(ControlOut.quality(QualityChoice(preset, adaptive = _state.value.adaptive)))
            _state.update { it.copy(info = "Requested ${preset.label} quality. The computer reports what it can actually do.") }
        } else {
            _state.update { it.copy(info = "Presets apply during a session. The pickers above set your defaults.") }
        }
    }

    private fun sendQuality() {
        if (!_state.value.inSession) return
        val s = _state.value
        viewerPeer.sendControl(
            ControlOut.quality(QualityPickers.choice(s.resolution, s.fps, s.bitrate, s.adaptive)),
        )
    }

    fun switchMonitor(id: Int) {
        if (id !in 0..ControlOut.MAX_MONITOR_ID) return
        _state.update { it.copy(activeMonitor = id) }
        viewerPeer.sendControl(ControlOut.monitor(id))
    }

    fun requestKeyframe() {
        viewerPeer.sendControl(ControlOut.keyframe())
    }

    /** video_pause on background/foreground (files-only sessions stay paused). */
    fun setBackgrounded(isBackgrounded: Boolean) {
        backgrounded = isBackgrounded
        if (!_state.value.inSession) return
        val pause = isBackgrounded || _state.value.filesOnlySession
        viewerPeer.sendControl(ControlOut.videoPause(pause))
        if (!isBackgrounded) requestKeyframe()
    }

    // ------------------------------------------------------------------ files

    fun loadFiles(path: String?) {
        if (!_state.value.inSession) return
        if (!_state.value.permissions.files) {
            _state.update { it.copy(info = "File transfer is not permitted in this session.") }
            return
        }
        viewModelScope.launch {
            try {
                if (path == null) {
                    val roots = fileClient.fsRoots()
                    _state.update { it.copy(filesRoots = roots, filesPath = null, filesEntries = emptyList()) }
                } else {
                    val (entries, truncated) = fileClient.fsList(path)
                    _state.update {
                        it.copy(filesPath = path, filesEntries = entries, filesTruncated = truncated)
                    }
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = friendly(e)) }
            }
        }
    }

    fun openEntry(entry: FsEntry) {
        val current = _state.value.filesPath ?: return
        if (entry.dir) loadFiles("$current/${entry.name}")
    }

    fun filesUp() {
        val current = _state.value.filesPath ?: return
        val parent = current.substringBeforeLast('/', "")
        loadFiles(parent.ifEmpty { null })
    }

    /** Share-menu / picker uploads. Queued (with a prompt to connect) when no session can take them. */
    fun queueShared(uris: List<Uri>) {
        if (uris.isEmpty()) return
        queuedShares.addAll(uris)
        _state.update { it.copy(queuedShareCount = queuedShares.size) }
        if (_state.value.inSession && _state.value.permissions.files && helloReceived) {
            flushQueuedShares()
        } else {
            _state.update {
                it.copy(
                    info = "${queuedShares.size} file(s) queued to send. " +
                        "Connect to a computer (Connect, or Files only) and they will upload to its " +
                        "\"CloudDesk Transfers/From phone\" folder.",
                )
            }
        }
    }

    private fun flushQueuedShares() {
        if (queuedShares.isEmpty()) return
        if (!_state.value.permissions.files) {
            _state.update {
                it.copy(info = "Queued files cannot be sent: file transfer is not permitted in this session.")
            }
            return
        }
        val uris = ArrayList(queuedShares)
        queuedShares.clear()
        _state.update { it.copy(queuedShareCount = 0) }
        uploadUris(uris, destDir = "transfers/From phone")
    }

    fun uploadUris(uris: List<Uri>, destDir: String? = null) {
        if (uris.isEmpty()) return
        if (!_state.value.inSession || !_state.value.permissions.files) {
            queueShared(uris)
            return
        }
        val dest = destDir ?: _state.value.filesPath ?: "transfers/From phone"
        viewModelScope.launch {
            for (uri in uris) {
                try {
                    val item = fileClient.upload(uri, dest)
                    _state.update { it.copy(info = "Sent ${item.name} to the computer.") }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    _state.update { it.copy(error = friendly(e)) }
                }
            }
            if (_state.value.screen == Screen.FILES) {
                _state.value.filesPath?.let { loadFiles(it) }
            }
        }
    }

    fun downloadEntry(entry: FsEntry) {
        val current = _state.value.filesPath ?: return
        if (entry.dir) return
        downloadPath("$current/${entry.name}", entry.size)
    }

    fun downloadPath(path: String, sizeHint: Long = 0) {
        viewModelScope.launch {
            try {
                val item = fileClient.download(path, sizeHint)
                _state.update {
                    it.copy(info = "Downloaded ${item.name}" + (item.savedTo?.let { s -> " to $s" } ?: "") + ".")
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(error = friendly(e)) }
            }
        }
    }

    fun downloadAvailable() {
        val available = _state.value.filesAvailable ?: return
        _state.update { it.copy(filesAvailable = null, screen = Screen.FILES) }
        viewModelScope.launch {
            try {
                if (available.names.isNotEmpty()) {
                    val sizes = try {
                        fileClient.fsList(available.path).first.associate { it.name to it.size }
                    } catch (e: Exception) {
                        emptyMap()
                    }
                    for (name in available.names) {
                        try {
                            fileClient.download("${available.path}/$name", sizes[name] ?: 0)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            _state.update { it.copy(error = friendly(e)) }
                        }
                    }
                } else {
                    val (entries, _) = fileClient.fsList(available.path)
                    _state.update {
                        it.copy(filesPath = available.path, filesEntries = entries)
                    }
                    for (entry in entries.filter { !it.dir }) {
                        try {
                            fileClient.download("${available.path}/${entry.name}", entry.size)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            _state.update { it.copy(error = friendly(e)) }
                        }
                    }
                }
                _state.update { it.copy(info = "Downloads finished. Check Pictures/Movies/Download, CloudDesk folder.") }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(error = friendly(e)) }
            }
        }
    }

    fun dismissFilesAvailable() {
        _state.update { it.copy(filesAvailable = null) }
    }

    fun cancelTransfer(id: String) = fileClient.cancel(id)

    fun clearFinishedTransfers() = fileClient.clearFinished()

    private fun updateTransferNotification(item: TransferItem) {
        if (item.status != TransferStatus.RUNNING) return
        val title = when (item.direction) {
            com.clouddesk.android.files.TransferDirection.UPLOAD -> "Sending ${item.name}"
            com.clouddesk.android.files.TransferDirection.DOWNLOAD -> "Downloading ${item.name}"
        }
        try {
            TransferService.startOrUpdate(getApplication<Application>(), title, item.bytesDone, item.totalBytes)
        } catch (e: Exception) {
            // Foreground-service start can be refused from the background on new
            // Android versions; the transfer itself still runs in-process.
        }
    }

    /** Files-only session: end it after 30 s with nothing queued (HANDOFF_PROMPT). */
    private fun scheduleFilesOnlyIdleEnd() {
        if (!_state.value.filesOnlySession || !_state.value.inSession) return
        if (fileClient.hasActiveTransfers || queuedShares.isNotEmpty()) return
        filesOnlyIdleJob?.cancel()
        filesOnlyIdleJob = viewModelScope.launch {
            delay(30_000)
            if (_state.value.filesOnlySession && _state.value.inSession &&
                !fileClient.hasActiveTransfers && queuedShares.isEmpty()
            ) {
                disconnect()
            }
        }
    }

    // ------------------------------------------------------------------ Wake-on-LAN

    fun wolMac(hostDeviceId: String): String = store.wolMac(hostDeviceId)

    fun saveWolMac(hostDeviceId: String, mac: String) {
        store.saveWolMac(hostDeviceId, mac)
    }

    fun wake(host: DeviceDto, macText: String) {
        if (WakeOnLan.parseMac(macText) == null) {
            _state.update {
                it.copy(error = "That MAC address is not valid. It looks like AA:BB:CC:DD:EE:FF.")
            }
            return
        }
        store.saveWolMac(host.id, macText)
        viewModelScope.launch {
            try {
                val targets = WakeOnLanSender.wake(macText)
                _state.update {
                    it.copy(
                        error = null,
                        info = "Wake packet sent to ${targets.joinToString(", ")}. " +
                            "This only works if the phone is on the same Wi-Fi/LAN as ${host.name} " +
                            "and Wake-on-LAN is enabled on that PC. It cannot wake a PC over the internet.",
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = friendly(e)) }
            }
        }
    }

    private fun friendly(e: Exception): String = when (e) {
        is ApiException -> e.message ?: "Something went wrong."
        else -> e.message ?: "Something went wrong."
    }
}
