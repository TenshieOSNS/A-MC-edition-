package com.clouddesk.android

import com.clouddesk.android.core.ControlOut
import com.clouddesk.android.core.HostMessages
import com.clouddesk.android.core.HostMsg
import com.clouddesk.android.core.MouseButton
import com.clouddesk.android.core.Permissions
import com.clouddesk.android.core.SignalIn
import com.clouddesk.android.core.SignalMessages
import com.clouddesk.android.core.SignalOut
import com.clouddesk.android.core.Wire
import com.clouddesk.android.core.bool
import com.clouddesk.android.core.long
import com.clouddesk.android.core.num
import com.clouddesk.android.core.obj
import com.clouddesk.android.core.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagesRoundtripTest {

    @Test
    fun signalOutBuildersHaveProtocolFields() {
        val auth = Wire.parseObject(SignalOut.auth("tok", "dev-1"))!!
        assertEquals("auth", auth.str("type"))
        assertEquals("tok", auth.str("token"))
        assertEquals("dev-1", auth.str("deviceId"))

        val connect = Wire.parseObject(
            SignalOut.connectRequest("host-1", Permissions(true, false, true), "ref-1"),
        )!!
        assertEquals("connect_request", connect.str("type"))
        assertEquals("host-1", connect.str("hostDeviceId"))
        assertEquals(true, connect.obj("permissions")!!.bool("input"))
        assertEquals(false, connect.obj("permissions")!!.bool("clipboard"))
        assertEquals("ref-1", connect.str("id"))

        val offer = Wire.parseObject(SignalOut.offer("sess-1", "v=0\r\n"))!!
        assertEquals("offer", offer.str("type"))
        assertEquals("offer", offer.obj("data")!!.str("type"))
        assertEquals("v=0\r\n", offer.obj("data")!!.str("sdp", 1000))

        val start = Wire.parseObject(
            SignalOut.transferStart("sess-1", "upload", "photo.jpg", 12345, "ref-2"),
        )!!
        assertEquals("transfer_start", start.str("type"))
        assertEquals("upload", start.str("direction"))
        assertEquals(12345L, start.long("size"))
        assertEquals("ref-2", start.str("id"))
    }

    @Test
    fun signalInParsing() {
        val accepted = SignalMessages.parse(
            """{"type":"session_accepted","sessionId":"s1","hostDeviceId":"h1",""" +
                """"permissions":{"input":true,"clipboard":false,"files":true},""" +
                """"autoApproved":false,"ice":{"iceServers":[{"urls":["stun:stun.example:3478"]}],"ttlSec":600}}""",
        )
        assertTrue(accepted is SignalIn.SessionAccepted)
        accepted as SignalIn.SessionAccepted
        assertEquals("s1", accepted.sessionId)
        assertTrue(accepted.permissions.input)
        assertTrue(accepted.permissions.files)
        assertEquals(1, accepted.ice.iceServers.size)
        assertEquals(listOf("stun:stun.example:3478"), accepted.ice.iceServers[0].urls)

        val started = SignalMessages.parse(
            """{"type":"transfer_started","transferId":"t1","sessionId":"s1",""" +
                """"direction":"download","name":"a.mp4","size":99,"ref":"ref-2"}""",
        )
        assertTrue(started is SignalIn.TransferStarted)
        started as SignalIn.TransferStarted
        assertEquals("t1", started.transferId)
        assertEquals("ref-2", started.ref)

        val presence = SignalMessages.parse(
            """{"type":"presence","hosts":[{"deviceId":"h1","online":true,"lastSeen":null}]}""",
        )
        assertTrue(presence is SignalIn.Presence)
        assertEquals(true, (presence as SignalIn.Presence).hosts[0].online)
    }

    @Test
    fun controlOutBuilders() {
        val move = Wire.parseObject(ControlOut.mouseMove(0, 0.5, 0.25))!!
        assertEquals("mm", move.str("t"))
        assertEquals(0.5, move.num("x")!!, 0.0001)
        assertEquals(0.25, move.num("y")!!, 0.0001)

        val button = Wire.parseObject(ControlOut.button(MouseButton.RIGHT, true))!!
        assertEquals("mb", button.str("t"))
        assertEquals("right", button.str("b"))
        assertEquals(true, button.bool("d"))

        val key = Wire.parseObject(ControlOut.key("KeyA", true)!!)!!
        assertEquals("k", key.str("t"))
        assertEquals("KeyA", key.str("c"))

        val pause = Wire.parseObject(ControlOut.videoPause(true))!!
        assertEquals("video_pause", pause.str("t"))
        assertEquals(true, pause.bool("on"))

        val texts = ControlOut.textMessages("x".repeat(600))
        assertEquals(3, texts.size)
        assertTrue(texts.all { (Wire.parseObject(it)!!.str("s", 1000)?.length ?: 0) <= 256 })
    }

    @Test
    fun hostMessageParsing() {
        val hello = HostMessages.parse(
            """{"t":"hello","v":1,"host":{"name":"DESKTOP","os":"Windows 11"},""" +
                """"monitors":[{"id":0,"name":"Main","x":0,"y":0,"w":1920,"h":1080,"primary":true}],""" +
                """"activeMonitor":0,"stream":{"codec":"h264","w":1920,"h":1080,"fps":30,"kbps":4000},""" +
                """"permissions":{"input":true,"clipboard":true,"files":true},"clipboardSharing":true}""",
        )
        assertTrue(hello is HostMsg.Hello)
        hello as HostMsg.Hello
        assertEquals(1, hello.version)
        assertEquals("DESKTOP", hello.hostName)
        assertEquals(1, hello.monitors.size)
        assertEquals(1920, hello.monitors[0].w)
        assertTrue(hello.permissions.files)

        val reply = HostMessages.parse(
            """{"t":"put_r","rid":"r1","ok":true,"offset":4096}""",
        )
        assertTrue(reply is HostMsg.Reply)
        assertEquals(4096L, HostMessages.parsePutReply((reply as HostMsg.Reply).body))

        val err = HostMessages.parse(
            """{"t":"err","rid":"r2","code":"exists","message":"already there"}""",
        )
        assertTrue(err is HostMsg.Err)
        assertEquals("exists", (err as HostMsg.Err).code)
    }
}
