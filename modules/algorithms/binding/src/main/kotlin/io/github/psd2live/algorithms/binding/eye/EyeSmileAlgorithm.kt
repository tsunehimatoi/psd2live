/** Reading modifier plugin that adds smile keys to fitted eye lids and closed lines. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Adds smile keys to fitted lids in their captured source frame. */
class EyeSmileAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = EyeSmileInputs.decode(input.context, checkpoint)
        val source = captured.measurements
        val scaffold = instance.config.getValue("scaffold")
        val targets = instance.targets.toSet()
        require(source.targets.keys.all { ModifierTarget("mesh", it) in targets })
        require(input.providers("rig.scaffold").any {
            it.instanceId == scaffold.jsonPrimitive.content && it.version == 2 && it.targets.containsAll(targets)
        }) { "Eye smile v2 requires a version 2 source scaffold" }
        val fitted = requireNotNull(input.providers("eye/fitted").singleOrNull {
            it.instanceId == instance.config.getValue("base").jsonPrimitive.content && it.targets.containsAll(targets)
        }) { "Missing fitted eye provider" }
        require(fitted.version in 1..4) { "Eye smile v2 requires fitted eyes v1..v4" }
        val preceding = input.upstream.filter { it.config["scaffold"] == scaffold && it.targets.any(targets::contains) }
        require(preceding.none { it.capability == TYPE }) { "Eye smile v2 cannot replace an earlier smile on the same mesh" }
        val values = fitted.config["values"]?.jsonObject.orEmpty()
        val lower = knob(values, "lowerShare", 5f, 0f..50f)
        val roundness = knob(values, "roundness", 100f, 40f..160f)
        val lashSquash = knob(values, "lashSquash", 60f, 20f..100f)
        val smileValues = instance.config["values"]?.jsonObject.orEmpty()
        val arch = .12f * knob(smileValues, "arch", 100f, 0f..200f)
        val push = knob(smileValues, "push", 50f, 0f..100f)
        val landmarks = BindingLandmarks.of(input)
        val faceCenterX = BindingLandmarks.resolveFaceCenterX(source.faceCenterX, landmarks)
        val alignment = BindingLandmarks.resolveAlignment(source.alignment, landmarks)
        val align = { x: Float, y: Float -> alignment?.point(x, y) ?: (x to y) }
        val fits = EyeFitting.fit(captured.art, faceCenterX, align).fits.mapValues { (side, fit) ->
            checkpoint()
            BindingLandmarks.resolveEyeFit(fit.moved(source.moves[side.name].orEmpty()), side, captured.art, alignment, landmarks)
        }
        if (fits.isEmpty() || captured.art.layers.none { it.tag == "EYELASH" }) return ModifierModelChanges()
        val artwork = EyeArtworkFitting.fit(captured.art, source.artworkStamps, fits, source.corrections, align)
        val rigs = HashMap<EyeOptions, FittedEyeMotion>()
        fun motion(options: EyeOptions) = rigs.getOrPut(options) {
            FittedEyeMotion(fits.mapValues { (side, fit) ->
                EyeRig(fit.copy(artwork = artwork[side]), lower, roundness, lashSquash,
                    options.smileArc, options.smilePush, options.wideLift)
            }, options)
        }

        val declared = parameters(source.parameterNames)
        val declaredById = declared.associateBy { it.id }
        val updates = instance.targets.mapNotNull { target ->
            checkpoint()
            val material = source.targets[target.id] ?: return@mapNotNull null
            val layer = captured.art.layerForTarget(target.id)
            val wide = preceding.lastOrNull { it.capability == "eye.wide" && target in it.targets }
            val options = EyeOptions(wide = wide != null, wideLift = knob(wide?.config?.get("values")?.jsonObject.orEmpty(), "lift", 10f, 0f..80f))
            val frame = material.frame.let { Bounds(it.left, it.top, it.right, it.bottom) }
            val mesh = requireNotNull(input.mesh(target.id)) { "Missing fitted lid: ${target.id}" }
            val branch = input.parentsOfMesh(mesh.id)
            val loweredCarrier = mesh.parent != material.parent
            require(!loweredCarrier || (mesh.parent != null && (material.parent == null || branch.any { it.id == material.parent }))) {
                "Eye smile v2 cannot migrate a fitted lid carrier: ${target.id}"
            }
            val geometry = requireNotNull(mesh.geometry)
            val rigPositions = IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, material.parent, branch, checkpoint)
            val afterOffsets = grid(layer, rigPositions, frame, motion(options.copy(smile = true, smileArc = arch, smilePush = push)))
                ?: return@mapNotNull null
            val before = grid(layer, rigPositions, frame, motion(options))
            val unchanged = if (before != null) mesh.offsets == before else mesh.offsets?.let {
                it.axes.isEmpty() && it.cells.singleOrNull()?.form?.deltas?.shared()?.all { value -> value == 0f } == true
            } ?: true
            if (!loweredCarrier && unchanged) {
                return@mapNotNull ModifierObjectUpdate(mesh, mesh.copy(offsets = afterOffsets)).takeIf { it.before != it.after }
            }
            val parameters = (mesh.offsets?.axes.orEmpty() + afterOffsets.axes).map { it.parameter }.distinct()
                .mapNotNull { id -> input.parameter(id) ?: declaredById[id] }
            val current = RigIR(input.canvas, parameters, deformers = branch, meshes = listOf(mesh))
            val sourceCanonical = if (!loweredCarrier) {
                mesh.copy(offsets = null, shapes = emptyList(), channels = emptyMap())
            } else {
                val normalizedPositions = FloatArray(rigPositions.size) { i ->
                    if (material.parent == null) rigPositions[i]
                    else if (i % 2 == 0) (rigPositions[i] - frame.left) / frame.width.coerceAtLeast(1e-4f)
                    else (rigPositions[i] - frame.top) / frame.height.coerceAtLeast(1e-4f)
                }
                mesh.copy(
                    parent = material.parent,
                    geometry = geometry.copy(positions = Floats.wrap(normalizedPositions)),
                    offsets = null,
                    shapes = emptyList(),
                    channels = emptyMap(),
                )
            }
            val stationary = BindingProjection.retain(RigIR(input.canvas, input.parameters + declared,
                deformers = branch, meshes = listOf(sourceCanonical)), emptySet(), checkpoint = checkpoint)
            fun projection(offsets: KeyGrid<MeshOffsets>?) = stationary.copy(parameters = current.parameters,
                meshes = listOf(sourceCanonical.copy(offsets = offsets)))
            val vertices = List(geometry.positions.size / 2) { VertexSource.FromOld(it) }
            val merged = GeometryResidual.geometry(current, projection(before), projection(afterOffsets), mesh.id, vertices, vertices, checkpoint)
            ModifierObjectUpdate(mesh, mesh.copy(offsets = merged)).takeIf { it.before != it.after }
        }
        val live = input.parameters
        val additions = declared.filter { parameter ->
            val existing = input.parameter(parameter.id)
            require(existing == null || existing.copy(name = parameter.name) == parameter) {
                "Incompatible eye smile parameter: ${parameter.id}"
            }
            existing == null
        }
        val tree = input.parameterTree
        val folder = ParameterNode.Group(ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.EYES), source.folderName, true,
            (eyeParameterIds + declared.map { it.id }).map { ParameterNode.Param(it) })
        val updatedTree = BindingMerge.appendTree(RigIR(input.canvas, live, parameterTree = tree), listOf(folder), additions.mapTo(hashSetOf()) { it.id },
            instance.outputAliases.keys.any { it.startsWith("parameter-folder:") })
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = updates),
            parameterTree = updatedTree.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) })
    }

    private fun grid(layer: ModifierSourceLayer, positions: FloatArray, frame: Bounds,
                     motion: FittedEyeMotion): KeyGrid<MeshOffsets>? {
        val side = Side.valueOf(layer.side)
        val eye = motion.rigs[side]
        val lid = EyeModules.meshOf(layer.tag, layer.role)
        return when {
            lid != null && side == Side.NONE -> EyeModules.pairedLidGrid(lid, layer.id, positions, frame, motion)
            lid != null && eye != null -> EyeModules.lidGrid(lid, side, positions, frame, eye, motion.options, layer.id)
            layer.tag == "EYE_CLOSE" && eye != null -> EyeModules.closedLineGrid(side, positions, frame, eye, motion.options)
            else -> null
        }
    }

    companion object {
        const val TYPE = "eye.smile"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6579652e736d696c65.v2/smile"
        val WRITES = setOf("mesh", "parameter", "hierarchy")
        private val coupled = setOf("eye.gaze-lid", "eye.emotion", "eye.aftershock", "brow.blink", "brow.lid-coupling", "mouth.cheek-lid")
        val optionalUpstream = coupled + setOf(TYPE, "eye.wide")
        private val eyeParameterIds = listOf("ParamEyeLOpen", "ParamEyeROpen", "ParamEyeBallX", "ParamEyeBallY", "ParamEyeBallForm")

        fun parameters(names: Map<String, String>) = listOf(Side.LEFT, Side.RIGHT).map {
            val id = EyeModules.smile(it)
            Parameter(id, names.getValue(id), 0f, 1f, 0f)
        }

        private fun knob(values: Map<String, JsonElement>, id: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            (values[id]?.jsonPrimitive?.float ?: default).also { require(it in range) { "Invalid eye value: $id" } } / 100f
    }
}
