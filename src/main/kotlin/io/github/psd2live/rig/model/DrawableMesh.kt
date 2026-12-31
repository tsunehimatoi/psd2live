package io.github.psd2live.rig.model

class DrawableMesh(
	val positions: FloatArray,
	val uvs: FloatArray,
	val indices: IntArray,
) {
	val vertexCount: Int get() = positions.size / 2
	val triangleCount: Int get() = indices.size / 3
}
