/** Modifier plugin computing legacy mouth deformation grids, fades, and mask bindings. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

/** Computes the legacy mouth's geometry, fade and clipping on the preceding authored rig. */
class MouthLegacyAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext,
                         checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version == VERSION && instance.targets.all { it.kind == "mesh" })
        val captured = MouthLegacyInputs.decode(context)
        val providerId = instance.config.getValue("scaffold").jsonPrimitive.content
        val provider = context.upstream.singleOrNull {
            it.capability == "rig.scaffold" && it.instanceId == providerId
        } ?: error("Missing legacy mouth scaffold provider")
        require(provider.type == "rig.scaffold")
        val scaffold = RigModifierInstance(providerId, provider.type, provider.version, provider.targets,
            config = provider.config, outputAliases = provider.outputAliases, plugin = provider.plugin)
        val definitions = parameters(captured.formName, captured.openName)
        val existing = input.parameters.associateBy { it.id }
        val added = definitions.filter { it.id !in existing }
        val targets = instance.targets.mapTo(hashSetOf()) { it.id }
        val meshes = input.meshes.associateBy { it.id }
        require(targets.all { it in meshes }) { "Unknown legacy mouth target" }
        val sources = ScaffoldMeshContext.decodeRawMeshes(captured.scaffold.resources.getValue("source_meshes"), checkpoint)
        val neutral by lazy { ScaffoldAlgorithm().buildSource(captured.scaffold, checkpoint) }
        val candidates = captured.layers.values.filter { it.maskSource && it.canonical in meshes }
        val live by lazy {
            input.copy(parameters = input.parameters + added, meshes = input.meshes.filter { it.id in targets && it.id in captured.layers })
        }
        val landmarks = BindingLandmarks.of(input)
        val changes = instance.targets.mapNotNull { target ->
            checkpoint()
            val before = meshes.getValue(target.id)
            val capturedLayer = captured.layers[target.id] ?: return@mapNotNull null
            val liveBounds = BindingLandmarks.resolveMeshBounds(capturedLayer.bounds, target.id, landmarks)
            val liveAperture = if (capturedLayer.tag in MouthLegacyInputs.OPEN_TAGS) {
                BindingLandmarks.resolveMouthAperture(capturedLayer.aperture, landmarks)
            } else capturedLayer.aperture
            val layer = if (liveBounds == capturedLayer.bounds && liveAperture == capturedLayer.aperture) capturedLayer
                else capturedLayer.copy(bounds = liveBounds, aperture = liveAperture)
            val actual = live.meshes.single { it.id == target.id }
            val grid = if (layer.tag in MouthLegacyInputs.OPEN_TAGS && actual.geometry != null) {
                val raw = sources.getValue(layer.canonical)
                val original = neutral.meshes.single { it.id == layer.canonical }.copy(id = actual.id)
                val authoredMesh = requireNotNull(actual.geometry)
                val originalMesh = requireNotNull(original.geometry)
                val parent = original.parent?.let { ScaffoldBinding.deformerId(scaffold, target.id, it) }
                val unchanged = BindingWrap.isDirectParent(actual.parent, parent) &&
                    authoredMesh.positions == originalMesh.positions &&
                    authoredMesh.indices == originalMesh.indices &&
                    authoredMesh.uvs == originalMesh.uvs &&
                    before.offsets == original.offsets
                val desired = geometry(raw.rigPositions, layer, captured.motion, checkpoint)
                if (unchanged) desired else {
                    val vertices = correspondence(originalMesh, authoredMesh, checkpoint)
                    val baseline = neutral.copy(meshes = listOf(original), canvas = live.canvas)
                    GeometryResidual.geometry(live, baseline, baseline.copy(meshes = listOf(original.copy(offsets = desired))),
                        actual.id, vertices, vertices, checkpoint)
                }
            } else actual.offsets
            val opacity = opacity(layer, captured, live, actual, checkpoint)
            val mask = if (layer.tag in MouthLegacyInputs.COMPONENTS) {
                val expected = listOfNotNull(layer.originalMask)
                val desired = listOfNotNull(selectMask(layer, candidates)?.canonical)
                if (expected == desired) before.maskedBy else {
                    require(!before.invertMask && (before.maskedBy == expected || before.maskedBy == desired)) {
                        "${instance.id}: incompatible authored masks on ${before.id}"
                    }
                    desired
                }
            } else before.maskedBy
            before.copy(offsets = grid, channels = opacity, maskedBy = mask)
                .takeIf { it != before }?.let { ModifierObjectUpdate(before, it) }
        }
        val tree = parameterTree(input, instance, added, captured.groupName)
        val pose = input.restPose + (OPEN to 1f)
        return ModifierModelChanges(
            parameters = ModifierObjectChanges(added = added, reused = definitions.mapNotNull { existing[it.id] }),
            meshes = ModifierObjectChanges(updated = changes),
            parameterTree = tree.takeIf { it != input.parameterTree }?.let { ModifierFieldChange(input.parameterTree, it) },
            restPose = pose.takeIf { it != input.restPose }?.let { ModifierFieldChange(input.restPose, it) },
        )
    }

    private fun parameterTree(input: RigIR, instance: RigModifierInstance, added: List<Parameter>, name: String): List<ParameterNode> {
        if (added.isEmpty()) return input.parameterTree
        val id = ModifierParameterGroups.resolveId(instance, ModifierParameterGroups.MOUTH)
        return ModifierParameterGroups.appendToFolder(input.parameterTree, input.parameters.map { it.id }, added.map { it.id }, id, name)
    }

    private fun selectMask(layer: MouthLegacyInputs.Layer, masks: List<MouthLegacyInputs.Layer>): MouthLegacyInputs.Layer? {
        val side = masks.filter { it.side == layer.side }
        val exact = side.filter { it.variant == layer.variant }
        return exact.ifEmpty { side.ifEmpty { masks.filter { it.side == Side.NONE }.ifEmpty { masks } } }.minByOrNull { mask ->
            val dx = mask.bounds.centerX - layer.bounds.centerX
            val dy = mask.bounds.centerY - layer.bounds.centerY
            dx * dx + dy * dy
        }
    }

    private fun opacity(layer: MouthLegacyInputs.Layer, inputs: MouthLegacyInputs, model: RigIR, actual: Mesh,
                        checkpoint: () -> Unit): Channels {
        if (!layer.preset) return actual.channels
        val closed = layer.tag == "MOUTH_CLOSE"
        if (!closed && layer.tag !in MouthLegacyInputs.COMPONENTS &&
            !(layer.tag == "MOUTH_OPEN" && inputs.closedMouth)) return actual.channels
        val fade = (inputs.teethFade / 100f).coerceAtLeast(0.01f)
        val keys = if (closed) floatArrayOf(0f, 1f) else floatArrayOf(0f, fade, 1f)
        val grid = KeyGrid(listOf(KeyAxis(OPEN, Floats.wrap(keys))), keys.mapIndexed { i, open ->
            KeyCell<ChannelValue>(Ints.values(i), ChannelValue.Scalar(if (closed) 1f - open else (open / fade).coerceIn(0f, 1f)))
        })
        val rest = if (closed) 0f else layer.opacity
        val existing = actual.channels
        if (existing[Channel.OPACITY] == null && actual.opacity == rest)
            return existing + (Channel.OPACITY to grid)
        val before = actual.copy(opacity = rest, channels = emptyMap())
        val after = before.copy(opacity = layer.opacity, channels = mapOf(Channel.OPACITY to grid))
        val merged = ChannelResidual.channels(model, actual.copy(channels = existing.filterKeys { it == Channel.OPACITY }),
            before, after, checkpoint)
        return existing + merged
    }

    private fun geometry(source: FloatArray, layer: MouthLegacyInputs.Layer, motion: MouthFittedInputs.Fallback,
                         checkpoint: () -> Unit): KeyGrid<MeshOffsets> {
        val formKeys = floatArrayOf(-1f, 0f, 1f)
        val openKeys = floatArrayOf(0f, 0.5f, 1f)
        val width = layer.frame.width.coerceAtLeast(1e-4f)
        val height = layer.frame.height.coerceAtLeast(1e-4f)
        val cells = buildList {
            for ((f, form) in formKeys.withIndex()) for ((o, open) in openKeys.withIndex()) {
                checkpoint()
                val deltas = FloatArray(source.size)
                for (i in source.indices step 2) {
                    if (i % 1024 == 0) checkpoint()
                    val (x, y) = motion.point(source[i], source[i + 1], layer.aperture, form, open)
                    deltas[i] = (x - source[i]) / width
                    deltas[i + 1] = (y - source[i + 1]) / height
                }
                add(KeyCell(Ints.values(f, o), meshOffsets(deltas)))
            }
        }
        return KeyGrid(listOf(KeyAxis(FORM, Floats.wrap(formKeys)), KeyAxis(OPEN, Floats.wrap(openKeys))), cells)
    }

    /** UVs identify source artwork on authored tessellations, independently of their posed positions. */
    private fun correspondence(source: MeshGeometry, authored: MeshGeometry, checkpoint: () -> Unit): List<VertexSource> {
        val srcUvs = source.uvs.shared()
        val srcIndices = source.indices.shared()
        val srcCount = srcUvs.size / 2
        val dstUvs = authored.uvs.shared()
        val dstCount = dstUvs.size / 2
        if (srcUvs.contentEquals(dstUvs)) return List(dstCount) { VertexSource.FromOld(it) }
        return List(dstCount) { index ->
            checkpoint()
            val x = dstUvs[index * 2]
            val y = dstUvs[index * 2 + 1]
            val nearest = (0 until srcCount).minBy { vertex ->
                val dx = srcUvs[vertex * 2].toDouble() - x
                val dy = srcUvs[vertex * 2 + 1].toDouble() - y
                dx * dx + dy * dy
            }
            if (abs(srcUvs[nearest * 2] - x) <= 1e-7f && abs(srcUvs[nearest * 2 + 1] - y) <= 1e-7f) {
                VertexSource.FromOld(nearest)
            } else {
                val point = BindingPaths.bind(srcUvs, srcIndices, x, y)
                if (minOf(point.wa, point.wb, point.wc) < -1e-4f) VertexSource.FromOld(nearest)
                else {
                    val a = point.wa.coerceAtLeast(0f)
                    val b = point.wb.coerceAtLeast(0f)
                    val c = point.wc.coerceAtLeast(0f)
                    val sum = a + b + c
                    VertexSource.BarycentricOf(point.a, point.b, point.c, a / sum, b / sum, c / sum)
                }
            }
        }
    }

    companion object {
        const val TYPE = "mouth/legacy"
        const val VERSION = 2
        private const val FORM = "ParamMouthForm"
        private const val OPEN = "ParamMouthOpenY"

        fun parameters(formName: String, openName: String) = listOf(
            Parameter(FORM, formName, -1f, 1f, 0f), Parameter(OPEN, openName, 0f, 1f, 0f),
        )
    }
}
