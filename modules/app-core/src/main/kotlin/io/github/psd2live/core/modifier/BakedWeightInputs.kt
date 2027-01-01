/** Serialized painted weight snapshots used to replay baked simulation inputs safely after remeshing. */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBake
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.VertexGroup
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlin.math.hypot

/**
 * Original values of painted groups, sufficient to replay the last bake with its exact input.
 * Order matters to older input fingerprints. An absent group has index -1.
 * Carries optional normalized [0, 1] [restPositions] so remeshing never corrupts pending weight edits.
 */
@Serializable
data class BakedWeightInput(
    val mesh: String,
    val name: String,
    val index: Int,
    val kind: String? = null,
    val weights: List<Float> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val restPositions: List<Float> = emptyList(),
) {
    companion object {
        fun capture(groups: List<VertexGroup>, mesh: String, name: String, meshPositions: FloatArray? = null): BakedWeightInput {
            val index = groups.indexOfFirst { it.mesh == mesh && it.name == name }
            val original = groups.getOrNull(index)
            val rawWeights = original?.weights?.shared()?.toList().orEmpty()
            val rest = if (meshPositions != null && rawWeights.isNotEmpty() && meshPositions.size == rawWeights.size * 2) {
                RigSimulationWeights.normalizedRestPositions(meshPositions).toList()
            } else emptyList()
            return BakedWeightInput(mesh, name, index, original?.kind, rawWeights, rest)
        }

        /** Other kinds of upstream change must still invalidate the bake. */
        fun replayInput(rig: RigIR, instance: RigModifierInstance, inputs: List<BakedWeightInput>): RigIR? {
            val sim = RigSimEdit.fromJson(instance.config)
            if (sim.bake == null) return null
            val restored = restore(rig.authoring.vertexGroups, inputs, rig) ?: return null
            val previous = rig.copy(authoring = rig.authoring.copy(vertexGroups = restored))
            if (!RigModifierInput.simulationMatches(previous, sim, instance.inputFingerprint)) return null
            val weighted = RigSimulationWeights.apply(previous, instance.config)
            return previous.takeUnless { SimBake.stale(weighted, sim) }
        }

        fun restore(groups: List<VertexGroup>, inputs: List<BakedWeightInput>, rig: RigIR? = null): List<VertexGroup>? {
            val keys = inputs.mapTo(HashSet()) { it.mesh to it.name }
            val result = groups.filterNot { (it.mesh to it.name) in keys }.toMutableList()
            for (input in inputs.filter { it.index >= 0 }.sortedBy { it.index }) {
                if (input.index > result.size) return null
                val targetGeom = rig?.meshes?.firstOrNull { it.id == input.mesh }?.geometry
                val targetCount = targetGeom?.let { it.positions.size / 2 }
                val rawWeights = input.weights.toFloatArray()
                val resolvedWeights = if (targetCount != null && targetCount != rawWeights.size) {
                    if (input.restPositions.size == rawWeights.size * 2 && rawWeights.isNotEmpty() && targetCount > 0) {
                        val srcNorm = input.restPositions.toFloatArray()
                        val dstNorm = RigSimulationWeights.normalizedRestPositions(targetGeom.positions.shared())
                        FloatArray(targetCount) { v ->
                            val tx = dstNorm[v * 2]; val ty = dstNorm[v * 2 + 1]
                            var best = 0; var bestD = Float.POSITIVE_INFINITY
                            for (i in rawWeights.indices) {
                                val d = hypot(srcNorm[i * 2] - tx, srcNorm[i * 2 + 1] - ty)
                                if (d < bestD) { bestD = d; best = i }
                            }
                            rawWeights[best].coerceIn(0f, 1f)
                        }
                    } else return null
                } else rawWeights
                result.add(input.index, VertexGroup(input.name, input.mesh, requireNotNull(input.kind), Floats.wrap(resolvedWeights)))
            }
            return result
        }
    }
}
