/** Computes per-eye gaze-lid coupling shapes and independent iris gaze carrier bindings. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierFieldChange
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierParameterGroups
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.MetaRigLandmarks
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterLink
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Computes shared and per-eye gaze from captured lid artwork and the fitted iris carriers. */
class EyeGazeLidAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = EyeSmileInputs.decode(sourceContext(input.context), checkpoint)
        val source = captured.measurements
        val scope = resolveEyeModifierScope(
            input, instance, source.targets.keys, TYPE, "Lid gaze v2",
            "Lid gaze v2 cannot replace an earlier gaze binding on the same mesh",
        )
        val fitted = scope.fitted
        val preceding = scope.preceding
        val hasPrecedingCoupled = preceding.any { it.capability in coupled }

        val landmarks = BindingLandmarks.of(input)
        val alignment = BindingLandmarks.resolveAlignment(source.alignment, landmarks)
        val fits = fits(captured, landmarks, alignment, checkpoint)
        if (fits.isEmpty() || captured.art.layers.none { it.tag == "EYELASH" }) return ModifierModelChanges()
        val values = fitted.config["values"]?.jsonObject.orEmpty()
        val follow = knob(instance.config["values"]?.jsonObject.orEmpty(), "follow", 100f, 0f..200f)
        val options = EyeOptions(gaze = true, gazeFollow = follow)
        val artwork = EyeArtworkFitting.fit(captured.art, source.artworkStamps, fits, source.corrections) { x, y ->
            alignment?.point(x, y) ?: (x to y)
        }
        val motion = eyeMotionFactory(values, fits, artwork)

        val declared = parameters(source.parameterNames)
        val declaredIds = declared.mapTo(hashSetOf()) { it.id }
        val live = input.parameters
        val lids = instance.targets.mapNotNull { target ->
            checkpoint()
            val lidTarget = resolveEyeLidTarget(input, captured, target, "Lid gaze v2", checkpoint)
                ?: return@mapNotNull null
            val (material, layer, lid, frame, side, mesh, branch, loweredCarrier, rigPositions) = lidTarget
            val emotion = preceding.lastOrNull { it.capability == "eye.emotion" && target in it.targets }
            val emotionValues = emotion?.config?.get("values")?.jsonObject.orEmpty()
            val lidOptions = applyPrecedingEyeOptions(
                options.copy(emotion = emotion != null, emotionStrength = knob(emotionValues, "strength", 100f, 0f..200f)),
                preceding, target,
            )
            val motion = motion(lidOptions)
            fun shapes(options: EyeOptions): List<BlendBinding<MeshShape>> =
                EyeModifierSupport.lidShapes(side, lid, layer.id, rigPositions, frame, motion, options)
            val gaze = shapes(lidOptions)
            if (gaze.isEmpty()) return@mapNotNull null
            if (!loweredCarrier) requireEyeLidGridUnchanged(
                mesh, side, lid, layer.id, rigPositions, frame, motion,
                "Lid gaze v2 cannot migrate edited or lowered lid geometry: ${target.id}",
            )
            val previousShapes = neutralized(shapes(lidOptions.copy(gaze = false)), mesh, live)
            if (!loweredCarrier && !hasPrecedingCoupled && shapesMatch(previousShapes, mesh.shapes)) {
                mesh to mesh.copy(shapes = neutralized(gaze, mesh, live))
            } else {
                val baseParamIds = previousShapes.mapTo(hashSetOf()) { it.parameter }
                val gazeAdded = gaze.filter { it.parameter !in baseParamIds }
                if (gazeAdded.isEmpty()) return@mapNotNull null
                require(mesh.shapes.none { existing -> gazeAdded.any { it.parameter == existing.parameter } }) {
                    "Lid gaze v2 cannot duplicate existing gaze shapes: ${target.id}"
                }
                val scaledAdded = if (!loweredCarrier) gazeAdded else {
                    val carrierModel = RigIR(input.canvas, live, deformers = branch, meshes = listOf(mesh))
                    val mapping = requireNotNull(meshSpaceMapping(carrierModel, emptyMap(), mesh.id))
                    EyeModifierSupport.scaleForLoweredCarrier(gazeAdded, mapping, material.parent, frame)
                }
                mesh to mesh.copy(shapes = mesh.shapes + neutralized(scaledAdded, mesh, live))
            }
        }

        val links = input.parameterLinks
        val desiredLinks = links.toMutableList()
        for (side in listOf("L", "R")) {
            val link = ParameterLink("ParamEyeBall${side}X", "ParamEyeBall${side}Y")
            val pair = setOf(link.horizontal, link.vertical)
            require(links.none { it != link && (it.horizontal in pair || it.vertical in pair) }) {
                "Incompatible gaze parameter link for ${link.horizontal} and ${link.vertical}"
            }
            if (link !in links) desiredLinks += link
        }
        val carriers = input.context.values.getValue("carriers").jsonObject
        val carrierUpdates = instance.targets.flatMap { input.parentsOfMesh(it.id) }
            .distinctBy { it.id }.mapNotNull { carrier ->
                val side = carriers[carrier.id]?.jsonPrimitive?.content?.takeIf { it != "Both" } ?: return@mapNotNull null
                require(carrier is Deformer.Warp)
                independentGaze(carrier, side, fitted.config["tuning"]?.jsonObject.orEmpty())
            }
        val usedDeclared = buildSet {
            for ((_, mesh) in lids) {
                for (shape in mesh.shapes) if (shape.parameter in declaredIds) add(shape.parameter)
            }
            for (update in carrierUpdates) {
                val warp = update.after as Deformer.Warp
                for (shape in warp.shapes) if (shape.parameter in declaredIds) add(shape.parameter)
            }
        }
        val finalizedDeclared = declared.map { parameter ->
            if (parameter.id !in usedDeclared) parameter
            else parameter.copy(blend = true, keys = Floats.values(-1f, 0f, 1f))
        }
        val updates = lids.mapNotNull { (before, after) ->
            ModifierObjectUpdate(before, after).takeIf { before != after }
        }
        val additions = requireCompatibleParameterAdditions(input, finalizedDeclared) {
            "Incompatible lid gaze parameter: ${it.id}"
        }
        val treeChange = appendParameterTreeGroupChange(
            input, instance, ModifierParameterGroups.EYES, source.folderName,
            eyeParameterIds + smileIds + declared.map { it.id } + emotionIds,
            additions.mapTo(hashSetOf()) { it.id },
        )
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = updates), deformers = ModifierObjectChanges(
                updated = carrierUpdates),
            parameterTree = treeChange,
            parameterLinks = desiredLinks.takeIf { it != links }?.let { ModifierFieldChange(links, it) })
    }

    private fun shapesMatch(expected: List<BlendBinding<MeshShape>>, actual: List<BlendBinding<MeshShape>>): Boolean =
        expected.size == actual.size && expected.zip(actual).all { (a, b) ->
            a.parameter == b.parameter && a.keys == b.keys && a.neutralIndex == b.neutralIndex &&
                a.limits == b.limits && a.shapes.size == b.shapes.size && a.shapes.zip(b.shapes).all { (sa, sb) ->
                (sa == null && sb == null) || (sa != null && sb != null &&
                    sa.deltas.size == sb.deltas.size &&
                    (0 until sa.deltas.size).all { kotlin.math.abs(sa.deltas[it] - sb.deltas[it]) <= 1e-3f } &&
                    kotlin.math.abs(sa.drawOrder - sb.drawOrder) <= 1e-3f &&
                    kotlin.math.abs(sa.opacity - sb.opacity) <= 1e-3f &&
                    sa.multiply == sb.multiply && sa.screen == sb.screen)
            }
        }

    private fun neutralized(shapes: List<BlendBinding<MeshShape>>, mesh: Mesh,
                            parameters: List<Parameter>): List<BlendBinding<MeshShape>> =
        EyeModifierSupport.neutralized(shapes, mesh, parameters)

    private fun independentGaze(warp: Deformer.Warp, side: String, tuning: Map<String, JsonElement>): ModifierObjectUpdate<Deformer> {
        val x = tuning["gazeX"]?.jsonPrimitive?.float ?: 10f
        val y = tuning["gazeY"]?.jsonPrimitive?.float ?: 8.5f
        require(x in 0f..30f && y in 0f..30f)
        fun points(gazeX: Float, gazeY: Float) = Floats.wrap(FloatArray(18) { index ->
            val vertex = index / 2
            if (index % 2 == 0) vertex % 3 / 2f + gazeX * x / 100f
            else vertex / 3 / 2f - gazeY * y / 100f
        })
        val lattice = warp.lattice
        val keys = floatArrayOf(-1f, 0f, 1f)
        require(side == "L" || side == "R")
        require(warp.rows == 2 && warp.columns == 2 && warp.bilinear && warp.shapes.isEmpty() &&
            lattice != null && lattice.axes == listOf(KeyAxis("ParamEyeBallX", Floats.wrap(keys)), KeyAxis("ParamEyeBallY", Floats.wrap(keys))) &&
            lattice.cells.size == 9 && lattice.cells.all { cell ->
                val coordinate = cell.coordinate.shared()
                coordinate.size == 2 && coordinate.all { it in keys.indices } &&
                    cell.form.points == points(keys[coordinate[0]], keys[coordinate[1]])
            }) { "Lid gaze v2 requires the fitted iris gaze lattice: ${warp.id}" }
        val shapes = listOf("X", "Y").map { axis ->
            BlendBinding("ParamEyeBall$side$axis", Floats.wrap(keys), 1, keys.map { value ->
                if (value == 0f) null else LatticeShape(points(if (axis == "X") value else 0f, if (axis == "Y") value else 0f),
                    1f, Rgb.White, Rgb.Black)
            })
        }
        return ModifierObjectUpdate(warp, warp.copy(shapes = shapes))
    }

    companion object {
        const val TYPE = "eye.gaze-lid"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6579652e67617a652d6c6964.v2/gaze"
        val WRITES = setOf("mesh", "deformer", "parameter", "hierarchy", "relations")
        private val coupled = setOf("eye.aftershock", "brow.lid-coupling", "mouth.cheek-lid")
        val optionalUpstream = coupled + setOf(TYPE, "eye.wide", "eye.smile", "eye.emotion")
        private val openIds = EyeModifierSupport.openIds
        private val smileIds = listOf("ParamEyeLSmile", "ParamEyeRSmile")
        private val emotionIds = listOf("ParamEyeLForm", "ParamEyeRForm", "ParamEyeLSquint", "ParamEyeRSquint")
        private val eyeParameterIds = openIds.toList() + listOf("ParamEyeBallX", "ParamEyeBallY", "ParamEyeBallForm")

        fun context(source: ModifierAlgorithmContext, carriers: Map<String, String>, shapeName: String) =
            ModifierAlgorithmContext(buildJsonObject {
                put("schema", "eye-gaze-lid/1")
                put("source", source.values)
                put("shapeName", shapeName)
                put("carriers", JsonObject(carriers.mapValues { JsonPrimitive(it.value) }))
            }, source.resources)

        fun parameters(names: Map<String, String>) = listOf("LX", "LY", "RX", "RY").map {
            val id = "ParamEyeBall$it"
            Parameter(id, names.getValue(id), -1f, 1f, 0f)
        }

        private fun sourceContext(context: ModifierAlgorithmContext): ModifierAlgorithmContext {
            require(context.values.keys == setOf("schema", "source", "carriers", "shapeName") &&
                context.values.getValue("schema").jsonPrimitive.content == "eye-gaze-lid/1") { "Unsupported lid gaze input schema" }
            return ModifierAlgorithmContext(context.values.getValue("source").jsonObject, context.resources)
        }

        private fun fits(
            captured: EyeSmileInputs.Companion.Decoded,
            landmarks: MetaRigLandmarks?,
            alignment: EyeFittedInputs.Alignment?,
            checkpoint: () -> Unit,
        ): Map<Side, EyeFit> = EyeModifierSupport.fits(captured, landmarks, alignment, checkpoint)

        private fun knob(values: Map<String, JsonElement>, id: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            EyeModifierSupport.knob(values, id, default, range)
    }
}
