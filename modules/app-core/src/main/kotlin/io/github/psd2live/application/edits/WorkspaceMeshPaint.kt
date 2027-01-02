/** Commits paint on a mesh no source layer stands for into the part of the atlas page that the mesh shows. */
package io.github.psd2live.application

import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PaintSpace
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Paint on a mesh of an imported model. The mesh has no raster of its own: it shows triangles of an atlas page that holds
 * the art of other meshes too. Each page pixel the mesh shows takes the paint lying where the mesh shows it at rest, and
 * every other page pixel stays as it is. So paint beyond the mesh is lost, and a mesh that shows the same page pixels
 * shows the same paint.
 */
object WorkspaceMeshPaint {
    /** The mesh to paint for [layerId], or null when a source layer takes the paint or nothing does. */
    fun target(document: WorkspaceDocument, model: RigPreviewModel, layerId: String): Drawable? =
        if (document.source.layers.any { it.id.raw == layerId }) null
        else model.meshWithoutSource(layerId)?.takeIf { mesh -> document.scene.mesh(mesh.id.raw)?.let { document.assets.asset(it.assetId) } != null }

    fun commit(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        mesh: Drawable,
        request: WorkspacePaintRaster,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        require(!request.rebuildMesh) {
            "Mesh ${request.layerId} shows a part of an atlas page and cannot be rebuilt from paint: leave rebuild_mesh out"
        }
        val node = requireNotNull(document.scene.mesh(mesh.id.raw))
        val page = document.assets.require(node.assetId)
        require(!page.isReadOnly) { "Read-only generated asset cannot be painted directly: ${page.id.raw}" }
        val rest = meshesAtRestOnCanvasRig(model.rig.puppet)
        val canvas = rest[mesh.id.raw]
        require(canvas != null && canvas.size == node.assetUvs.size) {
            "A modifier changes the vertices of mesh ${request.layerId}: turn it off to paint the mesh"
        }
        val art = Cmo3ModelImport.meshLayer(model, mesh, request.layerId, rest)
        val painted = PaintSpace.resampleInto(art, request.pixels, document.source.widthPx, document.source.heightPx, work::checkpoint)
        val others = document.scene.meshesUsingAsset(node.assetId).filter { it.id != node.id }
        val raster = MeshPagePainter(node, others, canvas, art, painted, page.raster, work).paint() ?: return document
        work.progress(1f, "Prepared painted document")
        // The page stays what it was imported as: its origin tells it from a layer that lies on the canvas.
        return document.withAssetPixels(page.id, DirectRasterPixelData(raster))
    }
}

/** Takes [painted], the [art] of [mesh] after a paint, over to the [page] the mesh shows. [canvas] is where its vertices lie. */
private class MeshPagePainter(
    private val mesh: ArtMeshNode,
    private val others: List<ArtMeshNode>,
    canvas: FloatArray,
    private val art: SourceLayer,
    private val painted: LayerRaster,
    private val page: LayerRaster,
    private val work: WorkspaceRasterWork,
) {
    private val onArt = LayerSpace.of(art).let { space ->
        FloatArray(canvas.size) { if (it % 2 == 0) space.canvasToRasterX(canvas[it]) else space.canvasToRasterY(canvas[it]) }
    }
    private val shown = AssetPaintEngine.rasterizeMeshCoverage(onArt, mesh.indices, painted.width, painted.height)
    private val changed = art.raster.rgba.let { before ->
        BooleanArray(painted.width * painted.height) { pixel ->
            val at = pixel * 4
            (before[at + 3].toInt() != 0 || painted.rgba[at + 3].toInt() != 0) && (0..3).any { before[at + it] != painted.rgba[at + it] }
        }
    }
    private val rgba by lazy { page.rgba.copyOf() }

    // The part of the page around the mesh.
    private val left = edge(0, page.width) { points, limit -> floor(points.min() - REACH).toInt().coerceIn(0, limit) }
    private val top = edge(1, page.height) { points, limit -> floor(points.min() - REACH).toInt().coerceIn(0, limit) }
    private val width = edge(0, page.width) { points, limit -> ceil(points.max() + REACH).toInt().coerceIn(0, limit) } - left
    private val height = edge(1, page.height) { points, limit -> ceil(points.max() + REACH).toInt().coerceIn(0, limit) } - top

    private fun edge(axis: Int, limit: Int, of: (List<Double>, Int) -> Int): Int {
        val points = mesh.assetUvs.indices.filter { it % 2 == axis }.map { mesh.assetUvs[it].toDouble() }.filter(Double::isFinite)
        return if (points.isEmpty()) 0 else of(points, limit)
    }

    /** The page with the paint on it, or null when none of it lies on the mesh. */
    fun paint(): LayerRaster? {
        if (width <= 0 || height <= 0 || changed.none { it }) return null
        var taken = false
        /** How far each page pixel around the mesh is from it, and the triangle it is nearest to; none for one the mesh shows. */
        val distance = DoubleArray(width * height) { Double.MAX_VALUE }
        val nearest = arrayOfNulls<PageTriangle>(width * height)
        for (triangle in triangles(mesh)) {
            val samples = triangle.samples()
            around(triangle) { x, y, index, away ->
                if (away == 0.0) {
                    distance[index] = 0.0; nearest[index] = null
                    if (take(triangle, x, y, samples)) taken = true
                } else if (away < distance[index]) {
                    distance[index] = away; nearest[index] = triangle
                }
            }
        }
        // Filtering reads a little beyond the outline, so the paint goes on there, as far as no other mesh is nearer.
        val toOthers = DoubleArray(width * height) { Double.MAX_VALUE }
        for (other in others) for (triangle in triangles(other)) around(triangle) { _, _, index, away -> if (away < toOthers[index]) toOthers[index] = away }
        for (index in nearest.indices) {
            val triangle = nearest[index] ?: continue
            if (toOthers[index] >= distance[index] && take(triangle, left + index % width, top + index / width, samples = 0)) taken = true
        }
        return if (taken) LayerRaster(page.width, page.height, rgba) else null
    }

    private fun triangles(of: ArtMeshNode): List<PageTriangle> = (0 until of.indices.size / 3).mapNotNull { triangle ->
        val corners = IntArray(3) { of.indices[triangle * 3 + it] }
        if (corners.any { it < 0 || it * 2 + 1 >= of.assetUvs.size }) null
        else PageTriangle(of.assetUvs, onArt.takeIf { of === mesh }, corners).takeIf { it.finite }
    }

    /** Calls [visit] for each page pixel within [REACH] of [triangle], with its place in the part around the mesh and its squared distance. */
    private inline fun around(triangle: PageTriangle, visit: (x: Int, y: Int, index: Int, away: Double) -> Unit) {
        for (y in maxOf(top, floor(triangle.y.min() - REACH).toInt()) until minOf(top + height, ceil(triangle.y.max() + REACH).toInt())) {
            work.checkpoint()
            for (x in maxOf(left, floor(triangle.x.min() - REACH).toInt()) until minOf(left + width, ceil(triangle.x.max() + REACH).toInt())) {
                val away = triangle.nearest(x + 0.5, y + 0.5)
                if (away < REACH * REACH) visit(x, y, (y - top) * width + x - left, away)
            }
        }
    }

    /**
     * Gives page pixel [x], [y] the paint on the art [triangle] shows there: the mean of [samples] by [samples] points of it,
     * or with none the nearest point of the triangle. The parts no paint changed keep the page's own colour. False when that
     * is all of it.
     */
    private fun take(triangle: PageTriangle, x: Int, y: Int, samples: Int): Boolean {
        val at = (y * page.width + x) * 4
        var count = 0; var touched = false
        var alpha = 0; val colour = IntArray(3)
        fun add(pixel: Int) {
            if (pixel < 0) return
            val from = if (changed[pixel]) painted.rgba else page.rgba
            val offset = if (changed[pixel]) pixel * 4 else at
            val opacity = from[offset + 3].toInt() and 255
            count++; alpha += opacity; touched = touched || changed[pixel]
            for (channel in 0..2) colour[channel] += (from[offset + channel].toInt() and 255) * opacity
        }
        if (samples == 0) {
            triangle.nearest(x + 0.5, y + 0.5)
            add(pixel(triangle.artX(), triangle.artY()))
        } else for (row in 0 until samples) for (column in 0 until samples) {
            triangle.across(x + (column + 0.5) / samples, y + (row + 0.5) / samples)
            add(pixel(triangle.artX(), triangle.artY()))
        }
        if (!touched) return false
        for (channel in 0..2) rgba[at + channel] = (if (alpha == 0) 0 else (colour[channel] + alpha / 2) / alpha).toByte()
        rgba[at + 3] = ((alpha + count / 2) / count).toByte()
        return true
    }

    /** The pixel of the art at [x], [y] that the mesh shows, or the nearest: on its outline the centre of a pixel may lie outside. */
    private fun pixel(x: Double, y: Double): Int {
        val column = floor(x).toInt().coerceIn(0, painted.width - 1); val row = floor(y).toInt().coerceIn(0, painted.height - 1)
        if (shown.get(row * painted.width + column)) return row * painted.width + column
        var best = -1; var least = Double.MAX_VALUE
        for (py in maxOf(0, row - 2)..minOf(painted.height - 1, row + 2)) for (px in maxOf(0, column - 2)..minOf(painted.width - 1, column + 2)) {
            val away = hypot(px + 0.5 - x, py + 0.5 - y)
            if (away < least && shown.get(py * painted.width + px)) { least = away; best = py * painted.width + px }
        }
        return best
    }

    private companion object {
        /** How many page pixels beyond a triangle bilinear filtering can read: the diagonal of one. */
        const val REACH = 1.5
    }
}

/** A triangle over the page, whose [corners] lie at [onPage] and, when it is one to paint, show the art at [onArt]. */
private class PageTriangle(onPage: FloatArray, private val onArt: FloatArray?, private val corners: IntArray) {
    val x = DoubleArray(3) { onPage[corners[it] * 2].toDouble() }
    val y = DoubleArray(3) { onPage[corners[it] * 2 + 1].toDouble() }
    val finite get() = (x + y).all(Double::isFinite) && corners.all { onArt == null || onArt[it * 2].isFinite() && onArt[it * 2 + 1].isFinite() }
    private val area = (x[1] - x[0]) * (y[2] - y[0]) - (x[2] - x[0]) * (y[1] - y[0])

    /** How much of each corner is in the last point asked for. */
    private val weights = DoubleArray(3)

    fun artX() = corners.indices.sumOf { weights[it] * requireNotNull(onArt)[corners[it] * 2] }
    fun artY() = corners.indices.sumOf { weights[it] * requireNotNull(onArt)[corners[it] * 2 + 1] }

    /** Goes to [px], [py] on the plane of the triangle, which must not be flat. */
    fun across(px: Double, py: Double) {
        weights[1] = ((px - x[0]) * (y[2] - y[0]) - (x[2] - x[0]) * (py - y[0])) / area
        weights[2] = ((x[1] - x[0]) * (py - y[0]) - (px - x[0]) * (y[1] - y[0])) / area
        weights[0] = 1 - weights[1] - weights[2]
    }

    /** Goes to the point of the triangle nearest to [px], [py], and returns the square of how far that is: nothing inside it. */
    fun nearest(px: Double, py: Double): Double {
        if (area != 0.0) {
            across(px, py)
            if (weights.all { it >= 0 }) return 0.0
        }
        var least = Double.MAX_VALUE; var side = 0; var along = 0.0
        for (from in 0..2) {
            val to = (from + 1) % 3
            val dx = x[to] - x[from]; val dy = y[to] - y[from]
            val length = dx * dx + dy * dy
            val part = if (length == 0.0) 0.0 else (((px - x[from]) * dx + (py - y[from]) * dy) / length).coerceIn(0.0, 1.0)
            val ex = x[from] + part * dx - px; val ey = y[from] + part * dy - py
            val away = ex * ex + ey * ey
            if (away < least) { least = away; side = from; along = part }
        }
        weights.fill(0.0)
        weights[side] = 1 - along; weights[(side + 1) % 3] = along
        return least
    }

    /** How many points across a page pixel to look at so that no pixel of a finer art is missed, within reason. */
    fun samples(): Int {
        if (area == 0.0) return 1
        across(x[0], y[0]); val x0 = artX(); val y0 = artY()
        across(x[0] + 1, y[0]); val right = hypot(artX() - x0, artY() - y0)
        across(x[0], y[0] + 1); val down = hypot(artX() - x0, artY() - y0)
        return ceil(maxOf(right, down) - 0.01).coerceIn(1.0, 4.0).toInt()
    }
}
