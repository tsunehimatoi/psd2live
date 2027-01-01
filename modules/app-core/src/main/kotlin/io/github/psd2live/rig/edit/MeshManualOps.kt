/**
 * Manual mesh topology operations including point insertion, constrained edge flipping, deletion, and retriangulation.
 */
package io.github.psd2live.rig.edit

import io.github.psd2live.rig.model.DrawableMesh
import kotlin.math.abs

class MeshShapes(val judge: FloatArray? = null, val forms: List<FloatArray> = emptyList()) {
	fun derived(sources: List<VertexSource>): MeshShapes =
		MeshShapes(judge?.let { derive(it, sources) }, forms.map { derive(it, sources) })

	private fun derive(frame: FloatArray, sources: List<VertexSource>): FloatArray {
		val out = FloatArray(sources.size * 2)
		fun add(target: Int, index: Int, weight: Float) {
			if (index * 2 + 1 >= frame.size) return
			out[target * 2] += frame[index * 2] * weight
			out[target * 2 + 1] += frame[index * 2 + 1] * weight
		}
		sources.forEachIndexed { target, source ->
			when (source) {
				is VertexSource.FromOld -> add(target, source.oldIndex, 1f)
				is VertexSource.AverageOf -> source.oldIndices.forEach { add(target, it, 1f / source.oldIndices.size) }
				is VertexSource.LerpOf -> { add(target, source.oldA, 1f - source.t); add(target, source.oldB, source.t) }
				is VertexSource.BarycentricOf -> { add(target, source.oldA, source.wa); add(target, source.oldB, source.wb); add(target, source.oldC, source.wc) }
				is VertexSource.WeightedOf -> source.indices.indices.forEach { add(target, source.indices[it], source.weights[it]) }
			}
		}
		return out
	}
}

object MeshManualOps {
	fun addPoints(
		mesh: DrawableMesh,
		points: List<Pair<Float, Float>>,
		shapes: MeshShapes = MeshShapes(),
		protectedEdges: Set<MeshElement.Edge> = emptySet(),
	): TopologyOpResult? {
		val duplicate = extent(mesh.positions) * 1e-5f
		val accepted = ArrayList<Pair<Float, Float>>(points.size)
		for ((x, y) in points) {
			if (!x.isFinite() || !y.isFinite()) continue
			val onVertex = (0 until mesh.vertexCount).any { abs(mesh.positions[it * 2] - x) <= duplicate && abs(mesh.positions[it * 2 + 1] - y) <= duplicate }
			val repeated = accepted.any { abs(it.first - x) <= duplicate && abs(it.second - y) <= duplicate }
			if (!onVertex && !repeated) accepted += x to y
		}
		if (accepted.isEmpty()) return null
		val (origUser, origSupport) = MeshMeshingOps.initialSets(mesh)
		val inserted = MeshRefinementOps.insertPoints(mesh, mesh.positions, accepted, extend = true, edgeSnap = duplicate) ?: return null
		val edit = inserted.result.edit
		val created = inserted.placed.filterNotNullTo(LinkedHashSet())
		val grown = shapes.derived(edit.vertexSources)
		val remappedMeshing = MeshMeshingOps.remap(origUser, origSupport, edit.vertexSources, edit.newMesh.indices)
		val locked = MeshMeshingOps.unpack(remappedMeshing.userEdges) + protectedEdges
		val tidy = Flips(edit.newMesh, grown).lawson(created, locked)
		val finalMeshing = MeshMeshingOps.pack(
			MeshMeshingOps.unpack(remappedMeshing.userEdges),
			MeshMeshingOps.unpack(remappedMeshing.supportEdges),
			tidy,
		)
		val result = DrawableMesh(edit.newMesh.positions, edit.newMesh.uvs, tidy, finalMeshing)
		if (!keepsLegal(mesh, result)) return null
		return TopologyOpResult(MeshTopologyEdit(result, edit.vertexSources), created.mapTo(LinkedHashSet()) { MeshElement.Vertex(it) })
	}

	/**
	 * Atomically inserts a new vertex at ([x], [y]) and connects it to [fromVertex] as a SOLID
	 * `User` edge via Sloan edge flipping (surrounding newly auto-filled edges stay DASHED).
	 */
	fun insertConnectedPoint(
		mesh: DrawableMesh,
		fromVertex: Int,
		x: Float,
		y: Float,
		shapes: MeshShapes = MeshShapes(),
	): TopologyOpResult? {
		if (fromVertex !in 0 until mesh.vertexCount) return null
		val added = addPoints(mesh, listOf(x to y), shapes) ?: return null
		val newVertex = added.newElements.filterIsInstance<MeshElement.Vertex>().firstOrNull()?.index ?: return null
		val addedMesh = added.edit.newMesh
		val target = MeshElement.Edge.of(fromVertex, newVertex)
		val addedUses = MeshTopology.edgeUses(addedMesh.indices)[target]?.size ?: 0
		if (addedUses == 1 || (addedUses == 2 && target in MeshMeshingOps.initialSets(addedMesh).first)) {
			// Boundary extension / boundary split / existing USER edge split already created a solid edge.
			return added
		}
		val grown = shapes.derived(added.edit.vertexSources)
		val connected = constrainEdge(addedMesh, fromVertex, newVertex, grown) ?: return null
		val finalMesh = connected.edit.newMesh
		return TopologyOpResult(
			MeshTopologyEdit(finalMesh, added.edit.vertexSources),
			setOf(MeshElement.Vertex(newVertex)),
		)
	}

	/**
	 * Promotes interior edge `(vertexA, vertexB)` into a SOLID `User` constraint edge:
	 * - If `(vertexA, vertexB)` already exists (even if currently a DASHED automatic edge), locks it
	 *   directly into `userEdges` so it immediately turns SOLID.
	 * - Otherwise recovers `(vertexA, vertexB)` via Sloan flipping (strictly refusing to cross any
	 *   boundary edge or existing `User` solid edge) and records it in `userEdges`.
	 */
	fun constrainEdge(
		mesh: DrawableMesh,
		vertexA: Int,
		vertexB: Int,
		shapes: MeshShapes = MeshShapes(),
		allowPromoteSupport: Boolean = true,
	): TopologyOpResult? {
		val n = mesh.vertexCount
		if (vertexA == vertexB || vertexA !in 0 until n || vertexB !in 0 until n) return null
		val (origUser, origSupport) = MeshMeshingOps.initialSets(mesh)
		val target = MeshElement.Edge.of(vertexA, vertexB)
		val uses = MeshTopology.edgeUses(mesh.indices)
		if (uses[target]?.size == 2) {
			if (target in origUser) return null
			if (!allowPromoteSupport && (mesh.meshing == null || target in origSupport)) return null
			val nextUser = LinkedHashSet(origUser).apply { add(target) }
			val nextMeshing = MeshMeshingOps.pack(nextUser, origSupport, mesh.indices)
			val result = DrawableMesh(mesh.positions, mesh.uvs, mesh.indices, nextMeshing)
			return TopologyOpResult(
				MeshTopologyEdit(result, List(n) { VertexSource.FromOld(it) }),
				setOf(MeshElement.Vertex(vertexA), MeshElement.Vertex(vertexB)),
			)
		}
		if (uses[target]?.size == 1) return null
		return connectByFlip(mesh, vertexA, vertexB, shapes, origUser, origSupport)
	}

	/**
	 * Connects [vertexA] and [vertexB] by Sloan constrained-Delaunay edge flipping without inserting
	 * spurious crossing vertices. Refuses (returns null) if the segment crosses a boundary edge or
	 * another locked `User` edge.
	 */
	fun connectByFlip(
		mesh: DrawableMesh,
		vertexA: Int,
		vertexB: Int,
		shapes: MeshShapes = MeshShapes(),
		userEdges: Set<MeshElement.Edge> = MeshMeshingOps.initialSets(mesh).first,
		supportEdges: Set<MeshElement.Edge> = MeshMeshingOps.initialSets(mesh).second,
	): TopologyOpResult? {
		val n = mesh.vertexCount
		if (vertexA == vertexB || vertexA !in 0 until n || vertexB !in 0 until n) return null
		val target = MeshElement.Edge.of(vertexA, vertexB)
		val flips = Flips(mesh, shapes)
		if (flips.owners(target).isNotEmpty()) return null

		val p = mesh.positions
		val ax = p[vertexA * 2].toDouble(); val ay = p[vertexA * 2 + 1].toDouble()
		val bx = p[vertexB * 2].toDouble(); val by = p[vertexB * 2 + 1].toDouble()
		val dx = bx - ax; val dy = by - ay
		val len2 = dx * dx + dy * dy
		if (len2 <= 1e-12) return null
		val len = kotlin.math.sqrt(len2)
		val tol = maxOf(extent(p).toDouble() * 1e-5, 1e-6)

		val along = ArrayList<Pair<Int, Double>>()
		along += vertexA to 0.0
		along += vertexB to 1.0
		for (v in 0 until n) {
			if (v == vertexA || v == vertexB) continue
			val vx = p[v * 2].toDouble(); val vy = p[v * 2 + 1].toDouble()
			val t = ((vx - ax) * dx + (vy - ay) * dy) / len2
			if (t <= 1e-4 || t >= 1.0 - 1e-4) continue
			val perp = abs((vx - ax) * dy - (vy - ay) * dx) / len
			if (perp <= tol) along += v to t
		}
		along.sortBy { it.second }

		val locked = LinkedHashSet(userEdges)
		val remainingSupport = LinkedHashSet(supportEdges)
		val touched = LinkedHashSet<Int>()
		var anyFlip = false
		var promotedAny = false

		for (segIndex in 0 until along.size - 1) {
			val u = along[segIndex].first
			val v = along[segIndex + 1].first
			val segEdge = MeshElement.Edge.of(u, v)
			val existingOwners = flips.owners(segEdge).size
			if (existingOwners == 2 && segEdge !in locked) promotedAny = true
			locked += segEdge
			touched += u; touched += v
			if (existingOwners > 0) continue

			val ux = p[u * 2].toDouble(); val uy = p[u * 2 + 1].toDouble()
			val vx = p[v * 2].toDouble(); val vy = p[v * 2 + 1].toDouble()
			val crossing = flips.allEdges().filter { e ->
				e.endpointLow != u && e.endpointLow != v && e.endpointHigh != u && e.endpointHigh != v &&
					segmentsCross(ux, uy, vx, vy, p[e.endpointLow * 2].toDouble(), p[e.endpointLow * 2 + 1].toDouble(), p[e.endpointHigh * 2].toDouble(), p[e.endpointHigh * 2 + 1].toDouble())
			}
			if (crossing.isEmpty()) return null
			if (crossing.any { e -> flips.owners(e).size != 2 || e in locked }) return null

			val queue = ArrayDeque(crossing)
			var guard = crossing.size * crossing.size * 4 + 32
			while (queue.isNotEmpty()) {
				if (--guard < 0) return null
				val e = queue.removeFirst()
				if (flips.owners(e).size != 2) continue
				val opposite = flips.oppositePair(e) ?: continue
				if (!flips.flip(e, delaunay = false, exactTexture = false)) {
					queue.addLast(e)
					continue
				}
				anyFlip = true
				remainingSupport -= e
				touched += e.endpointLow; touched += e.endpointHigh
				touched += opposite.first; touched += opposite.second
				val nextEdge = MeshElement.Edge.of(opposite.first, opposite.second)
				if (nextEdge != segEdge &&
					opposite.first != u && opposite.first != v && opposite.second != u && opposite.second != v &&
					segmentsCross(ux, uy, vx, vy, p[opposite.first * 2].toDouble(), p[opposite.first * 2 + 1].toDouble(), p[opposite.second * 2].toDouble(), p[opposite.second * 2 + 1].toDouble())
				) {
					queue.addLast(nextEdge)
				}
			}
			if (flips.owners(segEdge).isEmpty()) return null
		}

		if (!anyFlip && !promotedAny && flips.owners(target).isEmpty()) return null
		val indices = flips.lawson(touched, locked)
		val nextMeshing = MeshMeshingOps.pack(locked, remainingSupport, indices)
		val result = DrawableMesh(mesh.positions, mesh.uvs, indices, nextMeshing)
		if (!keepsLegal(mesh, result)) return null
		val newElements = along.mapTo(LinkedHashSet<MeshElement>()) { MeshElement.Vertex(it.first) }
		return TopologyOpResult(MeshTopologyEdit(result, List(n) { VertexSource.FromOld(it) }), newElements)
	}

	private fun segmentsCross(
		ax: Double, ay: Double, bx: Double, by: Double,
		cx: Double, cy: Double, dx: Double, dy: Double,
	): Boolean {
		fun orient(px: Double, py: Double, qx: Double, qy: Double, rx: Double, ry: Double) =
			(qx - px) * (ry - py) - (qy - py) * (rx - px)
		val o1 = orient(ax, ay, bx, by, cx, cy)
		val o2 = orient(ax, ay, bx, by, dx, dy)
		val o3 = orient(cx, cy, dx, dy, ax, ay)
		val o4 = orient(cx, cy, dx, dy, bx, by)
		return ((o1 > 1e-9 && o2 < -1e-9) || (o1 < -1e-9 && o2 > 1e-9)) &&
			((o3 > 1e-9 && o4 < -1e-9) || (o3 < -1e-9 && o4 > 1e-9))
	}

	/**
	 * Deletes edges cleanly under the Zipzi 2D / Cubism solid-vs-dashed model:
	 * - Boundary edge (`owners == 1`): removes the outer triangle and trims orphaned vertices cleanly.
	 * - Interior edge (`owners == 2`):
	 *   - If currently SOLID (`User` or `Support`), releases it from constraints so it immediately
	 *     turns DASHED (`Automatic`) and locally legalizes if Delaunay improves the quad (never
	 *     refusing non-convex quads just to release a solid edge!).
	 *   - If already DASHED (`Automatic`), flips it across its quad when convex (legacy behavior).
	 */
	fun deleteEdges(mesh: DrawableMesh, edges: Set<MeshElement.Edge>, shapes: MeshShapes = MeshShapes()): TopologyOpResult? {
		if (edges.isEmpty()) return null
		val (origUser, origSupport) = MeshMeshingOps.initialSets(mesh)
		val nextUser = LinkedHashSet(origUser)
		val nextSupport = LinkedHashSet(origSupport)
		val flips = Flips(mesh, shapes)
		val pinchedBefore = pinchedVertices(mesh.indices, mesh.vertexCount)
		val sortedEdges = edges.sortedWith(compareBy({ it.endpointLow }, { it.endpointHigh }))
		var releasedConstraint = false
		var flippedOrRemoved = false
		val legalizeAround = LinkedHashSet<Int>()

		for (edge in sortedEdges) {
			val owners = flips.owners(edge)
			when (owners.size) {
				1 -> {
					flips.remove(owners.single())
					flippedOrRemoved = true
				}
				2 -> {
					if (edge in nextUser) {
						nextUser -= edge
						nextSupport -= edge
						releasedConstraint = true
						legalizeAround += edge.endpointLow
						legalizeAround += edge.endpointHigh
						if (flips.flip(edge, delaunay = true, exactTexture = false)) {
							flippedOrRemoved = true
						}
					} else {
						if (!flips.flip(edge, delaunay = false, exactTexture = false)) return null
						nextSupport -= edge
						flippedOrRemoved = true
					}
				}
				else -> return null
			}
		}

		if (!releasedConstraint && !flippedOrRemoved) return null
		val triangles = if (legalizeAround.isNotEmpty() && !flippedOrRemoved) {
			flips.lawson(legalizeAround, nextUser)
		} else {
			flips.triangles()
		}
		if (triangles.isEmpty()) return null
		val used = BooleanArray(mesh.vertexCount)
		triangles.forEach { used[it] = true }
		val keep = (0 until mesh.vertexCount).filter { used[it] }
		val remap = IntArray(mesh.vertexCount) { -1 }
		keep.forEachIndexed { newIndex, oldIndex -> remap[oldIndex] = newIndex }
		val positions = FloatArray(keep.size * 2)
		val uvs = FloatArray(keep.size * 2)
		keep.forEachIndexed { newIndex, oldIndex ->
			for (component in 0..1) {
				positions[newIndex * 2 + component] = mesh.positions[oldIndex * 2 + component]
				uvs[newIndex * 2 + component] = mesh.uvs.getOrElse(oldIndex * 2 + component) { 0f }
			}
		}
		val indices = IntArray(triangles.size) { remap[triangles[it]] }
		val sources = keep.map { VertexSource.FromOld(it) }
		val nextMeshing = MeshMeshingOps.remap(nextUser, nextSupport, sources, indices)
		val result = DrawableMesh(positions, uvs, indices, nextMeshing)
		if (!keepsLegal(mesh, result)) return null
		val pinchedAfter = pinchedVertices(indices, keep.size).mapTo(HashSet()) { keep[it] }
		if (!pinchedBefore.containsAll(pinchedAfter)) return null
		return TopologyOpResult(MeshTopologyEdit(result, sources), emptySet())
	}

	/**
	 * Releases solid interior edges (`User` or `Support`) directly to DASHED `Automatic` edges
	 * (and locally legalizes toward Delaunay without refusing concave quads), while trimming any
	 * boundary edges cleanly. Used by the dedicated Mesh Delete / Eraser tool so clicking any
	 * solid interior edge always turns it dashed immediately.
	 */
	fun releaseEdges(mesh: DrawableMesh, edges: Set<MeshElement.Edge>, shapes: MeshShapes = MeshShapes()): TopologyOpResult? {
		if (edges.isEmpty()) return null
		val (origUser, origSupport) = MeshMeshingOps.initialSets(mesh)
		val nextUser = LinkedHashSet(origUser)
		val nextSupport = LinkedHashSet(origSupport)
		val flips = Flips(mesh, shapes)
		val pinchedBefore = pinchedVertices(mesh.indices, mesh.vertexCount)
		val sortedEdges = edges.sortedWith(compareBy({ it.endpointLow }, { it.endpointHigh }))
		var changed = false
		val legalizeAround = LinkedHashSet<Int>()

		for (edge in sortedEdges) {
			val owners = flips.owners(edge)
			when (owners.size) {
				1 -> {
					flips.remove(owners.single())
					changed = true
				}
				2 -> {
					val wasSolid = (edge in nextUser) || (edge in nextSupport)
					if (wasSolid) {
						nextUser -= edge
						nextSupport -= edge
						changed = true
						legalizeAround += edge.endpointLow
						legalizeAround += edge.endpointHigh
						flips.flip(edge, delaunay = true, exactTexture = false)
					} else if (flips.flip(edge, delaunay = false, exactTexture = false)) {
						changed = true
					}
				}
				else -> continue
			}
		}

		if (!changed) return null
		val triangles = if (legalizeAround.isNotEmpty()) {
			flips.lawson(legalizeAround, nextUser)
		} else {
			flips.triangles()
		}
		if (triangles.isEmpty()) return null
		val used = BooleanArray(mesh.vertexCount)
		triangles.forEach { used[it] = true }
		val keep = (0 until mesh.vertexCount).filter { used[it] }
		val remap = IntArray(mesh.vertexCount) { -1 }
		keep.forEachIndexed { newIndex, oldIndex -> remap[oldIndex] = newIndex }
		val positions = FloatArray(keep.size * 2)
		val uvs = FloatArray(keep.size * 2)
		keep.forEachIndexed { newIndex, oldIndex ->
			for (component in 0..1) {
				positions[newIndex * 2 + component] = mesh.positions[oldIndex * 2 + component]
				uvs[newIndex * 2 + component] = mesh.uvs.getOrElse(oldIndex * 2 + component) { 0f }
			}
		}
		val indices = IntArray(triangles.size) { remap[triangles[it]] }
		val sources = keep.map { VertexSource.FromOld(it) }
		val nextMeshing = MeshMeshingOps.remap(nextUser, nextSupport, sources, indices)
		val result = DrawableMesh(positions, uvs, indices, nextMeshing)
		if (!keepsLegal(mesh, result)) return null
		val pinchedAfter = pinchedVertices(indices, keep.size).mapTo(HashSet()) { keep[it] }
		if (!pinchedBefore.containsAll(pinchedAfter)) return null
		return TopologyOpResult(MeshTopologyEdit(result, sources), emptySet())
	}

	/**
	 * Legalizes unprotected interior edges toward Delaunay.
	 * When [dropSupport] is true (Auto-Reconnect), releases all `EdgeSupport` edges so every
	 * non-User interior edge is freely re-triangulated while keeping `Boundary` and ALL `User`
	 * solid edges intact.
	 */
	fun retriangulate(
		mesh: DrawableMesh,
		around: Set<Int>,
		shapes: MeshShapes = MeshShapes(),
		protectedEdges: Set<MeshElement.Edge> = emptySet(),
		dropSupport: Boolean = false,
	): TopologyOpResult? {
		val (origUser, origSupport) = MeshMeshingOps.initialSets(mesh)
		val locked = origUser + protectedEdges
		val scope = around.filterTo(LinkedHashSet()) { it in 0 until mesh.vertexCount }.ifEmpty { (0 until mesh.vertexCount).toSet() }
		val indices = Flips(mesh, shapes).lawson(scope, locked)
		val nextSupport = if (dropSupport) emptySet() else origSupport
		val nextMeshing = MeshMeshingOps.pack(origUser, nextSupport, indices)
		if (indices.contentEquals(mesh.indices) && (!dropSupport || nextMeshing == mesh.meshing)) return null
		val result = DrawableMesh(mesh.positions, mesh.uvs, indices, nextMeshing)
		if (!keepsLegal(mesh, result)) return null
		return TopologyOpResult(MeshTopologyEdit(result, List(mesh.vertexCount) { VertexSource.FromOld(it) }), emptySet())
	}

	/** Full Auto-Reconnect: keeps Boundary + all User solid edges and retriangulates all automatic edges. */
	fun reconnect(mesh: DrawableMesh, shapes: MeshShapes = MeshShapes()): TopologyOpResult? =
		retriangulate(mesh, emptySet(), shapes, dropSupport = true)

	fun outlineVertices(indices: IntArray): Set<Int> =
		MeshTopology.edgeUses(indices).filterValues { it.size == 1 }.keys
			.flatMapTo(sortedSetOf()) { listOf(it.endpointLow, it.endpointHigh) }

	fun isLegal(mesh: DrawableMesh): Boolean {
		val count = mesh.vertexCount
		if (mesh.indices.isEmpty() || mesh.indices.size % 3 != 0 || mesh.indices.any { it !in 0 until count }) return false
		val used = BooleanArray(count)
		mesh.indices.forEach { used[it] = true }
		if (!used.all { it }) return false
		val floor = extent(mesh.positions).let { it * it } * 1e-10f
		for (ordinal in 0 until mesh.indices.size / 3) {
			val a = mesh.indices[ordinal * 3]; val b = mesh.indices[ordinal * 3 + 1]; val c = mesh.indices[ordinal * 3 + 2]
			if (a == b || b == c || a == c) return false
			if (abs(area(mesh.positions, a, b, c)) <= floor) return false
		}
		return MeshTopology.edgeUses(mesh.indices).values.all { it.size <= 2 }
	}

	private fun keepsLegal(before: DrawableMesh, after: DrawableMesh): Boolean = isLegal(after) || !isLegal(before)

	fun pinchedVertices(indices: IntArray, vertexCount: Int): Set<Int> {
		val incident = Array(vertexCount) { ArrayList<Int>(6) }
		for (ordinal in 0 until indices.size / 3) for (slot in 0..2) indices[ordinal * 3 + slot].takeIf { it in 0 until vertexCount }?.let { incident[it] += ordinal }
		val pinched = LinkedHashSet<Int>()
		for (vertex in 0 until vertexCount) {
			val fan = incident[vertex]
			if (fan.size < 2) continue
			val reached = HashSet<Int>().apply { add(fan[0]) }
			val queue = ArrayDeque(listOf(fan[0]))
			while (queue.isNotEmpty()) {
				val current = queue.removeFirst()
				val corners = (0..2).map { indices[current * 3 + it] }.filter { it != vertex }
				for (other in fan) if (other !in reached && (0..2).any { indices[other * 3 + it] in corners }) { reached += other; queue += other }
			}
			if (reached.size != fan.size) pinched += vertex
		}
		return pinched
	}

	private class Flips(private val mesh: DrawableMesh, shapes: MeshShapes) {
		private val tris: MutableList<IntArray?> = mesh.indices.toList().chunked(3).map { it.toIntArray() }.toMutableList()
		private val uses = HashMap<MeshElement.Edge, MutableList<Int>>()
		private val judge = shapes.judge?.takeIf { it.size == mesh.positions.size } ?: mesh.positions
		private val checks = (listOf(mesh.positions, judge) + shapes.forms.filter { it.size == mesh.positions.size }).distinct()

		init {
			tris.forEachIndexed { ordinal, tri -> tri?.let { for (slot in 0..2) edge(it, slot).let { e -> uses.getOrPut(e) { ArrayList(2) } += ordinal } } }
		}

		private fun edge(tri: IntArray, slot: Int) = MeshElement.Edge.of(tri[slot], tri[(slot + 1) % 3])

		fun owners(edge: MeshElement.Edge): List<Int> = uses[edge].orEmpty()

		fun allEdges(): List<MeshElement.Edge> =
			uses.keys.sortedWith(compareBy({ it.endpointLow }, { it.endpointHigh }))

		fun oppositePair(edge: MeshElement.Edge): Pair<Int, Int>? {
			val owners = uses[edge] ?: return null
			if (owners.size != 2) return null
			val t1 = tris[owners[0]] ?: return null
			val t2 = tris[owners[1]] ?: return null
			val a = edge.endpointLow; val b = edge.endpointHigh
			val c = t1.firstOrNull { it != a && it != b } ?: return null
			val d = t2.firstOrNull { it != a && it != b } ?: return null
			return c to d
		}

		fun triangles(): IntArray = tris.filterNotNull().flatMap { it.toList() }.toIntArray()

		fun remove(ordinal: Int) {
			val tri = tris[ordinal] ?: return
			for (slot in 0..2) {
				val e = edge(tri, slot)
				uses[e]?.let { it.remove(ordinal); if (it.isEmpty()) uses.remove(e) }
			}
			tris[ordinal] = null
		}

		fun flip(edge: MeshElement.Edge, delaunay: Boolean, exactTexture: Boolean): Boolean {
			val owners = uses[edge] ?: return false
			if (owners.size != 2) return false
			val first = owners[0]; val second = owners[1]
			val t1 = tris[first] ?: return false; val t2 = tris[second] ?: return false
			val a = edge.endpointLow; val b = edge.endpointHigh
			val c = t1.firstOrNull { it != a && it != b } ?: return false
			val d = t2.firstOrNull { it != a && it != b } ?: return false
			if (c == d || MeshElement.Edge.of(c, d) in uses) return false
			if (checks.any { !convex(it, a, b, c, d) }) return false
			if (delaunay && !inCircle(judge, a, b, c, d)) return false
			if (exactTexture && !affineUv(a, b, c, d)) return false
			tris[first] = wound(intArrayOf(c, d, a), sign(t1))
			tris[second] = wound(intArrayOf(d, c, b), sign(t2))
			uses.remove(edge)
			uses[MeshElement.Edge.of(c, d)] = mutableListOf(first, second)
			uses[MeshElement.Edge.of(b, c)]?.let { list -> list[list.indexOf(first)] = second }
			uses[MeshElement.Edge.of(a, d)]?.let { list -> list[list.indexOf(second)] = first }
			return true
		}

		fun lawson(around: Set<Int>, protectedEdges: Set<MeshElement.Edge> = emptySet()): IntArray {
			val queue = ArrayDeque<MeshElement.Edge>()
			val queued = HashSet<MeshElement.Edge>()
			fun push(e: MeshElement.Edge) { if (uses[e]?.size == 2 && e !in protectedEdges && queued.add(e)) queue += e }
			uses.keys.sortedWith(compareBy({ it.endpointLow }, { it.endpointHigh }))
				.filter { e -> e !in protectedEdges && (e.endpointLow in around || e.endpointHigh in around || uses.getValue(e).any { ordinal -> tris[ordinal]!!.any { it in around } }) }
				.forEach(::push)
			var budget = maxOf(1024, tris.size * 8)
			while (queue.isNotEmpty() && budget > 0) {
				val e = queue.removeFirst()
				queued -= e
				if (e in protectedEdges) continue
				val owners = uses[e] ?: continue
				if (owners.size != 2) continue
				val c = tris[owners[0]]!!.first { it != e.endpointLow && it != e.endpointHigh }
				val d = tris[owners[1]]!!.first { it != e.endpointLow && it != e.endpointHigh }
				if (!flip(e, delaunay = true, exactTexture = true)) continue
				budget--
				for (corner in listOf(e.endpointLow, e.endpointHigh)) { push(MeshElement.Edge.of(corner, c)); push(MeshElement.Edge.of(corner, d)) }
			}
			return triangles()
		}

		private fun sign(tri: IntArray) = if (area(mesh.positions, tri[0], tri[1], tri[2]) >= 0f) 1f else -1f

		private fun wound(tri: IntArray, sign: Float): IntArray =
			if ((area(mesh.positions, tri[0], tri[1], tri[2]) >= 0f) == (sign > 0f)) tri else intArrayOf(tri[0], tri[2], tri[1])

		private fun convex(frame: FloatArray, a: Int, b: Int, c: Int, d: Int): Boolean {
			val floor = maxOf(lengthSquared(frame, a, b), lengthSquared(frame, c, d)) * 1e-6f
			val ac = area(frame, a, b, c); val ad = area(frame, a, b, d)
			val ca = area(frame, c, d, a); val cb = area(frame, c, d, b)
			return ac * ad < 0f && ca * cb < 0f && minOf(abs(ac), abs(ad), abs(ca), abs(cb)) > floor
		}

		private fun inCircle(frame: FloatArray, a: Int, b: Int, c: Int, d: Int): Boolean {
			val dx = frame[d * 2].toDouble(); val dy = frame[d * 2 + 1].toDouble()
			val scale = listOf(a, b, c).maxOf { maxOf(abs(frame[it * 2] - dx), abs(frame[it * 2 + 1] - dy)) }.takeIf { it > 0.0 } ?: return false
			fun x(i: Int) = (frame[i * 2] - dx) / scale
			fun y(i: Int) = (frame[i * 2 + 1] - dy) / scale
			val det = (x(a) * x(a) + y(a) * y(a)) * (x(b) * y(c) - x(c) * y(b)) - (x(b) * x(b) + y(b) * y(b)) * (x(a) * y(c) - x(c) * y(a)) +
				(x(c) * x(c) + y(c) * y(c)) * (x(a) * y(b) - x(b) * y(a))
			val orientation = (x(b) - x(a)) * (y(c) - y(a)) - (y(b) - y(a)) * (x(c) - x(a))
			return if (orientation > 0.0) det > 1e-9 else det < -1e-9
		}

		private fun affineUv(a: Int, b: Int, c: Int, d: Int): Boolean {
			if (mesh.uvs.size != mesh.positions.size) return false
			val p = mesh.positions
			val denominator = (p[b * 2 + 1] - p[c * 2 + 1]) * (p[a * 2] - p[c * 2]) + (p[c * 2] - p[b * 2]) * (p[a * 2 + 1] - p[c * 2 + 1])
			if (abs(denominator) < 1e-12f) return false
			val x = p[d * 2]; val y = p[d * 2 + 1]
			val wa = ((p[b * 2 + 1] - p[c * 2 + 1]) * (x - p[c * 2]) + (p[c * 2] - p[b * 2]) * (y - p[c * 2 + 1])) / denominator
			val wb = ((p[c * 2 + 1] - p[a * 2 + 1]) * (x - p[c * 2]) + (p[a * 2] - p[c * 2]) * (y - p[c * 2 + 1])) / denominator
			val wc = 1f - wa - wb
			val uv = mesh.uvs
			val tolerance = extent(uv) * 2e-4f
			return (0..1).all { k -> abs(uv[a * 2 + k] * wa + uv[b * 2 + k] * wb + uv[c * 2 + k] * wc - uv[d * 2 + k]) <= tolerance }
		}
	}

	private fun lengthSquared(frame: FloatArray, a: Int, b: Int): Float {
		val dx = frame[a * 2] - frame[b * 2]; val dy = frame[a * 2 + 1] - frame[b * 2 + 1]
		return dx * dx + dy * dy
	}

	private fun area(positions: FloatArray, a: Int, b: Int, c: Int): Float =
		(positions[b * 2] - positions[a * 2]) * (positions[c * 2 + 1] - positions[a * 2 + 1]) -
			(positions[b * 2 + 1] - positions[a * 2 + 1]) * (positions[c * 2] - positions[a * 2])

	private fun extent(positions: FloatArray): Float {
		if (positions.isEmpty()) return 1f
		var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
		for (index in positions.indices step 2) {
			minX = minOf(minX, positions[index]); maxX = maxOf(maxX, positions[index])
			minY = minOf(minY, positions[index + 1]); maxY = maxOf(maxY, positions[index + 1])
		}
		return maxOf(maxX - minX, maxY - minY, 1e-6f)
	}
}
