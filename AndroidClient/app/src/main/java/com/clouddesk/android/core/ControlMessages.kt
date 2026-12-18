package com.clouddesk.android.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builders for every message the viewer sends on the peer data channels (PROTOCOL.md sections 5-7).
 * Field names are exactly those the host's ControlDispatcher / FileTransferHost read ("t", "b", "d", "c", "s", "dx", "dy", ...).
 * Limits mirror the host (text <= 256 chars, clipboard <= 1 MiB, monitor id 0..63) so the viewer never sends something the host
 * is certain to drop. Permission gating is NOT done here: the UI/session layer decides what may be sent.
 */
object ControlOut {
    const val MAX_TEXT_CHARS = 256
    const val MAX_CLIPBOARD_BYTES = 1 shl 20
    const val MAX_MONITOR_ID = 63

    /**
     * Practical limit for ONE data-channel message. The protocol allows a 1 MiB clipboard, but libwebrtc's SCTP transport has a
     * default maximum message size of 256 KiB, so larger clipboards cannot be sent as one message. VERIFY against the library
     * (and agree a chunked clipboard in the protocol if 1 MiB is required).
     */
    const val MAX_CLIPBOARD_SEND_BYTES = 200 * 1024

    private const val MAX_WHEEL = 120 * 50

    // ------------------------------------------------------------------ stream control (cd-control)

    fun quality(choice: QualityChoice): String {
        val c = QualityPresets.normalize(choice)
        return buildJsonObject {
            put("t", "quality")
            put("preset", c.preset.wire)
            if (c.preset == QualityPreset.CUSTOM) {
                c.width?.let { put("w", it) }
                c.height?.let { put("h", it) }
                c.fps?.let { put("fps", it) }
                c.kbps?.let { put("kbps", it) }
            }
            put("adaptive", c.adaptive)
        }.toString()
    }

    fun monitor(id: Int): String {
        require(id in 0..MAX_MONITOR_ID) { "monitor id out of range" }
        return buildJsonObject { put("t", "monitor"); put("id", id) }.toString()
    }

    fun keyframe(): String = buildJsonObject { put("t", "keyframe") }.toString()

    /** NOT "pause": that name means "pause this file transfer" (PROTOCOL.md section 6). */
    fun videoPause(on: Boolean): String = buildJsonObject { put("t", "video_pause"); put("on", on) }.toString()

    /** Version mismatch / goodbye (PROTOCOL.md section 8). */
    fun bye(reason: String): String = buildJsonObject { put("t", "bye"); put("reason", reason.take(64)) }.toString()

    /** Null if the text is larger than the viewer can actually send (see [MAX_CLIPBOARD_SEND_BYTES]). */
    fun clipboard(text: String): String? {
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_CLIPBOARD_BYTES || bytes > MAX_CLIPBOARD_SEND_BYTES) return null
        return buildJsonObject { put("t", "clipboard"); put("text", text) }.toString()
    }

    // ------------------------------------------------------------------ input

    /** cd-move: absolute pointer position, normalised 0..1 within monitor [mon]. */
    fun mouseMove(mon: Int, x: Double, y: Double): String =
        buildJsonObject {
            put("t", "mm")
            put("mon", mon.coerceIn(0, MAX_MONITOR_ID))
            put("x", x.coerceIn(0.0, 1.0))
            put("y", y.coerceIn(0.0, 1.0))
        }.toString()

    /** cd-move: relative pointer movement in remote pixels (touchpad mode). */
    fun mouseRelative(dx: Int, dy: Int): String =
        buildJsonObject { put("t", "mr"); put("dx", dx); put("dy", dy) }.toString()

    fun button(button: MouseButton, down: Boolean): String =
        buildJsonObject { put("t", "mb"); put("b", button.wire); put("d", down) }.toString()

    /** One wheel notch = 120; positive [dy] = scroll up / away from the user (as on Windows). */
    fun wheel(dx: Int, dy: Int): String =
        buildJsonObject {
            put("t", "ms")
            put("dx", dx.coerceIn(-MAX_WHEEL, MAX_WHEEL))
            put("dy", dy.coerceIn(-MAX_WHEEL, MAX_WHEEL))
        }.toString()

    /** Null for a code the host does not know (it would ignore it anyway). */
    fun key(code: String, down: Boolean): String? {
        if (!KeyMap.isKnownCode(code)) return null
        return buildJsonObject { put("t", "k"); put("c", code); put("d", down) }.toString()
    }

    /** Unicode text from the on-screen keyboard. Split into messages of at most 256 chars, never inside a surrogate pair. */
    fun textMessages(text: String): List<String> = splitText(text).map {
        buildJsonObject { put("t", "text"); put("s", it) }.toString()
    }

    fun splitText(text: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            var end = minOf(i + MAX_TEXT_CHARS, text.length)
            if (end < text.length && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
            out.add(text.substring(i, end))
            i = end
        }
        return out
    }

    // ------------------------------------------------------------------ files (all on cd-control; chunks use ChunkFrame on cd-files)

    fun fsRoots(rid: String): String = buildJsonObject { put("t", "fs_roots"); put("rid", rid) }.toString()

    fun fsList(rid: String, path: String): String = pathMsg("fs_list", rid, path)
    fun fsMkdir(rid: String, path: String): String = pathMsg("fs_mkdir", rid, path)
    fun fsDelete(rid: String, path: String): String = pathMsg("fs_delete", rid, path)

    /** Start or resume a DOWNLOAD. The host replies `get_r {size, mtime}` and then streams chunks from [offset]. */
    fun get(rid: String, xid: String, path: String, offset: Long): String {
        requireWire(path)
        requireXid(xid)
        require(offset >= 0) { "offset" }
        return buildJsonObject {
            put("t", "get"); put("rid", rid); put("xid", xid); put("path", path); put("offset", offset)
        }.toString()
    }

    /** Start or resume an UPLOAD. The host replies `put_r {offset}` = how many bytes it already holds (<= [offset]). */
    fun put(rid: String, xid: String, path: String, size: Long, overwrite: Boolean, offset: Long): String {
        requireWire(path)
        requireXid(xid)
        require(size >= 0 && offset >= 0) { "size/offset" }
        return buildJsonObject {
            put("t", "put"); put("rid", rid); put("xid", xid); put("path", path)
            put("size", size); put("overwrite", overwrite); put("offset", offset)
        }.toString()
    }

    /** Sender announces the end of an upload (SHA-256 of the WHOLE file, lower-case hex). The host answers `end_r`. */
    fun end(rid: String, xid: String, bytes: Long, sha256: String): String {
        requireXid(xid)
        require(Sha256.isValidHex(sha256)) { "sha256" }
        return buildJsonObject {
            put("t", "end"); put("rid", rid); put("xid", xid); put("bytes", bytes); put("sha256", sha256)
        }.toString()
    }

    fun cancel(xid: String): String = xidMsg("cancel", xid)

    /** Pause a FILE transfer (not the video: that is [videoPause]). The partial upload stays on the host; resume = a new put/get with an offset. */
    fun pauseTransfer(xid: String): String = xidMsg("pause", xid)

    private fun pathMsg(t: String, rid: String, path: String): String {
        requireWire(path)
        return buildJsonObject { put("t", t); put("rid", rid); put("path", path) }.toString()
    }

    private fun xidMsg(t: String, xid: String): String {
        requireXid(xid)
        return buildJsonObject { put("t", t); put("xid", xid) }.toString()
    }

    private fun requireWire(path: String) = require(WirePath.isValid(path)) { "invalid path" }
    private fun requireXid(xid: String) = require(Uuids.toBytes(xid) != null) { "invalid xid" }
}

enum class MouseButton(val wire: String) { LEFT("left"), RIGHT("right"), MIDDLE("middle") }

// ====================================================================== host -> viewer

data class MonitorInfo(val id: Int, val name: String, val x: Int, val y: Int, val w: Int, val h: Int, val primary: Boolean)

/** Parameters the HOST says it is streaming. These are reports, but not measurements made by this app. */
data class StreamInfo(val codec: String?, val w: Int?, val h: Int?, val fps: Double?, val kbps: Double?)

data class FsEntry(val name: String, val dir: Boolean, val size: Long, val mtime: Long)
data class FsRoot(val id: String, val name: String)

sealed interface HostMsg {
    data class Hello(
        val version: Int,
        val hostName: String,
        val hostOs: String,
        val monitors: List<MonitorInfo>,
        val activeMonitor: Int,
        val stream: StreamInfo?,
        val permissions: Permissions,
        val clipboardSharing: Boolean,
    ) : HostMsg

    data class Stream(val info: StreamInfo, val monitor: Int?) : HostMsg
    data class Stats(val fpsEnc: Double?, val kbps: Double?, val encMs: Double?, val dropped: Long?) : HostMsg
    data class Clipboard(val text: String) : HostMsg
    data class Perm(val permissions: Permissions) : HostMsg
    data class Bye(val reason: String?) : HostMsg

    /** `<request>_r` reply (fs_roots_r, fs_list_r, get_r, put_r, end_r, ...). */
    data class Reply(val name: String, val rid: String?, val ok: Boolean, val body: JsonObject) : HostMsg

    /** Failure: `rid` set for a failed request, `xid` set for a failed running transfer, or neither (e.g. `overloaded`). */
    data class Err(val rid: String?, val xid: String?, val code: String, val message: String) : HostMsg

    /** Host finished sending a download: SHA-256 of the whole file. May arrive BEFORE the last chunks (different channel). */
    data class End(val xid: String, val bytes: Long, val sha256: String) : HostMsg

    data class Unknown(val t: String) : HostMsg
}

object HostMessages {
    const val PROTOCOL_VERSION = 1
    private const val MAX_CLIPBOARD_CHARS = 1 shl 20

    fun parse(text: String?): HostMsg? {
        val o = Wire.parseObject(text) ?: return null
        val t = o.str("t", 64) ?: return null
        return when (t) {
            "hello" -> parseHello(o)
            "stream" -> HostMsg.Stream(parseStream(o), o.long("monitor")?.toInt())
            "stats" -> HostMsg.Stats(o.num("fpsEnc"), o.num("kbps"), o.num("encMs"), o.long("dropped"))
            "clipboard" -> o.str("text", MAX_CLIPBOARD_CHARS)?.let { HostMsg.Clipboard(it) }
            "perm" -> HostMsg.Perm(Permissions.from(o.obj("permissions")))
            "bye" -> HostMsg.Bye(o.str("reason", 200))
            "end" -> {
                val xid = o.str("xid", 64)
                val bytes = o.long("bytes")
                val sha = o.str("sha256", 64)?.lowercase()
                if (xid == null || bytes == null || bytes < 0 || sha == null) HostMsg.Unknown(t) else HostMsg.End(xid, bytes, sha)
            }
            "err" -> HostMsg.Err(o.str("rid", 64), o.str("xid", 64), o.str("code", 64) ?: "error", o.str("message", 300) ?: "")
            else ->
                if (t.endsWith("_r")) HostMsg.Reply(t, o.str("rid", 64), o.bool("ok") ?: false, o)
                else HostMsg.Unknown(t)
        }
    }

    private fun parseStream(o: JsonObject): StreamInfo =
        StreamInfo(o.str("codec", 16), o.num("w")?.toInt(), o.num("h")?.toInt(), o.num("fps"), o.num("kbps"))

    private fun parseHello(o: JsonObject): HostMsg.Hello {
        val host = o.obj("host")
        val monitors = o.objs("monitors").mapNotNull { m ->
            val id = m.long("id")?.toInt() ?: return@mapNotNull null
            MonitorInfo(
                id = id,
                name = m.str("name", 128) ?: "Display ${id + 1}",
                x = m.num("x")?.toInt() ?: 0,
                y = m.num("y")?.toInt() ?: 0,
                w = m.num("w")?.toInt() ?: 0,
                h = m.num("h")?.toInt() ?: 0,
                primary = m.bool("primary") == true,
            )
        }
        return HostMsg.Hello(
            version = o.long("v")?.toInt() ?: 0,
            hostName = host?.str("name", 128) ?: "Computer",
            hostOs = host?.str("os", 128) ?: "",
            monitors = monitors,
            activeMonitor = o.long("activeMonitor")?.toInt() ?: 0,
            stream = o.obj("stream")?.let { parseStream(it) },
            permissions = Permissions.from(o.obj("permissions")),
            clipboardSharing = o.bool("clipboardSharing") == true,
        )
    }

    // ------------------------------------------------------------------ typed reply bodies

    fun parseRoots(body: JsonObject): List<FsRoot> =
        body.objs("roots").mapNotNull { r ->
            val id = r.str("id", 64) ?: return@mapNotNull null
            FsRoot(id, r.str("name", 255) ?: id)
        }

    /** (entries, truncated). Entries with a name the viewer could not use as a path segment are skipped. */
    fun parseList(body: JsonObject): Pair<List<FsEntry>, Boolean> {
        val entries = body.objs("entries").mapNotNull { e ->
            val name = e.str("name", 255) ?: return@mapNotNull null
            FsEntry(name, e.bool("dir") == true, e.long("size") ?: 0L, e.long("mtime") ?: 0L)
        }
        return entries to (body.bool("truncated") == true)
    }

    /** `get_r`: (size, mtime) or null if malformed. */
    fun parseGetReply(body: JsonObject): Pair<Long, Long?>? {
        val size = body.long("size") ?: return null
        if (size < 0) return null
        return size to body.long("mtime")
    }

    /** `put_r`: the offset the host actually holds, or null if malformed. */
    fun parsePutReply(body: JsonObject): Long? = body.long("offset")?.takeIf { it >= 0 }
}
