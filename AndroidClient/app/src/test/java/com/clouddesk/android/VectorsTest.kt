package com.clouddesk.android

import com.clouddesk.android.core.ChunkFrame
import com.clouddesk.android.core.Hex
import com.clouddesk.android.core.KeyMap
import com.clouddesk.android.core.Wire
import com.clouddesk.android.core.WirePath
import com.clouddesk.android.core.objs
import com.clouddesk.android.core.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Runs the SAME shared vectors as the Windows host and the JS reference.
 * The files land at the root of the test classpath via app/build.gradle.kts
 * (sourceSets.test.resources -> ../Shared/test-vectors).
 */
class VectorsTest {

    private fun load(name: String): JsonObject {
        val stream = javaClass.getResourceAsStream("/$name")
            ?: throw AssertionError("test vector $name not on classpath")
        val text = stream.bufferedReader(Charsets.UTF_8).readText()
        return Wire.parseObject(text)
            ?: throw AssertionError("test vector $name is not a JSON object")
    }

    private fun strings(array: JsonArray?): List<String> =
        array?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?: emptyList()

    @Test
    fun wirePathsOk() {
        val root = load("wire-paths.json")
        val ok = root.objs("ok")
        assertTrue("expected ok vectors", ok.isNotEmpty())
        for (case in ok) {
            val input = case.str("input", 4096) ?: throw AssertionError("ok case without input")
            val result = WirePath.parse(input)
            if (result !is WirePath.Result.Ok) {
                fail("expected ok for <$input>, got $result")
            }
            result as WirePath.Result.Ok
            assertEquals("rootId for <$input>", case.str("rootId", 64), result.rootId)
            assertEquals(
                "segments for <$input>",
                strings(case["segments"] as? JsonArray),
                result.segments,
            )
        }
    }

    @Test
    fun wirePathsRejected() {
        val root = load("wire-paths.json")
        val reject = strings(root["reject"] as? JsonArray)
        assertTrue("expected reject vectors", reject.isNotEmpty())
        for (input in reject) {
            val result = WirePath.parse(input)
            if (result is WirePath.Result.Ok) {
                fail("expected rejection for <$input>, got $result")
            }
        }
    }

    @Test
    fun chunkEncodeVectors() {
        val root = load("chunks.json")
        val cases = root.objs("encode")
        assertTrue("expected encode vectors", cases.isNotEmpty())
        for (case in cases) {
            val xid = case.str("xid", 64) ?: throw AssertionError("encode case without xid")
            val offset = (case.str("offset", 32) ?: throw AssertionError("encode case without offset")).toLong()
            val payload = Hex.decode(case.str("payloadHex", 1_000_000) ?: "")
                ?: throw AssertionError("bad payloadHex")
            val frame = ChunkFrame.encode(xid, offset, payload)
            assertEquals(ChunkFrame.HEADER_SIZE + payload.size, frame.size)
            val decoded = ChunkFrame.decode(frame)
            if (decoded !is ChunkFrame.Decoded.Ok) fail("roundtrip rejected: $decoded")
            decoded as ChunkFrame.Decoded.Ok
            assertEquals(xid, decoded.xid)
            assertEquals(offset, decoded.offset)
            assertEquals(payload.size, decoded.payloadLength)
            assertEquals(
                Hex.encode(payload),
                Hex.encode(frame, decoded.payloadOffset, decoded.payloadLength),
            )
        }
    }

    @Test
    fun chunkDecodeRejectVectors() {
        val root = load("chunks.json")
        val cases = root.objs("decodeReject")
        assertTrue("expected decodeReject vectors", cases.isNotEmpty())
        for (case in cases) {
            val frame = Hex.decode(case.str("frameHex", 1_000_000) ?: "")
                ?: throw AssertionError("bad frameHex")
            val decoded = ChunkFrame.decode(frame)
            if (decoded is ChunkFrame.Decoded.Ok) {
                fail("expected rejection (${case.str("why", 100)}), got $decoded")
            }
        }
    }

    @Test
    fun keyMapCodesAreInHostTable() {
        val root = load("keys-windows.json")
        val hostCodes = root.objs("keys").mapNotNull { it.str("code", 64) }.toSet()
        assertTrue("expected host key table", hostCodes.size > 100)
        for (code in KeyMap.allCodes) {
            assertTrue("KeyMap produces $code which the host does not know", code in hostCodes)
        }
        for (code in KeyMap.UNREACHABLE_FROM_ANDROID) {
            assertTrue("unreachable code $code should be in host table", code in hostCodes)
        }
        for (code in KeyMap.SPECIAL_BAR_CODES) {
            assertTrue("special bar code $code not in host table", code in hostCodes)
            assertNotNull(ControlOutKey(code))
        }
    }

    // Tiny indirection so this test also proves ControlOut accepts every bar code.
    private fun ControlOutKey(code: String): String? =
        com.clouddesk.android.core.ControlOut.key(code, true)
}
