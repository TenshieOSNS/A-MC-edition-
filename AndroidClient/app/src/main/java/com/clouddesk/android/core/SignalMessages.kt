package com.clouddesk.android.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Viewer -> server signaling messages (PROTOCOL.md section 2). Field names are exactly those SignalingServer/src/hub.js reads
 * (`type`, `token`, `deviceId`, `hostDeviceId`, `permissions`, `sessionId`, `data`, `state`, `transport`, `transferId`, ...).
 * The signaling protocol uses "type"; peer data channels use "t".
 */
object SignalOut {
    const val MAX_MESSAGE_BYTES = 256 * 1024

    /** First message after the socket opens (within 10 s). Viewer role: access token + registered viewer device id. */
    fun auth(accessToken: String, viewerDeviceId: String): String =
        buildJsonObject { put("type", "auth"); put("token", accessToken); put("deviceId", viewerDeviceId) }.toString()

    fun authRefresh(accessToken: String): String =
        buildJsonObject { put("type", "auth_refresh"); put("token", accessToken) }.toString()

    fun ping(t: Long): String = buildJsonObject { put("type", "ping"); put("t", t) }.toString()

    /** [id] is echoed by the server as `id` on session_pending and as `ref` on errors, so a refusal can be matched to this request. */
    fun connectRequest(hostDeviceId: String, permissions: Permissions, id: String): String =
        buildJsonObject {
            put("type", "connect_request")
            put("hostDeviceId", hostDeviceId)
            put("permissions", permissions.toJson())
            put("id", id)
        }.toString()

    fun offer(sessionId: String, sdp: String): String =
        buildJsonObject {
            put("type", "offer")
            put("sessionId", sessionId)
            put("data", buildJsonObject { put("type", "offer"); put("sdp", sdp) })
        }.toString()

    fun ice(sessionId: String, candidate: String, sdpMid: String?, sdpMLineIndex: Int): String =
        buildJsonObject {
            put("type", "ice")
            put("sessionId", sessionId)
            put("data", buildJsonObject {
                put("candidate", candidate)
                if (sdpMid != null) put("sdpMid", sdpMid)
                put("sdpMLineIndex", sdpMLineIndex)
            })
        }.toString()

    fun sessionUpdate(sessionId: String, state: String? = null, transport: String? = null): String =
        buildJsonObject {
            put("type", "session_update")
            put("sessionId", sessionId)
            if (state != null) put("state", state)
            if (transport != null) {
                require(transport == "lan" || transport == "p2p" || transport == "relay") { "transport" }
                put("transport", transport)
            }
        }.toString()

    fun endSession(sessionId: String, reason: String): String =
        buildJsonObject { put("type", "end_session"); put("sessionId", sessionId); put("reason", reason.take(100)) }.toString()

    /** [id] is echoed as `ref` on an error so a refused resume can be matched to its session. */
    fun resumeSession(sessionId: String, id: String = sessionId): String =
        buildJsonObject { put("type", "resume_session"); put("sessionId", sessionId); put("id", id) }.toString()

    // ------------------------------------------------------------------ file-transfer bookkeeping (bytes never touch the server)

    /** [direction] is `upload` (viewer -> host) or `download` (host -> viewer). Needs the `files` permission. */
    fun transferStart(sessionId: String, direction: String, name: String, size: Long, id: String): String {
        require(direction == "upload" || direction == "download") { "direction" }
        require(size >= 0) { "size" }
        return buildJsonObject {
            put("type", "transfer_start")
            put("sessionId", sessionId)
            put("direction", direction)
            put("name", name.take(255))
            put("size", size)
            put("id", id)
        }.toString()
    }

    fun transferProgress(transferId: String, bytes: Long): String =
        buildJsonObject { put("type", "transfer_progress"); put("transferId", transferId); put("bytes", bytes) }.toString()

    fun transferReport(transferId: String, sha256: String, bytes: Long): String {
        require(Sha256.isValidHex(sha256)) { "sha256 must be 64 lowercase hex characters" }
        return buildJsonObject {
            put("type", "transfer_report"); put("transferId", transferId); put("sha256", sha256); put("bytes", bytes)
        }.toString()
    }

    fun transferCancel(transferId: String): String =
        buildJsonObject { put("type", "transfer_cancel"); put("transferId", transferId) }.toString()
}

// ====================================================================== server -> viewer

data class HostPresence(val deviceId: String, val online: Boolean, val lastSeen: String?)

sealed interface SignalIn {
    data class AuthOk(val role: String, val deviceId: String, val tokenExpiresAt: String?) : SignalIn
    data class Presence(val hosts: List<HostPresence>) : SignalIn
    data class DeviceStatus(val deviceId: String, val online: Boolean, val lastSeen: String?) : SignalIn
    data class DevicePolicyChanged(val deviceId: String, val policy: DevicePolicy) : SignalIn
    data class AuthRefreshed(val tokenExpiresAt: String?) : SignalIn

    data class SessionPending(val sessionId: String, val hostDeviceId: String?, val id: String?) : SignalIn
    data class SessionAccepted(
        val sessionId: String,
        val hostDeviceId: String?,
        val permissions: Permissions,
        val autoApproved: Boolean,
        val ice: IceConfig,
    ) : SignalIn
    data class SessionDenied(val sessionId: String, val reason: String) : SignalIn
    data class SessionExpired(val sessionId: String, val reason: String) : SignalIn
    data class SessionEnded(val sessionId: String, val reason: String, val by: String?) : SignalIn

    data class Answer(val sessionId: String, val sdp: String) : SignalIn
    /** From the host. [candidate] may be empty (end-of-candidates marker). */
    data class Ice(val sessionId: String, val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int) : SignalIn
    data class SessionUpdate(val sessionId: String, val state: String?, val transport: String?) : SignalIn
    data class PeerLost(val sessionId: String, val role: String?, val graceMs: Long?) : SignalIn
    data class PeerResumed(val sessionId: String, val role: String?) : SignalIn
    data class SessionResumed(val sessionId: String, val peerOnline: Boolean, val permissions: Permissions) : SignalIn

    data class TransferStarted(
        val transferId: String,
        val sessionId: String?,
        val direction: String?,
        val name: String?,
        val size: Long?,
        val ref: String?,
    ) : SignalIn
    data class TransferProgress(val transferId: String, val bytes: Long) : SignalIn
    data class TransferUpdate(val transferId: String, val status: String?, val error: String?, val bytesDone: Long?) : SignalIn

    data class Pong(val t: Long?) : SignalIn
    data class Error(val code: String, val message: String, val ref: String?) : SignalIn
    data class Unknown(val type: String) : SignalIn
}

object SignalMessages {
    /** Parses one text frame from the server. Null = not a JSON object with a string `type`. Never throws. */
    fun parse(text: String?): SignalIn? {
        val o = Wire.parseObject(text) ?: return null
        val type = o.str("type", 64) ?: return null
        val sid = o.str("sessionId", 64)
        return when (type) {
            "auth_ok" -> SignalIn.AuthOk(o.str("role", 16) ?: "viewer", o.str("deviceId", 64) ?: "", o.str("tokenExpiresAt", 64))
            "presence" -> SignalIn.Presence(o.objs("hosts").mapNotNull { h ->
                val id = h.str("deviceId", 64) ?: return@mapNotNull null
                HostPresence(id, h.bool("online") == true, h.str("lastSeen", 64))
            })
            "device_status" -> o.str("deviceId", 64)?.let { SignalIn.DeviceStatus(it, o.bool("online") == true, o.str("lastSeen", 64)) }
            "device_policy" -> {
                val id = o.str("deviceId", 64)
                val p = o.obj("policy")
                if (id == null || p == null) null else SignalIn.DevicePolicyChanged(id, policyOf(p))
            }
            "auth_refreshed" -> SignalIn.AuthRefreshed(o.str("tokenExpiresAt", 64))
            "session_pending" -> sid?.let { SignalIn.SessionPending(it, o.str("hostDeviceId", 64), o.str("id", 64)) }
            "session_accepted" -> sid?.let {
                SignalIn.SessionAccepted(it, o.str("hostDeviceId", 64), Permissions.from(o.obj("permissions")),
                    o.bool("autoApproved") == true, IceConfig.fromJson(o.obj("ice")))
            }
            "session_denied" -> sid?.let { SignalIn.SessionDenied(it, o.str("reason", 200) ?: "denied") }
            "session_expired" -> sid?.let { SignalIn.SessionExpired(it, o.str("reason", 200) ?: "expired") }
            "session_ended" -> sid?.let { SignalIn.SessionEnded(it, o.str("reason", 200) ?: "ended", o.str("by", 16)) }
            "answer" -> {
                val sdp = o.obj("data")?.str("sdp", SignalOut.MAX_MESSAGE_BYTES)
                if (sid == null || sdp == null) null else SignalIn.Answer(sid, sdp)
            }
            "ice" -> {
                val d = o.obj("data")
                if (sid == null || d == null) null
                else SignalIn.Ice(sid, d.str("candidate", 4096) ?: "", d.str("sdpMid", 64), d.long("sdpMLineIndex")?.toInt() ?: 0)
            }
            "session_update" -> sid?.let { SignalIn.SessionUpdate(it, o.str("state", 32), o.str("transport", 16)) }
            "peer_lost" -> sid?.let { SignalIn.PeerLost(it, o.str("role", 16), o.long("graceMs")) }
            "peer_resumed" -> sid?.let { SignalIn.PeerResumed(it, o.str("role", 16)) }
            "session_resumed" -> sid?.let { SignalIn.SessionResumed(it, o.bool("peerOnline") == true, Permissions.from(o.obj("permissions"))) }
            "transfer_started" -> o.str("transferId", 64)?.let {
                SignalIn.TransferStarted(it, sid, o.str("direction", 16), o.str("name", 300), o.long("size"), o.str("ref", 64))
            }
            "transfer_progress" -> {
                val id = o.str("transferId", 64)
                val b = o.long("bytes")
                if (id == null || b == null) null else SignalIn.TransferProgress(id, b)
            }
            "transfer_update" -> o.str("transferId", 64)?.let {
                SignalIn.TransferUpdate(it, o.str("status", 32), o.str("error", 200), o.long("bytesDone"))
            }
            "pong" -> SignalIn.Pong(o.long("t"))
            "error" -> SignalIn.Error(o.str("code", 64) ?: "error", o.str("message", 300) ?: "", o.str("ref", 64))
            else -> SignalIn.Unknown(type)
        } ?: SignalIn.Unknown(type)
    }

    private fun policyOf(p: JsonObject): DevicePolicy = DevicePolicy(
        unattendedEnabled = p.bool("unattendedEnabled") == true,
        approvalMode = p.str("approvalMode", 32) ?: "always",
        fileTransferEnabled = p.bool("fileTransferEnabled") == true,
        clipboardEnabled = p.bool("clipboardEnabled") == true,
    )
}
