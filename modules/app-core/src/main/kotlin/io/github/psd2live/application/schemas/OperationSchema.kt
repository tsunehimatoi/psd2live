/** Thin wrappers delegating workspace operation schema checks to modifier schema validators. */
package io.github.psd2live.application

import kotlinx.serialization.json.*

typealias WorkspaceValidationException = io.github.psd2live.core.modifier.ModifierSchemaException
fun validateOperationSchema(value: JsonElement, schema: JsonObject, path: String = "request") =
    io.github.psd2live.core.modifier.validateModifierSchema(value, schema, path)
fun checkOperationSchema(schema: JsonObject) = io.github.psd2live.core.modifier.checkModifierSchema(schema)
