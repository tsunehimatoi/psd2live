package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.RuntimeFeature
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.internal.IrDeformationEvaluator
import io.github.psd2live.targets.cubism.internal.IrMeshSpaceMapping
import io.github.psd2live.targets.cubism.internal.buildTransformWorlds
import io.github.psd2live.targets.cubism.internal.normalizeParameterValue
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
						d.shapes.forEach { into.add(it.parameter) }
					}
					is Deformer.Rotation -> {
						d.pivot?.axes?.forEach { into.add(it.parameter) }
						d.shapes.forEach { into.add(it.parameter) }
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
			addFromGrid(mesh.offsets)
			mesh.shapes.firstOrNull { it.parameter == paramId }?.keys?.shared()?.forEach { set.add(it) }
			for (inf in mesh.influences) {
				addFromGrid(inf.localOffsets)
				inf.intensityChannels.forEach(::addFromGrid)
				inf.localShapes.firstOrNull { it.parameter == paramId }?.keys?.shared()?.forEach { set.add(it) }
			}
			for (d in ir.deformers) {
				when (d) {
					is Deformer.Warp -> {
						addFromGrid(d.lattice)
						d.shapes.firstOrNull { it.parameter == paramId }?.keys?.shared()?.forEach { set.add(it) }
					}
					is Deformer.Rotation -> {
						addFromGrid(d.pivot)
						d.shapes.firstOrNull { it.parameter == paramId }?.keys?.shared()?.forEach { set.add(it) }
					}
				}
			}
			return set.sorted().toFloatArray()
		}

		val bakedMeshes = ir.meshes.map { mesh ->
			if (mesh.influences.isEmpty()) return@map mesh
			bakeSingleMesh(ir, mesh, paramsById, defaults, supportsBlendShapes, ::collectDeformerChainParams, ::collectKeysForParam)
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
						d.shapes.forEach { into.add(it.parameter) }
					}
					is Deformer.Rotation -> {
						d.pivot?.axes?.forEach { into.add(it.parameter) }
						d.shapes.forEach { into.add(it.parameter) }
					}
				}
				cur = d.parent
			}
		},
		collectKeysForParam: (String, Mesh) -> FloatArray = { pid, m ->
			val p = paramsById[pid]
			val s = LinkedHashSet<Float>()
			if (p != null) { s.add(p.min); s.add(p.default.coerceIn(p.min, p.max)); s.add(p.max) } else s.add(0f)
			m.offsets?.axes?.firstOrNull { it.parameter == pid }?.keys?.shared()?.forEach { s.add(it) }
			s.sorted().toFloatArray()
		},
	): Mesh {
		val geo = mesh.geometry ?: return mesh.copy(influences = emptyList())
		val base = geo.positions.shared()
		val vertexCount = base.size / 2
		if (vertexCount == 0) return mesh.copy(influences = emptyList())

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
		}

		val evalIr = ir.copy(meshes = listOf(mesh), glues = emptyList(), surfaceSlices = emptyList())
		val allVertices = (0 until vertexCount).toSet()

		fun deltasAt(pose: Map<String, Float>): FloatArray {
			val evaluated = IrDeformationEvaluator.evaluate(evalIr, pose)
			val worldYNeg = evaluated.worldPositions[mesh.id] ?: return FloatArray(base.size)
			val paramFn: (String) -> Float = { id ->
				val raw = pose[id] ?: defaults[id] ?: 0f
				paramsById[id]?.let { normalizeParameterValue(it, raw) } ?: raw
			}
			val worlds = buildTransformWorlds(ir.deformers, ir.bones, paramFn, { defaults[it] ?: 0f })
			val parentWorld = mesh.parent?.let { worlds[it] }
			val local = IrMeshSpaceMapping(parentWorld).worldToLocal(worldYNeg, base, allVertices)
			return FloatArray(local.size) { i -> local[i] - base[i] }
		}

		val blendParams = if (supportsBlendShapes) {
			relevantParams.filter { pid -> paramsById[pid]?.blend == true }.toSet()
		} else {
			emptySet()
		}
		val gridParams = relevantParams.filter { it !in blendParams }.take(MAX_GRID_AXES)

		val newOffsets: KeyGrid<MeshOffsets>? = if (gridParams.isEmpty()) {
			val restDeltas = deltasAt(emptyMap())
			if (restDeltas.any { abs(it) > DELTA_EPS }) KeyGrid.single(MeshOffsets(Floats.wrap(restDeltas))) else mesh.offsets
		} else {
			val rawKeys = LinkedHashMap<String, FloatArray>()
			for (pid in gridParams) rawKeys[pid] = collectKeysForParam(pid, mesh)
			val axes = thinToBudget(rawKeys, defaults, MAX_GRID_CELLS)
			val coords = cartesian(axes)
			var anyNonZero = false
			val cells = coords.map { coord ->
				val pose = HashMap<String, Float>(axes.size)
				for (a in axes.indices) pose[axes[a].parameter] = axes[a].keys[coord[a]]
				val deltas = deltasAt(pose)
				if (!anyNonZero && deltas.any { abs(it) > DELTA_EPS }) anyNonZero = true
				KeyCell(Ints.wrap(coord), MeshOffsets(Floats.wrap(deltas)))
			}
			if (anyNonZero) KeyGrid(axes, cells) else null
		}

		val newShapes = ArrayList<BlendBinding<MeshShape>>(mesh.shapes.size + blendParams.size)
		val existingShapeParams = mesh.shapes.mapTo(HashSet()) { it.parameter }
		newShapes.addAll(mesh.shapes)
		for (pid in blendParams) {
			if (pid in existingShapeParams) continue
			val keys = collectKeysForParam(pid, mesh)
			val def = defaults[pid] ?: 0f
			val neutralIdx = keys.indexOfFirst { abs(it - def) < 1e-4f }.takeIf { it >= 0 } ?: 0
			var anyNonZero = false
			val shapes = keys.indices.map { idx ->
				if (idx == neutralIdx) null
				else {
					val deltas = deltasAt(mapOf(pid to keys[idx]))
					if (deltas.any { abs(it) > DELTA_EPS }) anyNonZero = true
					MeshShape(Floats.wrap(deltas), mesh.drawOrder, mesh.opacity, mesh.multiply, mesh.screen)
				}
			}
			if (anyNonZero) newShapes.add(BlendBinding(pid, Floats.wrap(keys), neutralIdx, shapes))
		}

		return mesh.copy(offsets = newOffsets, shapes = newShapes, influences = emptyList())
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
