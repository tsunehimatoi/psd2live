/** Modifier plugin building mouth outline lip ribbons and deform paths from source traces. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.*
import java.util.UUID

/** Builds outline ribbons from the source trace, neutral scaffold contour and declared motion providers. */
class MouthOutlineAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance,
                         checkpoint: () -> Unit): ModifierModelChanges {
        val context = input.context
        val captured = MouthOutlineInputs.decode(context)
        val targets = instance.targets.mapTo(HashSet()) { it.id }
        require(instance.targets.all { it.kind == "mesh" } && targets.containsAll(captured.targets.keys))
        val thickness = instance.config["values"]?.jsonObject?.get("thickness")?.jsonPrimitive?.float ?: 1.5f
        val color = instance.config["color"]?.jsonPrimitive?.int
        require(thickness in .5f..8f && (color == null || color in 0..0xffffff))
        if (captured.targets.isEmpty()) return ModifierModelChanges()
        val source = captured.targets.keys.associateWith { requireNotNull(input.mesh(it)) { "Missing outline owner: $it" } }
        // Lowering observes the axes and shape kinds on the surrounding rig, while the geometry conversion
        // only needs the captured owners. Textures and authored sidecars are attached by the host.
        val model = RigIR(input.canvas, input.parameters, parts = input.parts,
            deformers = input.deformers, meshes = source.values.toList(), glues = input.glues)
        val landmarks = BindingLandmarks.of(input)
        val capturedAperture = captured.targets.values.firstOrNull()?.aperture?.let {
            Bounds(it.left, it.top, it.right, it.bottom)
        }
        val fitted = BindingLandmarks.resolveMouthSource(captured.fitted, capturedAperture, landmarks)?.rig()
        val head = captured.head?.let { BindingLandmarks.resolveHeadTurn(it, landmarks) }?.rig(checkpoint)
        val topologies = HashMap<String, MouthOutlineInputs.Topology>()
        val rasters = buildList {
            for ((id, target) in captured.targets) {
                checkpoint()
                val liveAperture = BindingLandmarks.resolveMouthAperture(
                    Bounds(target.aperture.left, target.aperture.top, target.aperture.right, target.aperture.bottom),
                    landmarks,
                )
                val resolvedTarget = if (liveAperture.left == target.aperture.left &&
                    liveAperture.top == target.aperture.top &&
                    liveAperture.right == target.aperture.right &&
                    liveAperture.bottom == target.aperture.bottom
                ) target else target.copy(aperture = ModifierSourceBounds(liveAperture.left, liveAperture.top, liveAperture.right, liveAperture.bottom))
                val mouth = resolvedTarget.fittedProvider?.let { provider ->
                    requireProvider(context, provider, "mouth/fitted", id)
                    requireNotNull(fitted).takeIf { fitsTarget(resolvedTarget, it) }
                }
                val turn = if (resolvedTarget.headOnMesh) {
                    val provider = requireNotNull(captured.head).provider
                    require(context.upstream.any { it.instanceId == provider && it.type in setOf("face/fitted", "face.depth-turn", "face") &&
                        ModifierTarget("mesh", id) in it.targets }) { "Missing outline head provider for $id" }
                    requireNotNull(head)
                } else null
                if (resolvedTarget.rasterColumns.isEmpty() || resolvedTarget.sides.isEmpty()) continue
                val layer = captured.artwork.layerForTarget(id)
                val raster = captured.artwork.raster(layer)
                val rgb = color ?: MouthOutlineRaster.perimeterColor(raster.width, raster.height, raster.rgba(),
                    captured.alphaThreshold, checkpoint)
                val topology = resolvedTarget.topology?.let { digest -> topologies.getOrPut(digest) { captured.topology(resolvedTarget, checkpoint) } }
                    ?: captured.topology(resolvedTarget, checkpoint)
                val positions = topology.positions
                val triangles = topology.triangles
                val neutral = if (resolvedTarget.contourOwner) MouthContour.ownerContour(positions, triangles) else null
                val columns = MouthContour.uniformColumns(neutral?.positions ?: positions, neutral?.triangles ?: triangles)
                if (columns.size < 2) continue
                val owner = source.getValue(id)
                val legacy = MouthOutlineMotion(resolvedTarget.aperture, captured.curve.points.map { it.x to it.y }, captured.tuning)
                for (side in resolvedTarget.sides.sorted()) {
                    val art = MouthOutlineRaster.render(resolvedTarget.rasterColumns, side, rgb, thickness, resolvedTarget::rasterToCanvas, checkpoint)
                    add(ribbon(instance, owner, resolvedTarget, columns, thickness, side,
                        art, legacy, mouth, turn, model, checkpoint))
                }
            }
        }
        return ModifierModelChanges(rasters = rasters)
    }

    private fun fitsTarget(target: MouthOutlineInputs.Target, mouth: MouthRig): Boolean {
        val left = mouth.fit.toCanvas(0f, 0f)
        val right = mouth.fit.toCanvas(1f, mouth.fit.cornerV)
        val fitCenterX = 0.5f * (left.first + right.first)
        val fitCenterY = 0.5f * (left.second + right.second)
        val fitWidth = mouth.fit.width.coerceAtLeast(1f)
        val ap = target.aperture
        val apCenterX = 0.5f * (ap.left + ap.right)
        val apCenterY = 0.5f * (ap.top + ap.bottom)
        val apWidth = (ap.right - ap.left).coerceAtLeast(1f)
        return kotlin.math.abs(apCenterX - fitCenterX) <= 0.6f * fitWidth &&
            kotlin.math.abs(apCenterY - fitCenterY) <= 0.6f * fitWidth &&
            apWidth in (0.4f * fitWidth)..(2.2f * fitWidth)
    }

    private fun requireProvider(context: ModifierAlgorithmContext, provider: String, type: String, id: String) {
        require(context.upstream.any { it.instanceId == provider && it.capability == type && ModifierTarget("mesh", id) in it.targets }) {
            "Missing outline $type provider for $id"
        }
    }

    private fun ribbon(
        instance: RigModifierInstance, owner: Mesh, target: MouthOutlineInputs.Target,
        columns: List<MouthColumn>, thickness: Float, side: Int, art: MouthOutlineRaster.Result,
        legacy: MouthOutlineMotion, mouth: MouthRig?, turn: HeadTurn?, model: RigIR, checkpoint: () -> Unit,
    ): ModifierRasterOutput {
        val stroke = MouthOutlineStroke(columns, side, thickness)
        val positions = stroke.parentPositions(target.frame)
        val triangles = stroke.indices()
        val uvs = stroke.positions().also { points ->
            for (i in points.indices step 2) {
                val (x, y) = target.toCanvas(points[i], points[i + 1])
                points[i] = (x - art.left).coerceIn(0f, art.width.toFloat())
                points[i + 1] = (y - art.top).coerceIn(0f, art.height.toFloat())
            }
        }
        val geometry = if (mouth == null) legacy.ribbonGrid(stroke, target.frame, form, open, checkpoint)
        else {
            val grid = mouth.keyed(form, open) { pose ->
                stroke.ribbonDelta(target.frame, positions) { upper, x, y -> mouth.strokeCenterPoint(upper, x, y, pose) }
            }
            KeyGrid(grid.axes, grid.cells.map { cell -> KeyCell(cell.coordinate, meshOffsets(cell.form)) })
        }
        val name = if (side == 0) target.upperName else target.lowerName
        val id = instance.outputId("mouth-lip:${owner.id}:$side")
        val base = owner.copy(id = id, name = name, geometry = MeshGeometry(Floats.wrap(positions), Floats.wrap(uvs), Ints.wrap(triangles)),
            offsets = geometry, blend = ColorBlend.NORMAL, page = 0, tile = null,
            textureSource = null, drawOrder = (owner.drawOrder + 1f).coerceAtMost(1000f), shapes = emptyList())
        val mouthShapes = mouth?.shapes({ pose ->
            stroke.ribbonDelta(target.frame, positions) { upper, x, y -> mouth.strokeCenterPoint(upper, x, y, pose) }
        }, visible = { if (it) 1f else Float.NaN }).orEmpty()
        val frame = target.frame
        val headShapes = turn?.shapes(stroke.positions(), Bounds(frame.left, frame.top, frame.right, frame.bottom),
            HeadShell.SKIN, angleX, angleY).orEmpty()
        val posed = base.copy(shapes = neutralize(base, mouthShapes + headShapes))
        // Outline output reuses the live owner's parent; a canonical ribbon's private carrier is not an output.
        val active = model.parameters.mapTo(hashSetOf()) { it.id }
        val axes = listOf(form, open).filterNot { it in active }.map {
            Parameter(it, it, if (it == form) -1f else 0f, 1f, 0f)
        }
        // Raster outputs own a mesh, not additional carrier deformers. Keep mouth/head shapes as
        // native additive RigIR shapes; Cubism compile boundary (RigIrCompiler -> CubismBlendShapes)
        // lowers them cleanly at export time.
        val loweringInput = model.copy(meshes = listOf(posed), parameters = model.parameters + axes)
        val drawable = BindingProjection.retain(loweringInput, active, mapOf(open to 1f), checkpoint).meshes.single()
            .copy(parent = owner.parent)
        val points = stroke.handles(frame).mapNotNull { handle ->
            try {
                BindingPaths.bind(positions, triangles, handle.x, handle.y, handle.corner).let {
                    PathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner)
                }
            } catch (_: IllegalArgumentException) { null }
        }
        val canonical = UUID.nameUUIDFromBytes("psd2live:generated-path:${target.canonical}_lip_$side:lip".encodeToByteArray())
        val paths = if (points.size < 2) emptyList() else listOf(DeformPath(
            instance.outputId("mouth-path:${owner.id}:$side:$canonical"), id, points,
            DEFAULT_PATH_WIDTH, DEFAULT_PATH_HARDNESS, false, 2))
        val layer = SourceLayer(instance.outputId("mouth-art:${owner.id}:$side"), name, target.groupPath,
            art.left, art.top, art.width, art.height, target.sourceVisible)
        return ModifierRasterOutput(owner, drawable, layer, ModifierAlgorithmResource(art.rgba), paths)
    }

    private fun neutralize(drawable: Mesh, shapes: List<BlendBinding<MeshShape>>): List<BlendBinding<MeshShape>> {
        val pose: (String) -> Float = { if (it == "ParamEyeLOpen" || it == "ParamEyeROpen") 1f else 0f }
        val opacity by lazy { drawable.channels.scalarAt(Channel.OPACITY, drawable.opacity, pose) }
        val order by lazy { drawable.channels.scalarAt(Channel.DRAW_ORDER, drawable.drawOrder, pose) }
        val multiply by lazy { drawable.channels.colorAt(Channel.MULTIPLY_COLOR, drawable.multiply, pose) }
        val screen by lazy { drawable.channels.colorAt(Channel.SCREEN_COLOR, drawable.screen, pose) }
        val rest by lazy { meshGridDefaultDeltas(drawable, pose) }
        return shapes.map { binding ->
            binding.copy(shapes = binding.shapes.map { value ->
                value?.let {
                    val base = if (binding.parameter == angleX || binding.parameter == angleY) rest else null
                    val src = it.deltas.shared()
                    val deltas = if (base == null) it.deltas else Floats.wrap(FloatArray(base.size) { i -> src[i] + base[i] })
                    MeshShape(deltas, order, if (binding.parameter in MouthRig.OPENING && !it.opacity.isNaN())
                        it.opacity * drawable.opacity else opacity, multiply, screen)
                }
            })
        }
    }

    companion object {
        private const val DEFAULT_PATH_WIDTH = 50f
        private const val DEFAULT_PATH_HARDNESS = 50f
        private const val form = "ParamMouthForm"
        private const val open = "ParamMouthOpenY"
        private const val angleX = "ParamAngleX"
        private const val angleY = "ParamAngleY"
    }
}
