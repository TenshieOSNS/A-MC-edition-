package com.clouddesk.android

import com.clouddesk.android.core.CloudDeskConfig
import com.clouddesk.android.core.ServerUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Same-account login: one default server, blank saved address falls back to it. */
class CloudDeskConfigTest {

    @Test
    fun defaultServerIsHttpsPlaceholder() {
        // CHANGE_ME placeholder until the real backend is deployed; must stay
        // https so sign-in needs no unencrypted-connection warning.
        assertEquals("https://clouddesk-backend-57qz.onrender.com", CloudDeskConfig.DEFAULT_SERVER_URL)
        assertFalse(ServerUrl.isPublicHttp(CloudDeskConfig.DEFAULT_SERVER_URL))
        val ok = ServerUrl.normalize(CloudDeskConfig.DEFAULT_SERVER_URL)
        assertTrue(ok is ServerUrl.Result.Ok)
        ok as ServerUrl.Result.Ok
        assertEquals("https://clouddesk-backend-57qz.onrender.com/", ok.baseUrl)
        assertEquals("wss://clouddesk.onrender.com/ws", ok.wsUrl)
    }

    @Test
    fun blankSavedServerResolvesToDefault() {
        assertEquals(CloudDeskConfig.DEFAULT_SERVER_URL, CloudDeskConfig.resolveServerUrl(null))
        assertEquals(CloudDeskConfig.DEFAULT_SERVER_URL, CloudDeskConfig.resolveServerUrl(""))
        assertEquals(CloudDeskConfig.DEFAULT_SERVER_URL, CloudDeskConfig.resolveServerUrl("   "))
        assertTrue(CloudDeskConfig.isDefaultServer(null))
        assertTrue(CloudDeskConfig.isDefaultServer(""))
        assertTrue(CloudDeskConfig.isDefaultServer(CloudDeskConfig.DEFAULT_SERVER_URL + "/"))
    }

    @Test
    fun customSavedServerIsKept() {
        // Advanced / pairing addresses (self-host, LAN test server) still win.
        assertEquals(
            "http://192.168.1.10:8080",
            CloudDeskConfig.resolveServerUrl("  http://192.168.1.10:8080  "),
        )
        assertFalse(CloudDeskConfig.isDefaultServer("http://192.168.1.10:8080"))
        assertFalse(CloudDeskConfig.isDefaultServer("https://desk.example.org"))
    }
}
