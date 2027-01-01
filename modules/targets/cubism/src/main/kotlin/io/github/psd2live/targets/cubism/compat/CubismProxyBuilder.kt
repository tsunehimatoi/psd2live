/** Hidden proxy mesh builders and unique identifier helpers for Cubism seam compatibility. */
package io.github.psd2live.targets.cubism.compat

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Rgb

internal data class ExternalVertexSpec(
	val deformerId: String?,
	val restX: Float,
	val restY: Float,
	val sourceInfluence: DeformInfluence,
	val sourceEntryIndex: Int,
	val referencePage: Int,
	val referenceTile: String?,
	val referenceMeshId: String? = null,
)

internal fun buildProxyMesh(
	proxyId: String,
	deformerId: String?,
	restXs: FloatArray,
	restYs: FloatArray,
	sourceInfluence: DeformInfluence,
	origEntryIndices: IntArray,
	page: Int,
	tile: String?,
	textureSource: String? = null,
): Mesh {
	val activeCount = restXs.size
	val proxyVertCount = maxOf(activeCount, 3)
	val proxyPos = FloatArray(proxyVertCount * 2)
	val proxyUvs = FloatArray(proxyVertCount * 2)
	for (i in 0 until activeCount) {
		proxyPos[i * 2] = restXs[i]
		proxyPos[i * 2 + 1] = restYs[i]
	}
	for (i in activeCount until proxyVertCount) {
		proxyPos[i * 2] = proxyPos[0]
		proxyPos[i * 2 + 1] = proxyPos[1]
	}
	val proxyIndices = intArrayOf(0, 1, 2)

	val proxyOffsets = sourceInfluence.localOffsets?.let { grid ->
		KeyGrid(
			grid.axes,
			grid.cells.map { cell ->
				val srcD = cell.form.deltas.shared()
				val outD = FloatArray(proxyVertCount * 2)
				for (i in 0 until activeCount) {
					val oi = origEntryIndices[i]
					if (oi >= 0 && oi * 2 + 1 < srcD.size) {
						outD[i * 2] = srcD[oi * 2]
						outD[i * 2 + 1] = srcD[oi * 2 + 1]
					}
				}
				cell.copy(form = cell.form.copy(deltas = Floats.wrap(outD)))
			},
		)
	}
	// Zero drawOrder/opacity/color on proxy BlendShapes so hidden proxy meshes never leak
	// non-zero opacity or drawOrder when a BlendShape parameter is non-neutral.
	val proxyShapes = sourceInfluence.localShapes.map { binding ->
		binding.copy(
			shapes = binding.shapes.map { shape ->
				shape?.let { s ->
					val srcD = s.deltas.shared()
					val outD = FloatArray(proxyVertCount * 2)
					for (i in 0 until activeCount) {
						val oi = origEntryIndices[i]
						if (oi >= 0 && oi * 2 + 1 < srcD.size) {
							outD[i * 2] = srcD[oi * 2]
							outD[i * 2 + 1] = srcD[oi * 2 + 1]
						}
					}
					s.copy(
						deltas = Floats.wrap(outD),
						drawOrder = 0f,
						opacity = 0f,
						multiply = Rgb.White,
						screen = Rgb.Black,
					)
				}
			},
		)
	}

	return Mesh(
		id = proxyId,
		name = proxyId,
		parent = deformerId,
		geometry = MeshGeometry(Floats.wrap(proxyPos), Floats.wrap(proxyUvs), Ints.wrap(proxyIndices)),
		offsets = proxyOffsets ?: if (deformerId != null) KeyGrid.single(MeshOffsets(Floats.wrap(FloatArray(proxyVertCount * 2)))) else null,
		shapes = proxyShapes,
		opacity = 0f,
		drawOrder = 0f,
		culling = false,
		visible = true,
		selectable = false,
		page = page,
		tile = tile,
		textureSource = textureSource,
	)
}

internal fun buildCombinedExternalProxyMesh(proxyId: String, specs: List<ExternalVertexSpec>): Mesh {
	val activeCount = specs.size
	val proxyVertCount = maxOf(activeCount, 3)
	val proxyPos = FloatArray(proxyVertCount * 2)
	val proxyUvs = FloatArray(proxyVertCount * 2)
	for (i in 0 until activeCount) {
		proxyPos[i * 2] = specs[i].restX
		proxyPos[i * 2 + 1] = specs[i].restY
	}
	for (i in activeCount until proxyVertCount) {
		proxyPos[i * 2] = proxyPos[0]
		proxyPos[i * 2 + 1] = proxyPos[1]
	}
	val first = specs[0]
	val refGrid = specs.firstNotNullOfOrNull { it.sourceInfluence.localOffsets }
	val proxyOffsets = refGrid?.let { grid ->
		KeyGrid(
			grid.axes,
			grid.cells.mapIndexed { cellIdx, cell ->
				val outD = FloatArray(proxyVertCount * 2)
				for (i in 0 until activeCount) {
					val sGrid = specs[i].sourceInfluence.localOffsets ?: continue
					val sCell = sGrid.cells.getOrNull(cellIdx) ?: continue
					val srcD = sCell.form.deltas.shared()
					val oi = specs[i].sourceEntryIndex
					if (oi * 2 + 1 < srcD.size) {
						outD[i * 2] = srcD[oi * 2]
						outD[i * 2 + 1] = srcD[oi * 2 + 1]
					}
				}
				cell.copy(form = cell.form.copy(deltas = Floats.wrap(outD)))
			},
		)
	}
	val shapesByParam = LinkedHashMap<String, BlendBinding<MeshShape>>()
	for (s in specs) {
		for (b in s.sourceInfluence.localShapes) {
			shapesByParam.putIfAbsent(b.parameter, b)
		}
	}
	val proxyShapes = shapesByParam.values.map { refBinding ->
		refBinding.copy(
			shapes = refBinding.shapes.mapIndexed { shapeIdx, shape ->
				shape?.let { s ->
					val outD = FloatArray(proxyVertCount * 2)
					for (i in 0 until activeCount) {
						val sb = specs[i].sourceInfluence.localShapes.firstOrNull { it.parameter == refBinding.parameter } ?: continue
						val sShape = sb.shapes.getOrNull(shapeIdx) ?: continue
						val srcD = sShape.deltas.shared()
						val oi = specs[i].sourceEntryIndex
						if (oi * 2 + 1 < srcD.size) {
							outD[i * 2] = srcD[oi * 2]
							outD[i * 2 + 1] = srcD[oi * 2 + 1]
						}
					}
					s.copy(
						deltas = Floats.wrap(outD),
						drawOrder = 0f,
						opacity = 0f,
						multiply = Rgb.White,
						screen = Rgb.Black,
					)
				}
			},
		)
	}
	return Mesh(
		id = proxyId,
		name = proxyId,
		parent = first.deformerId,
		geometry = MeshGeometry(Floats.wrap(proxyPos), Floats.wrap(proxyUvs), Ints.wrap(intArrayOf(0, 1, 2))),
		offsets = proxyOffsets ?: if (first.deformerId != null) KeyGrid.single(MeshOffsets(Floats.wrap(FloatArray(proxyVertCount * 2)))) else null,
		shapes = proxyShapes,
		opacity = 0f,
		drawOrder = 0f,
		culling = false,
		visible = true,
		selectable = false,
		page = first.referencePage,
		tile = first.referenceTile,
		textureSource = first.referenceMeshId,
	)
}

internal fun uniqueProxyId(existing: Set<String>, meshId: String, index: Int): String {
	var candidate = "__p2l_proxy_${meshId}_$index"
	var suffix = 2
	while (candidate in existing) {
		candidate = "__p2l_proxy_${meshId}_${index}_$suffix"
		suffix++
	}
	return candidate
}
