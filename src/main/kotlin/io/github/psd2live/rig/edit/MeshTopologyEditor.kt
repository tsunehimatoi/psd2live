package io.github.psd2live.rig.edit

import io.github.psd2live.format.eval.VertexSource as IrVertexSource
import io.github.psd2live.rig.model.*
import kotlin.math.abs
import kotlin.math.hypot

enum class MeshSelectMode {
	Vertex,
	Edge,
	Face,
}

sealed interface MeshElement {
	data class Vertex(val index: Int) : MeshElement

	data class Edge(val endpointLow: Int, val endpointHigh: Int) : MeshElement {
		companion object {
			fun of(vertexA: Int, vertexB: Int): Edge =
				if (vertexA <= vertexB) {
					Edge(vertexA, vertexB)
				} else {
					Edge(vertexB, vertexA)
				}
		}
	}

	data class Face(val triangleIndex: Int) : MeshElement
}

sealed interface VertexSource {
	data class FromOld(val oldIndex: Int) : VertexSource
	data class AverageOf(val oldIndices: List<Int>) : VertexSource
	data class LerpOf(val oldA: Int, val oldB: Int, val t: Float) : VertexSource
	data class BarycentricOf(
		val oldA: Int,
		val oldB: Int,
		val oldC: Int,
		val wa: Float,
		val wb: Float,
		val wc: Float,
	) : VertexSource
	data class WeightedOf(val indices: IntArray, val weights: FloatArray) : VertexSource
}

fun VertexSource.toIr(): IrVertexSource = when (this) {
	is VertexSource.FromOld -> IrVertexSource.FromOld(oldIndex)
	is VertexSource.AverageOf -> IrVertexSource.AverageOf(oldIndices)
	is VertexSource.LerpOf -> IrVertexSource.LerpOf(oldA, oldB, t)
	is VertexSource.BarycentricOf -> IrVertexSource.BarycentricOf(oldA, oldB, oldC, wa, wb, wc)
	is VertexSource.WeightedOf -> IrVertexSource.WeightedOf(indices, weights)
}

class MeshTopologyEdit(
	val newMesh: DrawableMesh,
	val vertexSources: List<VertexSource>,
)

fun PuppetModel.withMeshTopologyEdit(id: DrawableId, edit: MeshTopologyEdit): PuppetModel {
	val drawable = drawables.firstOrNull { candidate -> candidate.id == id } ?: return this
	val oldMesh = drawable.mesh ?: return this
	val newVertexCount = edit.newMesh.vertexCount
	if (edit.vertexSources.size != newVertexCount) {
		return this
	}

	val newGeometry =
		drawable.geometryGrid?.let { grid ->
			KeyformGrid(
				axes = grid.axes,
				cells =
					grid.cells.map { cell ->
						KeyformCell(cell.coordinate, remapMeshDeltas(cell.form, edit.vertexSources, oldMesh.vertexCount))
					},
			)
		}
	val newBlendShapes =
		drawable.blendShapes.map { binding ->
			binding.copy(
				forms =
					binding.forms.map { form ->
						form?.let {
							MeshForm(
								remapMeshDeltas(MeshDeltaForm(it.positionDeltas), edit.vertexSources, oldMesh.vertexCount).positionDeltas,
								it.drawOrder,
								it.opacity,
								it.multiplyColor,
								it.screenColor,
							)
						}
					},
			)
		}

	val oldToNewIndex = IntArray(oldMesh.vertexCount) { -1 }
	edit.vertexSources.forEachIndexed { newIndex, source ->
		when (source) {
			is VertexSource.FromOld ->
				if (source.oldIndex in 0 until oldMesh.vertexCount && oldToNewIndex[source.oldIndex] == -1) {
					oldToNewIndex[source.oldIndex] = newIndex
				}

			is VertexSource.AverageOf ->
				for (oldIndex in source.oldIndices) {
					if (oldIndex in 0 until oldMesh.vertexCount && oldToNewIndex[oldIndex] == -1) {
						oldToNewIndex[oldIndex] = newIndex
					}
				}

			is VertexSource.LerpOf -> {}
			is VertexSource.BarycentricOf -> {}
			is VertexSource.WeightedOf -> {}
		}
	}

	val newInfluences =
		drawable.influences.mapNotNull { inf ->
			if (inf.vertexIndices.isNotEmpty()) {
				remapSparseInfluence(inf, edit, oldMesh)
			} else {
				val remapped = remapInfluenceValues(inf, edit.vertexSources, oldMesh.vertexCount)
				remapped.copy(weights = FloatArray(newVertexCount) { remapped.weights[it].coerceIn(0f, 1f) })
			}
		}

	val newDrawables =
		drawables.map { candidate ->
			if (candidate.id == id) {
				candidate.copy(mesh = edit.newMesh, geometryGrid = newGeometry, blendShapes = newBlendShapes, influences = newInfluences)
			} else {
				candidate
			}
		}
	val newSurfaceSlices =
		if (surfaceSlices.isEmpty()) surfaceSlices else surfaceSlices.map { slice ->
			if (slice.meshId != id) {
				slice
			} else {
				val remappedUvs = slice.uvs?.let { oldUvs ->
					remapMeshDeltas(MeshDeltaForm(oldUvs), edit.vertexSources, oldMesh.vertexCount).positionDeltas
				}
				val remappedIndices = if (slice.indices.contentEquals(oldMesh.indices)) {
					edit.newMesh.indices.copyOf()
				} else {
					val out = ArrayList<Int>(slice.indices.size)
					var t = 0
					while (t + 2 < slice.indices.size) {
						val a = oldToNewIndex.getOrElse(slice.indices[t]) { -1 }
						val b = oldToNewIndex.getOrElse(slice.indices[t + 1]) { -1 }
						val c = oldToNewIndex.getOrElse(slice.indices[t + 2]) { -1 }
						if (a >= 0 && b >= 0 && c >= 0) {
							out.add(a); out.add(b); out.add(c)
						}
						t += 3
					}
					out.toIntArray()
				}
				slice.copy(indices = remappedIndices, uvs = remappedUvs)
			}
		}
	val newGlues =
		glues.map { glue ->
			if (glue.meshA != id && glue.meshB != id) {
				glue
			} else {
				val remappedPairs =
					glue.pairs.mapNotNull { pair ->
						val newIndexA = if (glue.meshA == id) oldToNewIndex.getOrElse(pair.indexA) { -1 } else pair.indexA
						val newIndexB = if (glue.meshB == id) oldToNewIndex.getOrElse(pair.indexB) { -1 } else pair.indexB
						if (newIndexA < 0 || newIndexB < 0) {
							null
						} else {
							GluePair(newIndexA, newIndexB, pair.weightA, pair.weightB)
						}
					}
				glue.copy(pairs = remappedPairs)
			}
		}
	val newVertexGroups = vertexGroups.map { group ->
		if (group.drawableId != id) group else group.copy(weights = remapVertexWeights(group, edit.vertexSources, oldMesh.vertexCount))
	}
	return copy(drawables = newDrawables, surfaceSlices = newSurfaceSlices, glues = newGlues, vertexGroups = newVertexGroups)
}

/** The old vertices a new one is made of, with their shares, which add up to one. */
private fun VertexSource.shares(): List<Pair<Int, Float>> {
	val shares = when (this) {
		is VertexSource.FromOld -> listOf(oldIndex to 1f)
		is VertexSource.AverageOf -> oldIndices.map { it to 1f }
		is VertexSource.LerpOf -> listOf(oldA to 1f - t, oldB to t)
		is VertexSource.BarycentricOf -> listOf(oldA to wa, oldB to wb, oldC to wc)
		is VertexSource.WeightedOf -> indices.indices.map { indices[it] to weights[it] }
	}.filter { abs(it.second) > 1e-4f }
	val total = shares.fold(0f) { sum, share -> sum + share.second }
	return shares.map { (index, share) -> index to share / total }
}

/**
 * A sparse influence, such as glue, holds for the vertices it lists and says nothing about their neighbours. So a new
 * vertex belongs to it only if all the old ones it is made of do. Null if none is left.
 */
private fun remapSparseInfluence(inf: DeformInfluence, edit: MeshTopologyEdit, oldMesh: DrawableMesh): DeformInfluence? {
	val entryOf = HashMap<Int, Int>()
	inf.vertexIndices.forEachIndexed { entry, vertex -> entryOf[vertex] = entry }
	fun distance(newIndex: Int, oldIndex: Int) = hypot(
		edit.newMesh.positions[newIndex * 2] - oldMesh.positions[oldIndex * 2],
		edit.newMesh.positions[newIndex * 2 + 1] - oldMesh.positions[oldIndex * 2 + 1],
	)
	// A remesh takes the nearest old vertex for a new one outside the old mesh. Only the closest of them continues it.
	val closest = HashMap<Int, Float>()
	edit.vertexSources.forEachIndexed { newIndex, source ->
		if (source is VertexSource.FromOld && source.oldIndex in entryOf) {
			closest.merge(source.oldIndex, distance(newIndex, source.oldIndex), ::minOf)
		}
	}
	val vertices = ArrayList<Int>()
	val entries = ArrayList<VertexSource>()
	edit.vertexSources.forEachIndexed { newIndex, source ->
		val shares = source.shares()
		if (shares.isEmpty() || shares.any { it.first !in entryOf }) return@forEachIndexed
		if (source is VertexSource.FromOld && distance(newIndex, source.oldIndex) > closest.getValue(source.oldIndex)) return@forEachIndexed
		vertices += newIndex
		entries += VertexSource.WeightedOf(
			IntArray(shares.size) { entryOf.getValue(shares[it].first) },
			FloatArray(shares.size) { shares[it].second },
		)
	}
	if (vertices.isEmpty()) return null
	return remapInfluenceValues(inf, entries, inf.vertexIndices.size).copy(vertexIndices = vertices.toIntArray())
}

/** The per-vertex values of [inf], where [sources] refer to its [oldCount] entries. */
private fun remapInfluenceValues(inf: DeformInfluence, sources: List<VertexSource>, oldCount: Int): DeformInfluence {
	fun remap(values: FloatArray) = remapMeshDeltas(MeshDeltaForm(values), sources, oldCount)
	val weights = remap(FloatArray(oldCount * 2) { if (it % 2 == 0) inf.weights.getOrElse(it / 2) { 0f } else 0f }).positionDeltas
	return inf.copy(
		weights = FloatArray(sources.size) { weights[it * 2] },
		sourceRestPositions = inf.sourceRestPositions?.let { remap(it).positionDeltas },
		localOffsets = inf.localOffsets?.let { grid ->
			KeyformGrid(axes = grid.axes, cells = grid.cells.map { cell -> KeyformCell(cell.coordinate, remap(cell.form.positionDeltas)) })
		},
		localShapes = inf.localShapes.map { binding ->
			binding.copy(
				forms = binding.forms.map { form ->
					form?.let { MeshForm(remap(it.positionDeltas).positionDeltas, it.drawOrder, it.opacity, it.multiplyColor, it.screenColor) }
				},
			)
		},
	)
}

private fun remapVertexWeights(group: VertexGroup, vertexSources: List<VertexSource>, oldVertexCount: Int): FloatArray {
	val asDeltas = FloatArray(group.weights.size * 2) { if (it % 2 == 0) group.weights[it / 2] else 0f }
	val remapped = remapMeshDeltas(MeshDeltaForm(asDeltas), vertexSources, oldVertexCount).positionDeltas
	return FloatArray(vertexSources.size) { remapped[it * 2].coerceIn(0f, 1f) }
}

private fun remapMeshDeltas(form: MeshDeltaForm, vertexSources: List<VertexSource>, oldVertexCount: Int): MeshDeltaForm {
	val oldDeltas = form.positionDeltas

	fun oldDeltaX(oldIndex: Int): Float = if (oldIndex in 0 until oldVertexCount && oldIndex * 2 < oldDeltas.size) oldDeltas[oldIndex * 2] else 0f

	fun oldDeltaY(oldIndex: Int): Float = if (oldIndex in 0 until oldVertexCount && oldIndex * 2 + 1 < oldDeltas.size) oldDeltas[oldIndex * 2 + 1] else 0f
	val newDeltas = FloatArray(vertexSources.size * 2)
	vertexSources.forEachIndexed { newIndex, source ->
		when (source) {
			is VertexSource.FromOld -> {
				newDeltas[newIndex * 2] = oldDeltaX(source.oldIndex)
				newDeltas[newIndex * 2 + 1] = oldDeltaY(source.oldIndex)
			}

			is VertexSource.AverageOf -> {
				if (source.oldIndices.isNotEmpty()) {
					var sumX = 0f
					var sumY = 0f
					for (oldIndex in source.oldIndices) {
						sumX += oldDeltaX(oldIndex)
						sumY += oldDeltaY(oldIndex)
					}
					newDeltas[newIndex * 2] = sumX / source.oldIndices.size
					newDeltas[newIndex * 2 + 1] = sumY / source.oldIndices.size
				}
			}

			is VertexSource.LerpOf -> {
				newDeltas[newIndex * 2] = oldDeltaX(source.oldA) + (oldDeltaX(source.oldB) - oldDeltaX(source.oldA)) * source.t
				newDeltas[newIndex * 2 + 1] = oldDeltaY(source.oldA) + (oldDeltaY(source.oldB) - oldDeltaY(source.oldA)) * source.t
			}

			is VertexSource.BarycentricOf -> {
				newDeltas[newIndex * 2] = oldDeltaX(source.oldA) * source.wa + oldDeltaX(source.oldB) * source.wb + oldDeltaX(source.oldC) * source.wc
				newDeltas[newIndex * 2 + 1] = oldDeltaY(source.oldA) * source.wa + oldDeltaY(source.oldB) * source.wb + oldDeltaY(source.oldC) * source.wc
			}

			is VertexSource.WeightedOf -> {
				for (slot in source.indices.indices) {
					val index = source.indices[slot]
					val weight = source.weights[slot]
					newDeltas[newIndex * 2] += oldDeltaX(index) * weight
					newDeltas[newIndex * 2 + 1] += oldDeltaY(index) * weight
				}
			}
		}
	}
	return MeshDeltaForm(newDeltas)
}

object MeshTopology {
	fun uniqueEdges(triangleIndices: IntArray): List<MeshElement.Edge> {
		val edges = LinkedHashSet<MeshElement.Edge>()
		val triangleCount = triangleIndices.size / 3
		for (triangleIndex in 0 until triangleCount) {
			edges.addAll(edgesOfTriangle(triangleIndices, triangleIndex))
		}
		return edges.toList()
	}

	fun edgesOfTriangle(triangleIndices: IntArray, triangleIndex: Int): List<MeshElement.Edge> {
		val cornerA = triangleIndices[triangleIndex * 3]
		val cornerB = triangleIndices[triangleIndex * 3 + 1]
		val cornerC = triangleIndices[triangleIndex * 3 + 2]
		return listOf(
			MeshElement.Edge.of(cornerA, cornerB),
			MeshElement.Edge.of(cornerB, cornerC),
			MeshElement.Edge.of(cornerC, cornerA),
		)
	}

	fun verticesOfTriangle(triangleIndices: IntArray, triangleIndex: Int): Set<Int> =
		setOf(
			triangleIndices[triangleIndex * 3],
			triangleIndices[triangleIndex * 3 + 1],
			triangleIndices[triangleIndex * 3 + 2],
		)

	fun coveredVertexIndices(elements: Set<MeshElement>, triangleIndices: IntArray): Set<Int> {
		val covered = HashSet<Int>()
		for (element in elements) {
			when (element) {
				is MeshElement.Vertex -> covered.add(element.index)

				is MeshElement.Edge -> {
					covered.add(element.endpointLow)
					covered.add(element.endpointHigh)
				}

				is MeshElement.Face -> covered.addAll(verticesOfTriangle(triangleIndices, element.triangleIndex))
			}
		}
		return covered
	}

	fun edgesWithBothEndpointsSelected(triangleIndices: IntArray, selectedVertexIndices: Set<Int>): Set<MeshElement.Edge> =
		uniqueEdges(triangleIndices)
			.filter { edge -> edge.endpointLow in selectedVertexIndices && edge.endpointHigh in selectedVertexIndices }
			.toSet()

	fun facesWithAllVerticesSelected(triangleIndices: IntArray, selectedVertexIndices: Set<Int>): Set<MeshElement.Face> {
		val faces = HashSet<MeshElement.Face>()
		val triangleCount = triangleIndices.size / 3
		for (triangleIndex in 0 until triangleCount) {
			if (verticesOfTriangle(triangleIndices, triangleIndex).all { vertexIndex -> vertexIndex in selectedVertexIndices }) {
				faces.add(MeshElement.Face(triangleIndex))
			}
		}
		return faces
	}

	fun facesWithAllEdgesSelected(triangleIndices: IntArray, selectedEdges: Set<MeshElement.Edge>): Set<MeshElement.Face> {
		val faces = HashSet<MeshElement.Face>()
		val triangleCount = triangleIndices.size / 3
		for (triangleIndex in 0 until triangleCount) {
			if (edgesOfTriangle(triangleIndices, triangleIndex).all { edge -> edge in selectedEdges }) {
				faces.add(MeshElement.Face(triangleIndex))
			}
		}
		return faces
	}

	fun buildVertexAdjacency(vertexCount: Int, triangleIndices: IntArray): List<IntArray> {
		val neighborSets = List(vertexCount) { HashSet<Int>() }

		fun connect(vertexA: Int, vertexB: Int) {
			if (vertexA in 0 until vertexCount && vertexB in 0 until vertexCount && vertexA != vertexB) {
				neighborSets[vertexA].add(vertexB)
				neighborSets[vertexB].add(vertexA)
			}
		}
		val triangleCount = triangleIndices.size / 3
		for (triangleIndex in 0 until triangleCount) {
			val cornerA = triangleIndices[triangleIndex * 3]
			val cornerB = triangleIndices[triangleIndex * 3 + 1]
			val cornerC = triangleIndices[triangleIndex * 3 + 2]
			connect(cornerA, cornerB)
			connect(cornerB, cornerC)
			connect(cornerC, cornerA)
		}
		return neighborSets.map { neighbors -> neighbors.toIntArray() }
	}

	fun connectedVertices(adjacency: List<IntArray>, seedVertexIndex: Int): Set<Int> {
		if (seedVertexIndex !in adjacency.indices) {
			return emptySet()
		}
		val reached = HashSet<Int>()
		val frontier = ArrayDeque<Int>()
		reached.add(seedVertexIndex)
		frontier.add(seedVertexIndex)
		while (frontier.isNotEmpty()) {
			val vertexIndex = frontier.removeFirst()
			for (neighbor in adjacency[vertexIndex]) {
				if (reached.add(neighbor)) {
					frontier.add(neighbor)
				}
			}
		}
		return reached
	}

	fun selectionIslands(adjacency: List<IntArray>, vertexIndices: Set<Int>): List<Set<Int>> {
		val unvisited = vertexIndices.filterTo(LinkedHashSet()) { vertexIndex -> vertexIndex in adjacency.indices }
		val islands = ArrayList<Set<Int>>()
		while (unvisited.isNotEmpty()) {
			val seed = unvisited.first()
			val island = HashSet<Int>()
			val frontier = ArrayDeque<Int>()
			island.add(seed)
			unvisited.remove(seed)
			frontier.add(seed)
			while (frontier.isNotEmpty()) {
				val vertexIndex = frontier.removeFirst()
				for (neighbor in adjacency[vertexIndex]) {
					if (neighbor in unvisited) {
						unvisited.remove(neighbor)
						island.add(neighbor)
						frontier.add(neighbor)
					}
				}
			}
			islands.add(island)
		}
		return islands
	}

	fun edgeUses(triangleIndices: IntArray): Map<MeshElement.Edge, List<Int>> {
		val uses = LinkedHashMap<MeshElement.Edge, MutableList<Int>>()
		for (ordinal in 0 until triangleIndices.size / 3) {
			for (slot in 0..2) {
				val a = triangleIndices[ordinal * 3 + slot]
				val b = triangleIndices[ordinal * 3 + (slot + 1) % 3]
				uses.getOrPut(MeshElement.Edge.of(a, b)) { mutableListOf() }.add(ordinal)
			}
		}
		return uses
	}

	fun rimLoops(triangleIndices: IntArray, keptTriangle: (Int) -> Boolean): List<IntArray> {
		val triangles = triangleIndices.toList().chunked(3)
		val uses = edgeUses(triangleIndices)
		val outgoing = HashMap<Int, ArrayDeque<Int>>()
		for (ordinal in triangles.indices) {
			if (!keptTriangle(ordinal)) continue
			val triangle = triangles[ordinal]
			for (slot in 0..2) {
				val from = triangle[slot]
				val to = triangle[(slot + 1) % 3]
				val usedBy = uses[MeshElement.Edge.of(from, to)] ?: continue
				if (usedBy.size < 2 || usedBy.all(keptTriangle)) continue
				outgoing.getOrPut(to) { ArrayDeque() }.add(from)
			}
		}

		val closed = ArrayList<IntArray>()
		val open = ArrayList<IntArray>()
		var budget = outgoing.values.sumOf { it.size } + 1
		while (budget-- > 0) {
			val start = outgoing.entries.firstOrNull { it.value.isNotEmpty() }?.key ?: break
			val walk = ArrayList<Int>()
			var current = start
			var closedLoop = false
			while (true) {
				walk.add(current)
				val successors = outgoing[current]
				if (successors.isNullOrEmpty()) break
				val next = successors.removeLast()
				if (next == start) {
					closedLoop = true
					break
				}
				current = next
				if (walk.size > triangles.size + 1) break
			}
			if (walk.isNotEmpty()) {
				if (closedLoop) closed.add(walk.toIntArray()) else open.add(walk.toIntArray())
			}
		}
		return closed + open
	}
}

enum class MergeTarget {
	AtCenter,
	AtFirst,
	AtLast,
}

class TopologyOpResult(
	val edit: MeshTopologyEdit,
	val newElements: Set<MeshElement>,
)

object MeshTopologyOps {
	fun duplicateElements(mesh: DrawableMesh, coveredVertices: Set<Int>): TopologyOpResult? {
		val orderedCovered = coveredVertices.filter { vertexIndex -> vertexIndex in 0 until mesh.vertexCount }.sorted()
		if (orderedCovered.isEmpty()) {
			return null
		}
		val oldCount = mesh.vertexCount
		val copyIndexByOld = HashMap<Int, Int>(orderedCovered.size)
		orderedCovered.forEachIndexed { copyOrdinal, oldIndex -> copyIndexByOld[oldIndex] = oldCount + copyOrdinal }

		val newCount = oldCount + orderedCovered.size
		val newPositions = FloatArray(newCount * 2)
		val newUvs = FloatArray(newCount * 2)
		mesh.positions.copyInto(newPositions)
		mesh.uvs.copyInto(newUvs, endIndex = minOf(mesh.uvs.size, newUvs.size))
		orderedCovered.forEachIndexed { copyOrdinal, oldIndex ->
			val newIndex = oldCount + copyOrdinal
			newPositions[newIndex * 2] = mesh.positions[oldIndex * 2]
			newPositions[newIndex * 2 + 1] = mesh.positions[oldIndex * 2 + 1]
			if (oldIndex * 2 + 1 < mesh.uvs.size) {
				newUvs[newIndex * 2] = mesh.uvs[oldIndex * 2]
				newUvs[newIndex * 2 + 1] = mesh.uvs[oldIndex * 2 + 1]
			}
		}

		val copiedTriangles = ArrayList<Int>()
		val triangleCount = mesh.indices.size / 3
		for (triangleIndex in 0 until triangleCount) {
			val cornerA = mesh.indices[triangleIndex * 3]
			val cornerB = mesh.indices[triangleIndex * 3 + 1]
			val cornerC = mesh.indices[triangleIndex * 3 + 2]
			if (cornerA in copyIndexByOld && cornerB in copyIndexByOld && cornerC in copyIndexByOld) {
				copiedTriangles.add(copyIndexByOld.getValue(cornerA))
				copiedTriangles.add(copyIndexByOld.getValue(cornerB))
				copiedTriangles.add(copyIndexByOld.getValue(cornerC))
			}
		}
		val newIndices = mesh.indices + copiedTriangles.toIntArray()

		val sources = ArrayList<VertexSource>(newCount)
		for (oldIndex in 0 until oldCount) {
			sources.add(VertexSource.FromOld(oldIndex))
		}
		for (oldIndex in orderedCovered) {
			sources.add(VertexSource.FromOld(oldIndex))
		}
		val newElements = copyIndexByOld.values.map { copyIndex -> MeshElement.Vertex(copyIndex) }.toSet<MeshElement>()
		return TopologyOpResult(MeshTopologyEdit(DrawableMesh(newPositions, newUvs, newIndices), sources), newElements)
	}

	fun mergeVertices(mesh: DrawableMesh, orderedVertices: List<Int>, target: MergeTarget): TopologyOpResult? {
		val merged = orderedVertices.filter { vertexIndex -> vertexIndex in 0 until mesh.vertexCount }.distinct()
		if (merged.size < 2) {
			return null
		}
		val mergedSet = merged.toSet()
		val oldCount = mesh.vertexCount
		val keptOld = (0 until oldCount).filter { oldIndex -> oldIndex !in mergedSet }
		val survivorIndex = keptOld.size
		val newCount = keptOld.size + 1

		val oldToNew = IntArray(oldCount) { -1 }
		keptOld.forEachIndexed { newIndex, oldIndex -> oldToNew[oldIndex] = newIndex }
		for (oldIndex in merged) {
			oldToNew[oldIndex] = survivorIndex
		}

		val newPositions = FloatArray(newCount * 2)
		val newUvs = FloatArray(newCount * 2)

		fun uvX(oldIndex: Int): Float = if (oldIndex * 2 < mesh.uvs.size) mesh.uvs[oldIndex * 2] else 0f

		fun uvY(oldIndex: Int): Float = if (oldIndex * 2 + 1 < mesh.uvs.size) mesh.uvs[oldIndex * 2 + 1] else 0f
		keptOld.forEachIndexed { newIndex, oldIndex ->
			newPositions[newIndex * 2] = mesh.positions[oldIndex * 2]
			newPositions[newIndex * 2 + 1] = mesh.positions[oldIndex * 2 + 1]
			newUvs[newIndex * 2] = uvX(oldIndex)
			newUvs[newIndex * 2 + 1] = uvY(oldIndex)
		}
		val survivorSource: VertexSource
		when (target) {
			MergeTarget.AtCenter -> {
				var sumX = 0f
				var sumY = 0f
				var sumU = 0f
				var sumV = 0f
				for (oldIndex in merged) {
					sumX += mesh.positions[oldIndex * 2]
					sumY += mesh.positions[oldIndex * 2 + 1]
					sumU += uvX(oldIndex)
					sumV += uvY(oldIndex)
				}
				newPositions[survivorIndex * 2] = sumX / merged.size
				newPositions[survivorIndex * 2 + 1] = sumY / merged.size
				newUvs[survivorIndex * 2] = sumU / merged.size
				newUvs[survivorIndex * 2 + 1] = sumV / merged.size
				survivorSource = VertexSource.AverageOf(merged)
			}

			MergeTarget.AtFirst, MergeTarget.AtLast -> {
				val keeper = if (target == MergeTarget.AtFirst) merged.first() else merged.last()
				newPositions[survivorIndex * 2] = mesh.positions[keeper * 2]
				newPositions[survivorIndex * 2 + 1] = mesh.positions[keeper * 2 + 1]
				newUvs[survivorIndex * 2] = uvX(keeper)
				newUvs[survivorIndex * 2 + 1] = uvY(keeper)
				survivorSource = VertexSource.FromOld(keeper)
			}
		}

		val newIndices = ArrayList<Int>(mesh.indices.size)
		val triangleCount = mesh.indices.size / 3
		for (triangleIndex in 0 until triangleCount) {
			val cornerA = oldToNew[mesh.indices[triangleIndex * 3]]
			val cornerB = oldToNew[mesh.indices[triangleIndex * 3 + 1]]
			val cornerC = oldToNew[mesh.indices[triangleIndex * 3 + 2]]
			if (cornerA != cornerB && cornerB != cornerC && cornerC != cornerA) {
				newIndices.add(cornerA)
				newIndices.add(cornerB)
				newIndices.add(cornerC)
			}
		}

		val sources = ArrayList<VertexSource>(newCount)
		for (oldIndex in keptOld) {
			sources.add(VertexSource.FromOld(oldIndex))
		}
		sources.add(survivorSource)
		return TopologyOpResult(
			MeshTopologyEdit(DrawableMesh(newPositions, newUvs, newIndices.toIntArray()), sources),
			setOf(MeshElement.Vertex(survivorIndex)),
		)
	}

	fun ripElements(mesh: DrawableMesh, coveredVertices: Set<Int>, triangleTakesCopy: (Int) -> Boolean): TopologyOpResult? {
		val orderedCovered = coveredVertices.filter { vertexIndex -> vertexIndex in 0 until mesh.vertexCount }.sorted()
		if (orderedCovered.isEmpty()) {
			return null
		}
		val oldCount = mesh.vertexCount
		val triangleCount = mesh.indices.size / 3
		val copyIndexByOld = LinkedHashMap<Int, Int>()
		for (oldIndex in orderedCovered) {
			var marked = 0
			var unmarked = 0
			for (triangleIndex in 0 until triangleCount) {
				val hasCorner =
					mesh.indices[triangleIndex * 3] == oldIndex ||
						mesh.indices[triangleIndex * 3 + 1] == oldIndex ||
						mesh.indices[triangleIndex * 3 + 2] == oldIndex
				if (hasCorner) {
					if (triangleTakesCopy(triangleIndex)) {
						marked++
					} else {
						unmarked++
					}
				}
			}
			if (marked > 0 && unmarked > 0) {
				copyIndexByOld[oldIndex] = oldCount + copyIndexByOld.size
			}
		}
		if (copyIndexByOld.isEmpty()) {
			return null
		}

		val newCount = oldCount + copyIndexByOld.size
		val newPositions = FloatArray(newCount * 2)
		val newUvs = FloatArray(newCount * 2)
		mesh.positions.copyInto(newPositions)
		mesh.uvs.copyInto(newUvs, endIndex = minOf(mesh.uvs.size, newUvs.size))
		for ((oldIndex, copyIndex) in copyIndexByOld) {
			newPositions[copyIndex * 2] = mesh.positions[oldIndex * 2]
			newPositions[copyIndex * 2 + 1] = mesh.positions[oldIndex * 2 + 1]
			if (oldIndex * 2 + 1 < mesh.uvs.size) {
				newUvs[copyIndex * 2] = mesh.uvs[oldIndex * 2]
				newUvs[copyIndex * 2 + 1] = mesh.uvs[oldIndex * 2 + 1]
			}
		}
		val newIndices = mesh.indices.copyOf()
		for (triangleIndex in 0 until triangleCount) {
			if (!triangleTakesCopy(triangleIndex)) {
				continue
			}
			for (cornerSlot in 0 until 3) {
				val copyIndex = copyIndexByOld[newIndices[triangleIndex * 3 + cornerSlot]]
				if (copyIndex != null) {
					newIndices[triangleIndex * 3 + cornerSlot] = copyIndex
				}
			}
		}

		val sources = ArrayList<VertexSource>(newCount)
		for (oldIndex in 0 until oldCount) {
			sources.add(VertexSource.FromOld(oldIndex))
		}
		for (oldIndex in copyIndexByOld.keys) {
			sources.add(VertexSource.FromOld(oldIndex))
		}
		val newElements = copyIndexByOld.values.map { copyIndex -> MeshElement.Vertex(copyIndex) }.toSet<MeshElement>()
		return TopologyOpResult(MeshTopologyEdit(DrawableMesh(newPositions, newUvs, newIndices), sources), newElements)
	}

	fun connectVertices(mesh: DrawableMesh, vertexA: Int, vertexB: Int): TopologyOpResult? {
		val vertexCount = mesh.vertexCount
		if (vertexA == vertexB || vertexA !in 0 until vertexCount || vertexB !in 0 until vertexCount) {
			return null
		}
		if (MeshTopology.uniqueEdges(mesh.indices).contains(MeshElement.Edge.of(vertexA, vertexB))) {
			return null
		}
		val startX = mesh.positions[vertexA * 2]
		val startY = mesh.positions[vertexA * 2 + 1]
		val endX = mesh.positions[vertexB * 2]
		val endY = mesh.positions[vertexB * 2 + 1]

		val crossingByEdge = LinkedHashMap<MeshElement.Edge, Int>()
		val crossingSources = ArrayList<VertexSource.LerpOf>()
		val oldCount = vertexCount
		for (edge in MeshTopology.uniqueEdges(mesh.indices)) {
			if (edge.endpointLow == vertexA || edge.endpointLow == vertexB || edge.endpointHigh == vertexA || edge.endpointHigh == vertexB) {
				continue
			}
			val crossing =
				properSegmentCrossing(
					startX,
					startY,
					endX,
					endY,
					mesh.positions[edge.endpointLow * 2],
					mesh.positions[edge.endpointLow * 2 + 1],
					mesh.positions[edge.endpointHigh * 2],
					mesh.positions[edge.endpointHigh * 2 + 1],
				) ?: continue
			crossingByEdge[edge] = oldCount + crossingSources.size
			crossingSources.add(VertexSource.LerpOf(edge.endpointLow, edge.endpointHigh, crossing))
		}
		if (crossingByEdge.isEmpty()) {
			return null
		}

		val newCount = oldCount + crossingSources.size
		val newPositions = FloatArray(newCount * 2)
		val newUvs = FloatArray(newCount * 2)
		mesh.positions.copyInto(newPositions)
		mesh.uvs.copyInto(newUvs, endIndex = minOf(mesh.uvs.size, newUvs.size))
		crossingSources.forEachIndexed { crossingOrdinal, source ->
			val newIndex = oldCount + crossingOrdinal
			val t = source.t
			newPositions[newIndex * 2] = mesh.positions[source.oldA * 2] + (mesh.positions[source.oldB * 2] - mesh.positions[source.oldA * 2]) * t
			newPositions[newIndex * 2 + 1] =
				mesh.positions[source.oldA * 2 + 1] + (mesh.positions[source.oldB * 2 + 1] - mesh.positions[source.oldA * 2 + 1]) * t
			if (source.oldA * 2 + 1 < mesh.uvs.size && source.oldB * 2 + 1 < mesh.uvs.size) {
				newUvs[newIndex * 2] = mesh.uvs[source.oldA * 2] + (mesh.uvs[source.oldB * 2] - mesh.uvs[source.oldA * 2]) * t
				newUvs[newIndex * 2 + 1] = mesh.uvs[source.oldA * 2 + 1] + (mesh.uvs[source.oldB * 2 + 1] - mesh.uvs[source.oldA * 2 + 1]) * t
			}
		}

		val newIndices = ArrayList<Int>(mesh.indices.size + crossingSources.size * 6)
		val triangleCount = mesh.indices.size / 3
		for (triangleIndex in 0 until triangleCount) {
			val corners = intArrayOf(mesh.indices[triangleIndex * 3], mesh.indices[triangleIndex * 3 + 1], mesh.indices[triangleIndex * 3 + 2])
			val crossedSlots = ArrayList<Int>(2)
			val crossingIndices = ArrayList<Int>(2)
			for (cornerSlot in 0 until 3) {
				val edge = MeshElement.Edge.of(corners[cornerSlot], corners[(cornerSlot + 1) % 3])
				val crossingIndex = crossingByEdge[edge]
				if (crossingIndex != null) {
					crossedSlots.add(cornerSlot)
					crossingIndices.add(crossingIndex)
				}
			}
			val hasEndpointCorner = corners.contains(vertexA) || corners.contains(vertexB)
			when {
				crossedSlots.isEmpty() -> {
					newIndices.add(corners[0])
					newIndices.add(corners[1])
					newIndices.add(corners[2])
				}

				crossedSlots.size == 1 && hasEndpointCorner -> {
					val slot = crossedSlots[0]
					val crossing = crossingIndices[0]
					val apex = corners[(slot + 2) % 3]
					if (apex != vertexA && apex != vertexB) {
						return null
					}
					newIndices.add(apex)
					newIndices.add(corners[slot])
					newIndices.add(crossing)
					newIndices.add(apex)
					newIndices.add(crossing)
					newIndices.add(corners[(slot + 1) % 3])
				}

				crossedSlots.size == 2 -> {
					val slotFirst = crossedSlots[0]
					val slotSecond = crossedSlots[1]
					val crossingFirst = crossingIndices[0]
					val crossingSecond = crossingIndices[1]
					val sharedCorner =
						when {
							slotFirst == 0 && slotSecond == 1 -> 1
							slotFirst == 1 && slotSecond == 2 -> 2
							slotFirst == 0 && slotSecond == 2 -> 0
							else -> return null
						}
					val previousCorner = corners[(sharedCorner + 2) % 3]
					val nextCorner = corners[(sharedCorner + 1) % 3]
					val entering =
						if (slotFirst == (sharedCorner + 2) % 3) {
							crossingFirst
						} else if (slotSecond == (sharedCorner + 2) % 3) {
							crossingSecond
						} else {
							-1
						}
					val leaving =
						if (slotFirst == sharedCorner) {
							crossingFirst
						} else if (slotSecond == sharedCorner) {
							crossingSecond
						} else {
							-1
						}
					if (entering < 0 || leaving < 0) {
						return null
					}
					newIndices.add(corners[sharedCorner])
					newIndices.add(leaving)
					newIndices.add(entering)
					newIndices.add(entering)
					newIndices.add(leaving)
					newIndices.add(nextCorner)
					newIndices.add(entering)
					newIndices.add(nextCorner)
					newIndices.add(previousCorner)
				}

				else -> return null
			}
		}

		val sources = ArrayList<VertexSource>(newCount)
		for (oldIndex in 0 until oldCount) {
			sources.add(VertexSource.FromOld(oldIndex))
		}
		sources.addAll(crossingSources)
		val newElements =
			buildSet<MeshElement> {
				add(MeshElement.Vertex(vertexA))
				add(MeshElement.Vertex(vertexB))
				for (crossingIndex in crossingByEdge.values) {
					add(MeshElement.Vertex(crossingIndex))
				}
			}
		return TopologyOpResult(MeshTopologyEdit(DrawableMesh(newPositions, newUvs, newIndices.toIntArray()), sources), newElements)
	}

	private fun properSegmentCrossing(
		startX: Float,
		startY: Float,
		endX: Float,
		endY: Float,
		edgeStartX: Float,
		edgeStartY: Float,
		edgeEndX: Float,
		edgeEndY: Float,
	): Float? {
		val segmentX = endX - startX
		val segmentY = endY - startY
		val edgeX = edgeEndX - edgeStartX
		val edgeY = edgeEndY - edgeStartY
		val denominator = segmentX * edgeY - segmentY * edgeX
		if (abs(denominator) < 1e-6f) {
			return null
		}
		val betweenX = edgeStartX - startX
		val betweenY = edgeStartY - startY
		val segmentT = (betweenX * edgeY - betweenY * edgeX) / denominator
		val edgeT = (betweenX * segmentY - betweenY * segmentX) / denominator
		val epsilon = 1e-4f
		if (segmentT <= epsilon || segmentT >= 1f - epsilon || edgeT <= epsilon || edgeT >= 1f - epsilon) {
			return null
		}
		return edgeT
	}
}
