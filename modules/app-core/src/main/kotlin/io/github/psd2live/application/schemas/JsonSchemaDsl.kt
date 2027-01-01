/** Reflection-free JSON Schema builders emitting standard JsonObject contracts for workspace operations and results. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun schemaString(
    minLength: Int? = null,
    maxLength: Int? = null,
    pattern: String? = null,
    enumValues: Collection<String>? = null,
    description: String? = null,
): JsonObject = buildJsonObject {
    put("type", "string")
    minLength?.let { put("minLength", it) }
    maxLength?.let { put("maxLength", it) }
    pattern?.let { put("pattern", it) }
    enumValues?.let { put("enum", JsonArray(it.map(::JsonPrimitive))) }
    description?.let { put("description", it) }
}

internal fun schemaNonEmptyString(description: String? = null): JsonObject =
    schemaString(minLength = 1, description = description)

internal fun schemaConst(value: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("const", value)
}

internal fun schemaBool(description: String? = null): JsonObject = buildJsonObject {
    put("type", "boolean")
    description?.let { put("description", it) }
}

internal fun schemaInt(
    minimum: Int? = null,
    maximum: Int? = null,
    description: String? = null,
): JsonObject = buildJsonObject {
    put("type", "integer")
    minimum?.let { put("minimum", it) }
    maximum?.let { put("maximum", it) }
    description?.let { put("description", it) }
}

internal fun schemaNumber(
    minimum: Double? = null,
    maximum: Double? = null,
    exclusiveMinimum: Double? = null,
    description: String? = null,
): JsonObject = buildJsonObject {
    put("type", "number")
    minimum?.let { put("minimum", it) }
    maximum?.let { put("maximum", it) }
    exclusiveMinimum?.let { put("exclusiveMinimum", it) }
    description?.let { put("description", it) }
}

internal fun schemaArray(
    items: JsonObject,
    minItems: Int? = null,
    maxItems: Int? = null,
    uniqueItems: Boolean = false,
    description: String? = null,
): JsonObject = buildJsonObject {
    put("type", "array")
    put("items", items)
    minItems?.let { put("minItems", it) }
    maxItems?.let { put("maxItems", it) }
    if (uniqueItems) put("uniqueItems", true)
    description?.let { put("description", it) }
}

internal fun schemaMap(
    additionalProperties: JsonObject,
    minProperties: Int? = null,
    description: String? = null,
): JsonObject = buildJsonObject {
    put("type", "object")
    minProperties?.let { put("minProperties", it) }
    put("additionalProperties", additionalProperties)
    description?.let { put("description", it) }
}

internal fun schemaNullable(inner: JsonObject): JsonObject =
    schemaOneOf(inner, buildJsonObject { put("type", "null") })

internal fun schemaOneOf(vararg variants: JsonObject): JsonObject = buildJsonObject {
    put("oneOf", JsonArray(variants.asList()))
}

internal fun schemaAnyOf(vararg variants: JsonObject): JsonObject = buildJsonObject {
    put("anyOf", JsonArray(variants.asList()))
}

internal fun schemaObject(
    properties: Map<String, JsonObject>,
    required: Collection<String> = emptyList(),
    additionalProperties: Boolean = false,
    minProperties: Int? = null,
    description: String? = null,
): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(properties))
    put("additionalProperties", additionalProperties)
    minProperties?.let { put("minProperties", it) }
    if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
    description?.let { put("description", it) }
}

internal fun schemaObject(
    required: Collection<String> = emptyList(),
    additionalProperties: Boolean = false,
    minProperties: Int? = null,
    description: String? = null,
    properties: MutableMap<String, JsonObject>.() -> Unit,
): JsonObject = schemaObject(
    properties = LinkedHashMap<String, JsonObject>().apply(properties),
    required = required,
    additionalProperties = additionalProperties,
    minProperties = minProperties,
    description = description,
)

internal fun schemaEnum(values: Collection<String>, description: String? = null): JsonObject =
    schemaString(enumValues = values, description = description)
