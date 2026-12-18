package com.clouddesk.android.files

/**
 * Pure file-name helpers (JVM-testable, no Android imports).
 *
 * Uploads never overwrite by default: when the host answers `exists`, the viewer
 * retries as `name (2).ext`, `name (3).ext`, ... (HANDOFF_PROMPT file feature).
 */
object FileNames {
    /** attempt 1 = the name itself; attempt n>=2 = "stem (n).ext". */
    fun attemptName(name: String, attempt: Int): String {
        if (attempt <= 1) return name
        val dot = name.lastIndexOf('.')
        // A leading dot (.hidden) is not an extension separator.
        return if (dot > 0) {
            "${name.substring(0, dot)} ($attempt)${name.substring(dot)}"
        } else {
            "$name ($attempt)"
        }
    }

    /** First name from the attempt sequence that is not in [taken] (case-insensitive, like Windows). */
    fun firstAvailable(name: String, taken: Collection<String>): String {
        val lower = taken.mapTo(HashSet()) { it.lowercase() }
        var attempt = 1
        while (true) {
            val candidate = attemptName(name, attempt)
            if (candidate.lowercase() !in lower) return candidate
            attempt++
        }
    }

    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) name.substring(dot + 1).lowercase() else ""
    }

    fun isImage(name: String): Boolean =
        extensionOf(name) in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")

    fun isVideo(name: String): Boolean =
        extensionOf(name) in setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "3gp", "ts")
}
