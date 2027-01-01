/** Inverse warp mapping, mesh/canvas coordinate conversion, and legacy glue lifter for RigIR. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RigIR
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val WARP_INVERSE_MAX_ITERATIONS: Int = 20
private const val WARP_INVERSE_JACOBIAN_STEP: Float = 1e-4f
private const val WARP_INVERSE_MAX_STEP: Float = 0.5f
private const val RIGID_INVERSE_MAX_ITERATIONS: Int = 24
private const val LATTICE_CENTRE: Float = 0.5f

/** The squared convergence tolerance for the warp inverse, scaled to [cp]'s bounding extent. */
public fun warpInverseToleranceSquared(cp: FloatArray): Float {
	var minX = Float.MAX_VALUE
	var maxX = -Float.MAX_VALUE
	var minY = Float.MAX_VALUE
	var maxY = -Float.MAX_VALUE
	val pointCount = cp.size / 2
	for (pointIndex in 0 until pointCount) {
		val x = cp[pointIndex * 2]
		val y = cp[pointIndex * 2 + 1]
		minX = minOf(minX, x)
		maxX = maxOf(maxX, x)
		minY = minOf(minY, y)
		maxY = maxOf(maxY, y)
	}
	val span = max(maxX - minX, maxY - minY)
	val tolerance = max(1e-5f * span, 1e-6f)
	return tolerance * tolerance
}

/** Remaps one `(u, v)` point from [cpOld] to [cpNew] preserving its parent-space position. */
public fun warpRemapPoint(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): Pair<Float, Float> {
	warpApply(cpOld, cols, rows, bilinear, u, v, scratch, 0)
	val targetX = scratch[0]
	val targetY = scratch[1]
	var currentU = u
	var currentV = v
	var bestU = currentU
	var bestV = currentV
	var bestErrorSquared = Float.MAX_VALUE
	val h = WARP_INVERSE_JACOBIAN_STEP
	for (iteration in 0 until RIGID_INVERSE_MAX_ITERATIONS) {
		warpApply(cpNew, cols, rows, bilinear, currentU, currentV, scratch, 0)
		val resX = scratch[0] - targetX
		val resY = scratch[1] - targetY
		val err = resX * resX + resY * resY
		if (err < bestErrorSquared) {
			bestErrorSquared = err
			bestU = currentU
			bestV = currentV
		}
		if (err <= toleranceSquared) break
		warpApply(cpNew, cols, rows, bilinear, currentU + h, currentV, scratch, 0)
		val dxDu = (scratch[0] - targetX - resX) / h
		val dyDu = (scratch[1] - targetY - resY) / h
		warpApply(cpNew, cols, rows, bilinear, currentU, currentV + h, scratch, 0)
		val dxDv = (scratch[0] - targetX - resX) / h
		val dyDv = (scratch[1] - targetY - resY) / h
		val det = dxDu * dyDv - dxDv * dyDu
		if (abs(det) < 1e-12f) break
		currentU += (-resX * dyDv + dxDv * resY) / det
		currentV += (-resY * dxDu + dyDu * resX) / det
	}
	return Pair(bestU, bestV)
}

/** Remaps interleaved `(u, v)` points from [cpOld] to [cpNew] preserving parent-space positions. */
public fun warpRemapPoints(
	cpOld: FloatArray,
	cpNew: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	points: FloatArray,
	scratch: FloatArray = FloatArray(2),
	toleranceSquared: Float = warpInverseToleranceSquared(cpNew),
): FloatArray {
	val out = FloatArray(points.size)
	for (i in points.indices step 2) {
		val (nu, nv) = warpRemapPoint(cpOld, cpNew, cols, rows, bilinear, points[i], points[i + 1], scratch, toleranceSquared)
		out[i] = nu
		out[i + 1] = nv
	}
	return out
}

private const val LEGACY_LIFT_WEIGHT_EPS: Float = 1e-7f

private data class LegacyLiftTermKey(
	val originMesh: String,
	val originVertex: Int,
	val channelIds: List<Int>,
)

private data class LegacyLiftTermMeta(
	val weight: Float,
	val groupId: String?,
	val order: Int,
)

private data class LegacyLiftBucketKey(
	val originMesh: String,
	val channelIds: List<Int>,
	val groupId: String?,
	val order: Int,
)

private data class LegacyLiftVertexEntry(
	val targetVertex: Int,
	val originVertex: Int,
	val weight: Float,
)

/**
 * Lifts any legacy cross-mesh bindings (`ir.glues`) once at load/prepare time into per-mesh
 * independent [DeformInfluence] (`WEIGHTED_SUM`) entries via exact symbolic linear expansion.
 */
public fun liftLegacyGlues(
	ir: RigIR,
	channelOverrides: Map<Pair<String, Channel>, ChannelValue> = emptyMap(),
	maxTermsPerVertex: Int = Int.MAX_VALUE,
	maxTotalTerms: Int = Int.MAX_VALUE,
): RigIR {
	if (ir.glues.isEmpty()) return ir
	val meshById = ir.meshes.associateBy { it.id }
	val dynamicChannels = ArrayList<KeyGrid<ChannelValue>>()
	val state = HashMap<String, HashMap<Int, MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>>>()
	var totalTerms = 0

	fun exprOf(meshId: String, vertex: Int): MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta> {
		val byVertex = state.getOrPut(meshId) { HashMap() }
		return byVertex.getOrPut(vertex) {
			totalTerms++
			LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>().apply {
				put(LegacyLiftTermKey(meshId, vertex, emptyList()), LegacyLiftTermMeta(1f, null, -1))
			}
		}
	}

	fun mergeInto(
		target: MutableMap<LegacyLiftTermKey, LegacyLiftTermMeta>,
		key: LegacyLiftTermKey,
		deltaWeight: Float,
		groupId: String?,
		order: Int,
		targetMesh: String,
		targetVertex: Int,
		activeGlueId: String,
		activeGlueIndex: Int,
		prevVertexTerms: Int,
	) {
		if (abs(deltaWeight) < LEGACY_LIFT_WEIGHT_EPS) return
		val prev = target[key]
		if (prev == null) {
			if (target.size >= maxTermsPerVertex) {
				throw IllegalStateException(
					"Legacy glue lifting exceeded maximum $maxTermsPerVertex symbolic terms on mesh '$targetMesh' vertex $targetVertex " +
						"while lifting glue '$activeGlueId' (index $activeGlueIndex); chained dynamic glues cause exponential expansion",
				)
			}
			if (totalTerms - prevVertexTerms + target.size >= maxTotalTerms) {
				throw IllegalStateException(
					"Legacy glue lifting exceeded maximum $maxTotalTerms total symbolic terms while lifting glue '$activeGlueId' " +
						"(index $activeGlueIndex) on mesh '$targetMesh' vertex $targetVertex",
				)
			}
			target[key] = LegacyLiftTermMeta(deltaWeight, groupId, order)
		} else {
			val nextWeight = prev.weight + deltaWeight
			if (abs(nextWeight) < LEGACY_LIFT_WEIGHT_EPS) {
				target.remove(key)
			} else {
				target[key] = LegacyLiftTermMeta(nextWeight, prev.groupId ?: groupId, if (prev.order >= 0) prev.order else order)
			}
		}
	}

	for ((glueIndex, glue) in ir.glues.withIndex()) {
		val meshA = meshById[glue.meshA] ?: continue
		val meshB = meshById[glue.meshB] ?: continue
		val vertCountA = (meshA.geometry?.positions?.size ?: 0) / 2
		val vertCountB = (meshB.geometry?.positions?.size ?: 0) / 2
		if (vertCountA == 0 || vertCountB == 0 || glue.pairs.isEmpty()) continue

		val groupId = glue.id?.takeIf { it.isNotEmpty() } ?: "Seam_${glue.meshA}_${glue.meshB}_$glueIndex"
		val override = channelOverrides.takeIf { it.isNotEmpty() }?.let {
			glue.id?.let { id -> it[id to Channel.GLUE_INTENSITY] }
				?: it["${glue.meshA}->${glue.meshB}" to Channel.GLUE_INTENSITY]
		} as? ChannelValue.Scalar
		val dynamicTrack = if (override != null) null else glue.channels[Channel.GLUE_INTENSITY]
		val dynamicChannelId = if (dynamicTrack != null) {
			dynamicChannels.add(dynamicTrack)
			dynamicChannels.lastIndex
		} else {
			-1
		}
		val staticIntensity = when {
			override != null -> override.value
			dynamicTrack == null -> glue.intensity
			else -> 1f
		}
		if (dynamicTrack == null && abs(staticIntensity) < LEGACY_LIFT_WEIGHT_EPS) continue

		for (pair in glue.pairs) {
			if (pair.a !in 0 until vertCountA || pair.b !in 0 until vertCountB) continue
			if (abs(pair.weightA) < LEGACY_LIFT_WEIGHT_EPS && abs(pair.weightB) < LEGACY_LIFT_WEIGHT_EPS) continue

			val snapA = exprOf(glue.meshA, pair.a).toMap()
			val snapB = exprOf(glue.meshB, pair.b).toMap()

			fun applyUpdate(
				targetMesh: String,
				targetVertex: Int,
				selfSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
				otherSnap: Map<LegacyLiftTermKey, LegacyLiftTermMeta>,
				weight: Float,
			) {
				if (abs(weight) < LEGACY_LIFT_WEIGHT_EPS) return
				val byVertex = state.getOrPut(targetMesh) { HashMap() }
				val prevVertexTerms = byVertex[targetVertex]?.size ?: 0
				val next = LinkedHashMap<LegacyLiftTermKey, LegacyLiftTermMeta>()
				if (dynamicChannelId < 0) {
					val f = weight * staticIntensity
					val invF = 1f - f
					for ((k, meta) in selfSnap) {
						mergeInto(next, k, meta.weight * invF, meta.groupId, meta.order, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
					}
					for ((k, meta) in otherSnap) {
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, k, meta.weight * f, g, o, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
					}
				} else {
					for ((k, meta) in selfSnap) {
						mergeInto(next, k, meta.weight, meta.groupId, meta.order, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
					}
					for ((k, meta) in otherSnap) {
						val nextCh = (k.channelIds + dynamicChannelId).sorted()
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), meta.weight * weight, g, o, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
					}
					for ((k, meta) in selfSnap) {
						val nextCh = (k.channelIds + dynamicChannelId).sorted()
						val g = meta.groupId ?: groupId
						val o = if (meta.order >= 0) meta.order else glueIndex
						mergeInto(next, LegacyLiftTermKey(k.originMesh, k.originVertex, nextCh), -meta.weight * weight, g, o, targetMesh, targetVertex, groupId, glueIndex, prevVertexTerms)
					}
				}
				byVertex[targetVertex] = next
				totalTerms = totalTerms - prevVertexTerms + next.size
			}

			applyUpdate(glue.meshA, pair.a, snapA, snapB, pair.weightA)
			applyUpdate(glue.meshB, pair.b, snapB, snapA, pair.weightB)
		}
	}

	if (state.isEmpty()) return ir.copy(glues = emptyList())

	val liftedMeshes = ir.meshes.map { mesh ->
		val byVertex = state[mesh.id] ?: return@map mesh
		val buckets = LinkedHashMap<LegacyLiftBucketKey, ArrayList<LegacyLiftVertexEntry>>()
		for (v in byVertex.keys.sorted()) {
			val terms = byVertex[v] ?: continue
			for ((key, meta) in terms) {
				if (key.originMesh == mesh.id && key.originVertex == v) continue
				if (abs(meta.weight) < LEGACY_LIFT_WEIGHT_EPS) continue
				val bucketKey = LegacyLiftBucketKey(
					originMesh = key.originMesh,
					channelIds = key.channelIds,
					groupId = meta.groupId,
					order = if (meta.order >= 0) meta.order else 0,
				)
				buckets.getOrPut(bucketKey) { ArrayList() }.add(LegacyLiftVertexEntry(v, key.originVertex, meta.weight))
			}
		}
		if (buckets.isEmpty()) return@map mesh

		val lifted = ArrayList<DeformInfluence>(buckets.size)
		for ((bucketKey, allEntries) in buckets) {
			val srcMesh = meshById[bucketKey.originMesh] ?: continue
			val srcBase = srcMesh.geometry?.positions?.shared() ?: continue
			val tracks = bucketKey.channelIds.map { dynamicChannels[it] }
			val layers = partitionUniqueLiftVertices(allEntries)
			for ((layerIdx, entries) in layers.withIndex()) {
				val count = entries.size
				val vertexIndices = IntArray(count)
				val weights = FloatArray(count)
				val restPositions = FloatArray(count * 2)
				val originVertices = IntArray(count)
				for (i in 0 until count) {
					val e = entries[i]
					vertexIndices[i] = e.targetVertex
					weights[i] = e.weight
					originVertices[i] = e.originVertex
					val srcIdx = e.originVertex * 2
					if (srcIdx + 1 < srcBase.size) {
						restPositions[i * 2] = srcBase[srcIdx]
						restPositions[i * 2 + 1] = srcBase[srcIdx + 1]
					}
				}
				val slicedOffsets = sliceLiftOffsets(srcMesh.offsets, originVertices)
				val slicedShapes = sliceLiftShapes(srcMesh.shapes, originVertices)
				val idSuffix = if (layerIdx == 0) "" else "_$layerIdx"
				val infId = bucketKey.groupId?.let { "${it}_${mesh.id}$idSuffix" }
				lifted.add(
					DeformInfluence(
						source = InfluenceSource.DeformerChain(srcMesh.parent),
						weights = Floats.wrap(weights),
						blendMode = InfluenceBlendMode.WEIGHTED_SUM,
						vertexIndices = Ints.wrap(vertexIndices),
						intensity = 1f,
						intensityChannels = tracks,
						sourceRestPositions = Floats.wrap(restPositions),
						localOffsets = slicedOffsets,
						localShapes = slicedShapes,
						id = infId,
						groupId = bucketKey.groupId,
						order = bucketKey.order,
					),
				)
			}
		}
		if (lifted.isEmpty()) mesh else mesh.copy(influences = mesh.influences + lifted)
	}
	return ir.copy(meshes = liftedMeshes, glues = emptyList())
}

private fun partitionUniqueLiftVertices(entries: List<LegacyLiftVertexEntry>): List<List<LegacyLiftVertexEntry>> {
	val layers = ArrayList<ArrayList<LegacyLiftVertexEntry>>()
	val seenPerLayer = ArrayList<HashSet<Int>>()
	for (entry in entries) {
		var placed = false
		for (i in layers.indices) {
			if (seenPerLayer[i].add(entry.targetVertex)) {
				layers[i].add(entry)
				placed = true
				break
			}
		}
		if (!placed) {
			layers.add(arrayListOf(entry))
			seenPerLayer.add(hashSetOf(entry.targetVertex))
		}
	}
	return layers
}

private fun sliceLiftOffsets(grid: KeyGrid<MeshOffsets>?, originVertices: IntArray): KeyGrid<MeshOffsets>? {
	if (grid == null || originVertices.isEmpty()) return null
	var anyNonZero = false
	val slicedCells = ArrayList<KeyCell<MeshOffsets>>(grid.cells.size)
	for (cell in grid.cells) {
		val srcDeltas = cell.form.deltas.shared()
		val out = FloatArray(originVertices.size * 2)
		for (i in originVertices.indices) {
			val srcIdx = originVertices[i] * 2
			if (srcIdx + 1 < srcDeltas.size) {
				val dx = srcDeltas[srcIdx]
				val dy = srcDeltas[srcIdx + 1]
				out[i * 2] = dx
				out[i * 2 + 1] = dy
				if (dx != 0f || dy != 0f) anyNonZero = true
			}
		}
		slicedCells.add(KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(out))))
	}
	return if (anyNonZero) KeyGrid(grid.axes, slicedCells) else null
}

private fun sliceLiftShapes(bindings: List<BlendBinding<MeshShape>>, originVertices: IntArray): List<BlendBinding<MeshShape>> {
	if (bindings.isEmpty() || originVertices.isEmpty()) return emptyList()
	val result = ArrayList<BlendBinding<MeshShape>>()
	for (binding in bindings) {
		var anyNonZero = false
		val slicedShapes = binding.shapes.map { shape ->
			if (shape == null) null
			else {
				val srcDeltas = shape.deltas.shared()
				val out = FloatArray(originVertices.size * 2)
				for (i in originVertices.indices) {
					val srcIdx = originVertices[i] * 2
					if (srcIdx + 1 < srcDeltas.size) {
						val dx = srcDeltas[srcIdx]
						val dy = srcDeltas[srcIdx + 1]
						out[i * 2] = dx
						out[i * 2 + 1] = dy
						if (dx != 0f || dy != 0f) anyNonZero = true
					}
				}
				shape.copy(deltas = Floats.wrap(out))
			}
		}
		if (anyNonZero) {
			result.add(binding.copy(shapes = slicedShapes))
		}
	}
	return result
}

/**
 * Maps between a mesh's local space and world space (`IrDeformedGeometry.worldPositions`, Y negated
 * relative to canvas) at one fixed pose.
 */
public class IrMeshSpaceMapping(private val parentWorld: IrDeformerWorld?) {
	public fun rotationFrame(originX: Float, originY: Float): IrMeshSpaceMapping {
		val reference = Deformer.Rotation(
			"__rotation_guide__", "", null, null, 0f,
			KeyGrid.single(Pivot(originX, originY, 0f, 1f)),
		)
		return IrMeshSpaceMapping(buildRotationWorld(reference, { 0f }, { 0f }, parentWorld, emptyMap()))
	}

	public fun localToWorld(local: FloatArray): FloatArray {
		val world = FloatArray(local.size)
		val vertexCount = local.size / 2
		for (vertexIndex in 0 until vertexCount) {
			if (parentWorld != null) {
				parentWorld.apply(local[vertexIndex * 2], local[vertexIndex * 2 + 1], world, vertexIndex * 2)
			} else {
				world[vertexIndex * 2] = local[vertexIndex * 2]
				world[vertexIndex * 2 + 1] = local[vertexIndex * 2 + 1]
			}
			world[vertexIndex * 2 + 1] = -world[vertexIndex * 2 + 1]
		}
		return world
	}

	public fun worldToLocal(world: FloatArray, seedLocal: FloatArray, indices: Set<Int>): FloatArray {
		val local = seedLocal.copyOf()
		val scratch = FloatArray(2)
		for (vertexIndex in indices) {
			val coordIndex = vertexIndex * 2
			if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
			val targetX = world[coordIndex]
			val targetY = -world[coordIndex + 1]
			when (parentWorld) {
				null -> {
					local[coordIndex] = targetX
					local[coordIndex + 1] = targetY
				}
				is IrRotationWorld -> invertRotation(parentWorld, targetX, targetY, local, coordIndex)
				is IrWarpWorld -> invertWarp(parentWorld, targetX, targetY, local, coordIndex, scratch)
			}
		}
		return local
	}

	public fun worldToLocalLinearized(world: FloatArray, seedLocal: FloatArray, worldRest: FloatArray, indices: Set<Int>): FloatArray =
		worldToLocalLinearized(world, seedLocal, worldRest, indices, null)

	public fun worldToLocalLinearized(
		world: FloatArray,
		seedLocal: FloatArray,
		worldRest: FloatArray,
		indices: Set<Int>,
		worldTolerance: Float?,
	): FloatArray {
		require(worldTolerance == null || worldTolerance.isFinite() && worldTolerance > 0f) { "Invalid inverse world tolerance" }
		val local = seedLocal.copyOf()
		when (parentWorld) {
			null -> {
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					local[coordIndex] = world[coordIndex]
					local[coordIndex + 1] = -world[coordIndex + 1]
				}
			}
			is IrRotationWorld -> {
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					invertRotation(parentWorld, world[coordIndex], -world[coordIndex + 1], local, coordIndex)
				}
			}
			is IrWarpWorld -> {
				val relativeTolerance = warpInverseToleranceSquared(parentWorld.cp)
				val toleranceSquared = worldTolerance?.let { minOf(relativeTolerance, it * it) } ?: relativeTolerance
				val scratch = FloatArray(2)
				for (vertexIndex in indices) {
					val coordIndex = vertexIndex * 2
					if (coordIndex + 1 >= world.size || coordIndex + 1 >= local.size) continue
					invertWarpUncapped(parentWorld, world[coordIndex], -world[coordIndex + 1], local, coordIndex, toleranceSquared, scratch)
				}
			}
		}
		return local
	}

	private fun invertRotation(rotation: IrRotationWorld, targetX: Float, targetY: Float, local: FloatArray, coordIndex: Int) {
		val xform = rotation.xform
		val determinant = xform.c12 * xform.c13 - xform.c15 * xform.c14
		if (abs(determinant) < 1e-12f) return
		val relativeX = targetX - xform.ox
		val relativeY = targetY - xform.oy
		local[coordIndex] = (relativeX * xform.c13 - xform.c15 * relativeY) / determinant
		local[coordIndex + 1] = (xform.c12 * relativeY - xform.c14 * relativeX) / determinant
	}

	private fun invertWarp(warp: IrWarpWorld, targetX: Float, targetY: Float, local: FloatArray, coordIndex: Int, scratch: FloatArray) {
		val toleranceSquared = warpInverseToleranceSquared(warp.cp)
		var currentU = local[coordIndex]
		var currentV = local[coordIndex + 1]
		var bestU = currentU
		var bestV = currentV
		var bestErrorSquared = Float.MAX_VALUE
		for (iteration in 0 until WARP_INVERSE_MAX_ITERATIONS) {
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV, scratch, 0)
			val residualX = scratch[0] - targetX
			val residualY = scratch[1] - targetY
			val errorSquared = residualX * residualX + residualY * residualY
			if (errorSquared < bestErrorSquared) {
				bestErrorSquared = errorSquared
				bestU = currentU
				bestV = currentV
			}
			if (errorSquared <= toleranceSquared) break
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU + WARP_INVERSE_JACOBIAN_STEP, currentV, scratch, 0)
			val dxDu = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDu = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV + WARP_INVERSE_JACOBIAN_STEP, scratch, 0)
			val dxDv = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDv = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			val determinant = dxDu * dyDv - dxDv * dyDu
			if (abs(determinant) < 1e-12f) break
			var stepU = (-residualX * dyDv + dxDv * residualY) / determinant
			var stepV = (-residualY * dxDu + dyDu * residualX) / determinant
			val stepLength = sqrt(stepU * stepU + stepV * stepV)
			if (stepLength > WARP_INVERSE_MAX_STEP) {
				val damping = WARP_INVERSE_MAX_STEP / stepLength
				stepU *= damping
				stepV *= damping
			}
			currentU += stepU
			currentV += stepV
		}
		local[coordIndex] = bestU
		local[coordIndex + 1] = bestV
	}

	private fun invertWarpUncapped(
		warp: IrWarpWorld,
		targetX: Float,
		targetY: Float,
		local: FloatArray,
		coordIndex: Int,
		toleranceSquared: Float,
		scratch: FloatArray,
	) {
		var currentU = local[coordIndex]
		var currentV = local[coordIndex + 1]
		var bestU = currentU
		var bestV = currentV
		var bestErrorSquared = Float.MAX_VALUE
		for (iteration in 0 until RIGID_INVERSE_MAX_ITERATIONS) {
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV, scratch, 0)
			val residualX = scratch[0] - targetX
			val residualY = scratch[1] - targetY
			val errorSquared = residualX * residualX + residualY * residualY
			if (errorSquared < bestErrorSquared) {
				bestErrorSquared = errorSquared
				bestU = currentU
				bestV = currentV
			}
			if (errorSquared <= toleranceSquared) break
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU + WARP_INVERSE_JACOBIAN_STEP, currentV, scratch, 0)
			val dxDu = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDu = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			warpApply(warp.cp, warp.cols, warp.rows, warp.bilinear, currentU, currentV + WARP_INVERSE_JACOBIAN_STEP, scratch, 0)
			val dxDv = (scratch[0] - (residualX + targetX)) / WARP_INVERSE_JACOBIAN_STEP
			val dyDv = (scratch[1] - (residualY + targetY)) / WARP_INVERSE_JACOBIAN_STEP
			val determinant = dxDu * dyDv - dxDv * dyDu
			if (abs(determinant) < 1e-12f) break
			currentU += (-residualX * dyDv + dxDv * residualY) / determinant
			currentV += (-resYTimesDx(residualY, dxDu, dyDu, residualX)) / determinant
		}
		local[coordIndex] = bestU
		local[coordIndex + 1] = bestV
	}

	private fun resYTimesDx(residualY: Float, dxDu: Float, dyDu: Float, residualX: Float): Float =
		residualY * dxDu - dyDu * residualX
}

/** Builds the local<->world mapping for [meshId] at [parameters], or null when missing or hidden. */
public fun meshSpaceMapping(ir: RigIR, parameters: Map<String, Float>, meshId: String): IrMeshSpaceMapping? {
	val mesh = ir.meshes.firstOrNull { it.id == meshId } ?: return null
	val parentId = mesh.parent ?: return IrMeshSpaceMapping(null)
	val defaults = ir.parameters.associate { it.id to it.default }
	val paramValue = normalizedParamLookup(ir, parameters)
	val parentWorld = buildTransformWorlds(ir.deformers, ir.bones, paramValue, { defaults[it] ?: 0f })[parentId] ?: return null
	return IrMeshSpaceMapping(parentWorld)
}

/** [meshId]'s blended local posed positions at [parameters], or null when missing or hidden. */
public fun meshLocalPosed(ir: RigIR, parameters: Map<String, Float>, meshId: String): FloatArray? {
	val mesh = ir.meshes.firstOrNull { it.id == meshId } ?: return null
	val geo = mesh.geometry ?: return null
	val grid = mesh.offsets ?: return geo.positions.toArray()
	return sampleMeshLocal(grid, geo.positions.shared(), normalizedParamLookup(ir, parameters))
}

/**
 * Where each mesh of [ir] shows without its glue: at the default pose changed by [wanted] or, hidden there, at the nearest
 * pose that shows it. All hidden meshes share one if there is one that shows them all. Those that take turns have none.
 */
private class ShownMeshes(private val ir: RigIR, private val wanted: Map<String, Float>) {
	private val unglued = ir.copy(
		glues = emptyList(),
		meshes = ir.meshes.map { if (it.influences.isEmpty()) it else it.copy(influences = emptyList()) },
	)
	private val poseById = HashMap<String, Map<String, Float>>()
	val worldPositions = HashMap<String, FloatArray>()

	init {
		show(ir.meshes, wanted)
		hidden().let { if (it.isNotEmpty()) show(it, nearestShowing(it)) }
		for (mesh in hidden()) show(listOf(mesh), nearestShowing(listOf(mesh)))
	}

	private fun hidden(): List<Mesh> = ir.meshes.filter { it.geometry != null && it.id !in worldPositions }

	private fun nearestShowing(meshes: List<Mesh>): Map<String, Float> = clampedDefaultsFor(ir, meshes.map { it.id }) + wanted

	private fun show(meshes: List<Mesh>, pose: Map<String, Float>) {
		val shown = IrDeformationEvaluator.evaluate(unglued, pose).worldPositions
		for (mesh in meshes) shown[mesh.id]?.let { worldPositions[mesh.id] = it; poseById[mesh.id] = pose }
	}

	fun poseOf(meshId: String): Map<String, Float> = poseById[meshId] ?: wanted
}

private fun clampedDefaultsFor(ir: RigIR, hiddenIds: List<String>): Map<String, Float> {
	val meshById = ir.meshes.associateBy { it.id }
	val deformerById = ir.deformers.associateBy { it.id }
	val lowerByParameter = HashMap<String, Float>()
	val upperByParameter = HashMap<String, Float>()

	fun addAxes(grid: KeyGrid<*>?) {
		for (axis in grid?.axes.orEmpty()) {
			if (axis.keys.isEmpty()) continue
			val firstKey = axis.keys[0]
			val lastKey = axis.keys[axis.keys.size - 1]
			lowerByParameter[axis.parameter] = max(lowerByParameter[axis.parameter] ?: firstKey, firstKey)
			upperByParameter[axis.parameter] = min(upperByParameter[axis.parameter] ?: lastKey, lastKey)
		}
	}

	for (meshId in hiddenIds) {
		val mesh = meshById[meshId] ?: continue
		addAxes(mesh.offsets)
		var parentId = mesh.parent
		var chainSteps = 0
		while (parentId != null && chainSteps <= ir.deformers.size) {
			val deformer = deformerById[parentId] ?: break
			when (deformer) {
				is Deformer.Warp -> addAxes(deformer.lattice)
				is Deformer.Rotation -> addAxes(deformer.pivot)
			}
			deformer.channels.values.forEach(::addAxes)
			parentId = deformer.parent
			chainSteps++
		}
	}

	val defaultByParameter = ir.parameters.associate { it.id to it.default }
	return buildMap {
		for ((parameterId, lowerBound) in lowerByParameter) {
			val upperBound = upperByParameter[parameterId] ?: lowerBound
			val defaultValue = defaultByParameter[parameterId] ?: 0f
			put(parameterId, if (lowerBound <= upperBound) defaultValue.coerceIn(lowerBound, upperBound) else lowerBound)
		}
	}
}

/**
 * Where the vertices of each mesh lie on the canvas at the default pose, in pixels with y down, by mesh id.
 * [initialPoseOverrides] change that pose. A mesh it hides is taken at the nearest pose that shows it; glue does not count.
 */
public fun meshesOnCanvas(ir: RigIR, initialPoseOverrides: Map<String, Float> = emptyMap()): Map<String, FloatArray> =
	ShownMeshes(ir, initialPoseOverrides).worldPositions.mapValues { (_, world) ->
		FloatArray(world.size) { i -> if (i % 2 == 1) -world[i] else world[i] }
	}

/**
 * Where the vertices of each mesh lie on the canvas at rest, like [meshesOnCanvas] for a pose. The parent puts them there,
 * except in a project saved by an older .cmo3 import: its meshes rest on the canvas as they are, whatever their parent.
 * The key nearest to the rest tells the two apart. It shows the mesh close to its rest in only one of the two places.
 */
public fun meshesAtRestOnCanvas(ir: RigIR): Map<String, FloatArray> {
	fun place(offsetsOf: (Mesh) -> MeshOffsets?) = meshesOnCanvas(
		ir.copy(meshes = ir.meshes.map { mesh -> mesh.copy(offsets = offsetsOf(mesh)?.let { KeyGrid.single(it) }, shapes = emptyList()) }),
	)
	val throughParents = place { null }
	val nearestKeys = place { mesh -> mesh.offsets?.cells?.map { it.form }?.minByOrNull { key -> key.deltas.shared().maxOfOrNull(::abs) ?: 0f } }
	val rests = ir.meshes.associate { it.id to it.geometry?.positions?.shared() }
	return throughParents.mapValues { (id, place) ->
		val rest = rests[id]
		val key = nearestKeys[id]
		if (rest != null && key != null && rest.restsOnCanvas(place, key)) rest else place
	}
}

/** Whether this rest lies on the canvas itself: nearer to where [key] shows the mesh than the [place] its parent gives it. */
private fun FloatArray.restsOnCanvas(place: FloatArray, key: FloatArray): Boolean {
	fun farthest(points: FloatArray) = points.indices.maxOfOrNull { abs(points[it] - key[it]) } ?: 0f
	fun size(points: FloatArray) = points.indices.maxOfOrNull { abs(points[it] - points[it % 2]) } ?: 0f
	// A rest in the 0..1 of a warp is near a key in the top left corner of the canvas too, but tiny beside it.
	return farthest(this) < farthest(place) && size(this) * 10f >= size(key)
}

/**
 * Rewrites each mesh's rest geometry to its default-pose canvas-space geometry (pre-Y-negation),
 * rebasing `offsets` and `shapes` so `base + delta` continues to reconstruct parent-space positions.
 * Under a warp the pixels take digits from every offset; [meshesOnCanvas] gives the same geometry beside an exact rig.
 */
public fun restMeshesToCanvasSpace(ir: RigIR, initialPoseOverrides: Map<String, Float> = emptyMap()): RigIR {
	val onCanvas = meshesOnCanvas(ir, initialPoseOverrides)
	val updatedMeshes = ir.meshes.map { mesh ->
		val geo = mesh.geometry ?: return@map mesh
		val canvasBase = onCanvas[mesh.id] ?: return@map mesh
		if (canvasBase.size != geo.positions.size) return@map mesh
		val anyCellMismatches =
			(mesh.offsets?.cells?.any { it.form.deltas.size != geo.positions.size } ?: false) ||
				mesh.shapes.any { binding -> binding.shapes.any { shape -> shape != null && shape.deltas.size != geo.positions.size } }
		if (anyCellMismatches) return@map mesh

		val oldPositions = geo.positions.shared()
		val rebasedOffsets = mesh.offsets?.let { grid ->
			KeyGrid(
				grid.axes,
				grid.cells.map { cell ->
					val oldDeltas = cell.form.deltas.shared()
					KeyCell(
						cell.coordinate,
						MeshOffsets(Floats.wrap(FloatArray(oldDeltas.size) { i -> (oldPositions[i] + oldDeltas[i]) - canvasBase[i] })),
					)
				},
			)
		}
		val rebasedShapes = if (mesh.offsets == null) mesh.shapes else mesh.shapes.map { binding ->
			binding.copy(
				shapes = binding.shapes.map { shape ->
					shape?.let { s ->
						val oldDeltas = s.deltas.shared()
						MeshShape(
							Floats.wrap(FloatArray(oldDeltas.size) { i -> (oldPositions[i] + oldDeltas[i]) - canvasBase[i] }),
							s.drawOrder,
							s.opacity,
							s.multiply,
							s.screen,
						)
					}
				},
			)
		}
		mesh.copy(
			geometry = MeshGeometry(Floats.wrap(canvasBase), geo.uvs, geo.indices),
			offsets = rebasedOffsets,
			shapes = rebasedShapes,
		)
	}
	return ir.copy(meshes = updatedMeshes)
}

/**
 * Inverts a mesh's canvas-space rest positions back through its parent-deformer chain at the same
 * pose [restMeshesToCanvasSpace] mapped it forward with.
 */
public fun canvasToParentSpaceFor(
	ir: RigIR,
	initialPoseOverrides: Map<String, Float> = emptyMap(),
): (String, FloatArray) -> FloatArray? {
	val shown = ShownMeshes(ir, initialPoseOverrides)
	return { meshId, positions ->
		meshSpaceMapping(ir, shown.poseOf(meshId), meshId)?.let { mapping ->
			val world = FloatArray(positions.size) { index -> if (index % 2 == 0) positions[index] else -positions[index] }
			val seed = FloatArray(positions.size) { LATTICE_CENTRE }
			mapping.worldToLocal(world, seed, (0 until positions.size / 2).toSet())
		}
	}
}
