package com.clouddesk.android.core

/**
 * Wire-path syntax (PROTOCOL.md section 6): `rootId/sub/dir/file`, `/`-separated, relative to a shared root.
 *
 * This is the Kotlin twin of Shared/reference/wire.js `parseWirePath` and the host's WirePathParser, and it is tested
 * against the same vectors (Shared/test-vectors/wire-paths.json). The host re-validates everything; the viewer
 * validates too so it never sends a path the host is certain to refuse.
 *
 * NOTE: deliberately no regex with `$` (in some engines `$` also matches before a trailing newline).
 */
object WirePath {
    const val MAX_PATH = 1024
    const val MAX_SEGMENT = 255

    sealed interface Result {
        data class Ok(val rootId: String, val segments: List<String>) : Result
        data class Rejected(val reason: String) : Result
    }

    private val RESERVED_STEMS = setOf(
        "con", "prn", "aux", "nul",
        "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9",
    )

    fun parse(path: String?): Result {
        if (path == null) return Result.Rejected("not_string")
        if (path.isEmpty() || path.length > MAX_PATH) return Result.Rejected("length")
        val parts = path.split('/')
        val rootId = parts[0]
        if (!isValidRootId(rootId)) return Result.Rejected("root_id")
        val segments = ArrayList<String>(parts.size - 1)
        for (i in 1 until parts.size) {
            val s = parts[i]
            val reason = segmentProblem(s)
            if (reason != null) return Result.Rejected(reason)
            segments.add(s)
        }
        return Result.Ok(rootId, segments)
    }

    fun isValid(path: String?): Boolean = parse(path) is Result.Ok

    /** Null if [name] is acceptable as ONE path segment (a file or folder name), else the reason. */
    fun segmentProblem(name: String): String? {
        if (name.isEmpty()) return "empty_segment"
        if (name.length > MAX_SEGMENT) return "segment_too_long"
        if (name == "." || name == "..") return "dot_segment"
        if (name.any { isBadChar(it) }) return "bad_char"
        val last = name[name.length - 1]
        if (last == ' ' || last == '.') return "trailing_space_or_dot"
        val dot = name.indexOf('.')
        val stem = if (dot < 0) name else name.substring(0, dot)
        if (stem.lowercase() in RESERVED_STEMS) return "reserved_name"
        return null
    }

    fun isValidSegment(name: String): Boolean = segmentProblem(name) == null

    /** Appends one validated segment to a (valid) path. */
    fun child(parent: String, name: String): String {
        require(isValidSegment(name)) { "invalid file name" }
        return "$parent/$name"
    }

    /** Parent path, or null if [path] is already a root id (nothing above a shared root is reachable). */
    fun parent(path: String): String? {
        val i = path.lastIndexOf('/')
        return if (i < 0) null else path.substring(0, i)
    }

    /** Last segment (or the root id for a root). */
    fun leaf(path: String): String = path.substringAfterLast('/')

    /**
     * Turns an arbitrary display name (e.g. from the Android document picker) into a name the host will accept, or null
     * if nothing usable is left. Replaces forbidden characters with `_`, trims trailing dots/spaces, and prefixes `_`
     * to reserved device names.
     */
    fun sanitizeSegment(raw: String): String? {
        val sb = StringBuilder(raw.length)
        for (c in raw) sb.append(if (isBadChar(c) || c == '/') '_' else c)
        var s = sb.toString().trimEnd(' ', '.')
        if (s.isEmpty() || s == "." || s == "..") return null
        if (s.length > MAX_SEGMENT) {
            // keep the extension if there is a reasonable one
            val dot = s.lastIndexOf('.')
            s = if (dot in 1..16 && s.length - dot <= 16) s.substring(0, MAX_SEGMENT - (s.length - dot)) + s.substring(dot) else s.substring(0, MAX_SEGMENT)
            s = s.trimEnd(' ', '.')
            if (s.isEmpty()) return null
        }
        if (segmentProblem(s) == "reserved_name") s = "_$s"
        return if (segmentProblem(s) == null) s else null
    }

    private fun isValidRootId(id: String): Boolean {
        if (id.isEmpty() || id.length > 32) return false
        for (c in id) {
            val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '_' || c == '-'
            if (!ok) return false
        }
        return true
    }

    private fun isBadChar(c: Char): Boolean {
        val code = c.code
        if (code <= 0x1f || code in 0x7f..0x9f) return true               // control characters
        if ("<>:\"|?*\\".indexOf(c) >= 0) return true                      // illegal on Windows; ':' = alternate data streams
        if (code == 0x2028 || code == 0x2029) return true                  // line / paragraph separators
        if (code in 0x202a..0x202e || code in 0x2066..0x2069) return true  // bidi overrides (spoofed extensions)
        return false
    }
}
