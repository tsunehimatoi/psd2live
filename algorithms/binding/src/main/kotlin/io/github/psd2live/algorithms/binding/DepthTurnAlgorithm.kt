package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.fit.FaceTurn
import io.github.psd2live.core.fit.HairTurn
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*

/** Computes the depth-turn addition on the canonical output of the preceding native bindings. */
class DepthTurnAlgorithm : ChangingModifierAlgorithmPlugin {
    override fun changes(input: RigIR, instance: RigModifierInstance, context: ModifierAlgorithmContext,
                         checkpoint: () -> Unit): ModifierModelChanges {
        require(instance.version >= 1 && instance.targets.all { it.kind == "mesh" }) { "Invalid depth-turn invocation" }
        val scaffold = requireNotNull(context.upstream.singleOrNull { it.capability == "rig.scaffold" }) {
            "Depth turn requires an explicit scaffold provider"
        }
        require(context.upstream.count { it.capability == "face/legacy" } == 1) {
            "Depth turn requires an explicit base face provider"
        }
        val result = project(input, instance.targets.mapTo(linkedSetOf()) { it.id }, DepthTurnInputs.decode(context), checkpoint)
        val beforeMeshes = input.meshes.associateBy { it.id }
        val beforeDeformers = input.deformers.associateBy { it.id }
        val beforeParameters = input.parameters.associateBy { it.id }
        val newIds = result.deformers.filter { it.id !in beforeDeformers }.associateBy { it.id }
        val shared = scaffold.version >= 2
        val outputs = LinkedHashMap<String, String>()
        for (mesh in result.meshes) {
            var parent = mesh.parent
            while (parent != null && parent in newIds) {
                val id = ScaffoldBinding.deformerId(instance, mesh.id, parent, shared)
                val existing = outputs.putIfAbsent(parent, id)
                require(existing == null || existing == id) { "Incompatible depth turn carrier ownership" }
                parent = newIds.getValue(parent).parent
            }
        }
        require(outputs.keys == newIds.keys) { "Depth turn emitted an unreferenced carrier" }
        val remap = ModelIdRemap(deformers = outputs)
        return ModifierModelChanges(
            meshes = ModifierObjectChanges(updated = result.meshes.mapNotNull { mesh ->
                if (beforeMeshes[mesh.id] === mesh) null
                else {
                    checkpoint()
                    val before = beforeMeshes.getValue(mesh.id)
                    val after = remap.drawable(mesh)
                    update(before, before.copy(parent = after.parent, geometry = after.geometry, offsets = after.offsets,
                        channels = after.channels, shapes = after.shapes))
                }
            }),
            deformers = ModifierObjectChanges(
                added = newIds.values.map { remap.deformer(it) },
                updated = result.deformers.mapNotNull { deformer ->
                    beforeDeformers[deformer.id]?.let { update(it, deformer) }
                },
            ),
            parameters = ModifierObjectChanges(updated = result.parameters.mapNotNull {
                update(beforeParameters.getValue(it.id), it)
            }),
        )
    }

    fun project(
        source: RigIR, targets: Set<String>, inputs: DepthTurnInputs, checkpoint: () -> Unit = {},
    ): RigIR {
        checkpoint()
        require(targets.all { id -> id in inputs.layers && source.meshes.any { it.id == id } }) {
            "Missing depth turn mesh or layer measurements"
        }
        if (targets.isEmpty() || inputs.layers.values.none { it.tag == "FACE" }) return source
        require(source.parameters.any { it.id == yaw } && source.parameters.any { it.id == pitch }) {
            "Depth turn requires the base face Angle X and Angle Y parameters"
        }
        val shell = HeadTurn(inputs.container.pivotX, inputs.centerY, inputs.radiusX, inputs.radiusY,
            inputs.shellTurn, inputs.shellDepth, inputs.chinY, checkpoint)
        val style = FaceTurn(inputs.landmarks, inputs.style).takeIf { it.usable }
        val parents = source.deformers.associate { it.id to it.parent }
        fun ancestors(parent: String?) = buildSet {
            var id = parent
            while (id != null) {
                require(id in parents && add(id)) { "Invalid depth turn branch" }
                id = parents[id]
            }
        }
        val selectedBranches = source.meshes.filter { it.id in targets }
            .flatMapTo(hashSetOf()) { ancestors(it.parent) }
        val underFace = if (style == null) emptySet() else parents.keys.filterTo(hashSetOf()) {
            face in ancestors(parents[it])
        }
        // In the native pipeline face lean is added after the styled field and after mouth warp sampling.
        val unleaned = source.deformers.map { deformer ->
            if (deformer.id !in selectedBranches || deformer !is Deformer.Warp) deformer
            else if (style != null && (deformer.id == face || deformer.id == contour || deformer.id in underFace ||
                        deformer.id in hairFollow) || deformer.id == mouthWarp && inputs.mouthWarp != null) {
                withoutLean(deformer)
            } else deformer
        }
        val posed = if (style != null) DepthTurnMotion.deformers(unleaned, style, inputs.head, inputs.face, inputs.container,
            inputs.frames, underFace, inputs.fittedEyes, inputs.fittedBrows, inputs.landmarks, checkpoint)
        else unleaned.map { deformer ->
            if (deformer.id == mouthWarp && deformer.id in selectedBranches && deformer is Deformer.Warp)
                inputs.mouthWarp?.place(deformer, shell, inputs.container.pivotX, inputs.radiusX, inputs.container.strength, checkpoint)
                    ?: deformer
            else deformer
        }
        val deformers = DepthTurnMotion.withFaceLean(posed, inputs.leanDown, inputs.leanUp).mapIndexed { i, deformer ->
            if (deformer.id in selectedBranches) deformer else source.deformers[i]
        }
        val raw = inputs.sourceMeshes?.let { ScaffoldMeshContext.decodeRawMeshes(it, checkpoint) }.orEmpty()
        val sourceById = source.meshes.associateBy { it.id }
        val hairDepths = HashMap<String, HairTurn.LockDepth?>()
        fun carrierDepth(layer: DepthTurnInputs.Layer): HairTurn.LockDepth? {
            if (layer.tag != "FRONT_HAIR" || layer.role != "SHADOW") return null
            val id = layer.hairCarrier ?: return null
            return hairDepths.getOrPut(id) {
                val carrier = inputs.layers[id]?.takeIf { it.tag == layer.tag && it.role != "SHADOW" }
                    ?: return@getOrPut null
                val mesh = sourceById[id]?.geometry ?: return@getOrPut null
                HairTurn.depthProfile(positions(mesh, carrier, raw))
            }
        }
        val mouth = inputs.mouth?.rig()
        val faceOrder = source.meshes.filter { inputs.layers[it.id]?.tag == "FACE" }.minOfOrNull { it.drawOrder }
        val meshes = source.meshes.map { mesh ->
            checkpoint()
            if (mesh.id !in targets) return@map mesh
            val layer = inputs.layers.getValue(mesh.id)
            val geometry = mesh.geometry ?: return@map mesh
            val parent = mesh.parent
            val onFace = parent == contour || parent in underFace
            val shellOfLayer = DepthTurnMotion.shell(layer.tag, layer.role)
            val shaped = when {
                style != null && styled(layer) -> DepthTurnMotion.styledShapes(DepthTurnMotion.styleTag(layer.tag, layer.role),
                    positions(geometry, layer, raw), layer.frame, inputs.head, inputs.container, style, carrierDepth(layer), checkpoint)
                shellOfLayer == null || parent?.startsWith("DeformMouthShape") == true || style != null && onFace -> emptyList()
                else -> {
                    val rest = positions(geometry, layer, raw)
                    val closed = when {
                        mouth != null && layer.closesFace -> mouth.atRestFace(rest, inputs.mouthChin)
                        mouth != null && layer.follow != null -> mouth.atRest(rest, layer.follow, inputs.mouthChin)
                        else -> rest
                    }
                    shell.shapes(closed, layer.frame, shellOfLayer, yaw, pitch)
                }
            }
            val bound = if (shaped.isEmpty()) mesh else {
                val additions = neutralize(mesh, shaped)
                val index = mesh.shapes.indexOfFirst { it.parameter in lateShapes }
                    .takeIf { it >= 0 } ?: mesh.shapes.size
                mesh.copy(shapes = mesh.shapes.take(index) + additions + mesh.shapes.drop(index))
            }
            if (faceOrder != null && layer.tag == "FRONT_HAIR" && layer.role == "SIDE")
                DepthTurnMotion.sideLock(bound, faceOrder, layer.farRight)
            else bound
        }
        val native = source.copy(deformers = deformers, meshes = meshes)
        val lowered = BlendShapeLowering({ head, name ->
            (if (head) inputs.turnName else inputs.shapeName).replace("{meshName}", name)
        }, checkpoint).lawful(native)
        val retained = source.meshes.associateBy { it.id }
        val byId = lowered.deformers.associateBy { it.id }
        val emitted = lowered.meshes.filter { it.id in targets }.flatMapTo(hashSetOf()) { mesh ->
            buildList {
                var parent = mesh.parent
                while (parent != null && parent !in parents) {
                    add(parent)
                    parent = byId.getValue(parent).parent
                }
            }
        }
        return lowered.copy(meshes = lowered.meshes.map {
            if (it.id in targets) it else retained.getValue(it.id)
        }, deformers = lowered.deformers.filter { it.id in parents || it.id in emitted })
    }

    private fun positions(geometry: MeshGeometry, layer: DepthTurnInputs.Layer, raw: Map<String, ScaffoldMesh.RawMesh>): FloatArray {
        layer.sourceMesh?.let { id ->
            val source = raw.getValue(id)
            val frame = layer.frame
            if (source.rigPositions.size == geometry.positions.size && source.triangles.contentEquals(geometry.indices.shared()) &&
                source.rigPositions.indices.all { i ->
                    val local = if (i % 2 == 0) (source.rigPositions[i] - frame.left) / frame.width.coerceAtLeast(1e-4f)
                        else (source.rigPositions[i] - frame.top) / frame.height.coerceAtLeast(1e-4f)
                    local.toRawBits() == geometry.positions[i].toRawBits()
                }) return source.rigPositions
        }
        return FloatArray(geometry.positions.size) { i ->
            if (i % 2 == 0) layer.frame.left + geometry.positions[i] * layer.frame.width
            else layer.frame.top + geometry.positions[i] * layer.frame.height
        }
    }

    private fun styled(layer: DepthTurnInputs.Layer): Boolean = when (layer.tag) {
        "FRONT_HAIR", "BACK_HAIR", "EARWEAR" -> true
        "HEADWEAR" -> layer.role !in setOf("RIBBON", "PENDANT", "ANIMAL")
        else -> false
    }

    private fun withoutLean(warp: Deformer.Warp): Deformer.Warp {
        val grid = warp.lattice ?: return warp
        val i = grid.axes.indexOfFirst { it.parameter == lean }
        if (i < 0) return warp
        val keys = grid.axes[i].keys.shared()
        val neutral = keys.indexOfFirst { it == 0f }
        require(neutral >= 0) { "Depth turn needs the neutral body lean key" }
        return warp.copy(lattice = KeyGrid(grid.axes.filterIndexed { j, _ -> j != i },
            grid.cells.filter { it.coordinate[i] == neutral }.map { cell ->
                KeyCell(Ints.wrap(cell.coordinate.shared().filterIndexed { j, _ -> j != i }.toIntArray()), cell.form)
            }))
    }

    private fun neutralize(mesh: Mesh, shapes: List<BlendBinding<MeshShape>>): List<BlendBinding<MeshShape>> {
        val pose = { id: String -> if (id == "ParamEyeLOpen" || id == "ParamEyeROpen") 1f else 0f }
        val channels = mesh.channels
        val rest = meshGridDefaultDeltas(mesh, pose)
        val opacity = channels.scalarAt(Channel.OPACITY, mesh.opacity, pose)
        val order = channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, pose)
        val multiply = channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, pose)
        val screen = channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, pose)
        return shapes.map { binding -> binding.copy(shapes = binding.shapes.map { form ->
            form?.let {
                val deltas = if (rest?.size == it.deltas.size)
                    Floats.wrap(FloatArray(it.deltas.size) { i -> it.deltas[i] + rest[i] }) else it.deltas
                MeshShape(deltas, order, opacity, multiply, screen)
            }
        }) }
    }

    private fun <T> update(before: T, after: T) = if (before == after) null else ModifierObjectUpdate(before, after)

    companion object {
        private const val yaw = "ParamAngleX"
        private const val pitch = "ParamAngleY"
        private const val lean = "ParamBodyLean"
        private const val face = "DeformFaceNinePose"
        private const val contour = "DeformFaceContour"
        private const val mouthWarp = "DeformMouthShapeBoth"
        private val hairFollow = setOf("DeformHairFrontFollow", "DeformHairBackFollow")
        private val lateShapes = setOf("ParamBustX", "ParamBustY", "ParamAngleZ")
    }
}
