package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.RuntimeFeature
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.internal.IrDeformationEvaluator
import io.github.psd2live.targets.cubism.internal.IrMeshSpaceMapping
import io.github.psd2live.targets.cubism.internal.buildTransformWorlds
import io.github.psd2live.targets.cubism.internal.normalizeParameterValue
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Late-lowers native [RigIR.bones] and bone [DeformInfluence] bindings into Cubism nested
 * [Deformer.Rotation] nodes + Cubism 5.0 BlendShape corrective keyforms (`< 5.0` regular keyforms).
 *
 * Reuses the proven mathematical strategy from `SkeletonRig`:
 * - 1:1 parent-local [Bone] -> [Deformer.Rotation] hierarchy
 * - Home-bone selection (proximal / highest-load bone)
 * - Uncoupled additive BlendShape separation when supported by [target]
 * - Adaptive chord-tolerance sampling (`TOLERANCE_PX`) within Cubism's 3-axis / keyform budget
 */
internal object CubismBoneLowering {
	private const val TOLERANCE_PX = 0.5f
	private const val MIN_STEP_DEGREES = 5f
	private const val MAX_GRID_AXES = 3
	private const val MAX_GRID_CELLS = 64
	private const val DELTA_EPS = 1e-4f

	fun lower(ir: RigIR, target: RuntimeTarget): RigIR {
		val hasBones = ir.bones.isNotEmpty()
		val hasBoneInfluences = ir.meshes.any { m -> m.influences.any { it.source is InfluenceSource.Bone } }
		if (!hasBones && !hasBoneInfluences) return ir

		val boneById = ir.bones.associateBy { it.id }
		val existingDeformerIds = ir.deformers.mapTo(HashSet()) { it.id }
		val loweredRotations = ArrayList<Deformer.Rotation>(ir.bones.size)
		for (bone in ir.bones) {
			if (bone.id in existingDeformerIds) continue
			loweredRotations.add(
				Deformer.Rotation(
					id = bone.id,
					name = bone.name,
					parent = bone.parent,
					part = bone.part,
					baseAngle = bone.restAngle,
					pivot = bone.pivot ?: KeyGrid.single(Pivot(bone.restX, bone.restY, 0f, 1f)),
					flipX = bone.flipX,
					flipY = bone.flipY,
					selectable = bone.selectable,
					visible = bone.visible,
					enabled = bone.enabled,
					shapes = bone.shapes,
					handleLength = bone.length.takeIf { it.isFinite() && it > 0f },
				),
			)
		}

		val paramsById = ir.parameters.associateBy { it.id }
		val defaults = ir.parameters.associate { it.id to it.default }
		val supportsBlendShapes = target.supports(RuntimeFeature.MeshWarpBlendShapes)
		val allDeformers = ir.deformers + loweredRotations

		// Precompute which parameters drive each bone (directly or via bone ancestors).
		val boneParams = HashMap<String, Set<String>>()
		fun paramsOfBone(boneId: String): Set<String> = boneParams.getOrPut(boneId) {
			val collected = LinkedHashSet<String>()
			var cur: String? = boneId
			val guard = HashSet<String>()
			while (cur != null && guard.add(cur)) {
				val b = boneById[cur] ?: break
				b.pivot?.axes?.forEach { collected.add(it.parameter) }
				b.shapes.forEach { collected.add(it.parameter) }
				cur = b.parent
			}
			collected
		}

		fun boneDepth(boneId: String): Int {
			var depth = 0
			var cur = boneById[boneId]?.parent
			val guard = HashSet<String>()
			while (cur != null && cur in boneById && guard.add(cur)) {
				depth++
				cur = boneById[cur]?.parent
			}
			return depth
		}

		fun boneAncestors(boneId: String): Set<String> {
			val set = LinkedHashSet<String>()
			var cur: String? = boneId
			while (cur != null && cur in boneById && set.add(cur)) {
				cur = boneById[cur]?.parent
			}
			return set
		}

		// Evaluate pre-influence rest pose once for base geometry rebasing.
		val restWorlds = buildTransformWorlds(allDeformers, emptyList(), { defaults[it] ?: 0f }, { defaults[it] ?: 0f })

		val loweredMeshes = ir.meshes.map { mesh ->
			val boneInfluences = mesh.influences.filter { it.source is InfluenceSource.Bone }
			if (boneInfluences.isEmpty()) return@map mesh
			val geo = mesh.geometry ?: return@map mesh
			val vertexCount = geo.positions.size / 2
			if (vertexCount == 0) return@map mesh
			val otherInfluences = mesh.influences.filterNot { it.source is InfluenceSource.Bone }

			// 1. Choose home bone (highest total weight load; break ties by most proximal bone).
			val loadByBone = LinkedHashMap<String, Double>()
			for (inf in boneInfluences) {
				val bid = (inf.source as InfluenceSource.Bone).boneId
				if (bid !in boneById) continue
				val w = inf.weights.shared()
				var sum = 0.0
				for (v in w) sum += abs(v.toDouble())
				loadByBone[bid] = (loadByBone[bid] ?: 0.0) + sum
			}
			if (loadByBone.isEmpty()) return@map mesh.copy(influences = otherInfluences)
			val homeBoneId = loadByBone.entries
				.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { boneDepth(it.key) })
				.first().key

			val homeRestWorld = restWorlds[homeBoneId] ?: return@map mesh.copy(influences = otherInfluences)
			val homeAncestors = boneAncestors(homeBoneId)

			// 2. Build a single-mesh IR slice containing ONLY this mesh + its bone influences for exact evaluation.
			val evalIr = ir.copy(
				meshes = listOf(mesh.copy(influences = boneInfluences)),
				glues = emptyList(),
				surfaceSlices = emptyList(),
			)
			val restPose = IrDeformationEvaluator.evaluate(evalIr, emptyMap())
			val restWorldYNeg = restPose.worldPositions[mesh.id] ?: return@map mesh.copy(influences = otherInfluences)

			// Invert rest world into home bone's local space.
			val allVertexSet = (0 until vertexCount).toSet()
			val seedZeros = FloatArray(vertexCount * 2)
			val homeRestLocal = IrMeshSpaceMapping(homeRestWorld).worldToLocal(restWorldYNeg, seedZeros, allVertexSet)

			// 3. Identify moving bones relative to home & their driving parameters.
			val movingParams = LinkedHashSet<String>()
			val perVertexParams = Array(vertexCount) { HashSet<String>() }
			for (inf in boneInfluences) {
				val bid = (inf.source as InfluenceSource.Bone).boneId
				val chain = boneAncestors(bid)
				val relativeBones = (chain - homeAncestors) + (homeAncestors - chain)
				if (relativeBones.isEmpty() && inf.intensityChannels.isEmpty()) continue
				val pSet = LinkedHashSet<String>()
				for (rb in relativeBones) pSet.addAll(paramsOfBone(rb))
				for (track in inf.intensityChannels) track.axes.forEach { pSet.add(it.parameter) }
				if (pSet.isEmpty()) continue
				movingParams.addAll(pSet)
				val sparse = inf.vertexIndices.shared()
				val weights = inf.weights.shared()
				val count = if (sparse.isNotEmpty()) sparse.size else vertexCount
				for (i in 0 until count) {
					if (i >= weights.size || abs(weights[i]) < 1e-6f) continue
					val v = if (sparse.isNotEmpty()) sparse[i] else i
					if (v in 0 until vertexCount) perVertexParams[v].addAll(pSet)
				}
			}

			// Include any parameters already on the mesh's own offsets grid.
			val existingOffsetParams = mesh.offsets?.axes?.map { it.parameter }.orEmpty()
			movingParams.addAll(existingOffsetParams)

			// Separate blend-shape parameters (already marked blend=true & uncoupled) vs keyform grid parameters.
			val coupledParams = HashSet<String>()
			for (vParams in perVertexParams) {
				if (vParams.size > 1) coupledParams.addAll(vParams)
			}
			val blendParams = if (supportsBlendShapes) {
				movingParams.filter { pid ->
					val p = paramsById[pid]
					p != null && p.blend && pid !in coupledParams && pid !in existingOffsetParams
				}.toSet()
			} else {
				emptySet()
			}
			val gridParams = movingParams.filter { it !in blendParams }.take(MAX_GRID_AXES)

			fun evalLocalDeltasAt(pose: Map<String, Float>): FloatArray {
				val evaluated = IrDeformationEvaluator.evaluate(evalIr, pose)
				val worldYNeg = evaluated.worldPositions[mesh.id] ?: return FloatArray(vertexCount * 2)
				val paramFn: (String) -> Float = { id ->
					val raw = pose[id] ?: defaults[id] ?: 0f
					paramsById[id]?.let { normalizeParameterValue(it, raw) } ?: raw
				}
				val worldsAtPose = buildTransformWorlds(allDeformers, emptyList(), paramFn, { defaults[it] ?: 0f })
				val homeWorldAtPose = worldsAtPose[homeBoneId] ?: homeRestWorld
				val localAtPose = IrMeshSpaceMapping(homeWorldAtPose).worldToLocal(worldYNeg, homeRestLocal, allVertexSet)
				return FloatArray(localAtPose.size) { i -> localAtPose[i] - homeRestLocal[i] }
			}

			fun sampleKeysFor(paramId: String): FloatArray {
				val p = paramsById[paramId] ?: return floatArrayOf(0f)
				val def = p.default.coerceIn(p.min, p.max)
				val belowRange = def - p.min
				val aboveRange = p.max - def
				fun fitSide(limit: Float, span: Float): Int {
					if (span < 1e-4f) return 0
					val maxSteps = ceil(span / MIN_STEP_DEGREES).toInt().coerceIn(1, 8)
					var n = 1
					while (n < maxSteps) {
						var ok = true
						for (s in 0 until n) {
							val aVal = def + (limit - def) * s / n
							val bVal = def + (limit - def) * (s + 1) / n
							val mVal = (aVal + bVal) * 0.5f
							val a = evalLocalDeltasAt(mapOf(paramId to aVal))
							val b = evalLocalDeltasAt(mapOf(paramId to bVal))
							val m = evalLocalDeltasAt(mapOf(paramId to mVal))
							if (!isStraight(a, b, m, TOLERANCE_PX)) {
								ok = false
								break
							}
						}
						if (ok) return n
						n++
					}
					return maxSteps
				}
				val below = fitSide(p.min, belowRange)
				val above = fitSide(p.max, aboveRange)
				val keys = ArrayList<Float>(below + above + 1)
				for (i in below downTo 1) keys.add(def - belowRange * i / below)
				keys.add(def)
				for (i in 1..above) keys.add(def + aboveRange * i / above)
				return keys.distinct().sorted().toFloatArray()
			}

			// 4. Build corrective KeyGrid<MeshOffsets> for gridParams (thinning if > MAX_GRID_CELLS).
			val newOffsets: KeyGrid<MeshOffsets>? = if (gridParams.isEmpty()) {
				null
			} else {
				val rawKeysByParam = LinkedHashMap<String, FloatArray>()
				for (pid in gridParams) rawKeysByParam[pid] = sampleKeysFor(pid)
				val axes = thinAxesToBudget(rawKeysByParam, defaults, MAX_GRID_CELLS)
				val coords = cartesian(axes)
				var anyNonZero = false
				val cells = coords.map { coord ->
					val pose = HashMap<String, Float>(axes.size)
					for (a in axes.indices) pose[axes[a].parameter] = axes[a].keys[coord[a]]
					val deltas = evalLocalDeltasAt(pose)
					if (!anyNonZero && deltas.any { abs(it) > DELTA_EPS }) anyNonZero = true
					KeyCell(Ints.wrap(coord), MeshOffsets(Floats.wrap(deltas)))
				}
				if (anyNonZero) KeyGrid(axes, cells) else null
			}

			// 5. Build corrective BlendBinding<MeshShape> for uncoupled blendParams (Cubism 5.0+).
			val newShapes = ArrayList<BlendBinding<MeshShape>>(mesh.shapes.size + blendParams.size)
			newShapes.addAll(mesh.shapes)
			for (pid in blendParams) {
				val keys = sampleKeysFor(pid)
				val def = defaults[pid] ?: 0f
				val neutralIdx = keys.indexOfFirst { abs(it - def) < 1e-4f }.takeIf { it >= 0 } ?: 0
				var anyNonZero = false
				val shapes = keys.indices.map { idx ->
					if (idx == neutralIdx) {
						null
					} else {
						val deltas = evalLocalDeltasAt(mapOf(pid to keys[idx]))
						if (deltas.any { abs(it) > DELTA_EPS }) anyNonZero = true
						MeshShape(
							deltas = Floats.wrap(deltas),
							drawOrder = mesh.drawOrder,
							opacity = mesh.opacity,
							multiply = mesh.multiply,
							screen = mesh.screen,
						)
					}
				}
				if (anyNonZero) {
					newShapes.add(BlendBinding(pid, Floats.wrap(keys), neutralIdx, shapes))
				}
			}

			mesh.copy(
				parent = homeBoneId,
				geometry = MeshGeometry(Floats.wrap(homeRestLocal), geo.uvs, geo.indices),
				offsets = newOffsets,
				shapes = newShapes,
				influences = otherInfluences,
			)
		}

		return ir.copy(
			deformers = allDeformers,
			bones = emptyList(),
			meshes = loweredMeshes,
		)
	}

	private fun isStraight(a: FloatArray, b: FloatArray, middle: FloatArray, tolerance: Float): Boolean {
		val tolSq = tolerance * tolerance
		var i = 0
		while (i + 1 < middle.size) {
			val dx = middle[i] - (a[i] + b[i]) * 0.5f
			val dy = middle[i + 1] - (a[i + 1] + b[i + 1]) * 0.5f
			if (dx * dx + dy * dy > tolSq) return false
			i += 2
		}
		return true
	}

	private fun thinAxesToBudget(
		keysByParam: Map<String, FloatArray>,
		defaults: Map<String, Float>,
		maxCells: Int,
	): List<KeyAxis> {
		val lists = keysByParam.mapValues { (_, arr) -> arr.toMutableList() }
		fun total(): Long = lists.values.fold(1L) { acc, list -> if (acc > maxCells) acc else acc * list.size }
		while (total() > maxCells) {
			val densest = lists.entries.maxByOrNull { it.value.size } ?: break
			if (densest.value.size <= 3) break
			val def = defaults[densest.key] ?: 0f
			// Drop an interior non-default key closest to its neighbors.
			var dropIdx = -1
			var bestSpan = Float.MAX_VALUE
			val list = densest.value
			for (i in 1 until list.size - 1) {
				if (abs(list[i] - def) < 1e-4f) continue
				val span = list[i + 1] - list[i - 1]
				if (span < bestSpan) {
					bestSpan = span
					dropIdx = i
				}
			}
			if (dropIdx < 0) break
			list.removeAt(dropIdx)
		}
		return lists.map { (pid, list) -> KeyAxis(pid, Floats.wrap(list.toFloatArray())) }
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
