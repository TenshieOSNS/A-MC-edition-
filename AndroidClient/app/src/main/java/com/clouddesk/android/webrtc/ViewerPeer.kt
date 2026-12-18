package com.clouddesk.android.webrtc

import android.content.Context
import com.clouddesk.android.core.CandidatePairInfo
import com.clouddesk.android.core.IceConfig
import com.clouddesk.android.core.InboundSample
import com.clouddesk.android.core.MeasuredStats
import com.clouddesk.android.core.SdpTools
import com.clouddesk.android.core.StreamStatsMath
import com.clouddesk.android.core.TransportClassifier
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/**
 * The viewer side of the WebRTC peer (PROTOCOL.md sections 3-5).
 *
 * The viewer creates the offer and the three data channels:
 *  - cd-control: reliable ordered JSON
 *  - cd-move:    unreliable, unordered, maxRetransmits=0 (mouse moves only)
 *  - cd-files:   reliable ordered binary chunk frames
 * One recvonly video transceiver; H.264 is preferred by reordering the offer SDP
 * (SdpTools.preferH264). Stats are measured locally from getStats(), never copied
 * from what the host advertises.
 *
 * VERIFY: org.webrtc API surface of io.getstream:stream-webrtc-android. Written
 * against the standard libwebrtc Android API (DataChannel.Observer incl.
 * onBufferedAmountChange(long), PeerConnection.Observer, SdpObserver,
 * RtpTransceiver, RTCStatsReport.statsMap).
 */
class ViewerPeer(
    context: Context,
    private val scope: CoroutineScope,
    private val onControlText: (String) -> Unit,
    private val onFilesBytes: (ByteArray) -> Unit,
    private val onLocalIce: (candidate: String, sdpMid: String?, sdpMLineIndex: Int) -> Unit,
    private val onConnectionState: (String) -> Unit,
    private val onStats: (MeasuredStats, transport: String?) -> Unit,
    private val onVideoSize: (width: Int, height: Int) -> Unit,
    private val onChannelOpen: (label: String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val eglBase: EglBase = EglBase.create()
    private var factory: PeerConnectionFactory? = null

    @Volatile private var pc: PeerConnection? = null
    @Volatile private var control: DataChannel? = null
    @Volatile private var move: DataChannel? = null
    @Volatile private var files: DataChannel? = null
    @Volatile private var videoTrack: VideoTrack? = null
    @Volatile private var renderer: SurfaceViewRenderer? = null
    @Volatile private var rendererInitialised = false

    private var statsJob: Job? = null
    private var prevSample: InboundSample? = null
    @Volatile private var lastTransport: String? = null

    val isOpen: Boolean get() = pc != null
    val controlOpen: Boolean get() = control?.state() == DataChannel.State.OPEN
    val filesBufferedAmount: Long get() = files?.bufferedAmount() ?: 0L

    // ------------------------------------------------------------------ lifecycle

    /** Creates a fresh PeerConnection + channels. Call before [createOffer]. */
    fun start(ice: IceConfig) {
        closePeer()
        val f = factory ?: createFactory().also { factory = it }
        val iceServers = ice.iceServers.map { server ->
            val builder = PeerConnection.IceServer.builder(server.urls)
            if (server.username != null) builder.setUsername(server.username)
            if (server.credential != null) builder.setPassword(server.credential)
            builder.createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val connection = f.createPeerConnection(config, peerObserver)
            ?: throw IllegalStateException("Could not create the peer connection.")
        pc = connection

        control = connection.createDataChannel("cd-control", DataChannel.Init().apply {
            ordered = true
        })?.also { it.registerObserver(channelObserver("cd-control")) }
        move = connection.createDataChannel("cd-move", DataChannel.Init().apply {
            ordered = false
            maxRetransmits = 0
        })?.also { it.registerObserver(channelObserver("cd-move")) }
        files = connection.createDataChannel("cd-files", DataChannel.Init().apply {
            ordered = true
        })?.also { it.registerObserver(channelObserver("cd-files")) }

        connection.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        prevSample = null
        lastTransport = null
        startStatsPolling()
    }

    private fun createFactory(): PeerConnectionFactory {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .createInitializationOptions(),
        )
        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        return PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    /** Creates the offer (H.264 preferred), sets it as local description, returns the SDP to signal. */
    suspend fun createOffer(iceRestart: Boolean = false): String {
        val connection = pc ?: throw IllegalStateException("Peer is not started.")
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            if (iceRestart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        val created = CompletableDeferred<SessionDescription>()
        connection.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) { created.complete(desc) }
            override fun onCreateFailure(error: String?) {
                created.completeExceptionally(IllegalStateException(error ?: "createOffer failed"))
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, constraints)
        val offer = created.await()
        val munged = SessionDescription(SessionDescription.Type.OFFER, SdpTools.preferH264(offer.description))
        setLocal(connection, munged)
        return munged.description
    }

    suspend fun setRemoteAnswer(sdp: String) {
        val connection = pc ?: return
        val done = CompletableDeferred<Unit>()
        connection.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {}
            override fun onCreateFailure(error: String?) {}
            override fun onSetSuccess() { done.complete(Unit) }
            override fun onSetFailure(error: String?) {
                done.completeExceptionally(IllegalStateException(error ?: "setRemoteDescription failed"))
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
        done.await()
    }

    private suspend fun setLocal(connection: PeerConnection, desc: SessionDescription) {
        val done = CompletableDeferred<Unit>()
        connection.setLocalDescription(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription) {}
            override fun onCreateFailure(error: String?) {}
            override fun onSetSuccess() { done.complete(Unit) }
            override fun onSetFailure(error: String?) {
                done.completeExceptionally(IllegalStateException(error ?: "setLocalDescription failed"))
            }
        }, desc)
        done.await()
    }

    fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (candidate.isEmpty()) return // end-of-candidates marker; nothing to add
        try {
            pc?.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
        } catch (e: Exception) { /* malformed candidate must not kill the app */ }
    }

    /** Closes the peer connection + channels; the factory/EGL stay for the next session. */
    fun closePeer() {
        statsJob?.cancel(); statsJob = null
        videoTrack?.let { track -> renderer?.let { track.removeSink(it) } }
        videoTrack = null
        listOf(control, move, files).forEach { channel ->
            try { channel?.unregisterObserver() } catch (e: Exception) { /* already gone */ }
            try { channel?.close() } catch (e: Exception) { /* already gone */ }
            try { channel?.dispose() } catch (e: Exception) { /* already gone */ }
        }
        control = null; move = null; files = null
        try { pc?.close() } catch (e: Exception) { /* already gone */ }
        try { pc?.dispose() } catch (e: Exception) { /* already gone */ }
        pc = null
        prevSample = null
    }

    /** Final teardown (ViewModel cleared). */
    fun dispose() {
        closePeer()
        detachRenderer()
        try { factory?.dispose() } catch (e: Exception) { /* already gone */ }
        factory = null
        try { eglBase.release() } catch (e: Exception) { /* already gone */ }
    }

    // ------------------------------------------------------------------ rendering

    /** Attaches the Compose-hosted renderer. Safe to call before the track arrives. */
    fun attachRenderer(view: SurfaceViewRenderer) {
        if (renderer === view && rendererInitialised) {
            videoTrack?.addSink(view)
            return
        }
        detachRenderer()
        renderer = view
        view.init(eglBase.eglBaseContext, object : org.webrtc.RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {}
            override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                val swapped = rotation == 90 || rotation == 270
                onVideoSize(if (swapped) height else width, if (swapped) width else height)
            }
        })
        rendererInitialised = true
        view.setScalingType(org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        view.setEnableHardwareScaler(true)
        view.setMirror(false)
        videoTrack?.addSink(view)
    }

    fun detachRenderer() {
        val view = renderer ?: return
        videoTrack?.removeSink(view)
        if (rendererInitialised) {
            try { view.release() } catch (e: Exception) { /* already released */ }
        }
        renderer = null
        rendererInitialised = false
    }

    // ------------------------------------------------------------------ sending

    fun sendControl(text: String): Boolean = sendText(control, text)
    fun sendMove(text: String): Boolean = sendText(move, text)

    private fun sendText(channel: DataChannel?, text: String): Boolean {
        val ch = channel ?: return false
        if (ch.state() != DataChannel.State.OPEN) return false
        return ch.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
    }

    fun sendFiles(frame: ByteArray): Boolean {
        val ch = files ?: return false
        if (ch.state() != DataChannel.State.OPEN) return false
        return ch.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))
    }

    /** Back-pressure: wait until the files channel drains below [limitBytes] (PROTOCOL.md section 6). */
    suspend fun awaitFilesDrained(limitBytes: Long = 256 * 1024) {
        while (files != null && filesBufferedAmount > limitBytes) {
            delay(20)
        }
    }

    // ------------------------------------------------------------------ observers

    private fun channelObserver(label: String): DataChannel.Observer = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {
            // Polling in awaitFilesDrained is the actual gate; this exists so the
            // observer contract is complete across libwebrtc versions.
        }

        override fun onStateChange() {
            val channel = when (label) {
                "cd-control" -> control
                "cd-move" -> move
                else -> files
            }
            if (channel?.state() == DataChannel.State.OPEN) onChannelOpen(label)
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            when (label) {
                "cd-control" -> onControlText(String(bytes, Charsets.UTF_8))
                "cd-files" -> onFilesBytes(bytes)
                else -> Unit // cd-move is send-only for the viewer
            }
        }
    }

    private val peerObserver = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            onConnectionState(state.name.lowercase())
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            onConnectionState(state.name.lowercase())
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
        override fun onIceCandidate(candidate: IceCandidate) {
            onLocalIce(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {
            // Channels are created by the viewer; a host-created channel is unexpected.
            try { channel.close() } catch (e: Exception) { /* ignore */ }
        }
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            try {
                val track = receiver.track() as? VideoTrack ?: return
                videoTrack = track
                track.setEnabled(true)
                renderer?.let { track.addSink(it) }
            } catch (e: Exception) { /* renderer race must not kill the app */ }
        }
    }

    // ------------------------------------------------------------------ stats

    private fun startStatsPolling() {
        statsJob?.cancel()
        statsJob = scope.launch {
            while (isActive && pc != null) {
                delay(1_000)
                val connection = pc ?: break
                connection.getStats { report -> try {
                    val stats = report.statsMap.values
                    val inbound = stats.firstOrNull { s ->
                        s.type == "inbound-rtp" &&
                            (s.members["kind"] == "video" || s.members["mediaType"] == "video")
                    }
                    val pairs = stats.filter { it.type == "candidate-pair" }
                    val byId = report.statsMap
                    val pairInfos = pairs.map { pair ->
                        val local = (pair.members["localCandidateId"] as? String)?.let { byId[it] }
                        val remote = (pair.members["remoteCandidateId"] as? String)?.let { byId[it] }
                        CandidatePairInfo(
                            localType = local?.members?.get("candidateType") as? String,
                            remoteType = remote?.members?.get("candidateType") as? String,
                            selected = pair.members["selected"] == true,
                            nominated = pair.members["nominated"] == true,
                            state = pair.members["state"] as? String,
                            rttMs = (pair.members["currentRoundTripTime"] as? Number)
                                ?.toDouble()?.times(1000.0),
                        )
                    }
                    val picked = TransportClassifier.pick(pairInfos)
                    val transport = picked?.let { TransportClassifier.classify(it.localType, it.remoteType) }
                        ?: lastTransport
                    if (transport != null) lastTransport = transport
                    val sample = inbound?.let { s ->
                        InboundSample(
                            timeMs = System.currentTimeMillis(),
                            bytesReceived = longMember(s, "bytesReceived"),
                            framesDecoded = longMember(s, "framesDecoded"),
                            packetsReceived = longMember(s, "packetsReceived"),
                            packetsLost = longMember(s, "packetsLost"),
                            frameWidth = (s.members["frameWidth"] as? Number)?.toInt(),
                            frameHeight = (s.members["frameHeight"] as? Number)?.toInt(),
                        )
                    }
                    if (sample != null) {
                        val measured = StreamStatsMath.compute(prevSample, sample, picked?.rttMs)
                        prevSample = sample
                        if (sample.frameWidth != null && sample.frameHeight != null &&
                            sample.frameWidth > 0 && sample.frameHeight > 0
                        ) {
                            onVideoSize(sample.frameWidth, sample.frameHeight)
                        }
                        onStats(measured, transport)
                    } else if (transport != null) {
                        onStats(MeasuredStats(rttMs = picked?.rttMs), transport)
                    }
                    } catch (e: Exception) { /* stats must never crash the session */ }
                }
            }
        }
    }

    private fun longMember(stats: RTCStats, name: String): Long =
        (stats.members[name] as? Number)?.toLong() ?: 0L
}
