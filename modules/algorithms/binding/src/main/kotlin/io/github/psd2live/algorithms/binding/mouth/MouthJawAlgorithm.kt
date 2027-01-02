/** Modifier plugin adding local lower-face jaw drop driven by mouth openness. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Adds the fitted mouth's local lower-face drop on the existing openness axis. */
class MouthJawAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        val context = input.context
        require(instance.version == VERSION && context.values.getValue("schema").jsonPrimitive.content == "mouth-jaw/1")
        val scaffold = input.requireScaffoldV2(instance.config.getValue("scaffold").jsonPrimitive.content, instance.targets) {
            "Mouth jaw v2 requires a shared v2 scaffold"
        }
        require(input.hasCompatibleProvider("mouth/fitted", instance.config.getValue("base").jsonPrimitive.content, instance.targets, 1..2)) {
            "Mouth jaw v2 requires a compatible fitted mouth"
        }
        for ((type, id) in context.values.getValue("providers").jsonObject) {
            require(type in optionalUpstream && input.providers(type).any { it.instanceId == id.jsonPrimitive.content }) {
                "Missing source provider for mouth jaw v2: $type"
            }
        }
        val structure = scaffold.toInstance()
        val targets = context.values.getValue("targets").jsonObject
        val raw = ScaffoldMeshContext.decodeRawMeshes(context.resources.getValue("source_meshes"), checkpoint)
        val (capturedOriginX, capturedOriginY, capturedAxisX, capturedAxisY, capturedWidth) =
            context.values.getValue("fit").jsonArray.map { it.jsonPrimitive.float }
        val capturedOpening = context.values.getValue("fit").jsonArray[5].jsonPrimitive.float
        val landmarks = BindingLandmarks.of(input)
        val (originX, originY, axisX, axisY, width, opening) = BindingLandmarks.resolveMouthJawFit(
            capturedOriginX, capturedOriginY, capturedAxisX, capturedAxisY, capturedWidth, capturedOpening,
            landmarks = landmarks,
        )
        val chin = context.values.getValue("chin").jsonPrimitive.float
        val reach = context.values.getValue("reach").jsonPrimitive.float
        val share = instance.config["values"]?.jsonObject?.get("share")?.jsonPrimitive?.float ?: 15f
        require(share in 5f..30f)
        val open = requireNotNull(input.parameter("ParamMouthOpenY"))
        require(!open.blend && open.default == 0f)
        val parameters = input.parameters
        val defaults = parameters.associate { it.id to it.default }
        val carriers = ArrayList<Deformer>()
        val updates = targets.map { (id, data) ->
            checkpoint()
            require(ModifierTarget("mesh", id) in instance.targets)
            val target = data.jsonObject
            val source = raw.getValue(id)
            val mesh = requireNotNull(input.mesh(id))
            val geometry = requireNotNull(mesh.geometry)
            val (left, top, right, bottom) = target.getValue("frame").jsonArray.map { it.jsonPrimitive.float }
            val frame = Bounds(left, top, right, bottom)
            val invW = 1f / (right - left).coerceAtLeast(1e-4f)
            val invH = 1f / (bottom - top).coerceAtLeast(1e-4f)
            val nose = target.getValue("nose").jsonPrimitive.boolean
            val canonicalParent = target.getValue("parent").jsonPrimitive.contentOrNull
            val parent = canonicalParent?.let { ScaffoldBinding.deformerId(structure, id, it) }
            val directParent = BindingWrap.isDirectParent(mesh.parent, parent)
            val rawPositions0 = mouthLayerPositions(source.rigPositions, frame, canonicalParent, checkpoint)
            val rawGeometry0 = MeshGeometry(Floats.wrap(rawPositions0), Floats.wrap(source.atlasUvs), Ints.wrap(source.triangles))
            val points = when {
                directParent && geometry == rawGeometry0 -> source.rigPositions
                BindingWrap.hasAncestor(input, mesh.parent, parent) && geometry.uvs == Floats.wrap(source.atlasUvs) ->
                    IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, parent, checkpoint = checkpoint)
                else -> mouthSourcePoints(source, geometry, checkpoint)
            }
            val positions = if (points === source.rigPositions) rawPositions0
                else mouthLayerPositions(points, frame, canonicalParent, checkpoint)
            val rawGeometry = if (points === source.rigPositions) rawGeometry0
                else MeshGeometry(Floats.wrap(positions), Floats.wrap(source.atlasUvs), Ints.wrap(source.triangles))
            val preserved = !directParent || geometry != rawGeometry
            require(mesh.shapes.none { it.parameter == open.id }) { "Mouth jaw v2 requires an unedited openness track: $id" }
            val rest: (String) -> Float = { defaults[it] ?: 0f }
            val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, rest)
            val opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, rest)
            val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, rest)
            val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, rest)
            fun pose(amount: Float, strength: Float = share): MeshShape {
                val drop = strength / 100f * opening
                val deltas = FloatArray(points.size)
                for (i in points.indices step 2) {
                    if (i % 1024 == 0) checkpoint()
                    val x = (points[i] - originX) / width
                    val y = (points[i + 1] - originY) / width
                    val u = x * axisX + y * axisY
                    val v = x * -axisY + y * axisX
                    val t = ((v - .02f) / (chin - .02f).coerceAtLeast(.05f)).coerceIn(0f, 1f)
                    val weight = t * t * (3f - 2f * t)
                    val du = if (nose) 0f else -(u - .5f) * .25f * amount * drop * weight
                    val dv = if (nose) amount * drop * .08f else amount * drop * weight
                    deltas[i] = (du * axisX + dv * -axisY) * width * invW
                    deltas[i + 1] = (du * axisY + dv * axisX) * width * invH
                }
                return MeshShape(Floats.wrap(deltas), order, opacity, multiply, screen)
            }
            val keys = if (reach > 1.001f) floatArrayOf(0f, 1f, reach) else floatArrayOf(0f, 1f)
            val neutralDeltas = meshGridDefaultDeltas(mesh, rest) ?: FloatArray(points.size)
            val jaw = BlendBinding(open.id, Floats.wrap(keys), 0, keys.map { amount ->
                if (amount == 0f) null else pose(amount).let { form ->
                    form.copy(deltas = Floats.wrap(FloatArray(points.size) { i -> neutralDeltas[i] + form.deltas[i] }))
                }
            })
            val projectedJaw = if (!preserved) emptyList() else {
                val rawJaw = BlendBinding(open.id, Floats.wrap(keys), 0,
                    keys.map { amount -> if (amount == 0f) null else pose(amount) })
                mouthProjectShapes(input, parameters, mesh, parent, parent, points, positions, frame, null,
                    listOf(rawJaw), checkpoint)
            }
            // Keep the complete upstream grid, including coupled cells and interpolated defaults.
            // Shapes describe absolute forms; lowering subtracts the authored neutral above exactly once.
            val zero = MeshOffsets(Floats.wrap(FloatArray(points.size)))
            val witness = mesh.copy(id = "$id:openness", parent = null, channels = emptyMap(), shapes = emptyList(),
                offsets = KeyGrid(listOf(KeyAxis(open.id, Floats.wrap(keys))),
                    keys.indices.map { KeyCell(Ints.wrap(intArrayOf(it)), zero) }))
            val capture = context.values.getValue("providers").jsonObject.containsKey("mouth.capture")
            val shapes = if (!capture || share == 15f) mesh.shapes else mesh.shapes.map { binding ->
                if (binding.parameter != "ParamJawOpen") binding else {
                    val old = pose(1.2f, 15f).deltas
                    val changed = pose(1.2f).deltas
                    binding.copy(shapes = binding.shapes.mapIndexed { index, form -> form?.let {
                        val amount = binding.keys[index]
                        it.copy(deltas = Floats.wrap(FloatArray(points.size) { i ->
                            it.deltas[i] + (changed[i] - old[i]) * amount
                        }))
                    } })
                }
            }
            val parents = input.parentsOfMesh(id)
            val local = RigIR(input.canvas, parameters,
                meshes = listOf(mesh.copy(shapes = if (preserved) shapes else shapes + jaw), witness), deformers = parents)
            val loweredInput = if (!preserved) local else local.copy(
                meshes = listOf(local.meshes.first().let { it.copy(shapes = it.shapes + projectedJaw) }) + local.meshes.drop(1))
            val candidate = loweredInput.copy(deformers = loweredInput.deformers.map {
                when (it) {
                    is Deformer.Warp -> it.copy(shapes = emptyList())
                    is Deformer.Rotation -> it.copy(shapes = emptyList())
                }
            })
            // Contract note (MouthJawCompositionTest): ParamMouthOpenY jaw drop is folded directly
            // into mesh.offsets (or a fitted carrier warp on dense grids > 256 cells) so coupled
            // grids and capture-share deltas compose against meshGridDefaultDeltas without
            // retyping ParamMouthOpenY as a blend-shape parameter.
            val lowered = BlendShapeLowering({ _, name -> name }, checkpoint).lawful(candidate)
            val added = lowered.deformers.drop(candidate.deformers.size)
            val remap = ModelIdRemap(deformers = added.associate {
                it.id to instance.outputId("$id/carrier:${it.id}")
            })
            carriers += added.map(remap::deformer)
            val result = lowered.meshes.first().let {
                it.copy(parent = it.parent?.let(remap::deformer))
            }
            ModifierObjectUpdate(mesh, result)
        }
        return ModifierModelChanges(meshes = ModifierObjectChanges(updated = updates),
            deformers = ModifierObjectChanges(added = carriers))
    }

    companion object {
        const val TYPE = "mouth.jaw"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6d6f7574682e6a6177.v2/jaw"
        val mouthUpstream = setOf("mouth.outline", "mouth.vowel", "mouth.capture")
        val optionalUpstream = mouthUpstream + setOf("body/legacy", "face/legacy", "face/fitted", "face.depth-turn", "eye/fitted")
    }
}
