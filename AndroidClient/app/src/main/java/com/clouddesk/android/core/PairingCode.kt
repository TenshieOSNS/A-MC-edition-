package com.clouddesk.android.core

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Phone pairing code shown by CloudDesk Host on the PC (Pair phone window / QR):
 * `CD1.<base64url-no-pad UTF8 JSON {"u":url,"e":email,"p":password}>`.
 * It carries the account password, so treat it as a secret: never log it.
 */
object PairingCode {
    const val PREFIX = "CD1."

    data class Decoded(val url: String, val email: String, val password: String)

    sealed interface Result {
        data class Ok(val decoded: Decoded) : Result
        data class Invalid(val message: String) : Result
    }

    fun decode(input: String?): Result {
        val text = input?.trim().orEmpty()
        if (!text.startsWith(PREFIX)) {
            return Result.Invalid("That is not a CloudDesk pairing code. It starts with CD1. — copy the whole code from the PC, or scan its QR.")
        }
        val payload = text.removePrefix(PREFIX).replace("\\s".toRegex(), "")
        if (payload.isEmpty()) return Result.Invalid("The pairing code is empty after CD1.")
        val bytes = try {
            Base64.getUrlDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            return Result.Invalid("The pairing code looks damaged. Copy it again from the PC, or scan the QR instead.")
        }
        val obj = try {
            Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
        } catch (e: Exception) {
            return Result.Invalid("The pairing code looks damaged. Copy it again from the PC, or scan the QR instead.")
        }
        val url = obj["u"]?.jsonPrimitive?.content?.trim().orEmpty()
        val email = obj["e"]?.jsonPrimitive?.content?.trim().orEmpty()
        val password = obj["p"]?.jsonPrimitive?.content.orEmpty()
        if (url.isEmpty() || email.isEmpty() || password.isEmpty()) {
            return Result.Invalid("The pairing code is missing the server, email or password. Show a fresh code on the PC.")
        }
        return Result.Ok(Decoded(url, email, password))
    }

    /** True when [input] looks like a pairing code (used to route a pasted/scanned value). */
    fun looksLikePairingCode(input: String?): Boolean = input?.trim()?.startsWith(PREFIX) == true
}
