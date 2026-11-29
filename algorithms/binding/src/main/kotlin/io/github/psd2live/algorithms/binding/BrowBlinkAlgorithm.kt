package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import io.github.psd2live.bridge.PuppetIr
import kotlinx.serialization.json.*
import org.umamo.runtime.model.ParameterId

/** Adds the fitted brow's blink, widening and smile response in the captured source frame. */
class BrowBlinkAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" }) {
            "${instance.id}: brow blink requires algorithm v$VERSION and mesh targets"
        }
        val context = input.context
        val names = requireNotNull(context.values["carrier_names"] as? JsonObject) {
            "${instance.id}: brow blink requires captured carrier names"
        }
        val source = BrowShapeInputs.decode(ModifierAlgorithmContext(JsonObject(context.values - "carrier_names"), context.resources), checkpoint)
        val scaffold = instance.config.getValue("scaffold")
        val base = instance.config.getValue("base")
        require(input.providers("rig.scaffold").any {
            it.instanceId == scaffold.jsonPrimitive.content && it.version == 2 && it.targets.containsAll(instance.targets)
        }) { "Brow blink v2 requires a shared v2 scaffold" }
        val fitted = requireNotNull(input.providers("brow/fitted").singleOrNull {
            it.instanceId == base.jsonPrimitive.content && it.version in 1..2 && it.targets.containsAll(instance.targets) &&
                it.config["scaffold"] == scaffold
        }) { "Brow blink v2 requires a compatible fitted brow provider" }
        val targets = instance.targets.mapTo(HashSet()) { it.id }
        require(source.targets.keys == names.keys && targets.containsAll(source.targets.keys)) {
            "${instance.id}: brow blink capture does not match its mesh targets and carrier names"
        }
        val lift = knob(fitted.config, "lift", 45f, 20f..100f)
        val dip = knob(instance.config, "dip", 100f, 0f..200f)

        val carriers = ArrayList<Deformer>()
        val updates = source.targets.mapNotNull { (id, target) ->
            checkpoint()
            val providers = input.upstream.filter { it.config["scaffold"] == scaffold && ModifierTarget("mesh", id) in it.targets }
            require(providers.none { it.capability == TYPE }) {
                "Brow blink v2 requires a brow without preceding blink"
            }
            val eye = providers.lastOrNull { it.capability == "eye/fitted" }
            if (source.eyeProvider != null && target.eye != null)
                require(eye?.instanceId == source.eyeProvider && eye.version in 1..4) {
                    "$id: brow blink requires captured fitted eyes ${source.eyeProvider} (v1..v4)"
                }
            // Legacy projection removes the blink axis when its target has no upstream eye binding.
            if (eye == null && providers.none { it.capability == "eye/legacy" }) return@mapNotNull null

            val side = target.fit.side
            val suffix = if (side == Side.LEFT) "L" else "R"
            val open = EyeModules.open(side)
            val smileProvider = providers.lastOrNull { it.capability == "eye.smile" }
                ?: eye?.takeIf { it.type == "eye" && it.config["smile"]?.jsonPrimitive?.booleanOrNull == true }
            val smile = EyeModules.smile(side).takeIf { target.eye != null && smileProvider != null }
            // Folded eye settings describe requested features. The built opening range describes their result.
            val openParam = requireNotNull(input.parameter(open.raw)) { "$id: missing eye opening parameter ${open.raw}" }
            require(!openParam.blend && openParam.min == 0f && openParam.default == 1f && openParam.max in 1f..2f) {
                "$id: incompatible eye opening parameter ${open.raw} " +
                    "(min=${openParam.min}, max=${openParam.max}, default=${openParam.default}, blend=${openParam.blend}). " +
                    "Expected min=0, max=1..2, default=1, blend=false"
            }
            val smileParam = smile?.let {
                requireNotNull(input.parameter(it.raw)) { "$id: missing eye smile parameter ${it.raw}" }
            }
            require(smileParam == null || smileParam.min == 0f && smileParam.max == 1f && smileParam.default == 0f) {
                "$id: incompatible eye smile parameter ${smileParam?.id}. Expected min=0, max=1, default=0"
            }
            val mesh = requireNotNull(input.mesh(id)) { "Brow blink v2 requires the fitted source mesh: $id" }
            val geometry = requireNotNull(mesh.geometry) { "Brow blink v2 requires source mesh geometry: $id" }
            val raw = target.raw
            val frame = target.frame
            val expected = Floats.wrap(FloatArray(raw.rigPositions.size) { i ->
                if (i % 1024 == 0) checkpoint()
                val value = raw.rigPositions[i]
                if (target.parent == null) value
                else if (i % 2 == 0) (value - frame.left) / frame.width.coerceAtLeast(1e-4f)
                else (value - frame.top) / frame.height.coerceAtLeast(1e-4f)
            })
            require(mesh.parent == target.parent && geometry == MeshGeometry(expected, Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles))) {
                "Brow blink v2 requires the fitted source mesh and parent frame: $id"
            }
            val shape = providers.lastOrNull { it.capability == "brow.shape" }
            val strength = shape?.let { knob(it.config, "strength", 100f, 0f..200f) } ?: 1f
            val travel = target.eye?.let { it.opening * it.width * lift } ?: (target.fit.length * .25f * lift / .45f)
            val rig = BrowRig(target.fit, travel, BrowOptions(shape = shape != null, shapeStrength = strength, blink = true, blinkDip = dip), checkpoint)
            val height = ParameterId("ParamBrow${suffix}Y")
            val angle = ParameterId("ParamBrow${suffix}Angle")
            val fittedAxes = rig.gridAxes(height, angle).map { KeyAxis(it.parameterId.raw, Floats.wrap(it.keys)) }
            val retainsFittedAxes = fittedAxes.all { axis -> mesh.offsets?.axes?.contains(axis) == true }
            require(retainsFittedAxes && mesh.offsets?.axes?.none { it.parameter == open.raw || it.parameter == smile?.raw } == true &&
                mesh.channels.isEmpty() && mesh.shapes.all { it.parameter in setOf("ParamBrow${suffix}X", "ParamBrow${suffix}Form", "ParamBrow${suffix}Spring") }) {
                "Brow blink v2 requires fitted height and angle axes without existing blink or drawing tracks: $id"
            }
            val lid = smile?.takeIf { smileParam?.blend != true }?.let { parameter ->
                requireNotNull(requireNotNull(smileProvider).targets.asSequence().mapNotNull { input.mesh(it.id) }
                    .firstOrNull { other -> other.offsets?.axes?.any { it.parameter == parameter.raw } == true }) {
                    "Brow blink v2 requires an upstream lid grid keyed by ${parameter.raw}"
                }
            }
            val parent = mesh.parent?.let(input::deformer)
            val model = PuppetIr.toPuppet(RigIR(input.canvas, input.parameters, meshes = listOfNotNull(mesh, lid?.copy(shapes = emptyList())),
                deformers = listOfNotNull(parent)))
            val drawable = model.drawables.first()
            val blink = rig.blinkShapes(raw.rigPositions, frame, open, openParam.max, smile).map { binding ->
                binding.copy(forms = binding.forms.map { form -> form?.let {
                    org.umamo.runtime.model.MeshForm(it.positionDeltas, drawable.drawOrder, drawable.opacity, drawable.multiplyColor, drawable.screenColor)
                } })
            }
            val lowering = BlendShapeLowering({ _, _ -> names.getValue(id).jsonPrimitive.content }, checkpoint)
            val candidate = model.copy(drawables = listOf(drawable.copy(blendShapes = drawable.blendShapes + blink)) + model.drawables.drop(1),
                deformers = model.deformers.map { deformer ->
                    when (deformer) {
                        is org.umamo.runtime.model.Deformer.Warp -> deformer.copy(blendShapes = emptyList())
                        is org.umamo.runtime.model.Deformer.Rotation -> deformer.copy(blendShapes = emptyList())
                    }
                })
            val lowered = lowering.lawful(candidate)
            val added = lowered.deformers.drop(candidate.deformers.size)
            val remap = ModelIdRemap(deformers = added.associate {
                it.id to org.umamo.runtime.model.DeformerId(ScaffoldBinding.deformerId(instance, id, it.id.raw, shared = true))
            })
            carriers += added.map { PuppetIr.deformerToIr(remap.deformer(it)) }
            val next = PuppetIr.meshToIr(lowered.drawables.first().let { it.copy(parentDeformerId = it.parentDeformerId?.let(remap::deformer)) })
            ModifierObjectUpdate(mesh, next).takeIf { mesh != next }
        }
        return ModifierModelChanges(meshes = ModifierObjectChanges(updated = updates), deformers = ModifierObjectChanges(added = carriers))
    }

    companion object {
        const val TYPE = "brow.blink"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.62726f772e626c696e6b.v2/blink"
        val optionalUpstream = setOf("eye/fitted", "eye/legacy", "eye.wide", "eye.smile", "brow.shape", TYPE)
        val WRITES = setOf("mesh", "deformer")

        private fun knob(config: JsonObject, name: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            (config["values"]?.jsonObject?.get(name)?.jsonPrimitive?.float ?: default).also {
                require(it in range) { "Invalid brow value $name=$it. Expected ${range.start}..${range.endInclusive}" }
            } / 100f
    }
}
