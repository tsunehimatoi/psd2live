/** Applies blink, widening, and smile response shapes to fitted brow meshes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*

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

        val landmarks = BindingLandmarks.of(input)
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
            val openParam = requireNotNull(input.parameter(open)) { "$id: missing eye opening parameter $open" }
            require(!openParam.blend && openParam.min == 0f && openParam.default == 1f && openParam.max in 1f..2f) {
                "$id: incompatible eye opening parameter $open " +
                    "(min=${openParam.min}, max=${openParam.max}, default=${openParam.default}, blend=${openParam.blend}). " +
                    "Expected min=0, max=1..2, default=1, blend=false"
            }
            val smileParam = smile?.let {
                requireNotNull(input.parameter(it)) { "$id: missing eye smile parameter $it" }
            }
            require(smileParam == null || smileParam.min == 0f && smileParam.max == 1f && smileParam.default == 0f) {
                "$id: incompatible eye smile parameter ${smileParam?.id}. Expected min=0, max=1, default=0"
            }
            val mesh = requireNotNull(input.mesh(id)) { "Brow blink v2 requires the fitted source mesh: $id" }
            val geometry = requireNotNull(mesh.geometry) { "Brow blink v2 requires source mesh geometry: $id" }
            val frame = target.frame
            require(BindingWrap.hasAncestor(input, mesh.parent, target.parent) &&
                geometry.positions.size >= 2 && geometry.positions.size % 2 == 0) {
                "Brow blink v2 requires the fitted source mesh and parent frame: $id"
            }
            val rigPositions = IncomingRigMesh.rigPositionsThroughCarrier(input, mesh, frame, target.parent, checkpoint = checkpoint)
            val shape = providers.lastOrNull { it.capability == "brow.shape" }
            val strength = shape?.let { knob(it.config, "strength", 100f, 0f..200f) } ?: 1f
            val fit = BindingLandmarks.resolveBrowFit(target.fit, id, target.raw.rigPositions, landmarks)
            val travel = BindingLandmarks.resolveBrowTravel(fit, target.eye, lift, landmarks)
            val rig = BrowRig(fit, travel, BrowOptions(shape = shape != null, shapeStrength = strength, blink = true, blinkDip = dip), checkpoint)
            val height = "ParamBrow${suffix}Y"
            val angle = "ParamBrow${suffix}Angle"
            val fittedAxes = rig.gridAxes(height, angle)
            val retainsFittedAxes = fittedAxes.all { axis -> mesh.offsets?.axes?.contains(axis) == true }
            require(retainsFittedAxes && mesh.offsets?.axes?.none { it.parameter == open || it.parameter == smile } == true &&
                mesh.channels.isEmpty() && mesh.shapes.all {
                    it.parameter in setOf(
                        "ParamBrow${suffix}X", "ParamBrow${suffix}Form", "ParamBrow${suffix}Spring",
                        "ParamAngleX", "ParamAngleY", "ParamAngleZ",
                    )
                }) {
                "Brow blink v2 requires fitted height and angle axes without existing blink or drawing tracks: $id"
            }
            smile?.takeIf { smileParam?.blend != true }?.let { parameter ->
                requireNotNull(requireNotNull(smileProvider).targets.asSequence().mapNotNull { input.mesh(it.id) }
                    .firstOrNull { other -> other.offsets?.axes?.any { it.parameter == parameter } == true }) {
                    "Brow blink v2 requires an upstream lid grid keyed by $parameter"
                }
            }
            val rawBlink = rig.blinkShapes(rigPositions, frame, open, openParam.max, smile).map { binding ->
                binding.copy(shapes = binding.shapes.map { form -> form?.let {
                    MeshShape(it.deltas, mesh.drawOrder, mesh.opacity, mesh.multiply, mesh.screen)
                } })
            }
            val blink = if (BindingWrap.isDirectParent(mesh.parent, target.parent)) rawBlink else {
                val positions = mouthLayerPositions(rigPositions, frame, target.parent, checkpoint)
                mouthProjectShapes(input, input.parameters, mesh, target.parent, target.parent,
                    rigPositions, positions, frame, null, rawBlink, checkpoint)
            }
            // Fold ordinary blink/smile axes directly into mesh.offsets when within the 256-cell /
            // 120k-value budget (honoring BrowBlinkAlgorithmTest & BrowIrDrivenBindingTest), and
            // defer dense grids cleanly to native additive mesh.shapes without mid-stack carriers.
            val next = foldBlinkIntoOffsetsOrDefer(input, mesh, blink, geometry.positions.size, checkpoint)
            ModifierObjectUpdate(mesh, next).takeIf { mesh != next }
        }
        return ModifierModelChanges(meshes = ModifierObjectChanges(updated = updates))
    }

    private fun foldBlinkIntoOffsetsOrDefer(
        input: ModifierEvaluationInput,
        mesh: Mesh,
        blink: List<BlendBinding<MeshShape>>,
        positionFloats: Int,
        checkpoint: () -> Unit,
    ): Mesh {
        val (keepBlend, foldOrdinary) = blink.partition { input.parameter(it.parameter)?.blend == true }
        if (foldOrdinary.isEmpty()) return mesh.copy(shapes = mesh.shapes + blink)
        val baseGrid = mesh.offsets ?: KeyGrid(emptyList(), listOf(KeyCell(Ints.Empty, MeshOffsets(Floats.wrap(FloatArray(positionFloats))))))
        val newAxes = baseGrid.axes + foldOrdinary.map { KeyAxis(it.parameter, it.keys) }
        var totalCells = 1L
        for (axis in newAxes) {
            totalCells *= axis.keys.size.toLong()
            if (totalCells > MAX_FOLD_CELLS) return mesh.copy(shapes = mesh.shapes + blink)
        }
        if (totalCells * positionFloats.toLong() > MAX_FOLD_VALUES) {
            return mesh.copy(shapes = mesh.shapes + blink)
        }
        val addedAxisSizes = IntArray(foldOrdinary.size) { foldOrdinary[it].keys.size }
        var addedCombos = 1
        for (s in addedAxisSizes) addedCombos *= s
        val foldedCells = ArrayList<KeyCell<MeshOffsets>>(totalCells.toInt())
        val extraCoord = IntArray(foldOrdinary.size)
        for (combo in 0 until addedCombos) {
            var rem = combo
            for (a in foldOrdinary.indices) {
                extraCoord[a] = rem % addedAxisSizes[a]
                rem /= addedAxisSizes[a]
            }
            for (cell in baseGrid.cells) {
                checkpoint()
                val baseDeltas = cell.form.deltas.shared()
                val combined = baseDeltas.copyOf()
                for (a in foldOrdinary.indices) {
                    val shape = foldOrdinary[a].shapes[extraCoord[a]] ?: continue
                    val src = shape.deltas.shared()
                    for (i in combined.indices) combined[i] += src[i]
                }
                val coord = IntArray(baseGrid.axes.size + foldOrdinary.size)
                cell.coordinate.shared().copyInto(coord, 0)
                extraCoord.copyInto(coord, baseGrid.axes.size)
                foldedCells += KeyCell(Ints.wrap(coord), MeshOffsets(Floats.wrap(combined)))
            }
        }
        return mesh.copy(
            offsets = KeyGrid(newAxes, foldedCells),
            shapes = mesh.shapes + keepBlend,
        )
    }

    companion object {
        const val TYPE = "brow.blink"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.62726f772e626c696e6b.v2/blink"
        val optionalUpstream = setOf("eye/fitted", "eye/legacy", "eye.wide", "eye.smile", "brow.shape", TYPE)
        val WRITES = setOf("mesh", "deformer")
        private const val MAX_FOLD_CELLS = 256L
        private const val MAX_FOLD_VALUES = 120_000L

        private fun knob(config: JsonObject, name: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            (config["values"]?.jsonObject?.get(name)?.jsonPrimitive?.float ?: default).also {
                require(it in range) { "Invalid brow value $name=$it. Expected ${range.start}..${range.endInclusive}" }
            } / 100f
    }
}
