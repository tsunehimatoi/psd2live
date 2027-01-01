/**
 * Strips zero-area and degenerate triangles from exported mesh copies
 * so Cubism's editable mesh format accepts them without changing vertex indices.
 */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.RigIR

/** Cubism's editable mesh rejects self-edges produced by zero-area triangles. */
internal object Cmo3MeshSanitizer {
	/** [triangles] without those that have no area at [positions]. */
	fun cleanIndices(triangles: Ints, positions: FloatArray): Ints {
		val indices = triangles.shared()
		val vertexCount = positions.size / 2
		val clean = ArrayList<Int>(indices.size)
		for (start in 0 until indices.size - 2 step 3) {
			val a = indices[start]
			val b = indices[start + 1]
			val c = indices[start + 2]
			if (a == b || b == c || c == a || a !in 0 until vertexCount || b !in 0 until vertexCount || c !in 0 until vertexCount) continue
			val ax = positions[a * 2].toDouble()
			val ay = positions[a * 2 + 1].toDouble()
			val bx = positions[b * 2].toDouble()
			val by = positions[b * 2 + 1].toDouble()
			val cx = positions[c * 2].toDouble()
			val cy = positions[c * 2 + 1].toDouble()
			val twiceArea = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
			if (!twiceArea.isFinite() || twiceArea == 0.0) continue
			clean.add(a)
			clean.add(b)
			clean.add(c)
		}
		return if (clean.size == indices.size) triangles else Ints.wrap(clean.toIntArray())
	}

	/** Works on an export copy, preserving the editing model and all vertex/keyform indices. */
	fun sanitize(ir: RigIR, canvasBase: Cmo3CanvasBase): RigIR {
		var changed = false
		val meshes = ir.meshes.map { mesh ->
			val geometry = mesh.geometry ?: return@map mesh
			val cleaned = cleanIndices(geometry.indices, requireNotNull(canvasBase.of(mesh)))
			if (cleaned === geometry.indices) mesh else {
				changed = true
				mesh.copy(geometry = MeshGeometry(geometry.positions, geometry.uvs, cleaned))
			}
		}
		return if (changed) ir.copy(meshes = meshes) else ir
	}
}
