/** Typed JsonObject argument extractors shared across workspace operation handlers. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private fun JsonObject.nonNullElement(key: String): JsonElement? =
    this[key]?.takeUnless { it is JsonNull }

internal fun JsonObject.reqString(key: String): String =
    getValue(key).jsonPrimitive.contentOrNull
        ?: throw IllegalArgumentException("Required string field '$key' must not be null")

internal fun JsonObject.optString(key: String): String? =
    nonNullElement(key)?.jsonPrimitive?.content

internal fun JsonObject.reqBool(key: String): Boolean =
    getValue(key).jsonPrimitive.boolean

internal fun JsonObject.optBool(key: String, default: Boolean = false): Boolean =
    optBoolOrNull(key) ?: default

internal fun JsonObject.optBoolOrNull(key: String): Boolean? =
    nonNullElement(key)?.jsonPrimitive?.boolean

internal fun JsonObject.reqInt(key: String): Int =
    getValue(key).jsonPrimitive.int

internal fun JsonObject.optInt(key: String): Int? =
    nonNullElement(key)?.jsonPrimitive?.int

internal fun JsonObject.reqLong(key: String): Long =
    getValue(key).jsonPrimitive.long

internal fun JsonObject.optLong(key: String): Long? =
    nonNullElement(key)?.jsonPrimitive?.long

internal fun JsonObject.reqFloat(key: String): Float =
    getValue(key).jsonPrimitive.float

internal fun JsonObject.optFloat(key: String): Float? =
    nonNullElement(key)?.jsonPrimitive?.float

internal fun JsonObject.reqDouble(key: String): Double =
    getValue(key).jsonPrimitive.double

internal fun JsonObject.optDouble(key: String): Double? =
    nonNullElement(key)?.jsonPrimitive?.double

internal fun JsonObject.reqObject(key: String): JsonObject =
    getValue(key).jsonObject

internal fun JsonObject.optObject(key: String): JsonObject? =
    nonNullElement(key)?.jsonObject

internal fun JsonObject.reqArray(key: String): JsonArray =
    getValue(key).jsonArray

internal fun JsonObject.optArray(key: String): JsonArray? =
    nonNullElement(key)?.jsonArray

internal fun JsonObject.reqStringList(key: String): List<String> =
    reqArray(key).map { item ->
        item.jsonPrimitive.contentOrNull
            ?: throw IllegalArgumentException("String array field '$key' must not contain null")
    }

internal fun JsonObject.optStringList(key: String): List<String>? =
    optArray(key)?.map { item ->
        item.jsonPrimitive.contentOrNull
            ?: throw IllegalArgumentException("String array field '$key' must not contain null")
    }

internal fun JsonObject.reqBoolMap(key: String): Map<String, Boolean> =
    reqObject(key).mapValues { (_, value) -> value.jsonPrimitive.boolean }
