package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Computes shared and per-eye gaze from captured lid artwork and the fitted iris carriers. */
class EyeGazeLidAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = EyeSmileInputs.decode(sourceContext(input.context), checkpoint)
        val source = captured.measurements
        val scaffold = instance.config.getValue("scaffold")
        val targets = instance.targets.toSet()
        require(source.targets.keys.all { ModifierTarget("mesh", it) in targets })
        require(input.providers("rig.scaffold").any {
            it.instanceId == scaffold.jsonPrimitive.content && it.version == 2 && it.targets.containsAll(targets)
        }) { "Lid gaze v2 requires a version 2 source scaffold" }
        val fitted = requireNotNull(input.providers("eye/fitted").singleOrNull {
            it.instanceId == instance.config.getValue("base").jsonPrimitive.content && it.targets.containsAll(targets)
        }) { "Missing fitted eye provider" }
        require(fitted.version in 1..4) { "Lid gaze v2 requires fitted eyes v1..v4" }
        val preceding = input.upstream.filter { it.config["scaffold"] == scaffold && it.targets.any(targets::contains) }
        require(preceding.none { it.capability == TYPE }) {
            "Lid gaze v2 cannot replace an earlier gaze binding on the same mesh"
        }
        val hasPrecedingCoupled = preceding.any { it.capability in coupled }

        val fits = fits(captured, checkpoint)
        if (fits.isEmpty() || captured.art.layers.none { it.tag == "EYELASH" }) return ModifierModelChanges()
        val values = fitted.config["values"]?.jsonObject.orEmpty()
        val follow = knob(instance.config["values"]?.jsonObject.orEmpty(), "follow", 100f, 0f..200f)
        val options = EyeOptions(gaze = true, gazeFollow = follow)
        val artwork = EyeArtworkFitting.fit(captured.art, source.artworkStamps, fits, source.corrections) { x, y ->
            source.alignment?.point(x, y) ?: (x to y)
        }
        val motions = HashMap<EyeOptions, FittedEyeMotion>()
        fun motion(options: EyeOptions) = motions.getOrPut(options) {
            FittedEyeMotion(fits.mapValues { (side, fit) ->
                EyeRig(fit.copy(artwork = artwork[side]), knob(values, "lowerShare", 5f, 0f..50f),
                    knob(values, "roundness", 100f, 40f..160f), knob(values, "lashSquash", 60f, 20f..100f),
                    options.smileArc, options.smilePush, options.wideLift)
            }, options)
        }

        val declared = parameters(source.parameterNames)
        val declaredIds = declared.mapTo(hashSetOf()) { it.id }
        val live = input.parameters
        val lids = instance.targets.mapNotNull { target ->
            checkpoint()
            val material = source.targets[target.id] ?: return@mapNotNull null
            val layer = captured.art.layerForTarget(target.id)
            val lid = EyeModules.meshOf(layer.tag, layer.role) ?: return@mapNotNull null
            val frame = material.frame.let { Bounds(it.left, it.top, it.right, it.bottom) }
            val side = Side.valueOf(layer.side)
            val mesh = requireNotNull(input.mesh(target.id)) { "Missing fitted lid: ${target.id}" }
            val branch = input.parentsOfMesh(target.id)
            val loweredCarrier = mesh.parent != material.parent
            require(!loweredCarrier || (mesh.parent != null && (material.parent == null || branch.any { it.id == material.parent }))) {
                "Lid gaze v2 cannot migrate a fitted lid carrier: ${target.id}"
            }
            val rigPositions = IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, material.parent, branch, checkpoint)
            val wide = preceding.lastOrNull { it.capability == "eye.wide" && target in it.targets }
            val smile = preceding.lastOrNull { it.capability == "eye.smile" && target in it.targets }
            val wideValues = wide?.config?.get("values")?.jsonObject.orEmpty()
            val smileValues = smile?.config?.get("values")?.jsonObject.orEmpty()
            val emotion = preceding.lastOrNull { it.capability == "eye.emotion" && target in it.targets }
            val emotionValues = emotion?.config?.get("values")?.jsonObject.orEmpty()
            val lidOptions = options.copy(
                emotion = emotion != null, emotionStrength = knob(emotionValues, "strength", 100f, 0f..200f),
                wide = wide != null, wideLift = knob(wideValues, "lift", 10f, 0f..80f),
                smile = smile != null, smileArc = .12f * knob(smileValues, "arch", 100f, 0f..200f),
                smilePush = knob(smileValues, "push", 50f, 0f..100f),
            )
            val motion = motion(lidOptions)
            fun shapes(options: EyeOptions): List<BlendBinding<MeshShape>> = if (side == Side.NONE) {
                val owner = List(rigPositions.size / 2) { i ->
                    motion.sideAt(layer.id, rigPositions[i * 2], rigPositions[i * 2 + 1])
                }
                motion.rigs.flatMap { (eyeSide, eye) ->
                    EyeModules.lidShapes(lid, eyeSide, rigPositions, frame, eye, options, layer.id).map { shape ->
                        shape.copy(shapes = shape.shapes.map { form -> form?.let {
                            meshShape(FloatArray(it.deltas.size) { i -> if (owner[i / 2] == eyeSide) it.deltas[i] else 0f })
                        } })
                    }
                }
            } else motion.rigs[side]?.let { EyeModules.lidShapes(lid, side, rigPositions, frame, it, options, layer.id) }.orEmpty()
            val gaze = shapes(lidOptions)
            if (gaze.isEmpty()) return@mapNotNull null
            if (!loweredCarrier) {
                val expected = if (side == Side.NONE) EyeModules.pairedLidGrid(lid, layer.id, rigPositions, frame, motion)
                else EyeModules.lidGrid(lid, side, rigPositions, frame, motion.rigs.getValue(side), motion.options, layer.id)
                require(mesh.offsets == expected || (expected != null &&
                    expected.axes.all { axis -> mesh.offsets?.axes?.any { it.parameter == axis.parameter } == true })) {
                    "Lid gaze v2 cannot migrate edited or lowered lid geometry: ${target.id}"
                }
            }
            val previousShapes = neutralized(shapes(lidOptions.copy(gaze = false)), mesh, live)
            if (!loweredCarrier && !hasPrecedingCoupled) {
                require(shapesMatch(previousShapes, mesh.shapes)) {
                    "Lid gaze v2 cannot migrate edited or lowered lid shapes: ${target.id}"
                }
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
                    val corners = mapping.localToWorld(floatArrayOf(0f, 0f, 1f, 1f))
                    val carrierW = kotlin.math.abs(corners[2] - corners[0]).coerceAtLeast(1e-4f)
                    val carrierH = kotlin.math.abs(corners[3] - corners[1]).coerceAtLeast(1e-4f)
                    val refW = if (material.parent == null) 1f else frame.width
                    val refH = if (material.parent == null) 1f else frame.height
                    val sx = refW / carrierW
                    val sy = refH / carrierH
                    gazeAdded.map { binding ->
                        binding.copy(shapes = binding.shapes.map { form ->
                            form?.let {
                                MeshShape(Floats.wrap(FloatArray(it.deltas.size) { k ->
                                    it.deltas[k] * (if (k % 2 == 0) sx else sy)
                                }), it.drawOrder, it.opacity, it.multiply, it.screen)
                            }
                        })
                    }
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
        val carrierRefs = carriers.keys.mapNotNull(input::deformer)
        val byId = carrierUpdates.associateBy { it.before.id }
        val branches = lids.flatMap { (mesh, _) -> input.parentsOfMesh(mesh.id) }
        val contextDeformers = (carrierRefs + branches).distinctBy { it.id }
        val allParams = live.filterNot { it.id in declaredIds } + declared
        val model = RigIR(input.canvas, allParams,
            deformers = contextDeformers.map { byId[it.id]?.after ?: it })
        val used = (lids.flatMap { (_, m) -> m.shapes.map { it.parameter } } +
            model.deformers.flatMap { deformer -> when (deformer) {
                is Deformer.Warp -> deformer.shapes.map { it.parameter }
                is Deformer.Rotation -> deformer.shapes.map { it.parameter }
            } }).toSet()
        val witnesses = allParams.filter { !it.blend && it.id !in declaredIds && it.id in used }.map { parameter ->
            val keys = listOf(parameter.min, parameter.default, parameter.max).distinct().sorted().toFloatArray()
            Mesh(
                id = "__gaze_axis_witness__:${parameter.id}",
                name = parameter.id,
                parent = null,
                geometry = MeshGeometry(Floats.values(0f, 0f), Floats.values(0f, 0f), Ints.values()),
                offsets = KeyGrid(
                    listOf(KeyAxis(parameter.id, Floats.wrap(keys))),
                    keys.indices.map { KeyCell(Ints.values(it), MeshOffsets(Floats.values(0f, 0f))) },
                ),
            )
        }
        val localizedName = input.context.values.getValue("shapeName").jsonPrimitive.content
        val lowered = BlendShapeLowering({ _, name -> localizedName.replace("{meshName}", name) }, checkpoint)
            .lawful(model.copy(meshes = lids.map { it.second } + witnesses))
        val newCarriers = lowered.deformers.drop(contextDeformers.size)
        val remap = ModelIdRemap(deformers = newCarriers.associate { carrier ->
            carrier.id to ScaffoldBinding.deformerId(instance, "", carrier.id, shared = true)
        })
        val updates = lids.zip(lowered.meshes.take(lids.size)).map { (lid, mesh) ->
            val before = lid.first
            val after = remap.drawable(mesh)
            ModifierObjectUpdate(before, before.copy(parent = after.parent, geometry = after.geometry,
                offsets = after.offsets, channels = after.channels, shapes = after.shapes))
        }
        val additions = lowered.parameters.filter { parameter ->
            if (parameter.id !in declaredIds) return@filter false
            val existing = input.parameter(parameter.id)
            require(existing == null || existing.copy(name = parameter.name) == parameter) {
                "Incompatible lid gaze parameter: ${parameter.id}"
            }
            existing == null
        }
        val tree = input.parameterTree
        val folder = ParameterNode.Group(ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.EYES),
            source.folderName, true,
            (eyeParameterIds + smileIds + declared.map { it.id } + emotionIds).map { ParameterNode.Param(it) })
        val updatedTree = BindingMerge.appendTree(RigIR(input.canvas, live, parameterTree = tree), listOf(folder), additions.mapTo(hashSetOf()) { it.id },
            instance.outputAliases.keys.any { it.startsWith("parameter-folder:") })
        return ModifierModelChanges(parameters = ModifierObjectChanges(added = additions),
            meshes = ModifierObjectChanges(updated = updates), deformers = ModifierObjectChanges(
                added = newCarriers.map { remap.deformer(it) }, updated = carrierUpdates),
            parameterTree = updatedTree.takeIf { it != tree }?.let { ModifierFieldChange(tree, it) },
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
                            parameters: List<Parameter>): List<BlendBinding<MeshShape>> {
        val rest = { id: String -> if (id in openIds) 1f else 0f }
        val defaults = parameters.associate { it.id to it.default }
        val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, { defaults[it] ?: 0f })
        val opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, rest)
        val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
        val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
        return shapes.map { binding -> binding.copy(shapes = binding.shapes.map { form ->
            form?.let { MeshShape(it.deltas, order, opacity, multiply, screen) }
        }) }
    }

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
        private val openIds = setOf("ParamEyeLOpen", "ParamEyeROpen")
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

        private fun fits(captured: EyeSmileInputs.Companion.Decoded, checkpoint: () -> Unit): Map<Side, EyeFit> {
            val source = captured.measurements
            return EyeFitting.fit(captured.art, source.faceCenterX) { x, y ->
                source.alignment?.point(x, y) ?: (x to y)
            }.fits.mapValues { (side, fit) ->
                checkpoint()
                fit.moved(source.moves[side.name].orEmpty())
            }
        }

        private fun knob(values: Map<String, JsonElement>, id: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            (values[id]?.jsonPrimitive?.float ?: default).also { require(it in range) { "Invalid eye value: $id" } } / 100f
    }
}
