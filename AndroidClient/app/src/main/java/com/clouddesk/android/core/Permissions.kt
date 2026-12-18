package com.clouddesk.android.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The three capabilities a session can grant (PROTOCOL.md section 2.2). The EFFECTIVE set can only narrow:
 * requested AND what the host user ticked AND host policy. The UI gates every input/clipboard/file action on
 * the effective set the host reported; the host enforces it again.
 */
@Serializable
data class Permissions(
    val input: Boolean = false,
    val clipboard: Boolean = false,
    val files: Boolean = false,
) {
    fun intersect(other: Permissions): Permissions =
        Permissions(input && other.input, clipboard && other.clipboard, files && other.files)

    fun toJson(): JsonObject = buildJsonObject {
        put("input", input)
        put("clipboard", clipboard)
        put("files", files)
    }

    val any: Boolean get() = input || clipboard || files

    companion object {
        val NONE = Permissions()

        /** Defensive: anything that is not literally `true` counts as not granted. */
        fun from(o: JsonObject?): Permissions =
            if (o == null) NONE else Permissions(o.bool("input") == true, o.bool("clipboard") == true, o.bool("files") == true)
    }
}
