package com.clouddesk.android.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Shared JSON configuration and DEFENSIVE accessors (the Kotlin twin of the host's `Msg` class): a field of the
 * wrong type yields null, never an exception, so a malformed peer message cannot crash the app.
 * Unknown fields are ignored (PROTOCOL.md conventions).
 */
object Wire {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** Parses a JSON text into an object, or returns null (not JSON, or not an object). */
    fun parseObject(text: String?): JsonObject? {
        if (text.isNullOrEmpty()) return null
        return try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}

/** String field, or null if missing / not a JSON string / longer than [maxLen]. */
fun JsonObject.str(name: String, maxLen: Int = 4096): String? {
    val p = this[name] as? JsonPrimitive ?: return null
    if (!p.isString) return null
    val s = p.content
    return if (s.length <= maxLen) s else null
}

/** Integer field (a JSON number without fraction), or null. */
fun JsonObject.long(name: String): Long? {
    val p = this[name] as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.longOrNull
}

/** Finite number field, or null. */
fun JsonObject.num(name: String): Double? {
    val p = this[name] as? JsonPrimitive ?: return null
    if (p.isString) return null
    val d = p.doubleOrNull ?: return null
    return if (d.isNaN() || d.isInfinite()) null else d
}

/** Boolean field (a real JSON true/false, not the string "true"), or null. */
fun JsonObject.bool(name: String): Boolean? {
    val p = this[name] as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.booleanOrNull
}

fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject

/** Array of objects; non-object elements are skipped. */
fun JsonObject.objs(name: String): List<JsonObject> =
    (this[name] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
