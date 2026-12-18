package com.clouddesk.android

import com.clouddesk.android.core.PairingCode
import com.clouddesk.android.core.ServerUrl
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeTest {
    private fun encode(url: String, email: String, password: String): String {
        val json = """{"u":"$url","e":"$email","p":"$password"}"""
        val b64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
        return "CD1.$b64"
    }

    @Test
    fun decodesPcPairingCode() {
        val code = encode("http://203.0.113.7:8080", "owner@clouddesk.local", "s3cret-pw")
        val r = PairingCode.decode("  $code  ")
        assertTrue(r is PairingCode.Result.Ok)
        val d = (r as PairingCode.Result.Ok).decoded
        assertEquals("http://203.0.113.7:8080", d.url)
        assertEquals("owner@clouddesk.local", d.email)
        assertEquals("s3cret-pw", d.password)
    }

    @Test
    fun rejectsGarbage() {
        assertTrue(PairingCode.decode("") is PairingCode.Result.Invalid)
        assertTrue(PairingCode.decode("hello") is PairingCode.Result.Invalid)
        assertTrue(PairingCode.decode("CD1.!!!") is PairingCode.Result.Invalid)
        assertTrue(PairingCode.decode(encode("", "a@b.c", "pw")) is PairingCode.Result.Invalid)
    }

    @Test
    fun publicHttpNeedsExplicitAllow() {
        assertTrue(ServerUrl.isPublicHttp("http://203.0.113.7:8080"))
        assertTrue(ServerUrl.isPublicHttp("http://mycloud.example.org:8080"))
        assertFalse(ServerUrl.isPublicHttp("http://192.168.1.10:8080"))
        assertFalse(ServerUrl.isPublicHttp("https://203.0.113.7:8080"))
        // Refused by default, allowed only after the warning dialog is accepted.
        assertTrue(ServerUrl.normalize("http://203.0.113.7:8080") is ServerUrl.Result.Invalid)
        val ok = ServerUrl.normalize("http://203.0.113.7:8080", allowPublicHttp = true)
        assertTrue(ok is ServerUrl.Result.Ok)
        assertEquals("http://203.0.113.7:8080/", (ok as ServerUrl.Result.Ok).baseUrl)
        assertEquals("ws://203.0.113.7:8080/ws", ok.wsUrl)
        // LAN + https unchanged.
        assertTrue(ServerUrl.normalize("http://192.168.1.10:8080") is ServerUrl.Result.Ok)
        assertTrue(ServerUrl.normalize("https://desk.example.org") is ServerUrl.Result.Ok)
    }
}
