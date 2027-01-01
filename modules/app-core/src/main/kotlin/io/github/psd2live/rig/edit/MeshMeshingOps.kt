/**
 * Pure operations for classifying, packing, remapping, and preserving [MeshMeshing] solid/dashed edge sets.
 */
package io.github.psd2live.rig.edit

import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.MeshMeshing
import io.github.psd2live.rig.model.PuppetModel
import kotlin.math.abs

/** Visual and topological role of an edge in a [DrawableMesh]. */
enum class MeshEdgeRole {
	/** Outer contour rim (`edgeUseCount == 1`). Always SOLID. */
	BOUNDARY,
	/** User-authored / connected / knifed / fixed interior edge. Always SOLID and protected from flips. */
	USER,
	/** Initial auto-generated structural edge. Renders SOLID until a nearby edit releases it. */
	SUPPORT,
	/** Automatic CDT fill edge (e.g. cavity fill after deleting a vertex or unconnected insert). Renders DASHED. */
	AUTOMATIC,
}

/**
 * Pure operations over [MeshMeshing] edge sets (Zipzi 2D / Cubism solid-vs-dashed model).
 */
object MeshMeshingOps {

	fun unpack(pairs: IntArray): LinkedHashSet<MeshElement.Edge> {
		val out = LinkedHashSet<MeshElement.Edge>(pairs.size / 2)
		var i = 0
		while (i + 1 < pairs.size) {
			val a = pairs[i]
			val b = pairs[i + 1]
			if (a >= 0 && b >= 0 && a != b) out += MeshElement.Edge.of(a, b)
			i += 2
		}
		return out
	}

	/**
	 * Classifies every unique edge of [mesh].
	 *
	 * Untouched meshes (`mesh.meshing == null`) treat all existing interior edges as [MeshEdgeRole.SUPPORT]
	 * (SOLID) so auto-generated meshes never open as 100% dashed. Once any manual edit initializes
	 * [DrawableMesh.meshing], interior edges outside `userEdges ∪ supportEdges` classify as
	 * [MeshEdgeRole.AUTOMATIC] (DASHED).
	 */
	fun classifyEdges(mesh: DrawableMesh): Map<MeshElement.Edge, MeshEdgeRole> =
		classifyEdges(mesh.indices, mesh.meshing)

	fun classifyEdges(indices: IntArray, meshing: MeshMeshing?): Map<MeshElement.Edge, MeshEdgeRole> {
		val uses = MeshTopology.edgeUses(indices)
		if (uses.isEmpty()) return emptyMap()
		val out = LinkedHashMap<MeshElement.Edge, MeshEdgeRole>(uses.size * 2)
		if (meshing == null) {
			for ((edge, owners) in uses) {
				out[edge] = if (owners.size == 1) MeshEdgeRole.BOUNDARY else MeshEdgeRole.SUPPORT
			}
			return out
		}
		val user = unpack(meshing.userEdges)
		val support = unpack(meshing.supportEdges)
		for ((edge, owners) in uses) {
			out[edge] = when {
				owners.size == 1 -> MeshEdgeRole.BOUNDARY
				edge in user -> MeshEdgeRole.USER
				edge in support -> MeshEdgeRole.SUPPORT
				else -> MeshEdgeRole.AUTOMATIC
			}
		}
		return out
	}

	/**
	 * Returns `(userEdges, supportEdges)` for [mesh]. If [mesh] has not been manually edited yet
	 * (`mesh.meshing == null`), seeds `supportEdges` with all current interior edges and `userEdges`
	 * empty, so untouched regions stay SOLID while newly edited cavities turn DASHED immediately.
	 */
	fun initialSets(mesh: DrawableMesh): Pair<LinkedHashSet<MeshElement.Edge>, LinkedHashSet<MeshElement.Edge>> {
		val uses = MeshTopology.edgeUses(mesh.indices)
		val existing = mesh.meshing
		if (existing != null) {
			val user = unpack(existing.userEdges).filterTo(LinkedHashSet()) { uses[it]?.size == 2 }
			val support = unpack(existing.supportEdges).filterTo(LinkedHashSet()) { uses[it]?.size == 2 && it !in user }
			return user to support
		}
		val support = uses.entries.filter { it.value.size == 2 }.mapTo(LinkedHashSet()) { it.key }
		return LinkedHashSet<MeshElement.Edge>() to support
	}

	/** Packs canonical sorted interior edge sets into [MeshMeshing]. */
	fun pack(
		userEdges: Set<MeshElement.Edge>,
		supportEdges: Set<MeshElement.Edge>,
		indices: IntArray,
	): MeshMeshing {
		val uses = MeshTopology.edgeUses(indices)
		val cleanUser = userEdges
			.filter { uses[it]?.size == 2 }
			.sortedWith(compareBy({ it.endpointLow }, { it.endpointHigh }))
		val userSet = cleanUser.toHashSet()
		val cleanSupport = supportEdges
			.filter { uses[it]?.size == 2 && it !in userSet }
			.sortedWith(compareBy({ it.endpointLow }, { it.endpointHigh }))
		return MeshMeshing(
			userEdges = packList(cleanUser),
			supportEdges = packList(cleanSupport),
		)
	}

	private fun packList(edges: List<MeshElement.Edge>): IntArray {
		val arr = IntArray(edges.size * 2)
		edges.forEachIndexed { idx, e ->
			arr[idx * 2] = e.endpointLow
			arr[idx * 2 + 1] = e.endpointHigh
		}
		return arr
	}

	/**
	 * Remaps `(userEdges, supportEdges)` through [sources] into [newIndices].
	 *
	 * - Edges whose two endpoints both survive (`FromOld`) map to their new indices.
	 * - When a new vertex is inserted along an existing edge (`LerpOf(a, b, t)`), both resulting
	 *   sub-edges inherit the parent edge's `User` or `Support` solid status.
	 * - Support edges touching any vertex in [dropSupportOldVertices] are dropped (releasing them
	 *   so re-triangulated cavity edges become DASHED [MeshEdgeRole.AUTOMATIC]), while `User` edges
	 *   always survive intact.
	 */
	fun remap(
		userEdges: Set<MeshElement.Edge>,
		supportEdges: Set<MeshElement.Edge>,
		sources: List<VertexSource>,
		newIndices: IntArray,
		extraUserEdges: Set<MeshElement.Edge> = emptySet(),
		dropSupportOldVertices: Set<Int> = emptySet(),
	): MeshMeshing {
		val oldToNew = HashMap<Int, Int>(sources.size * 2)
		sources.forEachIndexed { newIdx, src ->
			when (src) {
				is VertexSource.FromOld -> oldToNew.putIfAbsent(src.oldIndex, newIdx)
				is VertexSource.AverageOf -> src.oldIndices.forEach { oldIdx -> oldToNew.putIfAbsent(oldIdx, newIdx) }
				else -> Unit
			}
		}
		// Track vertices split along an old edge `(oldA, oldB)` sorted by `t`.
		// Handles both direct `LerpOf` and 2-endpoint convex `WeightedOf` produced by `ComposedSteps.fold`.
		val splitsByOldEdge = HashMap<MeshElement.Edge, MutableList<Pair<Float, Int>>>()
		sources.forEachIndexed { newIdx, src ->
			when (src) {
				is VertexSource.LerpOf -> {
					val edge = MeshElement.Edge.of(src.oldA, src.oldB)
					val orderedT = if (src.oldA < src.oldB) src.t else 1f - src.t
					splitsByOldEdge.getOrPut(edge) { ArrayList(2) } += orderedT to newIdx
				}
				is VertexSource.WeightedOf -> {
					if (src.indices.size == 2 && src.weights.size == 2 && src.weights[0] > 0f && src.weights[1] > 0f) {
						val a = src.indices[0]; val b = src.indices[1]
						if (a != b) {
							val sum = src.weights[0] + src.weights[1]
							val edge = MeshElement.Edge.of(a, b)
							val orderedT = if (a < b) src.weights[1] / sum else src.weights[0] / sum
							splitsByOldEdge.getOrPut(edge) { ArrayList(2) } += orderedT to newIdx
						}
					}
				}
				else -> Unit
			}
		}

		fun remapSet(sourceSet: Set<MeshElement.Edge>, dropOld: Set<Int>): LinkedHashSet<MeshElement.Edge> {
			val out = LinkedHashSet<MeshElement.Edge>(sourceSet.size)
			for (oldEdge in sourceSet) {
				if (oldEdge.endpointLow in dropOld || oldEdge.endpointHigh in dropOld) continue
				val na = oldToNew[oldEdge.endpointLow] ?: continue
				val nb = oldToNew[oldEdge.endpointHigh] ?: continue
				if (na == nb) continue
				val splits = splitsByOldEdge[oldEdge]
				if (splits.isNullOrEmpty()) {
					out += MeshElement.Edge.of(na, nb)
				} else {
					val chain = ArrayList<Int>(splits.size + 2)
					chain += na
					splits.sortedBy { it.first }.forEach { chain += it.second }
					chain += nb
					for (i in 0 until chain.size - 1) {
						if (chain[i] != chain[i + 1]) out += MeshElement.Edge.of(chain[i], chain[i + 1])
					}
				}
			}
			return out
		}

		val nextUser = remapSet(userEdges, emptySet())
		nextUser.addAll(extraUserEdges)
		val nextSupport = remapSet(supportEdges, dropSupportOldVertices)
		return pack(nextUser, nextSupport, newIndices)
	}

	/**
	 * Updates [mesh]'s meshing after sliding vertices by [shift]: keeps all `User` solid edges,
	 * and releases `Support` edges incident to actually moved vertices (matching Zipzi 2D's
	 * `MoveVertices` behavior where moving vertices keeps user lines solid while letting support
	 * edges become dynamic).
	 */
	fun afterVertexMove(mesh: DrawableMesh, shift: FloatArray): MeshMeshing? {
		val moved = HashSet<Int>()
		var i = 0
		while (i + 1 < shift.size) {
			if (abs(shift[i]) > 1e-6f || abs(shift[i + 1]) > 1e-6f) moved += i / 2
			i += 2
		}
		if (moved.isEmpty()) return mesh.meshing
		val (user, support) = initialSets(mesh)
		val keptSupport = support.filterTo(LinkedHashSet()) { it.endpointLow !in moved && it.endpointHigh !in moved }
		return pack(user, keptSupport, mesh.indices)
	}

	/**
	 * Re-attaches persisted [MeshMeshing] metadata from [source] onto drawables in [target] whose
	 * triangle topology (`indices`) matches. Used across IR round-trips (such as modifier evaluation)
	 * because runtime `RigIR` intentionally omits editor-only solid/dashed edge metadata.
	 */
	fun preserveOn(target: PuppetModel, source: PuppetModel): PuppetModel {
		val sourceMeshing = HashMap<String, Pair<IntArray, MeshMeshing>>()
		for (d in source.drawables) {
			val m = d.mesh ?: continue
			val meshing = m.meshing ?: continue
			sourceMeshing[d.id.raw] = m.indices to meshing
		}
		if (sourceMeshing.isEmpty()) return target
		var anyUpdated = false
		val drawables = target.drawables.map { d ->
			val m = d.mesh ?: return@map d
			if (m.meshing != null) return@map d
			val (srcIndices, meshing) = sourceMeshing[d.id.raw] ?: return@map d
			if (!m.indices.contentEquals(srcIndices)) return@map d
			anyUpdated = true
			d.copy(mesh = DrawableMesh(m.positions, m.uvs, m.indices, meshing))
		}
		return if (anyUpdated) target.copy(drawables = drawables) else target
	}
}
