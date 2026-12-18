package com.clouddesk.android.core

/**
 * App-wide configuration: the single place to point CloudDesk at its server.
 *
 * Same-account login (like StarDesk): the phone and the Windows host both sign
 * in to this one server with the same email + password, and the user's
 * computers appear automatically. Nobody types a server address in normal use;
 * the login screen only exposes it under "Advanced" for self-hosting / LAN
 * test servers.
 */
object CloudDeskConfig {

    /**
     * CHANGE_ME: the one and only place the default server address is set.
     *
     * This is a placeholder. Replace it with the real deployed CloudDesk
     * backend URL (https, no trailing path) before shipping, e.g. the Render
     * service URL once the backend is deployed there. The Windows host must
     * use the same address for same-account login to find the PC.
     */
    const val DEFAULT_SERVER_URL: String = "https://clouddesk-backend-57qz.onrender.com" // CHANGE_ME

    /**
     * The server to actually use: a saved/typed address wins; blank or missing
     * falls back to [DEFAULT_SERVER_URL] so sign-in works with email +
     * password alone.
     */
    fun resolveServerUrl(saved: String?): String =
        saved?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SERVER_URL

    /** True when [url] is (or resolves to) the built-in default server. */
    fun isDefaultServer(url: String?): Boolean =
        resolveServerUrl(url).trimEnd('/') == DEFAULT_SERVER_URL.trimEnd('/')
}
