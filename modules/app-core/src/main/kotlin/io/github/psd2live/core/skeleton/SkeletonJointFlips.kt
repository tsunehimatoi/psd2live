/** Incremental Delaunay edge-flip refinement for quads adjacent to newly split joint faces. */
package io.github.psd2live.core

import io.github.psd2live.rig.edit.MeshElement.Edge
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.model.DrawableMesh

/** Only the quads touching the two replaced faces can change their flip decision. */
object SkeletonJointFlips {
    fun refine(mesh: DrawableMesh, frame: FloatArray, created: Set<Int>, uvTolerance: Float): IntArray {
        val indices = mesh.indices.copyOf()
        val slots = Array(indices.size) { i ->
            Edge.of(indices[i], indices[i - i % 3 + (i + 1) % 3])
        }
        val owners = HashMap<Edge, MutableList<Int>>()
        for (i in slots.indices) owners.getOrPut(slots[i]) { ArrayList(2) }.add(i / 3)
        val proposals = HashMap<Edge, IntArray>()
        fun update(edge: Edge) {
            proposals.remove(edge)
            val adjacent = owners[edge] ?: return
            if (adjacent.size != 2 || adjacent[0] == adjacent[1]) return
            val a = 3 * minOf(adjacent[0], adjacent[1])
            val b = 3 * maxOf(adjacent[0], adjacent[1])
            if ((0..2).none { indices[a + it] in created || indices[b + it] in created }) return
            val pair = intArrayOf(indices[a], indices[a + 1], indices[a + 2], indices[b], indices[b + 1], indices[b + 2])
            // Degenerate/non-manifold faces can share several edges; defer those to the reference solver.
            val quad = DrawableMesh(mesh.positions, mesh.uvs, pair)
            val next = MeshRefinementOps.flipTowardDelaunay(quad, frame, created, maxFlips = 1, uvTolerance = uvTolerance)
            if (!pair.contentEquals(next)) proposals[edge] = next
        }
        fun fallback(remaining: Int) = MeshRefinementOps.flipTowardDelaunay(
            DrawableMesh(mesh.positions, mesh.uvs, indices), frame, created, remaining, uvTolerance)
        if (owners.any { (e, f) -> e.endpointLow == e.endpointHigh || f.size > 2 } ||
            (indices.indices step 3).map { i -> (0..2).map { indices[i + it] }.sorted() }.toSet().size != indices.size / 3)
            return fallback(512)
        owners.keys.forEach(::update)
        // A manifold flip replaces one interior edge by one diagonal. Above 48 keys the
        // OpenJDK HashMap used by the reference always has its load-factor-sized table.
        // Check the observed order too; on another layout just visit the reference set.
        val edgeCount = owners.size
        var tableSize = 64
        while (edgeCount > tableSize * .75 && tableSize < (1 shl 30)) tableSize *= 2
        fun bucket(edge: Edge): Int {
            val hash = edge.hashCode()
            return (hash xor (hash ushr 16)) and (tableSize - 1)
        }
        val indexed = edgeCount > 48 && owners.keys.zipWithNext().all { (a, b) -> bucket(a) <= bucket(b) }
        fun firstProposal(): Edge {
            if (proposals.size == 1) return proposals.keys.first()
            if (indexed) {
                var first: Edge? = null
                var lowest = tableSize
                for (edge in proposals.keys) {
                    val bin = bucket(edge)
                    if (bin < lowest) {
                        first = edge
                        lowest = bin
                    } else if (bin == lowest) first = null
                }
                if (first != null) return first
            }
            val order = HashSet<Edge>()
            for (edge in slots) order.add(edge)
            return order.first(proposals::containsKey)
        }
        // Preserve the reference solver's edge visitation order, including ties. A fresh set
        // sees the same edge keys in face/slot order as its fresh HashMap on each iteration.
        repeat(512) {
            if (proposals.isEmpty()) return indices
            val chosen = firstProposal()
            val pair = proposals.getValue(chosen)
            // A diagonal that already belongs to another face makes the next mesh non-manifold.
            if (!owners[Edge.of(pair[1], pair[2])].isNullOrEmpty()) return fallback(512 - it)
            val faces = owners.getValue(chosen).sorted()
            val changed = mutableSetOf<Edge>()
            for (face in faces) for (i in face * 3 until face * 3 + 3) {
                val edge = slots[i]
                owners.getValue(edge).remove(face)
                changed += edge
            }
            for ((side, face) in faces.withIndex()) {
                pair.copyInto(indices, 3 * face, 3 * side, 3 * side + 3)
                for (j in 0..2) {
                    val edge = Edge.of(indices[face * 3 + j], indices[face * 3 + (j + 1) % 3])
                    slots[face * 3 + j] = edge
                    owners.getOrPut(edge) { ArrayList(2) }.add(face)
                    changed += edge
                }
            }
            changed.forEach(::update)
        }
        return indices
    }
}
