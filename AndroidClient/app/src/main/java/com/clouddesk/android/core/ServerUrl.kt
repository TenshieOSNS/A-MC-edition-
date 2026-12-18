package com.clouddesk.android.core

import java.net.URI
import java.net.URISyntaxException

/**
 * Server address validation. https:// anywhere; plain http:// to loopback / private LAN
 * addresses (192.168.x.x, 10.x.x.x, 172.16-31.x.x) so a home test server on the same Wi-Fi works.
 * Public http:// (the user's own cloud PC) is allowed ONLY when [normalize]'s allowPublicHttp is
 * true, which the UI sets after an explicit unencrypted-connection warning dialog the user accepts.
 * Credentials in the URL are refused; path/query/fragment dropped.
 */
object ServerUrl {
    val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "10.0.2.2")

    sealed interface Result {
        /** [baseUrl] always ends with `/`; [wsUrl] is `wss://host[:port]/ws` (or `ws://` for loopback http). */
        data class Ok(val baseUrl: String, val wsUrl: String) : Result
        data class Invalid(val message: String) : Result
    }

    fun normalize(input: String?, allowLoopbackHttp: Boolean = true, allowPublicHttp: Boolean = false): Result {
        val text = input?.trim().orEmpty()
        val example = "Enter the server address, for example http://192.168.1.10:8080 (same Wi-Fi) or https://desk.example.org"
        if (text.isEmpty()) return Result.Invalid(example)
        val uri = try {
            URI(text)
        } catch (e: URISyntaxException) {
            return Result.Invalid(example)
        }
        val scheme = uri.scheme?.lowercase() ?: return Result.Invalid(example)
        val host = uri.host?.lowercase() ?: return Result.Invalid(example)
        if (scheme != "https" && scheme != "http") {
            return Result.Invalid("The server address must start with https://")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return Result.Invalid("The server address must not contain a user name or password.")
        }
        if (scheme == "http" && !allowPublicHttp && !(allowLoopbackHttp && isPrivateLanHost(host))) {
            return Result.Invalid("Use https://, or http:// with a local Wi-Fi address like http://192.168.1.10:8080")
        }
        val port = if (uri.port == -1) "" else ":${uri.port}"
        // URI.host keeps the brackets of an IPv6 literal; add them only if a bare IPv6 address ever shows up.
        val authority = if (host.contains(':') && !host.startsWith("[")) "[$host]$port" else "$host$port"
        val base = "$scheme://$authority/"
        val ws = (if (scheme == "https") "wss" else "ws") + "://$authority/ws"
        return Result.Ok(base, ws)
    }

    /**
     * True when [input] is a syntactically usable public http:// address: not https, not
     * loopback/private LAN. The UI must show the unencrypted warning and get an explicit
     * accept before calling [normalize] with allowPublicHttp = true. Host approval on the
     * PC is still required for every session.
     */
    fun isPublicHttp(input: String?): Boolean {
        val text = input?.trim().orEmpty()
        if (text.isEmpty()) return false
        val uri = try { URI(text) } catch (e: URISyntaxException) { return false }
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return scheme == "http" && !isPrivateLanHost(host)
    }

    /** Loopback + RFC1918 private IPv4 (home Wi-Fi). */
    fun isPrivateLanHost(host: String): Boolean {
        if (host in LOOPBACK_HOSTS) return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val n = parts.map { it.toIntOrNull() ?: return false }
        if (n.any { it !in 0..255 }) return false
        return n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168)
    }
}
