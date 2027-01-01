/** Unit tests verifying exact JSON output of JsonSchemaDsl builders and typed JsonArgsReader accessors. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JsonSchemaDslAndArgsTest {
    @Test
    fun scalarSchemaBuildersEmitStandardJsonSchema() {
        assertEquals(
            buildJsonObject { put("type", "string") },
            schemaString(),
        )
        assertEquals(
            buildJsonObject {
                put("type", "string")
                put("minLength", 2)
                put("maxLength", 16)
                put("pattern", "^[a-z]+$")
                put("enum", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))))
                put("description", "Token")
            },
            schemaString(
                minLength = 2,
                maxLength = 16,
                pattern = "^[a-z]+$",
                enumValues = listOf("a", "b"),
                description = "Token",
            ),
        )
        assertEquals(
            buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("description", "ID")
            },
            schemaNonEmptyString("ID"),
        )
        assertEquals(
            buildJsonObject {
                put("type", "string")
                put("const", "rename")
            },
            schemaConst("rename"),
        )
        assertEquals(
            buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(listOf(JsonPrimitive("edit"), JsonPrimitive("preview"))))
                put("description", "Mode")
            },
            schemaEnum(listOf("edit", "preview"), description = "Mode"),
        )
        assertEquals(
            buildJsonObject { put("type", "boolean"); put("description", "Flag") },
            schemaBool("Flag"),
        )
        assertEquals(
            buildJsonObject {
                put("type", "integer")
                put("minimum", 0)
                put("maximum", 10)
                put("description", "Count")
            },
            schemaInt(minimum = 0, maximum = 10, description = "Count"),
        )
        assertEquals(
            buildJsonObject {
                put("type", "number")
                put("minimum", 0.0)
                put("maximum", 1.0)
                put("exclusiveMinimum", -1.0)
                put("description", "Weight")
            },
            schemaNumber(minimum = 0.0, maximum = 1.0, exclusiveMinimum = -1.0, description = "Weight"),
        )
    }

    @Test
    fun compositeSchemaBuildersEmitStandardJsonSchema() {
        assertEquals(
            buildJsonObject {
                put("type", "array")
                put("items", schemaNonEmptyString())
                put("minItems", 1)
                put("maxItems", 8)
                put("uniqueItems", true)
                put("description", "IDs")
            },
            schemaArray(schemaNonEmptyString(), minItems = 1, maxItems = 8, uniqueItems = true, description = "IDs"),
        )
        assertEquals(
            buildJsonObject {
                put("type", "object")
                put("minProperties", 1)
                put("additionalProperties", schemaBool())
                put("description", "Flags")
            },
            schemaMap(schemaBool(), minProperties = 1, description = "Flags"),
        )
        assertEquals(
            buildJsonObject {
                put("oneOf", JsonArray(listOf(schemaNonEmptyString(), buildJsonObject { put("type", "null") })))
            },
            schemaNullable(schemaNonEmptyString()),
        )
        assertEquals(
            buildJsonObject {
                put("oneOf", JsonArray(listOf(schemaConst("a"), schemaConst("b"))))
            },
            schemaOneOf(schemaConst("a"), schemaConst("b")),
        )
        assertEquals(
            buildJsonObject {
                put("anyOf", JsonArray(listOf(schemaInt(), schemaString())))
            },
            schemaAnyOf(schemaInt(), schemaString()),
        )
        val lambdaObj = schemaObject(
            required = listOf("state"),
            additionalProperties = true,
            minProperties = 1,
            description = "Payload",
        ) {
            put("state", schemaNonEmptyString())
            put("count", schemaInt(minimum = 0))
        }
        val mapObj = schemaObject(
            properties = linkedMapOf(
                "state" to schemaNonEmptyString(),
                "count" to schemaInt(minimum = 0),
            ),
            required = listOf("state"),
            additionalProperties = true,
            minProperties = 1,
            description = "Payload",
        )
        assertEquals(
            buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("state", schemaNonEmptyString())
                        put("count", schemaInt(minimum = 0))
                    },
                )
                put("additionalProperties", true)
                put("minProperties", 1)
                put("required", JsonArray(listOf(JsonPrimitive("state"))))
                put("description", "Payload")
            },
            lambdaObj,
        )
        assertEquals(lambdaObj, mapObj)
    }

    @Test
    fun argsReaderHandlesPresentMissingAndNullValues() {
        val obj = buildJsonObject {
            put("s", "hello")
            put("sNull", JsonNull)
            put("b", true)
            put("bNull", JsonNull)
            put("i", 42)
            put("iNull", JsonNull)
            put("l", 1234567890123L)
            put("lNull", JsonNull)
            put("f", 1.5f)
            put("fNull", JsonNull)
            put("d", 2.75)
            put("dNull", JsonNull)
            put("o", buildJsonObject { put("nested", 1) })
            put("oNull", JsonNull)
            put("a", buildJsonArray { add(JsonPrimitive("x")); add(JsonPrimitive("y")) })
            put("aNull", JsonNull)
            put("flags", buildJsonObject { put("eye", true); put("hair", false) })
            put("badList", buildJsonArray { add(JsonPrimitive("ok")); add(JsonNull) })
        }

        assertEquals("hello", obj.reqString("s"))
        assertEquals("hello", obj.optString("s"))
        assertNull(obj.optString("sNull"))
        assertNull(obj.optString("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqString("missing") }
        assertThrows(IllegalArgumentException::class.java) { obj.reqString("sNull") }

        assertTrue(obj.reqBool("b"))
        assertTrue(obj.optBool("b"))
        assertFalse(obj.optBool("missing"))
        assertTrue(obj.optBool("missing", default = true))
        assertTrue(obj.optBool("bNull", default = true))
        assertEquals(true, obj.optBoolOrNull("b"))
        assertNull(obj.optBoolOrNull("bNull"))
        assertNull(obj.optBoolOrNull("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqBool("missing") }

        assertEquals(42, obj.reqInt("i"))
        assertEquals(42, obj.optInt("i"))
        assertNull(obj.optInt("iNull"))
        assertNull(obj.optInt("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqInt("missing") }

        assertEquals(1234567890123L, obj.reqLong("l"))
        assertEquals(1234567890123L, obj.optLong("l"))
        assertNull(obj.optLong("lNull"))
        assertNull(obj.optLong("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqLong("missing") }

        assertEquals(1.5f, obj.reqFloat("f"))
        assertEquals(1.5f, obj.optFloat("f"))
        assertNull(obj.optFloat("fNull"))
        assertNull(obj.optFloat("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqFloat("missing") }

        assertEquals(2.75, obj.reqDouble("d"))
        assertEquals(2.75, obj.optDouble("d"))
        assertNull(obj.optDouble("dNull"))
        assertNull(obj.optDouble("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqDouble("missing") }

        assertEquals(buildJsonObject { put("nested", 1) }, obj.reqObject("o"))
        assertEquals(buildJsonObject { put("nested", 1) }, obj.optObject("o"))
        assertNull(obj.optObject("oNull"))
        assertNull(obj.optObject("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqObject("missing") }

        val expectedArr = buildJsonArray { add(JsonPrimitive("x")); add(JsonPrimitive("y")) }
        assertEquals(expectedArr, obj.reqArray("a"))
        assertEquals(expectedArr, obj.optArray("a"))
        assertNull(obj.optArray("aNull"))
        assertNull(obj.optArray("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqArray("missing") }

        assertEquals(listOf("x", "y"), obj.reqStringList("a"))
        assertEquals(listOf("x", "y"), obj.optStringList("a"))
        assertNull(obj.optStringList("aNull"))
        assertNull(obj.optStringList("missing"))
        assertThrows(NoSuchElementException::class.java) { obj.reqStringList("missing") }
        assertThrows(IllegalArgumentException::class.java) { obj.reqStringList("badList") }
        assertThrows(IllegalArgumentException::class.java) { obj.optStringList("badList") }

        assertEquals(mapOf("eye" to true, "hair" to false), obj.reqBoolMap("flags"))
        assertThrows(NoSuchElementException::class.java) { obj.reqBoolMap("missing") }
    }
}
