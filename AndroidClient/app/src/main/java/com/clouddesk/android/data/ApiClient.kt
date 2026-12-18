package com.clouddesk.android.data

import android.os.Build
import com.clouddesk.android.BuildConfig
import com.clouddesk.android.core.AuthResult
import com.clouddesk.android.core.DeviceDto
import com.clouddesk.android.core.ErrorText
import com.clouddesk.android.core.IceConfig
import com.clouddesk.android.core.RegisterDeviceResult
import com.clouddesk.android.core.Wire
import com.clouddesk.android.core.obj
import com.clouddesk.android.core.objs
import com.clouddesk.android.core.str
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A failed REST call. [message] is already plain-language (ErrorText); [code] is the server error code if any. */
class ApiException(
    val status: Int,
    val code: String?,
    message: String,
) : Exception(message) {
    val isUnauthorized: Boolean get() = status == 401
}

/**
 * REST client for PROTOCOL.md section 1. [baseUrl] always ends with `/` (ServerUrl.normalize).
 * All calls are suspend + IO; errors become [ApiException] with friendly text.
 */
class ApiClient(
    val baseUrl: String,
    private val http: OkHttpClient = sharedHttp(),
) {
    suspend fun register(email: String, password: String, displayName: String?): AuthResult =
        decode(
            post(
                "api/auth/register",
                buildJsonObject {
                    put("email", email.trim())
                    put("password", password)
                    if (!displayName.isNullOrBlank()) put("displayName", displayName.trim())
                    put("deviceLabel", deviceLabel())
                },
            ),
        )

    suspend fun login(email: String, password: String): AuthResult =
        decode(
            post(
                "api/auth/login",
                buildJsonObject {
                    put("email", email.trim())
                    put("password", password)
                    put("deviceLabel", deviceLabel())
                },
            ),
        )

    /** Rotates the refresh token: the caller MUST persist the returned AuthResult immediately. */
    suspend fun refresh(refreshToken: String): AuthResult =
        decode(post("api/auth/refresh", buildJsonObject { put("refreshToken", refreshToken) }))

    suspend fun logout(accessToken: String) {
        post("api/auth/logout", buildJsonObject { }, accessToken, expectBody = false)
    }

    /** Always succeeds from the user's point of view (server never reveals whether the account exists). */
    suspend fun forgotPassword(email: String) {
        post("api/auth/password/forgot", buildJsonObject { put("email", email.trim()) }, expectBody = false)
    }

    suspend fun resetPassword(token: String, newPassword: String) {
        post(
            "api/auth/password/reset",
            buildJsonObject { put("token", token.trim()); put("newPassword", newPassword) },
            expectBody = false,
        )
    }

    /**
     * Registers (or re-registers) this phone as the viewer device. Same installId keeps the
     * device id and rotates the device token, which the viewer discards (PROTOCOL.md section 1).
     */
    suspend fun registerViewerDevice(accessToken: String, installId: String): RegisterDeviceResult =
        decode(
            post(
                "api/devices",
                buildJsonObject {
                    put("kind", "viewer")
                    put("name", deviceLabel())
                    put("platform", "android")
                    put("installId", installId)
                    put("osVersion", Build.VERSION.RELEASE ?: "")
                    put("appVersion", BuildConfig.VERSION_NAME)
                },
                accessToken,
            ),
        )

    suspend fun devices(accessToken: String, kind: String? = null): List<DeviceDto> {
        val path = if (kind == null) "api/devices" else "api/devices?kind=$kind"
        val root = get(path, accessToken)
        return root.objs("devices").map { Wire.json.decodeFromJsonElement<DeviceDto>(it) }
    }

    suspend fun turnCredentials(accessToken: String): IceConfig =
        IceConfig.fromJson(get("api/turn-credentials", accessToken))

    // ------------------------------------------------------------------ plumbing

    private fun deviceLabel(): String {
        val model = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")
            .trim()
        return model.ifBlank { "Android phone" }
    }

    private suspend fun get(path: String, accessToken: String?): JsonObject =
        execute(Request.Builder().url(baseUrl + path).applyAuth(accessToken).get().build(), expectBody = true)

    private suspend fun post(
        path: String,
        body: JsonObject,
        accessToken: String? = null,
        expectBody: Boolean = true,
    ): JsonObject = execute(
        Request.Builder()
            .url(baseUrl + path)
            .applyAuth(accessToken)
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build(),
        expectBody,
    )

    private fun Request.Builder.applyAuth(accessToken: String?): Request.Builder = apply {
        header("Accept", "application/json")
        if (accessToken != null) header("Authorization", "Bearer $accessToken")
    }

    private suspend fun execute(request: Request, expectBody: Boolean): JsonObject =
        withContext(Dispatchers.IO) {
            val response = try {
                http.newCall(request).execute()
            } catch (e: IOException) {
                throw ApiException(0, null, ErrorText.api(0, null, e.message))
            }
            response.use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val err = Wire.parseObject(text)?.obj("error")
                    val code = err?.str("code", 64)
                    throw ApiException(resp.code, code, ErrorText.api(resp.code, code, err?.str("message", 300)))
                }
                if (!expectBody || text.isBlank()) {
                    buildJsonObject { }
                } else {
                    Wire.parseObject(text)
                        ?: throw ApiException(resp.code, null, "The server sent an unreadable reply.")
                }
            }
        }

    private inline fun <reified T> decode(obj: JsonObject): T = try {
        Wire.json.decodeFromJsonElement<T>(obj)
    } catch (e: Exception) {
        throw ApiException(0, null, "The server sent an unreadable reply.")
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** One client for REST + signaling (shared connection pool / dispatcher). */
        fun sharedHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // Server sends WS pings every 20 s; OkHttp answers pongs automatically.
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
