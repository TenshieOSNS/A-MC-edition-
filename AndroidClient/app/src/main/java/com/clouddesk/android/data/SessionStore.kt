package com.clouddesk.android.data

import android.content.Context
import android.content.SharedPreferences
import com.clouddesk.android.core.AuthResult
import com.clouddesk.android.core.BitrateChoice
import com.clouddesk.android.core.CloudDeskConfig
import com.clouddesk.android.core.ServerUrl
import com.clouddesk.android.core.FpsChoice
import com.clouddesk.android.core.InputMode
import com.clouddesk.android.core.ResolutionChoice
import com.clouddesk.android.core.UserDto
import com.clouddesk.android.core.Uuids

/** Everything needed to resume a signed-in session after process death. */
data class StoredSession(
    val serverUrl: String,
    val wsUrl: String,
    val user: UserDto,
    val sessionId: String,
    val accessToken: String,
    val accessTokenExpiresAt: String,
    val refreshToken: String,
    val refreshTokenExpiresAt: String,
    val viewerDeviceId: String?,
)

/**
 * Local persistence (SharedPreferences).
 *
 * KNOWN LIMITATION: access/refresh tokens are stored in plain SharedPreferences.
 * That is protected only by the Android app sandbox (and allowBackup=false). A
 * production build should move them to Android Keystore-backed encrypted storage;
 * that needs a new dependency, which this change deliberately does not add.
 */
class SessionStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("clouddesk", Context.MODE_PRIVATE)

    /** Random id generated once per installation; the server keys the viewer device on it. */
    fun installId(): String {
        prefs.getString(KEY_INSTALL_ID, null)?.let { return it }
        val id = Uuids.random()
        prefs.edit().putString(KEY_INSTALL_ID, id).apply()
        return id
    }

    /**
     * Saved server address, or [CloudDeskConfig.DEFAULT_SERVER_URL] when none
     * was ever saved (fresh install / cleared field): same-account sign-in
     * needs only email + password. A saved custom (Advanced/pairing) address
     * is kept as-is.
     */
    fun serverUrl(): String = CloudDeskConfig.resolveServerUrl(prefs.getString(KEY_SERVER, null))

    fun saveServer(serverUrl: String, wsUrl: String) {
        prefs.edit().putString(KEY_SERVER, serverUrl).putString(KEY_WS, wsUrl).apply()
    }

    fun saveAuth(auth: AuthResult) {
        prefs.edit()
            .putString(KEY_USER_ID, auth.user.id)
            .putString(KEY_USER_EMAIL, auth.user.email)
            .putString(KEY_USER_NAME, auth.user.displayName)
            .putString(KEY_SESSION_ID, auth.sessionId)
            .putString(KEY_ACCESS, auth.accessToken)
            .putString(KEY_ACCESS_EXP, auth.accessTokenExpiresAt)
            .putString(KEY_REFRESH, auth.refreshToken)
            .putString(KEY_REFRESH_EXP, auth.refreshTokenExpiresAt)
            .apply()
    }

    fun saveViewerDeviceId(id: String) {
        prefs.edit().putString(KEY_VIEWER_DEVICE, id).apply()
    }

    fun session(): StoredSession? {
        // Blank/missing server falls back to the default (see serverUrl());
        // a missing ws URL is re-derived from that server. allowPublicHttp:
        // a stored address was already accepted by the user when saved.
        val server = serverUrl()
        val ws = prefs.getString(KEY_WS, null)?.takeIf { it.isNotBlank() }
            ?: (ServerUrl.normalize(server, allowPublicHttp = true) as? ServerUrl.Result.Ok)?.wsUrl
            ?: return null
        val userId = prefs.getString(KEY_USER_ID, null) ?: return null
        val access = prefs.getString(KEY_ACCESS, null) ?: return null
        val refresh = prefs.getString(KEY_REFRESH, null) ?: return null
        return StoredSession(
            serverUrl = server,
            wsUrl = ws,
            user = UserDto(
                id = userId,
                email = prefs.getString(KEY_USER_EMAIL, "") ?: "",
                displayName = prefs.getString(KEY_USER_NAME, "") ?: "",
            ),
            sessionId = prefs.getString(KEY_SESSION_ID, "") ?: "",
            accessToken = access,
            accessTokenExpiresAt = prefs.getString(KEY_ACCESS_EXP, "") ?: "",
            refreshToken = refresh,
            refreshTokenExpiresAt = prefs.getString(KEY_REFRESH_EXP, "") ?: "",
            viewerDeviceId = prefs.getString(KEY_VIEWER_DEVICE, null),
        )
    }

    /** Sign out locally: tokens and device id go; server address, quality, MACs stay for convenience. */
    fun clearAuth() {
        prefs.edit()
            .remove(KEY_USER_ID).remove(KEY_USER_EMAIL).remove(KEY_USER_NAME)
            .remove(KEY_SESSION_ID).remove(KEY_ACCESS).remove(KEY_ACCESS_EXP)
            .remove(KEY_REFRESH).remove(KEY_REFRESH_EXP).remove(KEY_VIEWER_DEVICE)
            .apply()
    }

    // ------------------------------------------------------------------ preferences

    fun inputMode(): InputMode = InputMode.fromWire(prefs.getString(KEY_INPUT_MODE, null))

    fun saveInputMode(mode: InputMode) {
        prefs.edit().putString(KEY_INPUT_MODE, mode.wire).apply()
    }

    fun resolution(): ResolutionChoice =
        ResolutionChoice.entries.firstOrNull { it.name == prefs.getString(KEY_RES, null) }
            ?: ResolutionChoice.P1080

    fun fps(): FpsChoice =
        FpsChoice.entries.firstOrNull { it.name == prefs.getString(KEY_FPS, null) }
            ?: FpsChoice.FPS30

    fun bitrate(): BitrateChoice =
        BitrateChoice.entries.firstOrNull { it.name == prefs.getString(KEY_BITRATE, null) }
            ?: BitrateChoice.AUTO

    fun adaptive(): Boolean = prefs.getBoolean(KEY_ADAPTIVE, true)

    fun saveQuality(res: ResolutionChoice, fps: FpsChoice, bitrate: BitrateChoice, adaptive: Boolean) {
        prefs.edit()
            .putString(KEY_RES, res.name)
            .putString(KEY_FPS, fps.name)
            .putString(KEY_BITRATE, bitrate.name)
            .putBoolean(KEY_ADAPTIVE, adaptive)
            .apply()
    }

    // ------------------------------------------------------------------ Wake-on-LAN MAC per host device id

    fun wolMac(hostDeviceId: String): String =
        prefs.getString(KEY_WOL_PREFIX + hostDeviceId, "") ?: ""

    fun saveWolMac(hostDeviceId: String, mac: String) {
        prefs.edit().putString(KEY_WOL_PREFIX + hostDeviceId, mac.trim()).apply()
    }

    private companion object {
        const val KEY_INSTALL_ID = "installId"
        const val KEY_SERVER = "serverUrl"
        const val KEY_WS = "wsUrl"
        const val KEY_USER_ID = "userId"
        const val KEY_USER_EMAIL = "userEmail"
        const val KEY_USER_NAME = "userName"
        const val KEY_SESSION_ID = "sessionId"
        const val KEY_ACCESS = "accessToken"
        const val KEY_ACCESS_EXP = "accessTokenExpiresAt"
        const val KEY_REFRESH = "refreshToken"
        const val KEY_REFRESH_EXP = "refreshTokenExpiresAt"
        const val KEY_VIEWER_DEVICE = "viewerDeviceId"
        const val KEY_INPUT_MODE = "inputMode"
        const val KEY_RES = "qualityRes"
        const val KEY_FPS = "qualityFps"
        const val KEY_BITRATE = "qualityBitrate"
        const val KEY_ADAPTIVE = "qualityAdaptive"
        const val KEY_WOL_PREFIX = "wolMac:"
    }
}
