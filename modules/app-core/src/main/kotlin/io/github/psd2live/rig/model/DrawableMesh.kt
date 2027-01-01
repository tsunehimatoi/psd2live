/** Drawable mesh geometry and persistent manual-meshing edge classification. */
package io.github.psd2live.rig.model

/**
 * Persistent manual-meshing edge classification (Zipzi 2D / Cubism solid-vs-dashed model).
 *
 * - Outer boundary edges (`edgeUseCount == 1`) are always SOLID.
 * - [userEdges] (user-placed / connected / knifed / fixed edges) are always SOLID and strictly
 *   protected from Delaunay flips during deletion, movement, and Reconnect.
 * - [supportEdges] (initial structural edges of an auto-generated mesh) render SOLID until a
 *   nearby edit releases them, so untouched meshes appear clean rather than 100% dashed.
 * - Any remaining interior triangle edge is an Automatic fill edge and renders DASHED (e.g.,
 *   appearing instantly in a cavity after deleting a vertex or around an unconnected added vertex).
 *
 * Both arrays store sorted unique undirected pairs `[low0, high0, low1, high1, ...]` with `low < high`.
 */
class MeshMeshing(
	val userEdges: IntArray = IntArray(0),
	val supportEdges: IntArray = IntArray(0),
) {
	init {
		require(userEdges.size % 2 == 0) { "userEdges must be vertex-index pairs" }
		require(supportEdges.size % 2 == 0) { "supportEdges must be vertex-index pairs" }
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is MeshMeshing) return false
		return userEdges.contentEquals(other.userEdges) && supportEdges.contentEquals(other.supportEdges)
	}

	override fun hashCode(): Int = 31 * userEdges.contentHashCode() + supportEdges.contentHashCode()
}

class DrawableMesh(
	val positions: FloatArray,
	val uvs: FloatArray,
	val indices: IntArray,
	val meshing: MeshMeshing? = null,
) {
	val vertexCount: Int get() = positions.size / 2
	val triangleCount: Int get() = indices.size / 3
}
