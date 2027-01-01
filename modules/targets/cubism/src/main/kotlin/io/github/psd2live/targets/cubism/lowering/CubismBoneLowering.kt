/**
 * Late-lowers native bones and bone deform influences into Cubism nested rotation deformers
 * and corrective BlendShape/keyform grids.
 */
package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bone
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
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Pivot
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

	fun lower(
		ir: RigIR,
		target: RuntimeTarget,
		notices: MutableList<ExportNotice> = ArrayList(),
	): RigIR {
		val hasBones = ir.bones.isNotEmpty()
		val hasBoneInfluences = ir.meshes.any { m -> m.influences.any { it.source is InfluenceSource.Bone } }
		if (!hasBones && !hasBoneInfluences) return ir

		val rawBoneById = ir.bones.associateBy { it.id }
		val deformerById = ir.deformers.associateBy { it.id }
		fun isBoneEffectivelyEnabled(boneId: String): Boolean {
			var cur: String? = boneId
			val guard = HashSet<String>()
			while (cur != null && guard.add(cur)) {
				val b = rawBoneById[cur] ?: break
				if (!b.enabled) return false
				cur = b.parent
			}
			return true
		}
		val activeBones = ir.bones.filter { isBoneEffectivelyEnabled(it.id) }
		val boneById = activeBones.associateBy { it.id }
		val existingDeformerIds = deformerById.keys
		val loweredRotations = ArrayList<Deformer.Rotation>(activeBones.size)
		for (bone in activeBones) {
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
		val defaultValue: (String) -> Float = { defaults[it] ?: 0f }
		val supportsBlendShapes = target.supports(RuntimeFeature.MeshWarpBlendShapes)
		val allDeformers = ir.deformers + loweredRotations

		// Precompute which parameters drive each transform node (bone or deformer) directly.
		val ownNodeParams = HashMap<String, Set<String>>()
		fun ownParamsOf(nodeId: String): Set<String> = ownNodeParams.getOrPut(nodeId) {
			val collected = LinkedHashSet<String>()
			val bone = boneById[nodeId]
			if (bone != null) {
				bone.pivot?.axes?.forEach { collected.add(it.parameter) }
				for (shape in bone.shapes) {
					collected.add(shape.parameter)
					shape.limits.forEach { collected.add(it.parameter) }
				}
			} else {
				when (val d = deformerById[nodeId]) {
					is Deformer.Warp -> {
						d.lattice?.axes?.forEach { collected.add(it.parameter) }
						for (shape in d.shapes) {
							collected.add(shape.parameter)
							shape.limits.forEach { collected.add(it.parameter) }
						}
					}
					is Deformer.Rotation -> {
						d.pivot?.axes?.forEach { collected.add(it.parameter) }
						for (shape in d.shapes) {
							collected.add(shape.parameter)
							shape.limits.forEach { collected.add(it.parameter) }
						}
					}
					null -> Unit
				}
			}
			collected
		}

		fun transformParentOf(nodeId: String): String? =
			boneById[nodeId]?.parent ?: deformerById[nodeId]?.parent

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

		fun transformAncestors(nodeId: String?): Set<String> {
			if (nodeId == null) return emptySet()
			val set = LinkedHashSet<String>()
			var cur: String? = nodeId
			while (cur != null && (cur in boneById || cur in deformerById) && set.add(cur)) {
				cur = transformParentOf(cur)
			}
			return set
		}

		// Evaluate pre-influence default pose once for base geometry rebasing.
		val normalizedDefaultValue: (String) -> Float = { id ->
			val raw = defaults[id] ?: 0f
			paramsById[id]?.let { normalizeParameterValue(it, raw) } ?: raw
		}
		val restWorlds = buildTransformWorlds(allDeformers, emptyList(), normalizedDefaultValue, defaultValue)

		val loweredMeshes = ir.meshes.map { mesh ->
			val boneInfluences = mesh.influences.filter {
				val src = it.source
				src is InfluenceSource.Bone && src.boneId in boneById
			}
			val otherInfluences = mesh.influences.filterNot { it.source is InfluenceSource.Bone }
			if (boneInfluences.isEmpty()) {
				return@map if (otherInfluences.size == mesh.influences.size) mesh else mesh.copy(influences = otherInfluences)
			}
			val geo = mesh.geometry ?: return@map mesh
			val vertexCount = geo.positions.size / 2
			if (vertexCount == 0) return@map mesh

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
			val homeAncestors = transformAncestors(homeBoneId)
			val oldParentAncestors = transformAncestors(mesh.parent)

			// 2. Build a single-mesh IR slice containing ONLY this mesh (without existing blend shapes,
			// which are space-converted separately) + its bone influences for exact corrective evaluation.
			val evalIr = ir.copy(
				meshes = listOf(mesh.copy(shapes = emptyList(), influences = boneInfluences)),
				glues = emptyList(),
				surfaceSlices = emptyList(),
			)
			val restPose = IrDeformationEvaluator.evaluate(evalIr, emptyMap())
			val restWorldYNeg = restPose.worldPositions[mesh.id] ?: return@map mesh.copy(influences = otherInfluences)

			// Invert rest world into home bone's local space.
			val allVertexSet = (0 until vertexCount).toSet()
			val seedZeros = FloatArray(vertexCount * 2)
			val homeRestLocal = IrMeshSpaceMapping(homeRestWorld).worldToLocal(restWorldYNeg, seedZeros, allVertexSet)

			// 3. Identify moving bones/deformers relative to home & their driving parameters.
			val movingParams = LinkedHashSet<String>()
			val perVertexParams = Array(vertexCount) { HashSet<String>() }
			val vertexTotalBoneWeight = FloatArray(vertexCount)
			var hasDynamicBoneIntensity = false
			for (inf in boneInfluences) {
				val bid = (inf.source as InfluenceSource.Bone).boneId
				val chain = transformAncestors(bid)
				val relativeNodes = (chain - homeAncestors) + (homeAncestors - chain)
				if (inf.intensityChannels.isNotEmpty() || inf.intensityModulators.isNotEmpty()) hasDynamicBoneIntensity = true
				val pSet = LinkedHashSet<String>()
				for (rn in relativeNodes) pSet.addAll(ownParamsOf(rn))
				for (track in inf.intensityChannels) track.axes.forEach { pSet.add(it.parameter) }
				for (mod in inf.intensityModulators) {
					mod.track?.axes?.forEach { pSet.add(it.parameter) }
					for (b in mod.shapes) {
						pSet.add(b.parameter)
						b.limits.forEach { pSet.add(it.parameter) }
					}
				}
				val sparse = inf.vertexIndices.shared()
				val weights = inf.weights.shared()
				val count = if (sparse.isNotEmpty()) sparse.size else vertexCount
				for (i in 0 until count) {
					if (i >= weights.size) continue
					val w = abs(weights[i] * inf.intensity)
					if (w < 1e-6f) continue
					val v = if (sparse.isNotEmpty()) sparse[i] else i
					if (v in 0 until vertexCount) {
						vertexTotalBoneWeight[v] += w
						if (pSet.isNotEmpty()) perVertexParams[v].addAll(pSet)
					}
				}
				if (pSet.isNotEmpty()) movingParams.addAll(pSet)
			}

			// Include parameters from any non-shared ancestors of the old mesh parent deformer.
			val oldParentOnlyNodes = oldParentAncestors - homeAncestors
			if (oldParentOnlyNodes.isNotEmpty()) {
				val oldParentParams = LinkedHashSet<String>()
				for (n in oldParentOnlyNodes) oldParentParams.addAll(ownParamsOf(n))
				if (oldParentParams.isNotEmpty()) {
					movingParams.addAll(oldParentParams)
					for (v in 0 until vertexCount) perVertexParams[v].addAll(oldParentParams)
				}
			}

			// If any vertex is unbound or partially bound (< 1), home bone ancestors not shared with the
			// old parent move the mesh frame faster than the vertex's skinning weight, so sample them too.
			val homeOnlyNodes = homeAncestors - oldParentAncestors
			if (homeOnlyNodes.isNotEmpty()) {
				val partialVertices = ArrayList<Int>()
				for (v in 0 until vertexCount) {
					if (hasDynamicBoneIntensity || abs(vertexTotalBoneWeight[v] - 1f) > 1e-4f) {
						partialVertices.add(v)
					}
				}
				if (partialVertices.isNotEmpty()) {
					val homeOnlyParams = LinkedHashSet<String>()
					for (n in homeOnlyNodes) homeOnlyParams.addAll(ownParamsOf(n))
					if (homeOnlyParams.isNotEmpty()) {
						movingParams.addAll(homeOnlyParams)
						for (v in partialVertices) perVertexParams[v].addAll(homeOnlyParams)
					}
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
			val candidateGridParams = movingParams.filter { it !in blendParams }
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

			fun evalLocalDeltasFor(evalTarget: RigIR, pose: Map<String, Float>): FloatArray {
				val evaluated = IrDeformationEvaluator.evaluate(evalTarget, pose)
				val worldYNeg = evaluated.worldPositions[mesh.id] ?: return FloatArray(vertexCount * 2)
				val paramFn: (String) -> Float = { id ->
					val raw = pose[id] ?: defaults[id] ?: 0f
					paramsById[id]?.let { normalizeParameterValue(it, raw) } ?: raw
				}
				val worldsAtPose = buildTransformWorlds(allDeformers, emptyList(), paramFn, defaultValue)
				val homeWorldAtPose = worldsAtPose[homeBoneId] ?: homeRestWorld
				val localAtPose = IrMeshSpaceMapping(homeWorldAtPose).worldToLocal(worldYNeg, homeRestLocal, allVertexSet)
				return FloatArray(localAtPose.size) { i -> localAtPose[i] - homeRestLocal[i] }
			}

			fun evalLocalDeltasAt(pose: Map<String, Float>): FloatArray = evalLocalDeltasFor(evalIr, pose)

			fun sampleKeysFor(paramId: String): FloatArray {
				val p = paramsById[paramId] ?: return floatArrayOf(0f)
				val def = p.default.coerceIn(p.min, p.max)
				val belowRange = def - p.min
				val aboveRange = p.max - def
				fun fitSide(limit: Float, span: Float): Int {
					if (span < 1e-4f) return 0
					val maxSteps = if (span > MIN_STEP_DEGREES) ceil(span / MIN_STEP_DEGREES).toInt().coerceIn(2, 8) else 8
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

			// 5. Rebase existing mesh.shapes from old parent space into homeBoneId space through the exact
			// default-pose skinning pipeline, then merge corrective BlendBinding<MeshShape> for uncoupled
			// blendParams (Cubism 5.0+).
			val oldRefDeltas = meshGridDefaultDeltas(mesh, defaultValue)
			val newRefDeltas = newOffsets?.let { grid ->
				meshGridDefaultDeltas(mesh.copy(offsets = grid), defaultValue)
			}
			val refDrawOrder = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, defaultValue)
			val refOpacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, defaultValue)
			val refMultiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, defaultValue)
			val refScreen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, defaultValue)
			val homeMapping = IrMeshSpaceMapping(homeRestWorld)
			val rawExistingByParam = mesh.shapes.associateBy { it.parameter }
			val convertedExistingShapes = mesh.shapes.map { binding ->
				binding.copy(
					shapes = binding.shapes.mapIndexed { idx, form ->
						if (form == null || idx == binding.neutralIndex) {
							form
						} else {
							val oldDeltas = form.deltas.shared()
							val fullDeltas = FloatArray(vertexCount * 2) { i ->
								if (i < oldDeltas.size) oldDeltas[i] else (oldRefDeltas?.getOrNull(i) ?: 0f)
							}
							val shapeEvalIr = ir.copy(
								meshes = listOf(
									mesh.copy(
										offsets = KeyGrid.single(MeshOffsets(Floats.wrap(fullDeltas))),
										shapes = emptyList(),
										influences = boneInfluences,
									),
								),
								glues = emptyList(),
								surfaceSlices = emptyList(),
							)
							val worldYNeg = IrDeformationEvaluator.evaluate(shapeEvalIr, emptyMap()).worldPositions[mesh.id]
								?: restWorldYNeg
							val homeLocal = homeMapping.worldToLocal(worldYNeg, homeRestLocal, allVertexSet)
							val converted = FloatArray(vertexCount * 2) { i ->
								(homeLocal[i] - homeRestLocal[i]) + (newRefDeltas?.getOrNull(i) ?: 0f)
							}
							form.copy(deltas = Floats.wrap(converted))
						}
					},
				)
			}

			val existingByParam = convertedExistingShapes.associateBy { it.parameter }
			val newShapes = ArrayList<BlendBinding<MeshShape>>(convertedExistingShapes.size + blendParams.size)
			val mergedParams = HashSet<String>()
			for (existing in convertedExistingShapes) {
				if (existing.parameter !in blendParams) {
					newShapes.add(existing)
					continue
				}
				mergedParams.add(existing.parameter)
				val pid = existing.parameter
				val boneKeys = sampleKeysFor(pid)
				val mergedKeys = (existing.keys.shared().toList() + boneKeys.toList()).distinct().sorted().toFloatArray()
				val def = existing.keys.shared().getOrNull(existing.neutralIndex) ?: defaults[pid] ?: 0f
				val neutralIdx = mergedKeys.indexOfFirst { abs(it - def) < 1e-4f }.takeIf { it >= 0 } ?: 0
				val rawExisting = rawExistingByParam[pid]
				val evalIrWithExisting = if (rawExisting != null) {
					ir.copy(
						meshes = listOf(
							mesh.copy(
								shapes = listOf(rawExisting.copy(limits = emptyList())),
								influences = boneInfluences,
							),
						),
						glues = emptyList(),
						surfaceSlices = emptyList(),
					)
				} else {
					evalIr
				}
				val shapes = mergedKeys.indices.map { idx ->
					if (idx == neutralIdx) {
						null
					} else {
						val value = mergedKeys[idx]
						val combinedRel = evalLocalDeltasFor(evalIrWithExisting, mapOf(pid to value))
						val existingSample = sampleExistingShape(
							existing, value, mesh, newRefDeltas, refDrawOrder, refOpacity, refMultiply, refScreen,
						)
						val combined = FloatArray(vertexCount * 2) { i ->
							combinedRel[i] + (newRefDeltas?.getOrNull(i) ?: 0f)
						}
						MeshShape(
							deltas = Floats.wrap(combined),
							drawOrder = existingSample.drawOrder,
							opacity = existingSample.opacity,
							multiply = existingSample.multiply,
							screen = existingSample.screen,
						)
					}
				}
				newShapes.add(existing.copy(keys = Floats.wrap(mergedKeys), neutralIndex = neutralIdx, shapes = shapes))
			}

			for (pid in blendParams) {
				if (pid in mergedParams || pid in existingByParam) continue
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
						val withRef = if (newRefDeltas == null) deltas else FloatArray(deltas.size) { i ->
							deltas[i] + (newRefDeltas.getOrNull(i) ?: 0f)
						}
						MeshShape(
							deltas = Floats.wrap(withRef),
							drawOrder = refDrawOrder,
							opacity = refOpacity,
							multiply = refMultiply,
							screen = refScreen,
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

	private class SampledMeshShape(
		val deltas: FloatArray,
		val drawOrder: Float,
		val opacity: Float,
		val multiply: Rgb,
		val screen: Rgb,
	)

	private fun sampleExistingShape(
		binding: BlendBinding<MeshShape>,
		value: Float,
		mesh: Mesh,
		refDeltas: FloatArray?,
		refDrawOrder: Float,
		refOpacity: Float,
		refMultiply: Rgb,
		refScreen: Rgb,
	): SampledMeshShape {
		val coordCount = mesh.geometry!!.positions.size
		val outDeltas = FloatArray(coordCount) { i -> refDeltas?.getOrNull(i) ?: 0f }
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
				val fd = form.deltas.shared()
				val n = minOf(coordCount, fd.size)
				for (i in 0 until n) outDeltas[i] += w * (fd[i] - (refDeltas?.getOrNull(i) ?: 0f))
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
		return SampledMeshShape(outDeltas, drawOrder, opacity, Rgb(mr, mg, mb), Rgb(sr, sg, sb))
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
