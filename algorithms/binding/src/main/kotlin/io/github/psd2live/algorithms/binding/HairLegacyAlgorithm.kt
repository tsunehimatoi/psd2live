package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.warpControlPointsAt
import io.github.psd2live.format.model.*

/** Adds only the legacy hair contribution to the live scaffold and its authored residuals. */
class HairLegacyAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext,
                         checkpoint: () -> Unit): ModifierModelChanges {
        checkpoint()
        val captured = HairLegacyInputs.decode(context)
        val targets = instance.targets.mapTo(hashSetOf()) { target ->
            require(target.kind == "mesh") { "Legacy hair requires mesh targets" }
            target.id
        }
        require(targets.containsAll(captured.targets.keys)) { "Legacy hair source exceeds the captured target scope" }
        val additions = captured.parameters.filter { parameter -> input.parameters.none { it.id == parameter.id } }
        val parameters = input.parameters + additions
        val folder = ParameterNode.Group(ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.PHYSICS),
            captured.physicsFolderName, true, captured.parameters.map { ParameterNode.Param(it.id) })
        val tree = if (additions.isEmpty()) input.parameterTree else BindingMerge.appendTree(
            input.copy(parameters = parameters), listOf(folder), additions.mapTo(hashSetOf()) { it.id },
            instance.outputAliases.keys.any { it.startsWith("parameter-folder:") })
        val defaults = parameters.associate { it.id to it.default }
        val original = input.deformers.associateBy { it.id }
        val drawables = input.meshes.associateBy { it.id }
        val updated = linkedMapOf<String, Deformer.Warp>()
        val movedAtRest = hashSetOf<String>()
        val nativeCarriers = hashSetOf<String>()
        var model = input.copy(parameters = parameters, parameterTree = tree)

        for ((id, target) in captured.targets) {
            checkpoint()
            val sample = drawables.getValue(id)
            val measurements = captured.planes.getValue(target.plane)
            val frame = measurements.frame
            val sway = target.sway
            val face = target.fittedFace?.let { original[it] as? Deformer.Warp }
            val holdTurn = face?.lattice?.axes?.any { axis ->
                axis.parameter == "ParamAngleX" && axis.keys.size > 3
            } == true
            val geometry = listOfNotNull(
                Carrier(target.follow, target.head, 4,
                    if (target.earlierBinding) HairLegacyMotion.follow(frame, measurements.defaults, target.activeTurnAxes, holdTurn, checkpoint)
                    else ScaffoldPairs.identityWarp(target.plane.follow, "", ScaffoldHead.headId, frame.hair, frame.head, "PartHair" + target.plane.token, 4, 3).lattice!!,
                    HairLegacyMotion.follow(frame, measurements.current, target.activeTurnAxes, holdTurn, checkpoint)),
                sway?.let {
                    Carrier(it, target.follow, target.plane.rows,
                        HairLegacyMotion.sway(target.plane, frame.hair, measurements.defaults, false, checkpoint),
                        HairLegacyMotion.sway(target.plane, frame.hair, measurements.current, true, checkpoint))
                },
            )
            // The old merge applies the branch from the mesh upwards and keeps a shared carrier once.
            for (carrier in geometry.asReversed()) {
                checkpoint()
                val carrierId = carrier.id
                if (carrierId in updated) continue
                val actual = original[carrierId] as? Deformer.Warp
                    ?: error("${instance.id}: missing legacy hair scaffold warp ${carrier.id}")
                require(actual.rows == carrier.rows && actual.columns == 3) {
                    "${instance.id}: incompatible legacy hair lattice dimensions on ${carrier.id}"
                }
                val anchor = carrier.parent
                fun projected(grid: KeyGrid<LatticePoints>): Deformer.Warp {
                    val canonical = actual.copy(parent = anchor, lattice = grid, shapes = emptyList())
                    return if (actual.parent == anchor) canonical else BindingFrames.reparent(model, sample, canonical,
                        anchor, actual.parent, instance.outputId("$id/frame"), checkpoint)
                }
                val before = projected(carrier.before)
                val after = projected(carrier.after)
                if (actual.parent == anchor && actual.shapes.isEmpty() && actual == before) nativeCarriers += carrierId
                val merged = actual.copy(lattice = BindingMerge.warpDelta(actual.lattice, before.lattice,
                    after.lattice, defaults, checkpoint))
                val result = merged.copy(shapes = WarpBlendResidual.warp(model, model, model, actual, before, after,
                    merged, instance.outputId("$id/warp-morph:${if (sway == carrier.id) target.plane.sway else target.plane.follow}"),
                    checkpoint))
                fun rest(warp: Deformer.Warp) = requireNotNull(warpControlPointsAt(warp.lattice) { defaults[it] ?: 0f })
                if (!rest(actual).contentEquals(rest(result))) movedAtRest += carrierId
                updated[carrierId] = result
            }
        }

        model = model.copy(deformers = model.deformers.map { updated[it.id] ?: it })
        val meshUpdates = mutableListOf<ModifierObjectUpdate<Mesh>>()
        for ((id, target) in captured.targets) {
            checkpoint()
            val sample = drawables.getValue(id)
            val visited = hashSetOf<String>()
            var parent = sample.parent
            while (parent != null && parent !in movedAtRest) {
                require(visited.add(parent)) { "Cyclic legacy hair parent branch" }
                parent = original.getValue(parent).parent
            }
            if (parent == null) continue
            val geometry = sample.geometry ?: continue
            val native = sample.parent == (target.sway ?: target.follow) &&
                sample.offsets == null && sample.shapes.isEmpty() &&
                target.follow in nativeCarriers &&
                (target.sway == null || target.sway in nativeCarriers) &&
                HairLegacyInputs.meshIdentity(geometry) == target.neutralMesh
            if (native) continue
            val moved = BindingFrames.carriedToParent(input, model, sample.id, checkpoint).meshes.single { it.id == sample.id }
            val after = sample.copy(geometry = moved.geometry, offsets = moved.offsets, shapes = moved.shapes)
            if (sample != after) meshUpdates += ModifierObjectUpdate(sample, after)
        }

        val byId = input.deformers.associateBy { it.id }
        val warpUpdates = updated.values.mapNotNull { value ->
            val before = byId.getValue(value.id)
            if (before == value) null else ModifierObjectUpdate<Deformer>(before, value)
        }
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions), meshes = ModifierObjectChanges(updated = meshUpdates),
            deformers = ModifierObjectChanges(updated = warpUpdates),
            parameterTree = tree.takeIf { it != input.parameterTree }?.let { ModifierFieldChange(input.parameterTree, it) })
    }

    private data class Carrier(
        val id: String, val parent: String, val rows: Int,
        val before: KeyGrid<LatticePoints>, val after: KeyGrid<LatticePoints>,
    )
}
