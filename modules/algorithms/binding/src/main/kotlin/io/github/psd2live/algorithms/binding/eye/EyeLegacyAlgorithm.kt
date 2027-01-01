/** Canonical legacy eye blink, iris, and gaze transition builder. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierFieldChange
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.format.model.*

/** Computes the canonical eye transition, leaving the host's binding merge to transfer author residuals. */
class EyeLegacyAlgorithm(private val inputs: EyeLegacyInputs, checkpoint: () -> Unit = {}) {
    private val gazeIds = Side.entries.mapTo(HashSet(), ScaffoldHead::gazeId)
    private val rawMeshes = ScaffoldMeshContext.decodeRawMeshes(inputs.sourceMeshes, checkpoint)

    /** Typed changes for a canonical neutral scaffold. Author-space application still needs BindingMerge. */
    fun canonicalChanges(input: RigIR, definitions: List<Parameter>, groupName: String,
                         checkpoint: () -> Unit = {}): ModifierModelChanges {
        val meshes = input.meshes.filter { it.id in inputs.layers }
        val deformers = input.deformers.filter { it.id in gazeIds }
        val source = RigIR(input.canvas, input.parameters, meshes = meshes, deformers = deformers,
            parameterTree = input.parameterTree, parameterLinks = input.parameterLinks)
        val result = project(source, definitions, groupName, checkpoint)
        val meshUpdates = result.meshes.zip(source.meshes).mapIndexedNotNull { index, (mesh, before) ->
            if (mesh === before) return@mapIndexedNotNull null
            val original = meshes[index]
            val updated = original.copy(offsets = mesh.offsets, channels = mesh.channels, maskedBy = mesh.maskedBy)
            if (updated == original) null else ModifierObjectUpdate(original, updated)
        }
        val warpUpdates = result.deformers.zip(source.deformers).mapIndexedNotNull { index, (warp, before) ->
            if (warp === before) return@mapIndexedNotNull null
            val original = deformers[index]
            if (warp == original) null else ModifierObjectUpdate(original, warp)
        }
        return ModifierModelChanges(
            parameters = ModifierObjectChanges(added = result.parameters.drop(input.parameters.size)),
            meshes = ModifierObjectChanges(updated = meshUpdates),
            deformers = ModifierObjectChanges(updated = warpUpdates),
            parameterLinks = ModifierFieldChange(input.parameterLinks, result.parameterLinks),
            parameterTree = ModifierFieldChange(input.parameterTree, result.parameterTree),
        )
    }

    fun before(source: RigIR): RigIR = source.copy(meshes = source.meshes.map { mesh ->
        val layer = inputs.layers[mesh.id] ?: return@map mesh
        mesh.copy(maskedBy = layer.originalMasks)
    })

    fun project(
        source: RigIR,
        definitions: List<Parameter>,
        groupName: String,
        checkpoint: () -> Unit = {},
    ): RigIR {
        require(definitions.map { it.id } == listOf(EyeLegacyMotion.leftOpen, EyeLegacyMotion.rightOpen,
            EyeLegacyMotion.gazeX, EyeLegacyMotion.gazeY, EyeLegacyMotion.irisForm)) { "Invalid legacy eye declarations" }
        require(source.parameters.none { old -> definitions.any { it.id == old.id } }) { "Expected a neutral eye scaffold" }
        val meshes = source.meshes.map { mesh ->
            checkpoint()
            val layer = inputs.layers[mesh.id] ?: return@map mesh
            val positions = rawMeshes.getValue(mesh.id).rigPositions
            val geometry = when {
                layer.blink != null -> EyeLegacyMotion.blink(positions, layer.frame, layer.blink, layer.side, inputs.faceCenterX, checkpoint)
                layer.iris != null -> EyeLegacyMotion.iris(positions, layer.frame, layer.iris, checkpoint)
                else -> mesh.offsets
            }
            val tracks = if (!layer.closedDrawing) mesh.channels else
                mesh.channels + (Channel.OPACITY to EyeLegacyMotion.closedDrawing(layer.side))
            val masks = layer.irisSource?.let { iris ->
                val selected = EyeOpeningMatch.select(iris, inputs.openings).mapTo(HashSet()) { it.sourceId }
                inputs.openings.filter { it.sourceId in selected }.map { it.id }
            } ?: mesh.maskedBy
            mesh.copy(offsets = geometry, channels = tracks, maskedBy = masks)
        }
        val gaze = EyeLegacyMotion.gaze(inputs.tuning)
        val deformers = source.deformers.map { deformer ->
            checkpoint()
            if (deformer is Deformer.Warp && deformer.id in gazeIds) deformer.copy(lattice = gaze) else deformer
        }
        val tree = ParameterNode.Group(ModifierParameterGroups.EYES, groupName, true,
            definitions.map { ParameterNode.Param(it.id) })
        val nextParameters = source.parameters + definitions
        return source.copy(meshes = meshes, deformers = deformers, parameters = nextParameters,
            parameterTree = BindingMerge.appendTree(source.copy(parameters = nextParameters), listOf(tree), definitions.mapTo(hashSetOf()) { it.id }, false),
            parameterLinks = source.parameterLinks + ParameterLink(EyeLegacyMotion.gazeX, EyeLegacyMotion.gazeY))
    }
}
