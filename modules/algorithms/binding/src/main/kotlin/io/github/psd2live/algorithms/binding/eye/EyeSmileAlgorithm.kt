/** Reading modifier plugin that adds smile keys to fitted eye lids and closed lines. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.ModifierSourceLayer
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Adds smile keys to fitted lids in their captured source frame. */
class EyeSmileAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = EyeSmileInputs.decode(input.context, checkpoint)
        val source = captured.measurements
        val scope = resolveEyeModifierScope(
            input, instance, source.targets.keys, TYPE, "Eye smile v2",
            "Eye smile v2 cannot replace an earlier smile on the same mesh",
        )
        val fitted = scope.fitted
        val preceding = scope.preceding
        val values = fitted.config["values"]?.jsonObject.orEmpty()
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
        val motion = eyeMotionFactory(values, fits, artwork)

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
        val additions = requireCompatibleParameterAdditions(input, declared) {
            "Incompatible eye smile parameter: ${it.id}"
        }
        val treeChange = appendParameterTreeGroupChange(
            input, instance, ModifierParameterGroups.EYES, source.folderName,
            eyeParameterIds + declared.map { it.id }, additions.mapTo(hashSetOf()) { it.id },
        )
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = updates),
            parameterTree = treeChange)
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
