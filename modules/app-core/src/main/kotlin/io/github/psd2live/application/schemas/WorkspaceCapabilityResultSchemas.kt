/** Recursive JSON schemas describing workspace_list_operations and workspace_get_operation results. */
package io.github.psd2live.application

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Capability results describe recursive schemas using the same locally executable vocabulary. */
object WorkspaceCapabilityResultSchemas {
    private val s = WorkspaceResultSchema
    private val metadata = linkedMapOf("id" to s.handle(), "description" to s.handle(),
        "kind" to s.choices(*WorkspaceOperationKind.entries.map { it.name.lowercase() }.toTypedArray()),
        "capability" to s.choices(*OperationCapability.entries.map { it.key }.toTypedArray()),
        "abi_version" to s.handle()) +
        listOf("workspace_bound", "batchable", "job_backed", "read_only", "idempotent", "destructive").associateWith { s.boolean() }
    private val metadataRequired = metadata.keys - "abi_version"

    private fun ref(name: String) = buildJsonObject { put("\$ref", "#/\$defs/$name") }
    private val types = s.choices("object", "array", "string", "boolean", "number", "integer", "null")

    // The recursion advances through object fields or array elements; it never fetches external schemas.
    private val jsonValue = schemaOneOf(s.string(), s.number(), s.boolean(), buildJsonObject { put("type", "null") },
        s.dictionary(ref("json_value")), s.array(ref("json_value")))
    private val schema = s.obj(linkedMapOf(
        "type" to schemaOneOf(types, schemaArray(types, minItems = 1)), "properties" to s.dictionary(ref("schema")),
        "required" to schemaArray(s.string(), minItems = 0), "additionalProperties" to schemaOneOf(s.boolean(), ref("schema")),
        "items" to ref("schema"), "uniqueItems" to s.boolean(), "oneOf" to schemaArray(ref("schema"), minItems = 1), "enum" to schemaArray(ref("json_value"), minItems = 1),
        "const" to ref("json_value"), "default" to ref("json_value"), "examples" to schemaArray(ref("json_value"), minItems = 0),
        "pattern" to s.string(), "description" to s.string(), "title" to s.string(),
        "\$defs" to s.dictionary(ref("schema")), "\$ref" to s.handle(),
    ) + listOf("minProperties", "minItems", "maxItems", "minLength", "maxLength").associateWith { s.integer(0) } +
        listOf("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum").associateWith { s.number() }, emptySet())

    val list = s.obj(
        mapOf(
            "items" to s.array(s.obj(metadata, metadataRequired)),
            "total" to s.integer(0),
            "next" to s.integer(1),
            "domains" to s.dictionary(s.integer(1)),
        ),
        setOf("items", "total"),
    )
    private val contracts = mapOf("request_schema" to ref("schema"), "output_schema" to ref("schema"))
    val detail = JsonObject(s.union(listOf(
        s.obj(metadata + contracts + ("job_backed" to s.constant(false)), metadataRequired + contracts.keys),
        s.obj(metadata + contracts + mapOf("job_backed" to s.constant(true), "job_result_schema" to ref("schema")), metadataRequired + contracts.keys + "job_result_schema"),
    )) + ("\$defs" to buildJsonObject { put("schema", schema); put("json_value", jsonValue) }))

    fun forOperation(id: String): JsonObject? = when (id) {
        "workspace_list_operations" -> list
        "workspace_get_operation" -> detail
        else -> null
    }
}
