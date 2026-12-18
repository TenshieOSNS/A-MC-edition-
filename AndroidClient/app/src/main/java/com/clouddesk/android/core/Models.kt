package com.clouddesk.android.core

import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// DTOs for the REST API (PROTOCOL.md section 1). JSON is camelCase; unknown fields are ignored (Wire.json).
// Everything here is pure Kotlin so it can be exercised by JVM tests.

@Serializable
data class UserDto(
    val id: String,
    val email: String,
    val displayName: String = "",
    val createdAt: String? = null,
)

@Serializable
data class AuthResult(
    val user: UserDto,
    val sessionId: String,
    val accessToken: String,
    val accessTokenExpiresAt: String,
    val refreshToken: String,
    val refreshTokenExpiresAt: String,
)

@Serializable
data class DevicePolicy(
    val unattendedEnabled: Boolean = false,
    val approvalMode: String = "always",
    val fileTransferEnabled: Boolean = false,
    val clipboardEnabled: Boolean = false,
)

@Serializable
data class DeviceDto(
    val id: String,
    val kind: String,
    val name: String,
    val platform: String = "other",
    val osVersion: String = "",
    val appVersion: String = "",
    val status: String = "authorized",
    val online: Boolean = false,
    val lastSeen: String? = null,
    val createdAt: String? = null,
    val policy: DevicePolicy? = null,
)

/** The viewer discards `deviceToken` (it only authenticates hosts); the viewer socket uses the access token + device id. */
@Serializable
data class RegisterDeviceResult(
    val device: DeviceDto,
    val deviceToken: String? = null,
    val created: Boolean = false,
)

@Serializable
data class GrantDto(
    val viewerDeviceId: String,
    val viewerName: String = "",
    val permissions: Permissions = Permissions.NONE,
    val createdAt: String? = null,
)

@Serializable
data class SessionRecord(
    val id: String,
    val hostDeviceId: String? = null,
    val viewerDeviceId: String? = null,
    val hostName: String = "",
    val viewerName: String = "",
    val status: String = "",
    val transport: String? = null,
    val permissions: Permissions = Permissions.NONE,
    val autoApproved: Boolean = false,
    val requestedAt: String? = null,
    val acceptedAt: String? = null,
    val endedAt: String? = null,
    val endReason: String? = null,
    val durationSec: Int? = null,
)

data class IceServer(val urls: List<String>, val username: String?, val credential: String?)

/** `session_accepted.ice`. An EMPTY server list means the operator configured no STUN/TURN: only same-network (LAN) connections can work. */
data class IceConfig(
    val iceServers: List<IceServer>,
    val ttlSec: Int = 0,
    val stunConfigured: Boolean = false,
    val turnConfigured: Boolean = false,
) {
    val isEmpty: Boolean get() = iceServers.isEmpty()

    companion object {
        val NONE = IceConfig(emptyList())

        /** Accepts `urls` as a string or an array of strings (like the host's ParseIce). */
        fun fromJson(o: JsonObject?): IceConfig {
            if (o == null) return NONE
            val servers = ArrayList<IceServer>()
            for (s in o.objs("iceServers")) {
                val urls = when (val u = s["urls"]) {
                    is JsonArray -> u.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    is JsonPrimitive -> if (u.isString) listOf(u.content) else emptyList()
                    else -> emptyList()
                }
                if (urls.isNotEmpty()) servers.add(IceServer(urls, s.str("username", 200), s.str("credential", 200)))
            }
            return IceConfig(
                servers,
                (o.long("ttlSec") ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                o.bool("stunConfigured") == true,
                o.bool("turnConfigured") == true,
            )
        }
    }
}

/** ISO-8601 -> epoch milliseconds; null for null or unparsable input (never throws). */
fun parseIsoMillis(iso: String?): Long? {
    if (iso.isNullOrBlank()) return null
    return try {
        Instant.parse(iso).toEpochMilli()
    } catch (e: DateTimeParseException) {
        null
    }
}
