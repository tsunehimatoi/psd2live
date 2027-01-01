/**
 * Verifies modifier plugin output validation for mesh positions, dynamic parameters, and vertex weights.
 */
package io.github.psd2live.core

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.*
import kotlin.test.*

class ModifierPluginOutputTest {
    @Test fun meshPositionsKeepTopologyAndOnlyWriteSelectedMeshes() {
        val geometry = MeshGeometry(Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
            Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2))
        val cloth = Mesh("cloth", "Cloth", null, geometry = geometry, offsets = null)
        val other = cloth.copy(id = "other")
        val rig = RigIR(Canvas(100f, 100f), emptyList(), meshes = listOf(cloth, other))
        val instance = RigModifierInstance("curl", "test/curl", 1, listOf(ModifierTarget("mesh", "cloth")))
        val algorithm = ModifierPluginAlgorithm(instance.type, name = "Curl",
            configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        val change = Json.parseToJsonElement("""{"op":"mesh_positions","id":"cloth","positions":[0,0,12,1,2,11]}""").jsonObject
        val result = ModifierPluginOutput.apply(rig, instance, algorithm, JsonArray(listOf(change))) {}
        assertEquals(listOf(cloth.copy(geometry = geometry.copy(positions = Floats.values(0f, 0f, 12f, 1f, 2f, 11f))), other), result.meshes)
        assertFailsWith<IllegalArgumentException> {
            ModifierPluginOutput.apply(rig, instance, algorithm, JsonArray(listOf(JsonObject(change + ("id" to JsonPrimitive("other")))))) {}
        }
        assertFailsWith<IllegalArgumentException> {
            ModifierPluginOutput.apply(rig, instance, algorithm, JsonArray(listOf(JsonObject(change + ("positions" to JsonArray(emptyList())))))) {}
        }
    }

    @Test fun dynamicSharedParametersRequireExactHostApproval() {
        val rig = RigIR(Canvas(1f, 1f), emptyList())
        val parameter = Parameter("Expression", "Expression", 0f, 1f, 0f)
        val output = rig.copy(parameters = listOf(parameter))
        val instance = RigModifierInstance("m1", "test/expression", 1, listOf(ModifierTarget("mesh", "body")))
        val algorithm = ModifierPluginAlgorithm(instance.type, name = "Expression", writes = setOf("parameter"),
            configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        assertFailsWith<IllegalArgumentException> { ModifierPluginOutput.validate(rig, output, instance, algorithm) }
        assertEquals(output, ModifierPluginOutput.validate(rig, output, instance, algorithm, listOf(parameter)))
        assertFailsWith<IllegalArgumentException> {
            ModifierPluginOutput.validate(rig, output.copy(parameters = listOf(parameter.copy(max = 2f))), instance, algorithm, listOf(parameter))
        }
        assertFailsWith<IllegalArgumentException> {
            ModifierPluginOutput.validate(rig, output.copy(parameters = listOf(parameter, parameter.copy(id = "Unexpected"))), instance, algorithm, listOf(parameter))
        }
    }

    @Test fun vertexWeightsUseAuthoringDataAndCannotEscapeDeclaredWrites() {
        val rig = RigIR(Canvas(100f, 100f), emptyList(), meshes = listOf(Mesh("cloth", "Cloth", null,
            geometry = MeshGeometry(Floats.values(0f, 0f, 10f, 0f, 0f, 10f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2)), offsets = null)))
        val instance = RigModifierInstance("weights", "test/weights", 1, listOf(ModifierTarget("mesh", "cloth")))
        val algorithm = ModifierPluginAlgorithm(instance.type, name = "Weights", writes = setOf("*"), configSchema = JsonObject(emptyMap()), defaults = JsonObject(emptyMap()))
        val commands = Json.parseToJsonElement("""[{"op":"vertex_group_put","target":"mesh:cloth","name":"Pins","kind":"pin","weights":[0,0.5,1]}]""").jsonArray
        val result = ModifierPluginOutput.apply(rig, instance, algorithm, commands) {}
        assertContentEquals(floatArrayOf(0f, .5f, 1f), RigIrMapper.fromIr(result).vertexGroups.single().weights)
        assertTrue(ModifierPluginOutput.sidecars(rig, result).any { it.kind == "authoring" })
        assertFails { ModifierPluginOutput.apply(rig, instance, algorithm.copy(writes = setOf("mesh")), commands) {} }
        assertTrue(RigIrMapper.fromIr(rig).vertexGroups.isEmpty())
        val malformed = Json.parseToJsonElement("""[{"op":"vertex_group_put","target":"mesh:cloth","name":"Pins","kind":"pin","weights":[0]}]""").jsonArray
        assertFails { ModifierPluginOutput.apply(rig, instance, algorithm, malformed) {} }
    }
}
