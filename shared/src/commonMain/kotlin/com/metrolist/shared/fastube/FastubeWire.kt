/**
 * FasTUBE Metro (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Small JSON helpers for the jam wire, kept literal so the shapes stay
 * byte-compatible with the PC's `jam.rs` and the Cloudflare worker.
 */

package com.metrolist.shared.fastube

import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

internal object FastubeWire {
    /** Unix milliseconds; injected clocks come later if the tests want one. */
    fun now(): Long = epochMs()

    fun encodeParam(v: String): String = v.encodeURLParameter()

    fun mapOf(vararg pairs: Pair<String, Any?>): Map<String, JsonElement> = pairs.associate { (k, v) -> k to toElement(v) }

    fun toElement(v: Any?): JsonElement =
        when (v) {
            null -> JsonNull
            is JsonElement -> v
            is String -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            is Int -> JsonPrimitive(v)
            is Long -> JsonPrimitive(v)
            is Double -> JsonPrimitive(v)
            is Map<*, *> -> JsonObject(v.entries.associate { (k, e) -> k.toString() to toElement(e) })
            is List<*> -> JsonArray(v.map { toElement(it) })
            else -> JsonPrimitive(v.toString())
        }
}

internal fun JsonObject.str(key: String): String = strOrNull(key) ?: ""

internal fun JsonObject.strOrNull(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

internal fun JsonObject.bool(
    key: String,
    default: Boolean = false,
): Boolean = this[key]?.jsonPrimitive?.booleanOrNull ?: default

internal fun JsonObject.num(key: String): Long = this[key]?.jsonPrimitive?.longOrNull ?: 0L

internal fun JsonObject.arr(key: String): List<JsonObject> = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonObject) } ?: emptyList()

internal fun JsonObject.strList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()

internal operator fun Map<String, JsonElement>.plus(other: Map<String, JsonElement>): JsonObject = JsonObject(this + other)

/** A guest request command by kind: `{"k":"jump","index":3}` and friends. */
fun requestJson(
    kind: String,
    value: Int,
): JsonObject =
    JsonObject(
        mapOf(
            "k" to JsonPrimitive(kind),
            if (kind == "jump") "index" to JsonPrimitive(value) else "pos" to JsonPrimitive(value),
        ),
    )
