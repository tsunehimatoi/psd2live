package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.simulation.VertexGroupKind
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.VertexGroup
import kotlinx.serialization.json.*

/** Captured automatic weights belong to the simulation; existing authored groups take precedence. */
object RigSimulationWeights {
    fun apply(model: RigIR, config: JsonObject): RigIR {
        var result = model
        for (raw in config["automatic_weights"]?.jsonArray.orEmpty()) {
            val command = raw.jsonObject
            val target = command.getValue("target").jsonPrimitive.content.removePrefix("mesh:")
            require(command["op"]?.jsonPrimitive?.content == "vertex_group_put" &&
                config.getValue("targets").jsonArray.any { it.jsonPrimitive.content == target }) {
                "Automatic simulation weights must address the captured simulation meshes"
            }
            val name = command.getValue("name").jsonPrimitive.content
            if (result.authoring.vertexGroups.any { it.mesh == target && it.name == name }) continue
            require(command.getValue("target").jsonPrimitive.content.startsWith("mesh:")) { "Vertex groups belong to an ArtMesh" }
            val kindName = command.getValue("kind").jsonPrimitive.content
            if (kindName.lowercase() in VertexGroupKind.RETIRED) continue
            val mesh = requireNotNull(result.meshes.singleOrNull { it.id == target }?.geometry) { "Mesh not found: $target" }
            val vertexCount = mesh.positions.size / 2
            val weights = command.getValue("weights").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            require(weights.size == vertexCount) { "Vertex group has ${weights.size} weights for $vertexCount vertices" }
            val group = VertexGroup(name, target, VertexGroupKind.parse(kindName).jsonName, Floats.of(weights))
            result = result.copy(authoring = result.authoring.copy(vertexGroups = result.authoring.vertexGroups + group))
        }
        return result
    }
}
