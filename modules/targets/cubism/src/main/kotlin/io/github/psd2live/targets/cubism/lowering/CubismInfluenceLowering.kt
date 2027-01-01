/**
 * Lowers per-mesh DeformInfluence bindings via pluggable compatibility translation or
 * pure keyform-baking fallback for Cubism export.
 */
package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportEntityCategory
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.RuntimeFeature
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.IrMeshSpaceMapping
import io.github.psd2live.format.eval.buildTransformWorlds
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.normalizeParameterValue
import io.github.psd2live.format.eval.scalarAt
import kotlin.math.abs

/** Output of lowering per-mesh [DeformInfluence] bindings for Cubism export. */
internal data class LoweredInfluences(
	val ir: RigIR,
	val seams: List<CubismSeamRecord>,
)

/**
 * Pluggable strategy for lowering [DeformInfluence] (`INFL`) into Cubism-compatible structures.
 *
 * The default compatibility translator (`CubismInfluenceCompat`) lives in its own isolated file
 * and is discovered dynamically so removing it leaves `:targets:cubism` and the entire project
 * compiling cleanly with automatic fallback to [CubismInfluenceBakeFallback].
 */
internal interface CubismInfluenceStrategy {
	fun lower(ir: RigIR, target: RuntimeTarget, notices: MutableList<ExportNotice>): LoweredInfluences
}

internal object CubismInfluenceLowering {
	private const val COMPAT_CLASS = "io.github.psd2live.targets.cubism.compat.CubismInfluenceCompat"

	private val compatStrategy: CubismInfluenceStrategy? by lazy {
		runCatching {
			Class.forName(COMPAT_CLASS).getDeclaredConstructor().newInstance() as? CubismInfluenceStrategy
		}.getOrNull()
	}

	val isCompatAvailable: Boolean get() = compatStrategy != null

	fun lower(
		ir: RigIR,
		target: RuntimeTarget,
		enableCompat: Boolean,
		notices: MutableList<ExportNotice>,
	): LoweredInfluences {
		val hasInfluences = ir.meshes.any { it.influences.isNotEmpty() }
		val hasLegacyGlues = ir.glues.isNotEmpty()
		if (!hasInfluences && !hasLegacyGlues) {
			return LoweredInfluences(ir, emptyList())
		}
		val strategy = if (enableCompat) compatStrategy ?: CubismInfluenceBakeFallback else CubismInfluenceBakeFallback
		return strategy.lower(ir, target, notices)
	}
}

/**
 * Pure keyform-baking fallback for [DeformInfluence] (`INFL`) when `CubismInfluenceCompat` is
 * disabled or removed.
 *
 * Evaluates each influenced mesh's exact world positions at parameter keyform combinations and
 * inverts them into the mesh's parent deformer space (`KeyGrid<MeshOffsets>` / `BlendBinding<MeshShape>`),
 * emitting zero Cubism seam records.
 */
internal object CubismInfluenceBakeFallback : CubismInfluenceStrategy {
	private const val MAX_GRID_AXES = 3
	private const val MAX_GRID_CELLS = 64
	private const val DELTA_EPS = 1e-4f

	override fun lower(ir: RigIR, target: RuntimeTarget, notices: MutableList<ExportNotice>): LoweredInfluences {
		val paramsById = ir.parameters.associateBy { it.id }
		val defaults = ir.parameters.associate { it.id to it.default }
		val deformerById = ir.deformers.associateBy { it.id }
		val supportsBlendShapes = target.supports(RuntimeFeature.MeshWarpBlendShapes)

		fun collectDeformerChainParams(deformerId: String?, into: MutableSet<String>) {
			var cur = deformerId
			val guard = HashSet<String>()
			while (cur != null && guard.add(cur)) {
				val d = deformerById[cur] ?: break
				when (d) {
					is Deformer.Warp -> {
						d.lattice?.axes?.forEach { into.add(it.parameter) }
						for (b in d.shapes) {
							into.add(b.parameter)
							b.limits.forEach { into.add(it.parameter) }
						}
					}
					is Deformer.Rotation -> {
						d.pivot?.axes?.forEach { into.add(it.parameter) }
						for (b in d.shapes) {
							into.add(b.parameter)
							b.limits.forEach { into.add(it.parameter) }
						}
					}
				}
				cur = d.parent
			}
		}

		fun collectKeysForParam(paramId: String, mesh: Mesh): FloatArray {
			val set = LinkedHashSet<Float>()
			val p = paramsById[paramId]
			if (p != null) {
				set.add(p.min)
				set.add(p.default.coerceIn(p.min, p.max))
				set.add(p.max)
			} else {
				set.add(0f)
			}
			fun addFromGrid(grid: KeyGrid<*>?) {
				grid?.axes?.firstOrNull { it.parameter == paramId }?.keys?.shared()?.forEach { set.add(it) }
			}
			fun addFromShapes(bindings: List<BlendBinding<*>>) {
				for (b in bindings) {
					if (b.parameter == paramId) b.keys.shared().forEach { set.add(it) }
					b.limits.firstOrNull { it.parameter == paramId }?.points?.forEach { set.add(it.value) }
				}
			}
			addFromGrid(mesh.offsets)
			addFromShapes(mesh.shapes)
			for (inf in mesh.influences) {
				addFromGrid(inf.localOffsets)
				inf.intensityChannels.forEach(::addFromGrid)
				for (mod in inf.intensityModulators) {
					addFromGrid(mod.track)
					addFromShapes(mod.shapes)
				}
				addFromShapes(inf.localShapes)
			}
			for (d in ir.deformers) {
				when (d) {
					is Deformer.Warp -> {
						addFromGrid(d.lattice)
						addFromShapes(d.shapes)
					}
					is Deformer.Rotation -> {
						addFromGrid(d.pivot)
						addFromShapes(d.shapes)
					}
				}
			}
			return set.sorted().toFloatArray()
		}

		val bakedMeshes = ir.meshes.map { mesh ->
			if (mesh.influences.isEmpty()) return@map mesh
			bakeSingleMesh(ir, mesh, paramsById, defaults, supportsBlendShapes, ::collectDeformerChainParams, ::collectKeysForParam, notices)
		}

		return LoweredInfluences(
			ir = ir.copy(meshes = bakedMeshes, glues = emptyList()),
			seams = emptyList(),
		)
	}

	internal fun bakeSingleMesh(
		ir: RigIR,
		mesh: Mesh,
		paramsById: Map<String, io.github.psd2live.format.model.Parameter> = ir.parameters.associateBy { it.id },
		defaults: Map<String, Float> = ir.parameters.associate { it.id to it.default },
		supportsBlendShapes: Boolean = true,
		collectDeformerChainParams: (String?, MutableSet<String>) -> Unit = { deformerId, into ->
			val byId = ir.deformers.associateBy { it.id }
			var cur = deformerId
			val guard = HashSet<String>()
			while (cur != null && guard.add(cur)) {
				val d = byId[cur] ?: break
				when (d) {
					is Deformer.Warp -> {
						d.lattice?.axes?.forEach { into.add(it.parameter) }
						for (b in d.shapes) {
							into.add(b.parameter)
							b.limits.forEach { into.add(it.parameter) }
						}
					}
					is Deformer.Rotation -> {
						d.pivot?.axes?.forEach { into.add(it.parameter) }
						for (b in d.shapes) {
							into.add(b.parameter)
							b.limits.forEach { into.add(it.parameter) }
						}
					}
				}
				cur = d.parent
			}
		},
		collectKeysForParam: (String, Mesh) -> FloatArray = { pid, m ->
			defaultCollectKeysForParam(ir, paramsById, pid, m)
		},
		notices: MutableList<ExportNotice> = ArrayList(),
	): Mesh {
		val geo = mesh.geometry ?: return mesh.copy(influences = emptyList())
		val base = geo.positions.shared()
		val vertexCount = base.size / 2
		if (vertexCount == 0) return mesh.copy(influences = emptyList())

		val defaultValue: (String) -> Float = { defaults[it] ?: 0f }
		val relevantParams = LinkedHashSet<String>()
		mesh.offsets?.axes?.forEach { relevantParams.add(it.parameter) }
		collectDeformerChainParams(mesh.parent, relevantParams)
		for (inf in mesh.influences) {
			when (val src = inf.source) {
				is InfluenceSource.DeformerChain -> collectDeformerChainParams(src.deformerId, relevantParams)
				is InfluenceSource.Bone -> Unit
			}
			inf.localOffsets?.axes?.forEach { relevantParams.add(it.parameter) }
			inf.localShapes.forEach { relevantParams.add(it.parameter) }
			inf.intensityChannels.forEach { track -> track.axes.forEach { relevantParams.add(it.parameter) } }
			for (mod in inf.intensityModulators) {
				mod.track?.axes?.forEach { relevantParams.add(it.parameter) }
				for (b in mod.shapes) {
					relevantParams.add(b.parameter)
					b.limits.forEach { relevantParams.add(it.parameter) }
				}
			}
		}

		val evalIrNoShapes = ir.copy(meshes = listOf(mesh.copy(shapes = emptyList())), glues = emptyList(), surfaceSlices = emptyList())
		val allVertices = (0 until vertexCount).toSet()

		fun deltasFor(evalTarget: RigIR, pose: Map<String, Float>): FloatArray {
			val evaluated = IrDeformationEvaluator.evaluate(evalTarget, pose)
			val worldYNeg = evaluated.worldPositions[mesh.id] ?: return FloatArray(base.size)
			val paramFn: (String) -> Float = { id ->
				val raw = pose[id] ?: defaults[id] ?: 0f
				paramsById[id]?.let { normalizeParameterValue(it, raw) } ?: raw
			}
			val worlds = buildTransformWorlds(ir.deformers, ir.bones, paramFn, defaultValue)
			val parentWorld = mesh.parent?.let { worlds[it] }
			val local = IrMeshSpaceMapping(parentWorld).worldToLocal(worldYNeg, base, allVertices)
			return FloatArray(local.size) { i -> local[i] - base[i] }
		}

		val existingOffsetParams = mesh.offsets?.axes?.mapTo(HashSet()) { it.parameter }.orEmpty()
		val blendParams = if (supportsBlendShapes) {
			relevantParams.filter { pid -> paramsById[pid]?.blend == true && pid !in existingOffsetParams }.toSet()
		} else {
			emptySet()
		}
		val candidateGridParams = relevantParams.filter { it !in blendParams }
		val gridParams = candidateGridParams.take(MAX_GRID_AXES)
		if (candidateGridParams.size > MAX_GRID_AXES) {
			notices.add(
				ExportNotice.UnsupportedChange(
					category = ExportEntityCategory.Drawable,
					subject = mesh.id,
					reason = ExportNoticeReason.KeyformAxesTruncated(
						droppedParameterIds = candidateGridParams.drop(MAX_GRID_AXES),
						maxAxes = MAX_GRID_AXES,
					),
				),
			)
		}
		val restDeltas = deltasFor(evalIrNoShapes, emptyMap())

		val newOffsets: KeyGrid<MeshOffsets>? = if (gridParams.isEmpty()) {
			if (restDeltas.any { abs(it) > DELTA_EPS }) KeyGrid.single(MeshOffsets(Floats.wrap(restDeltas))) else null
		} else {
			val rawKeys = LinkedHashMap<String, FloatArray>()
			for (pid in gridParams) rawKeys[pid] = collectKeysForParam(pid, mesh)
			val axes = thinToBudget(rawKeys, defaults, MAX_GRID_CELLS)
			val coords = cartesian(axes)
			var anyNonZero = false
			val cells = coords.map { coord ->
				val pose = HashMap<String, Float>(axes.size)
				for (a in axes.indices) pose[axes[a].parameter] = axes[a].keys[coord[a]]
				val deltas = deltasFor(evalIrNoShapes, pose)
				if (!anyNonZero && deltas.any { abs(it) > DELTA_EPS }) anyNonZero = true
				KeyCell(Ints.wrap(coord), MeshOffsets(Floats.wrap(deltas)))
			}
			if (anyNonZero) KeyGrid(axes, cells) else null
		}

		val oldRefDeltas = meshGridDefaultDeltas(mesh, defaultValue)
		val newRefDeltas = newOffsets?.let { meshGridDefaultDeltas(mesh.copy(offsets = it), defaultValue) }
		val refDrawOrder = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, defaultValue)
		val refOpacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, defaultValue)
		val refMultiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, defaultValue)
		val refScreen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, defaultValue)

		val newShapes = ArrayList<BlendBinding<MeshShape>>(mesh.shapes.size + blendParams.size)
		val mergedParams = HashSet<String>()
		for (existing in mesh.shapes) {
			val pid = existing.parameter
			if (pid !in blendParams) {
				// Adjust existing BlendShape deltas when newOffsets or static influences shift the default pose.
				val adjustedShapes = existing.shapes.mapIndexed { idx, form ->
					if (form == null || idx == existing.neutralIndex) {
						form
					} else {
						val oldDeltas = form.deltas.shared()
						val fullDeltas = FloatArray(base.size) { i ->
							if (i < oldDeltas.size) oldDeltas[i] else (oldRefDeltas?.getOrNull(i) ?: 0f)
						}
						val shapeEvalIr = ir.copy(
							meshes = listOf(
								mesh.copy(
									offsets = KeyGrid.single(MeshOffsets(Floats.wrap(fullDeltas))),
									shapes = emptyList(),
								),
							),
							glues = emptyList(),
							surfaceSlices = emptyList(),
						)
						val shapedDeltas = deltasFor(shapeEvalIr, emptyMap())
						val adjusted = FloatArray(base.size) { i ->
							(shapedDeltas[i] - restDeltas[i]) + (newRefDeltas?.getOrNull(i) ?: 0f)
						}
						form.copy(deltas = Floats.wrap(adjusted))
					}
				}
				newShapes.add(existing.copy(shapes = adjustedShapes))
				continue
			}

			// Merge colliding blend-parameter influences with the existing BlendBinding instead of skipping.
			mergedParams.add(pid)
			val infKeys = collectKeysForParam(pid, mesh)
			val mergedKeys = (existing.keys.shared().toList() + infKeys.toList()).distinct().sorted().toFloatArray()
			val def = existing.keys.shared().getOrNull(existing.neutralIndex) ?: defaults[pid] ?: 0f
			val neutralIdx = mergedKeys.indexOfFirst { abs(it - def) < 1e-4f }.takeIf { it >= 0 } ?: 0
			val evalIrWithExisting = ir.copy(
				meshes = listOf(mesh.copy(shapes = listOf(existing.copy(limits = emptyList())))),
				glues = emptyList(),
				surfaceSlices = emptyList(),
			)
			val mergedShapes = mergedKeys.indices.map { idx ->
				if (idx == neutralIdx) {
					null
				} else {
					val value = mergedKeys[idx]
					val poseDeltas = deltasFor(evalIrWithExisting, mapOf(pid to value))
					val combined = FloatArray(base.size) { i ->
						(poseDeltas[i] - restDeltas[i]) + (newRefDeltas?.getOrNull(i) ?: 0f)
					}
					val channels = sampleShapeChannels(existing, value, refDrawOrder, refOpacity, refMultiply, refScreen)
					MeshShape(
						deltas = Floats.wrap(combined),
						drawOrder = channels.drawOrder,
						opacity = channels.opacity,
						multiply = channels.multiply,
						screen = channels.screen,
					)
				}
			}
			newShapes.add(existing.copy(keys = Floats.wrap(mergedKeys), neutralIndex = neutralIdx, shapes = mergedShapes))
		}

		for (pid in blendParams) {
			if (pid in mergedParams) continue
			val keys = collectKeysForParam(pid, mesh)
			val def = defaults[pid] ?: 0f
			val neutralIdx = keys.indexOfFirst { abs(it - def) < 1e-4f }.takeIf { it >= 0 } ?: 0
			var anyNonZero = false
			val shapes = keys.indices.map { idx ->
				if (idx == neutralIdx) {
					null
				} else {
					val poseDeltas = deltasFor(evalIrNoShapes, mapOf(pid to keys[idx]))
					val withRef = FloatArray(base.size) { i ->
						val diff = poseDeltas[i] - restDeltas[i]
						if (!anyNonZero && abs(diff) > DELTA_EPS) anyNonZero = true
						diff + (newRefDeltas?.getOrNull(i) ?: 0f)
					}
					MeshShape(Floats.wrap(withRef), refDrawOrder, refOpacity, refMultiply, refScreen)
				}
			}
			if (anyNonZero) newShapes.add(BlendBinding(pid, Floats.wrap(keys), neutralIdx, shapes))
		}

		return mesh.copy(offsets = newOffsets, shapes = newShapes, influences = emptyList())
	}

	private class SampledShapeChannels(
		val drawOrder: Float,
		val opacity: Float,
		val multiply: Rgb,
		val screen: Rgb,
	)

	private fun sampleShapeChannels(
		binding: BlendBinding<MeshShape>,
		value: Float,
		refDrawOrder: Float,
		refOpacity: Float,
		refMultiply: Rgb,
		refScreen: Rgb,
	): SampledShapeChannels {
		var drawOrder = refDrawOrder
		var opacity = refOpacity
		var mr = refMultiply.red
		var mg = refMultiply.green
		var mb = refMultiply.blue
		var sr = refScreen.red
		var sg = refScreen.green
		var sb = refScreen.blue
		val keys = binding.keys.shared()
		if (keys.size >= 2) {
			var lo = 0
			while (lo + 1 < keys.size && keys[lo + 1] <= value) lo++
			val span = if (lo + 1 < keys.size) keys[lo + 1] - keys[lo] else 0f
			val frac = when {
				value <= keys[0] -> 0f
				lo + 1 >= keys.size -> 0f
				span > 0f -> (value - keys[lo]) / span
				else -> 0f
			}
			fun accumulate(idx: Int, w: Float) {
				if (idx == binding.neutralIndex || w <= 0f) return
				val form = binding.shapes.getOrNull(idx) ?: return
				drawOrder += w * (form.drawOrder - refDrawOrder)
				opacity += w * (form.opacity - refOpacity)
				mr += w * (form.multiply.red - refMultiply.red)
				mg += w * (form.multiply.green - refMultiply.green)
				mb += w * (form.multiply.blue - refMultiply.blue)
				sr += w * (form.screen.red - refScreen.red)
				sg += w * (form.screen.green - refScreen.green)
				sb += w * (form.screen.blue - refScreen.blue)
			}
			accumulate(lo, 1f - frac)
			if (frac > 0f) accumulate(lo + 1, frac)
		}
		return SampledShapeChannels(drawOrder, opacity, Rgb(mr, mg, mb), Rgb(sr, sg, sb))
	}

	private fun defaultCollectKeysForParam(
		ir: RigIR,
		paramsById: Map<String, io.github.psd2live.format.model.Parameter>,
		paramId: String,
		mesh: Mesh,
	): FloatArray {
		val set = LinkedHashSet<Float>()
		val p = paramsById[paramId]
		if (p != null) {
			set.add(p.min)
			set.add(p.default.coerceIn(p.min, p.max))
			set.add(p.max)
		} else {
			set.add(0f)
		}
		fun addFromGrid(grid: KeyGrid<*>?) {
			grid?.axes?.firstOrNull { it.parameter == paramId }?.keys?.shared()?.forEach { set.add(it) }
		}
		fun addFromShapes(bindings: List<BlendBinding<*>>) {
			for (b in bindings) {
				if (b.parameter == paramId) b.keys.shared().forEach { set.add(it) }
				b.limits.firstOrNull { it.parameter == paramId }?.points?.forEach { set.add(it.value) }
			}
		}
		addFromGrid(mesh.offsets)
		addFromShapes(mesh.shapes)
		for (inf in mesh.influences) {
			addFromGrid(inf.localOffsets)
			inf.intensityChannels.forEach(::addFromGrid)
			for (mod in inf.intensityModulators) {
				addFromGrid(mod.track)
				addFromShapes(mod.shapes)
			}
			addFromShapes(inf.localShapes)
		}
		for (d in ir.deformers) {
			when (d) {
				is Deformer.Warp -> {
					addFromGrid(d.lattice)
					addFromShapes(d.shapes)
				}
				is Deformer.Rotation -> {
					addFromGrid(d.pivot)
					addFromShapes(d.shapes)
				}
			}
		}
		return set.sorted().toFloatArray()
	}

	private fun thinToBudget(keysByParam: Map<String, FloatArray>, defaults: Map<String, Float>, maxCells: Int): List<KeyAxis> {
		val lists = keysByParam.mapValues { (_, arr) -> arr.toMutableList() }
		fun total(): Long = lists.values.fold(1L) { acc, l -> if (acc > maxCells) acc else acc * l.size }
		while (total() > maxCells) {
			val densest = lists.entries.maxByOrNull { it.value.size } ?: break
			if (densest.value.size <= 3) break
			val def = defaults[densest.key] ?: 0f
			val list = densest.value
			var dropIdx = -1
			var bestSpan = Float.MAX_VALUE
			for (i in 1 until list.size - 1) {
				if (abs(list[i] - def) < 1e-4f) continue
				val span = list[i + 1] - list[i - 1]
				if (span < bestSpan) { bestSpan = span; dropIdx = i }
			}
			if (dropIdx < 0) break
			list.removeAt(dropIdx)
		}
		return lists.map { (pid, l) -> KeyAxis(pid, Floats.wrap(l.toFloatArray())) }
	}

	private fun cartesian(axes: List<KeyAxis>): List<IntArray> {
		val total = axes.fold(1) { acc, axis -> acc * axis.keys.size }
		return List(total) { linear ->
			var rem = linear
			IntArray(axes.size) { a ->
				val size = axes[a].keys.size
				(rem % size).also { rem /= size }
			}
		}
	}
}
