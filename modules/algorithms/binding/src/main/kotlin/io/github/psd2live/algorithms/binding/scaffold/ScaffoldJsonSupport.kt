/** Shared JSON validation and primitive encoding helpers for scaffold context payloads. */
package io.github.psd2live.algorithms.binding

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull

internal object ScaffoldJsonSupport {
    fun fields(value: JsonElement, scope: String, vararg keys: String): JsonObject {
        require(value is JsonObject && value.keys == keys.toSet()) { "Invalid $scope fields" }
        return value
    }

    fun array(value: JsonElement, scope: String): JsonArray =
        requireNotNull(value as? JsonArray) { "Expected $scope array" }

    fun tuple(value: JsonElement, size: Int, scope: String): JsonArray = array(value, scope).also {
        require(it.size == size) { "Invalid $scope coordinate count" }
    }

    inline fun <T> optional(value: JsonElement, read: (JsonElement) -> T): T? =
        if (value == JsonNull) null else read(value)

    fun string(value: JsonElement, scope: String): String =
        requireNotNull((value as? JsonPrimitive)?.takeIf { it.isString }) { "Expected $scope text" }.content

    inline fun <reified T : Enum<T>> enumValue(value: JsonElement, scope: String): T =
        enumValueOf<T>(string(value, scope))

    fun literal(value: JsonElement, scope: String): JsonPrimitive =
        requireNotNull((value as? JsonPrimitive)?.takeUnless { it.isString }) { "Expected $scope literal" }

    fun boolean(value: JsonElement, scope: String): Boolean =
        requireNotNull(literal(value, scope).booleanOrNull) { "Expected $scope boolean" }

    fun float(value: JsonElement, scope: String): Float =
        requireNotNull(literal(value, scope).floatOrNull?.takeIf(Float::isFinite)) { "Invalid $scope coordinate" }

    fun double(value: JsonElement, scope: String): Double =
        requireNotNull(literal(value, scope).doubleOrNull?.takeIf(Double::isFinite)) { "Invalid $scope coordinate" }

    fun number(value: Float, scope: String): JsonPrimitive {
        require(value.isFinite()) { "Non-finite $scope coordinate" }
        return JsonPrimitive(value)
    }

    fun number(value: Double, scope: String): JsonPrimitive {
        require(value.isFinite()) { "Non-finite $scope coordinate" }
        return JsonPrimitive(value)
    }

    fun validateBounds(value: Bounds, allowZero: Boolean, scope: String): Bounds = value.also {
        val validWidth = if (allowZero) it.width >= 0f else it.width > 0f
        val validHeight = if (allowZero) it.height >= 0f else it.height > 0f
        require(it.width.isFinite() && it.height.isFinite() && validWidth && validHeight) {
            "Invalid $scope bounds"
        }
    }

    fun encodeBounds(value: Bounds, allowZero: Boolean, scope: String): JsonArray =
        validateBounds(value, allowZero, scope).let {
            JsonArray(listOf(number(it.left, scope), number(it.top, scope), number(it.right, scope), number(it.bottom, scope)))
        }

    fun readBounds(value: JsonElement, allowZero: Boolean, scope: String): Bounds =
        tuple(value, 4, scope).let {
            validateBounds(Bounds(float(it[0], scope), float(it[1], scope), float(it[2], scope), float(it[3], scope)), allowZero, scope)
        }
}
