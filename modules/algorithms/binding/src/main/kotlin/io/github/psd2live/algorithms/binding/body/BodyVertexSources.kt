/** Maps authored mesh vertices through texture-space observation for body binding migration. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.eval.inversePlacementAffine
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.RigIR
import kotlin.math.abs

/** Maps authored topology through the same texture-space observation used by the legacy binding merge. */
internal object BodyVertexSources {
    fun match(model: RigIR, original: Mesh, target: Mesh, checkpoint: () -> Unit): List<VertexSource> {
        val tile = model.textures.tiles.single { it.id == target.tile }
        val reference = requireNotNull(tile.source) { "Body mesh migration requires source artwork" }
        val layer = model.authoring.sources.single { it.id == reference.source }.layers.single { it.key == reference.layer }
        val placement = tile.placement?.takeIf { model.textures.uvsAddressPages }
        val page = placement?.let { model.textures.tilePages[it.page] }
        val inverse = placement?.let { inversePlacementAffine(it) }
        require(tile.width > 0 && tile.height > 0 && layer.width > 0 && layer.height > 0)
        val scaleX = tile.width.toFloat() / layer.width
        val scaleY = tile.height.toFloat() / layer.height
        fun canvas(mesh: MeshGeometry) = FloatArray(mesh.uvs.size).also { points ->
            val uvs = mesh.uvs.shared()
            for (i in points.indices step 2) {
                checkpoint()
                val u = uvs[i]
                val v = uvs[i + 1]
                val raster = when {
                    placement == null -> floatArrayOf(u * tile.width, v * tile.height)
                    placement.rotation == 0f -> floatArrayOf(
                        (u * page!!.width - placement.x) / placement.scaleX,
                        (v * page.height - placement.y) / placement.scaleY,
                    )
                    else -> {
                        val inv = requireNotNull(inverse)
                        val ax = u * page!!.width
                        val ay = v * page.height
                        floatArrayOf(inv[0] * ax + inv[1] * ay + inv[2], inv[3] * ax + inv[4] * ay + inv[5])
                    }
                }
                points[i] = layer.left + raster[0] / scaleX
                points[i + 1] = layer.top + raster[1] / scaleY
            }
        }
        val old = requireNotNull(original.geometry)
        val next = requireNotNull(target.geometry)
        val a = canvas(old)
        val b = canvas(next)
        val oldIndices = old.indices.shared()
        val oldCount = old.positions.size / 2
        val nextCount = next.positions.size / 2
        if (a.contentEquals(b) && oldIndices.contentEquals(next.indices.shared()))
            return List(oldCount) { VertexSource.FromOld(it) }
        return List(nextCount) { vertex ->
            checkpoint()
            val x = b[vertex * 2]
            val y = b[vertex * 2 + 1]
            val nearest = if (vertex < oldCount && a[vertex * 2] == x && a[vertex * 2 + 1] == y) vertex
            else (0 until oldCount).minBy { index ->
                val dx = a[index * 2].toDouble() - x
                val dy = a[index * 2 + 1].toDouble() - y
                dx * dx + dy * dy
            }
            if (abs(a[nearest * 2] - x) <= 1e-6f && abs(a[nearest * 2 + 1] - y) <= 1e-6f) VertexSource.FromOld(nearest)
            else {
                val bound = BindingPaths.bind(a, oldIndices, x, y)
                if (minOf(bound.wa, bound.wb, bound.wc) < -1e-4f) VertexSource.FromOld(nearest)
                else {
                    val wa = bound.wa.coerceAtLeast(0f)
                    val wb = bound.wb.coerceAtLeast(0f)
                    val wc = bound.wc.coerceAtLeast(0f)
                    val total = wa + wb + wc
                    VertexSource.BarycentricOf(bound.a, bound.b, bound.c, wa / total, wb / total, wc / total)
                }
            }
        }
    }
}
