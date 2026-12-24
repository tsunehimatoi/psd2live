package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

/** Rebuilds the cheek-driven lid shapes from fitted eye artwork and lowers them against the live mouth axis. */
class MouthCheekLidAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val targets = instance.targets.toSet()
        val scaffold = instance.config.getValue("scaffold")
        fun provider(type: String, id: JsonElement) = requireNotNull(input.providers(type).singleOrNull {
            it.instanceId == id.jsonPrimitive.content && it.targets.containsAll(targets) &&
                (type == "rig.scaffold" || it.config["scaffold"] == scaffold)
        }) { "Missing cheek and lid provider: $type" }
        require(provider("rig.scaffold", scaffold).version == 2) { "Cheek and lid v2 requires a shared v2 scaffold" }
        val mouth = provider("mouth/fitted", instance.config.getValue("base"))
        require(mouth.version in 1..2) { "Cheek and lid v2 requires fitted mouths v1 or v2" }
        val eye = provider("eye/fitted", instance.config.getValue("dependencies").jsonObject.getValue("eye/fitted"))
        require(eye.version in 1..2) { "Cheek and lid v2 requires fitted eyes v1 or v2" }
        val preceding = input.upstream.filter { it.config["scaffold"] == scaffold && it.targets.any(targets::contains) }
        require(preceding.none { it.capability in unsupported }) {
            "Cheek and lid v2 requires lids without preceding depth turn or ordinary lid coupling. Use v1 for those stacks."
        }

        val context = input.context
        require(context.values.keys == setOf("schema", "source", "carriers") &&
            context.values.getValue("schema").jsonPrimitive.content == "mouth-cheek-lid/1")
        val captured = EyeSmileInputs.decode(ModifierAlgorithmContext(context.values.getValue("source").jsonObject, context.resources), checkpoint)
        val materials = captured.measurements
        val carrierNames = context.values.getValue("carriers").jsonObject
        require(carrierNames.keys == targets.mapTo(hashSetOf()) { it.id } && materials.targets.keys.all { it in carrierNames })
        val align = { x: Float, y: Float -> materials.alignment?.point(x, y) ?: (x to y) }
        val fits = EyeFitting.fit(captured.art, materials.faceCenterX, align).fits.mapValues { (side, fit) ->
            checkpoint()
            fit.moved(materials.moves[side.name].orEmpty())
        }
        // Eye whites already follow the fitted lid boundary; a separate eyelash layer is optional.
        // Require an actual supported target on a fitted eye, not an unrelated named layer.
        val fittedTargets = materials.targets.keys.filterTo(hashSetOf()) { id ->
            val layer = captured.art.layerForTarget(id)
            EyeModules.meshOf(layer.tag, layer.role) != null &&
                (layer.side == Side.NONE.name && fits.isNotEmpty() || fits.keys.any { it.name == layer.side })
        }
        require(fittedTargets.isNotEmpty()) {
            "Cheek and lid v2 requires a supported target with readable fitted eye artwork"
        }
        val artwork = EyeArtworkFitting.fit(captured.art, materials.artworkStamps, fits, materials.corrections, align)
        val lower = knob(eye.config, "lowerShare", 5f, 0f..50f)
        val roundness = knob(eye.config, "roundness", 100f, 40f..160f)
        val squash = knob(eye.config, "lashSquash", 60f, 20f..100f)
        val cheek = knob(instance.config, "strength", 100f, 0f..200f)
        val motions = HashMap<EyeOptions, FittedEyeMotion>()
        val parameters = input.parameters
        val mouthForm = requireNotNull(input.parameter(MOUTH_FORM))
        require(!mouthForm.blend && mouthForm.min == -1f && mouthForm.max == 1f && mouthForm.default == 0f)
        // Lowering needs a live grid using MouthForm to keep it an ordinary parameter.
        val mouthMesh = mouth.targets.asSequence().mapNotNull { input.mesh(it.id) }
            .firstOrNull { mesh -> mesh.id !in materials.targets && mesh.offsets?.axes.orEmpty().any { it.parameter == MOUTH_FORM } }
        requireNotNull(mouthMesh) { "Cheek and lid v2 requires a live fitted mouth form grid" }
        val defaults = parameters.associate { it.id to it.default }
        val atDefault: (String) -> Float = { id -> defaults[id] ?: 0f }
        val carriers = LinkedHashMap<String, Deformer>()
        val updates = instance.targets.mapNotNull { target ->
            checkpoint()
            if (target.id !in fittedTargets) return@mapNotNull null
            val material = materials.targets.getValue(target.id)
            val layer = captured.art.layerForTarget(target.id)
            val lid = EyeModules.meshOf(layer.tag, layer.role) ?: return@mapNotNull null
            val side = Side.valueOf(layer.side)
            if (side != Side.NONE && side !in fits) return@mapNotNull null
            val raw = captured.topology.getValue(material.layer)
            val positions = raw.rigPositions
            val frame = material.frame.run { Bounds(left, top, right, bottom) }
            val wide = preceding.lastOrNull { it.capability == "eye.wide" && target in it.targets }
            val smile = preceding.lastOrNull { it.capability == "eye.smile" && target in it.targets }
            val options = EyeOptions(cheekPush = true, cheekStrength = cheek,
                wide = wide != null, wideLift = knob(wide?.config, "lift", 10f, 0f..80f),
                smile = smile != null, smileArc = .12f * knob(smile?.config, "arch", 100f, 0f..200f),
                smilePush = knob(smile?.config, "push", 50f, 0f..100f))
            val motion = motions.getOrPut(options) {
                FittedEyeMotion(fits.mapValues { (owner, fit) ->
                    EyeRig(fit.copy(artwork = artwork[owner]), lower, roundness, squash, options.smileArc, options.smilePush, options.wideLift)
                }, options)
            }
            val vertexOwners = if (side == Side.NONE) List(positions.size / 2) { i ->
                motion.sideAt(layer.id, positions[i * 2], positions[i * 2 + 1])
            } else emptyList()
            val shapes = motion.rigs.filterKeys { side == Side.NONE || side == it }.flatMap { (owner, rig) ->
                val local = EyeModules.lidShapes(lid, owner, positions, frame, rig, options, layer.id)
                if (side != Side.NONE) local else local.map { shape -> shape.copy(shapes = shape.shapes.map { form ->
                    form?.let { meshShape(FloatArray(positions.size) { i -> if (vertexOwners[i / 2] == owner) it.deltas[i] else 0f }) }
                }) }
            }
            val mesh = requireNotNull(input.mesh(target.id))
            val points = Floats.wrap(FloatArray(positions.size) { i ->
                val point = positions[i]
                if (material.parent == null) point
                else if (i % 2 == 0) (point - frame.left) / frame.width.coerceAtLeast(1e-4f)
                else (point - frame.top) / frame.height.coerceAtLeast(1e-4f)
            })
            val geometry = requireNotNull(mesh.geometry)
            require(geometry.positions.size == positions.size && geometry.uvs == Floats.wrap(raw.atlasUvs) &&
                geometry.indices == Ints.wrap(raw.triangles)) { "Cheek and lid v2 requires the captured lid topology: ${target.id}" }
            require(mesh.shapes.none { it.parameter == MOUTH_FORM } &&
                mesh.offsets?.axes.orEmpty().none { it.parameter == MOUTH_FORM }) {
                "Cheek and lid v2 requires no existing mouth form cheek-lid tracks: ${target.id}"
            }
            val carrier = carrierNames.getValue(target.id).jsonObject
            val nativeId = carrier.getValue("id").jsonPrimitive.content
            val name = carrier.getValue("name").jsonPrimitive.content
            val branch = input.parentsOfMesh(target.id).mapTo(hashSetOf()) { it.id }
            // Shared gaze is keyed on the iris carriers, which need not be ancestors
            // of this lid. Retain those ordinary axes as read-only lowering context.
            val contextDeformers = input.deformers.map { deformer ->
                if (deformer.id in branch) deformer else when (deformer) {
                    is Deformer.Warp -> deformer.copy(shapes = emptyList())
                    is Deformer.Rotation -> deformer.copy(shapes = emptyList())
                }
            }
            val model = RigIR(input.canvas, parameters,
                meshes = listOf(mesh.copy(id = nativeId), mouthMesh.copy(shapes = emptyList())),
                deformers = contextDeformers)
            val drawable = model.meshes.first()
            val mapping = requireNotNull(meshSpaceMapping(model, emptyMap(), drawable.id))
            val world = mapping.localToWorld(requireNotNull(mesh.geometry).positions.shared())
            // Compare both frames through the same live ancestors. A scaffold's neutral
            // deformation is not an edit to the captured lid geometry.
            val reference = RigIR(input.canvas, parameters, deformers = contextDeformers,
                meshes = listOf(mesh.copy(parent = material.parent,
                    geometry = mesh.geometry!!.copy(positions = points))))
            val referenceMapping = requireNotNull(meshSpaceMapping(reference, emptyMap(), reference.meshes.single().id))
            val expectedWorld = referenceMapping.localToWorld(points.shared())
            require((world.indices step 2).all { i ->
                kotlin.math.abs(world[i] - expectedWorld[i]) <= .5f && kotlin.math.abs(world[i + 1] - expectedWorld[i + 1]) <= .5f
            }) { "Cheek and lid v2 cannot migrate an edited neutral lid frame: ${target.id}" }
            val opacity = drawable.channels.scalarAt(Channel.OPACITY, drawable.opacity, atDefault)
            val order = drawable.channels.scalarAt(Channel.DRAW_ORDER, drawable.drawOrder, atDefault)
            val multiply = drawable.channels.colorAt(Channel.MULTIPLY_COLOR, drawable.multiply, atDefault)
            val screen = drawable.channels.colorAt(Channel.SCREEN_COLOR, drawable.screen, atDefault)
            val loweredCarrier = mesh.parent != material.parent
            val scaledShapes = if (!loweredCarrier) shapes else {
                val corners = mapping.localToWorld(floatArrayOf(0f, 0f, 1f, 1f))
                val carrierW = kotlin.math.abs(corners[2] - corners[0]).coerceAtLeast(1e-4f)
                val carrierH = kotlin.math.abs(corners[3] - corners[1]).coerceAtLeast(1e-4f)
                val refW = if (material.parent == null) 1f else frame.width
                val refH = if (material.parent == null) 1f else frame.height
                val sx = refW / carrierW
                val sy = refH / carrierH
                shapes.map { binding ->
                    binding.copy(shapes = binding.shapes.map { form ->
                        form?.let {
                            MeshShape(Floats.wrap(FloatArray(it.deltas.size) { k ->
                                it.deltas[k] * (if (k % 2 == 0) sx else sy)
                            }), it.drawOrder, it.opacity, it.multiply, it.screen)
                        }
                    })
                }
            }
            val newShapes = scaledShapes.map { shape -> shape.copy(shapes = shape.shapes.map { form ->
                form?.let { MeshShape(it.deltas, order, opacity, multiply, screen) }
            }) }
            // This is a local lowering pass. Ordinary axes may be keyed on meshes outside
            // the lid's branch (for example shared gaze on the iris), so retain their kinds.
            val used = ((drawable.shapes + newShapes).map { it.parameter } +
                model.deformers.flatMap { deformer -> when (deformer) {
                    is Deformer.Warp -> deformer.shapes.map { it.parameter }
                    is Deformer.Rotation -> deformer.shapes.map { it.parameter }
                } }).toSet()
            val witnesses = parameters.filter { !it.blend && it.id in used }.map { parameter ->
                val keys = listOf(parameter.min, parameter.default, parameter.max).distinct().sorted().toFloatArray()
                drawable.copy(id = "$nativeId:axis:${parameter.id}",
                    parent = null, shapes = emptyList(), channels = emptyMap(),
                    offsets = KeyGrid(
                        listOf(KeyAxis(parameter.id, Floats.wrap(keys))),
                        keys.indices.map { KeyCell(Ints.values(it), meshOffsets(FloatArray(geometry.positions.size))) }))
            }
            val lowered = BlendShapeLowering({ _, _ -> name }, checkpoint).lawful(model.copy(
                meshes = listOf(drawable.copy(shapes = drawable.shapes + newShapes)) + model.meshes.drop(1) + witnesses))
            require(lowered.parameters == model.parameters && lowered.deformers.take(model.deformers.size) == model.deformers) {
                "Cheek and lid v2 cannot change existing parameter kinds or parent deformers: " +
                    "parameters=${lowered.parameters.filter { it !in model.parameters }.map { it.id }}, " +
                    "deformers=${lowered.deformers.take(model.deformers.size).filter { it !in model.deformers }.map { it.id }}"
            }
            val added = lowered.deformers.drop(model.deformers.size)
            val remap = ModelIdRemap(deformers = added.associate {
                it.id to ScaffoldBinding.deformerId(instance, target.id, it.id, shared = true)
            })
            for (item in added) {
                val converted = remap.deformer(item)
                val existing = carriers.putIfAbsent(converted.id, converted)
                require(existing == null || existing == converted) { "Incompatible shared lid carrier: ${converted.id}" }
            }
            val result = remap.drawable(lowered.meshes.first())
            val next = mesh.copy(parent = result.parent, geometry = result.geometry,
                offsets = result.offsets, channels = result.channels, shapes = result.shapes)
            ModifierObjectUpdate(mesh, next).takeIf { mesh != next }
        }
        return ModifierModelChanges(meshes = ModifierObjectChanges(updated = updates), deformers = ModifierObjectChanges(added = carriers.values.toList()))
    }

    companion object {
        const val TYPE = "mouth.cheek-lid"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6d6f7574682e636865656b2d6c6964.v2/coupling"
        val WRITES = setOf("mesh", "deformer")
        private const val MOUTH_FORM = "ParamMouthForm"
        private val unsupported = setOf(TYPE)
        val optionalUpstream = setOf(TYPE, "face/fitted", "face.depth-turn", "eye.gaze-lid", "brow.lid-coupling", "eye.smile", "eye.wide")

        fun context(source: ModifierAlgorithmContext, carriers: Map<String, Pair<String, String>>) =
            ModifierAlgorithmContext(buildJsonObject {
                put("schema", "mouth-cheek-lid/1")
                put("source", source.values)
                put("carriers", JsonObject(carriers.mapValues { (_, carrier) -> buildJsonObject {
                    put("id", carrier.first)
                    put("name", carrier.second)
                } }))
            }, source.resources)

        private fun knob(config: JsonObject?, name: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            (config?.get("values")?.jsonObject?.get(name)?.jsonPrimitive?.float ?: default).also { require(it in range) } / 100f
    }
}
