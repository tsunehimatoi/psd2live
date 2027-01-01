/** Maps authored mesh vertices through texture-space observation for body binding migration. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.eval.inversePlacementAffine
import io.github.psd2live.format.model.Authoring
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.Textures
import kotlin.math.abs

/** Maps authored topology through the same texture-space observation used by the legacy binding merge. */
internal object BodyVertexSources {
    fun match(model: RigIR, original: Mesh, target: Mesh, checkpoint: () -> Unit): List<VertexSource> {
        val old = requireNotNull(original.geometry)
        val next = requireNotNull(target.geometry)
        val a = canvasUV(old.uvs.shared(), target.tile, model.textures, model.authoring,
            "Body mesh migration requires source artwork", "Degenerate body texture placement", checkpoint)
        val b = canvasUV(next.uvs.shared(), target.tile, model.textures, model.authoring,
            "Body mesh migration requires source artwork", "Degenerate body texture placement", checkpoint)
        return correspondences(a, old.indices.shared(), b, next.indices.shared(), checkpoint)
    }

    fun canvasUV(
        uvs: FloatArray,
        tileId: String?,
        textures: Textures,
        authoring: Authoring,
        missingSourceMessage: String,
        degeneratePlacementMessage: String,
        checkpoint: () -> Unit = {},
    ): FloatArray {
        val tile = textures.tiles.single { it.id == tileId }
        val source = requireNotNull(tile.source) { missingSourceMessage }
        val bounds = authoring.sources.single { it.id == source.source }.layers.single { it.key == source.layer }
        require(tile.width > 0 && tile.height > 0 && bounds.width > 0 && bounds.height > 0)
        val scaleX = tile.width / bounds.width.toFloat()
        val scaleY = tile.height / bounds.height.toFloat()
        val placement = tile.placement?.takeIf { textures.uvsAddressPages }
        val page = placement?.let { textures.tilePages[it.page] }
        val inverse = placement?.let { inversePlacementAffine(it) }
        return FloatArray(uvs.size).also { canvas ->
            for (index in uvs.indices step 2) {
                checkpoint()
                val x = uvs[index]
                val y = uvs[index + 1]
                val raster = when {
                    placement == null -> floatArrayOf(x * tile.width, y * tile.height)
                    placement.rotation == 0f -> floatArrayOf(
                        (x * requireNotNull(page).width - placement.x) / placement.scaleX,
                        (y * requireNotNull(page).height - placement.y) / placement.scaleY,
                    )
                    else -> {
                        val inv = requireNotNull(inverse) { degeneratePlacementMessage }
                        val ax = x * requireNotNull(page).width
                        val ay = y * requireNotNull(page).height
                        floatArrayOf(inv[0] * ax + inv[1] * ay + inv[2], inv[3] * ax + inv[4] * ay + inv[5])
                    }
                }
                canvas[index] = bounds.left + raster[0] / scaleX
                canvas[index + 1] = bounds.top + raster[1] / scaleY
            }
        }
    }

    fun correspondences(
        original: FloatArray,
        originalTriangles: IntArray,
        uvs: FloatArray,
        triangles: IntArray,
        checkpoint: () -> Unit,
    ): List<VertexSource> {
        if (original.contentEquals(uvs) && originalTriangles.contentEquals(triangles))
            return List(uvs.size / 2) { VertexSource.FromOld(it) }
        return List(uvs.size / 2) { index ->
            checkpoint()
            val x = uvs[index * 2]
            val y = uvs[index * 2 + 1]
            val nearest = if (index < original.size / 2 && original[index * 2] == x && original[index * 2 + 1] == y) index
            else (0 until original.size / 2).minBy { vertex ->
                val dx = original[vertex * 2].toDouble() - x
                val dy = original[vertex * 2 + 1].toDouble() - y
                dx * dx + dy * dy
            }
            if (abs(original[nearest * 2] - x) <= 1e-6f && abs(original[nearest * 2 + 1] - y) <= 1e-6f)
                VertexSource.FromOld(nearest)
            else {
                val point = BindingPaths.bind(original, originalTriangles, x, y)
                if (minOf(point.wa, point.wb, point.wc) < -1e-4f) VertexSource.FromOld(nearest)
                else {
                    val a = point.wa.coerceAtLeast(0f)
                    val b = point.wb.coerceAtLeast(0f)
                    val c = point.wc.coerceAtLeast(0f)
                    val total = a + b + c
                    VertexSource.BarycentricOf(point.a, point.b, point.c, a / total, b / total, c / total)
                }
            }
        }
    }
}
