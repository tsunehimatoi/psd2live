package io.github.psd2live.core

import io.github.psd2live.core.mesh.ConstrainedTriangulator
import io.github.psd2live.core.mesh.Edge
import io.github.psd2live.core.mesh.Point
import io.github.psd2live.core.mesh.edgeOf
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.transform
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.model.DrawableMesh
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One detected region produced by cutting a source layer with [SplitCutCurve]s. */
data class DetectedSplitRegion(
    val index: Int,
    val defaultName: String,
    val opaquePixels: Int,
    val centroidCanvasX: Float,
    val centroidCanvasY: Float,
    val colorArgb: Int,
)

/**
 * Result of analyzing an ArtMesh split at preview or full resolution.
 * Supports instant region color overlay and on-demand solo-piece feathered/overlapped RGBA rendering.
 */
class ArtMeshSplitAnalysis internal constructor(
    val layer: SourceLayer,
    val curves: List<SplitCutCurve>,
    val gridWidth: Int,
    val gridHeight: Int,
    val scaleX: Float,
    val scaleY: Float,
    val regions: List<DetectedSplitRegion>,
    internal val ownerGrid: IntArray,
    internal val curvePolylinesGrid: List<List<Pair<Float, Float>>>,
    internal val regionCurveSides: Array<IntArray>,
    internal val previewRgba: ByteArray,
) {
    val regionCount: Int get() = regions.size

    /** Translucent color-coded overlay showing how the ArtMesh is partitioned. */
    fun buildColorOverlay(): BufferedImage {
        val img = BufferedImage(gridWidth, gridHeight, BufferedImage.TYPE_INT_ARGB)
        if (regions.isEmpty()) return img
        val row = IntArray(gridWidth)
        for (y in 0 until gridHeight) {
            val base = y * gridWidth
            for (x in 0 until gridWidth) {
                val idx = base + x
                val alpha = previewRgba[idx * 4 + 3].toInt() and 0xFF
                val owner = ownerGrid[idx]
                if (alpha > 8 && owner in regions.indices) {
                    val rgb = regions[owner].colorArgb and 0x00FFFFFF
                    val tintAlpha = ((alpha * 0.45f).roundToInt()).coerceIn(0, 140)
                    row[x] = (tintAlpha shl 24) or rgb
                } else {
                    row[x] = 0
                }
            }
            img.setRGB(0, y, gridWidth, 1, row, 0, gridWidth)
        }
        return img
    }

    /** Renders a single split piece with its true per-line left/right feathering and overlap at preview resolution. */
    fun renderSoloPiece(regionIndex: Int, checkpoint: () -> Unit = {}): BufferedImage {
        val img = BufferedImage(gridWidth, gridHeight, BufferedImage.TYPE_INT_ARGB)
        if (regionIndex !in regions.indices) return img
        val rgba = ArtMeshSplitEngine.composePieceRgba(
            srcRgba = previewRgba,
            width = gridWidth,
            height = gridHeight,
            ownerGrid = ownerGrid,
            curves = curves,
            curvePolylines = curvePolylinesGrid,
            regionCurveSides = regionCurveSides,
            regionIndex = regionIndex,
            pxScale = (scaleX + scaleY) * 0.5f,
            checkpoint = checkpoint,
        )
        val row = IntArray(gridWidth)
        for (y in 0 until gridHeight) {
            val base = y * gridWidth
            for (x in 0 until gridWidth) {
                val p = (base + x) * 4
                val r = rgba[p].toInt() and 0xFF
                val g = rgba[p + 1].toInt() and 0xFF
                val b = rgba[p + 2].toInt() and 0xFF
                val a = rgba[p + 3].toInt() and 0xFF
                row[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
            img.setRGB(0, y, gridWidth, 1, row, 0, gridWidth)
        }
        return img
    }
}

/**
 * Multi-curve Bezier ArtMesh splitting engine:
 * - Partitions a source layer into 2..N regions along arbitrary open/closed Bezier curves
 * - Applies per-curve independent left/right overlap & smoothstep feathering
 * - Generates resulting meshes with [SplitMeshRebuildMode.LOCAL_REBUILD] (preserving unaffected original vertices),
 *   [SplitMeshRebuildMode.CLIP_ONLY], or [SplitMeshRebuildMode.FULL_REBUILD]
 */
internal object ArtMeshSplitEngine {
    private val REGION_PALETTE = intArrayOf(
        0xFF5B8DEF.toInt(),
        0xFFE07A3D.toInt(),
        0xFF4CC38A.toInt(),
        0xFFB07BE0.toInt(),
        0xFFD9B43A.toInt(),
        0xFF3FBCD6.toInt(),
        0xFFE86A92.toInt(),
        0xFF8CC63F.toInt(),
    )

    fun analyze(
        layer: SourceLayer,
        curves: List<SplitCutCurve>,
        maxSide: Int = 512,
        alphaThreshold: Int = 8,
        checkpoint: () -> Unit = {},
    ): ArtMeshSplitAnalysis {
        val srcW = layer.raster.width
        val srcH = layer.raster.height
        val scale = if (maxSide > 0 && max(srcW, srcH) > maxSide) {
            maxSide.toFloat() / max(srcW, srcH).toFloat()
        } else 1f
        val gw = max(1, (srcW * scale).roundToInt())
        val gh = max(1, (srcH * scale).roundToInt())
        val sx = gw.toFloat() / srcW.toFloat()
        val sy = gh.toFloat() / srcH.toFloat()

        val previewRgba = if (gw == srcW && gh == srcH) {
            layer.raster.rgba
        } else {
            downsampleRgba(layer.raster.rgba, srcW, srcH, gw, gh, checkpoint)
        }

        val invTransform = layer.transform.inverse()
        fun canvasToGrid(cx: Float, cy: Float): Pair<Float, Float> {
            val lx = invTransform.x(cx, cy)
            val ly = invTransform.y(cx, cy)
            val rx = (lx - layer.bounds.left) * srcW.toFloat() / max(1, layer.bounds.width).toFloat()
            val ry = (ly - layer.bounds.top) * srcH.toFloat() / max(1, layer.bounds.height).toFloat()
            return (rx * sx) to (ry * sy)
        }

        fun gridToCanvas(gx: Float, gy: Float): Pair<Float, Float> {
            val rx = gx / sx
            val ry = gy / sy
            val lx = layer.bounds.left + rx * layer.bounds.width / max(1, srcW).toFloat()
            val ly = layer.bounds.top + ry * layer.bounds.height / max(1, srcH).toFloat()
            return layer.transform.x(lx, ly) to layer.transform.y(lx, ly)
        }

        val validCurves = curves.filter { it.anchors.size >= 2 }
        val polylinesGrid = validCurves.map { curve ->
            curve.flatten(tolerancePx = max(0.4f, 0.5f / max(sx, sy))).map { (cx, cy) -> canvasToGrid(cx, cy) }
        }

        val barrier = BooleanArray(gw * gh)
        for (poly in polylinesGrid) {
            for (i in 0 until poly.lastIndex) {
                rasterizeBarrierSegment(barrier, gw, gh, poly[i].first, poly[i].second, poly[i + 1].first, poly[i + 1].second)
            }
        }
        // Extend open curve endpoints along their end tangents until hitting another curve barrier or the raster border,
        // so cuts drawn across the artwork silhouette never leak around transparent bounding-box margins.
        for ((cIdx, curve) in validCurves.withIndex()) {
            if (curve.closed) continue
            val poly = polylinesGrid[cIdx]
            if (poly.size < 2) continue
            extendBarrierRay(barrier, gw, gh, poly[0].first, poly[0].second, poly[0].first - poly[1].first, poly[0].second - poly[1].second)
            val last = poly.lastIndex
            extendBarrierRay(barrier, gw, gh, poly[last].first, poly[last].second, poly[last].first - poly[last - 1].first, poly[last].second - poly[last - 1].second)
        }

        // 4-connected component labeling on non-barrier pixels.
        val rawLabels = IntArray(gw * gh) { -1 }
        val compOpaque = ArrayList<Int>()
        val compSumX = ArrayList<Double>()
        val compSumY = ArrayList<Double>()
        val queue = IntArray(gw * gh)
        for (y in 0 until gh) {
            checkpoint()
            for (x in 0 until gw) {
                val start = y * gw + x
                if (barrier[start] || rawLabels[start] != -1) continue
                val label = compOpaque.size
                var opaque = 0
                var sumX = 0.0
                var sumY = 0.0
                var head = 0
                var tail = 0
                rawLabels[start] = label
                queue[tail++] = start
                while (head < tail) {
                    val idx = queue[head++]
                    val a = previewRgba[idx * 4 + 3].toInt() and 0xFF
                    if (a > alphaThreshold) {
                        opaque++
                        sumX += (idx % gw) + 0.5
                        sumY += (idx / gw) + 0.5
                    }
                    val cx = idx % gw
                    val cy = idx / gw
                    if (cx > 0) {
                        val n = idx - 1
                        if (!barrier[n] && rawLabels[n] == -1) { rawLabels[n] = label; queue[tail++] = n }
                    }
                    if (cx + 1 < gw) {
                        val n = idx + 1
                        if (!barrier[n] && rawLabels[n] == -1) { rawLabels[n] = label; queue[tail++] = n }
                    }
                    if (cy > 0) {
                        val n = idx - gw
                        if (!barrier[n] && rawLabels[n] == -1) { rawLabels[n] = label; queue[tail++] = n }
                    }
                    if (cy + 1 < gh) {
                        val n = idx + gw
                        if (!barrier[n] && rawLabels[n] == -1) { rawLabels[n] = label; queue[tail++] = n }
                    }
                }
                compOpaque += opaque
                compSumX += sumX
                compSumY += sumY
            }
        }

        val minOpaque = max(4, (16f * sx * sy).roundToInt())
        val keptRaw = compOpaque.indices.filter { compOpaque[it] >= minOpaque }
            .sortedWith(compareBy<Int> { ((compSumY[it] / compOpaque[it]) / max(8.0, gh / 16.0)).toInt() }
                .thenBy { compSumX[it] / compOpaque[it] })

        val remap = IntArray(compOpaque.size) { -1 }
        keptRaw.forEachIndexed { newIdx, rawIdx -> remap[rawIdx] = newIdx }

        val ownerGrid = IntArray(gw * gh) { idx ->
            val r = rawLabels[idx]
            if (r >= 0) remap[r] else -1
        }

        // Fill barrier & tiny orphan pixels from their nearest kept region using multi-source BFS.
        if (keptRaw.isNotEmpty()) {
            var head = 0
            var tail = 0
            for (i in ownerGrid.indices) {
                if (ownerGrid[i] >= 0) queue[tail++] = i
            }
            while (head < tail) {
                val idx = queue[head++]
                val owner = ownerGrid[idx]
                val cx = idx % gw
                val cy = idx / gw
                if (cx > 0 && ownerGrid[idx - 1] < 0) { ownerGrid[idx - 1] = owner; queue[tail++] = idx - 1 }
                if (cx + 1 < gw && ownerGrid[idx + 1] < 0) { ownerGrid[idx + 1] = owner; queue[tail++] = idx + 1 }
                if (cy > 0 && ownerGrid[idx - gw] < 0) { ownerGrid[idx - gw] = owner; queue[tail++] = idx - gw }
                if (cy + 1 < gh && ownerGrid[idx + gw] < 0) { ownerGrid[idx + gw] = owner; queue[tail++] = idx + gw }
            }
        }

        val regionCount = keptRaw.size
        val regions = keptRaw.mapIndexed { newIdx, rawIdx ->
            val gx = (compSumX[rawIdx] / compOpaque[rawIdx]).toFloat()
            val gy = (compSumY[rawIdx] / compOpaque[rawIdx]).toFloat()
            val (cx, cy) = gridToCanvas(gx, gy)
            DetectedSplitRegion(
                index = newIdx,
                defaultName = "${layer.name}_${newIdx + 1}",
                opaquePixels = compOpaque[rawIdx],
                centroidCanvasX = cx,
                centroidCanvasY = cy,
                colorArgb = REGION_PALETTE[newIdx % REGION_PALETTE.size],
            )
        }

        // Determine which side (+1 left, -1 right, 0 non-adjacent) each region lies on relative to each curve.
        val regionCurveSides = Array(regionCount) { IntArray(validCurves.size) }
        for (cIdx in validCurves.indices) {
            val poly = polylinesGrid[cIdx]
            val leftVotes = IntArray(regionCount)
            val rightVotes = IntArray(regionCount)
            for (i in 0 until poly.lastIndex) {
                val ax = poly[i].first; val ay = poly[i].second
                val bx = poly[i + 1].first; val by = poly[i + 1].second
                val segLen = hypot(bx - ax, by - ay)
                val steps = max(1, ceil(segLen).toInt())
                val (nx, ny) = SplitCutCurve.leftNormal(bx - ax, by - ay)
                for (s in 0..steps) {
                    val t = s.toFloat() / steps
                    val px = ax + (bx - ax) * t
                    val py = ay + (by - ay) * t
                    val lx = (px + nx * 2.5f).roundToInt()
                    val ly = (py + ny * 2.5f).roundToInt()
                    if (lx in 0 until gw && ly in 0 until gh) {
                        val o = ownerGrid[ly * gw + lx]
                        if (o in 0 until regionCount) leftVotes[o]++
                    }
                    val rx = (px - nx * 2.5f).roundToInt()
                    val ry = (py - ny * 2.5f).roundToInt()
                    if (rx in 0 until gw && ry in 0 until gh) {
                        val o = ownerGrid[ry * gw + rx]
                        if (o in 0 until regionCount) rightVotes[o]++
                    }
                }
            }
            for (r in 0 until regionCount) {
                val lv = leftVotes[r]; val rv = rightVotes[r]
                regionCurveSides[r][cIdx] = when {
                    lv == 0 && rv == 0 -> 0
                    lv > rv * 2 -> 1
                    rv > lv * 2 -> -1
                    lv > rv -> 1
                    rv > lv -> -1
                    else -> 0
                }
            }
        }

        return ArtMeshSplitAnalysis(
            layer = layer,
            curves = validCurves,
            gridWidth = gw,
            gridHeight = gh,
            scaleX = sx,
            scaleY = sy,
            regions = regions,
            ownerGrid = ownerGrid,
            curvePolylinesGrid = polylinesGrid,
            regionCurveSides = regionCurveSides,
            previewRgba = previewRgba,
        )
    }

    /** Produces full-resolution [WorkspaceSourceLayer] pieces with per-curve left/right feathering and overlap. */
    fun materializePieceLayers(
        layer: SourceLayer,
        curves: List<SplitCutCurve>,
        names: List<String>,
        pieceIds: List<String>,
        checkpoint: () -> Unit = {},
    ): Pair<ArtMeshSplitAnalysis, List<WorkspaceSourceLayer>> {
        val analysis = analyze(layer, curves, maxSide = 0, checkpoint = checkpoint)
        require(analysis.regionCount >= 2) { "Cut curves must separate the artwork into at least two nonempty regions" }
        require(names.size == analysis.regionCount && pieceIds.size == analysis.regionCount) {
            "Expected ${analysis.regionCount} piece names and IDs, got ${names.size}"
        }
        val pieces = (0 until analysis.regionCount).map { idx ->
            checkpoint()
            val rgba = composePieceRgba(
                srcRgba = layer.raster.rgba,
                width = analysis.gridWidth,
                height = analysis.gridHeight,
                ownerGrid = analysis.ownerGrid,
                curves = analysis.curves,
                curvePolylines = analysis.curvePolylinesGrid,
                regionCurveSides = analysis.regionCurveSides,
                regionIndex = idx,
                pxScale = 1f,
                checkpoint = checkpoint,
            )
            (WorkspaceSourceLayer.copyOf(layer, layer.order) as WorkspaceSourceLayer).copy(
                id = LayerId(pieceIds[idx]),
                name = names[idx].trim(),
                raster = LayerRaster(analysis.gridWidth, analysis.gridHeight, rgba),
                sourceAssetId = null,
                sourceSpatialReferenceId = null,
                derived = true,
            )
        }
        return analysis to pieces
    }

    internal fun composePieceRgba(
        srcRgba: ByteArray,
        width: Int,
        height: Int,
        ownerGrid: IntArray,
        curves: List<SplitCutCurve>,
        curvePolylines: List<List<Pair<Float, Float>>>,
        regionCurveSides: Array<IntArray>,
        regionIndex: Int,
        pxScale: Float,
        checkpoint: () -> Unit = {},
    ): ByteArray {
        val out = ByteArray(srcRgba.size)
        val sides = regionCurveSides[regionIndex]

        // Precompute bounding boxes for active bordering curves to skip distant pixels quickly.
        data class CurveBand(
            val curveIndex: Int,
            val side: Int,
            val overlap: Float,
            val feather: Float,
            val reach: Float,
            val minX: Int,
            val maxX: Int,
            val minY: Int,
            val maxY: Int,
        )

        val bands = curves.indices.mapNotNull { cIdx ->
            val side = sides[cIdx]
            if (side == 0) return@mapNotNull null
            val curve = curves[cIdx]
            val overlap = (if (side > 0) curve.leftOverlapPx else curve.rightOverlapPx) * pxScale
            val feather = (if (side > 0) curve.leftFeatherPx else curve.rightFeatherPx) * pxScale
            val reach = max(overlap, feather) + 1.5f
            if (overlap <= 0.01f && feather <= 0.01f) return@mapNotNull null
            val poly = curvePolylines[cIdx]
            if (poly.size < 2) return@mapNotNull null
            var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for ((px, py) in poly) {
                minX = min(minX, px); maxX = max(maxX, px)
                minY = min(minY, py); maxY = max(maxY, py)
            }
            CurveBand(
                curveIndex = cIdx,
                side = side,
                overlap = overlap,
                feather = feather,
                reach = reach,
                minX = max(0, floor(minX - reach).toInt()),
                maxX = min(width - 1, ceil(maxX + reach).toInt()),
                minY = max(0, floor(minY - reach).toInt()),
                maxY = min(height - 1, ceil(maxY + reach).toInt()),
            )
        }

        for (y in 0 until height) {
            if (y % 64 == 0) checkpoint()
            val rowBase = y * width
            for (x in 0 until width) {
                val idx = rowBase + x
                val p = idx * 4
                val srcAlpha = srcRgba[p + 3].toInt() and 0xFF
                if (srcAlpha == 0) continue
                val owner = ownerGrid[idx]
                var weight: Float
                if (owner == regionIndex) {
                    weight = 1f
                    for (band in bands) {
                        if (band.feather <= band.overlap + 1e-3f) continue
                        if (x < band.minX || x > band.maxX || y < band.minY || y > band.maxY) continue
                        val signed = SplitCutCurve.signedDistanceToPolyline(
                            x + 0.5f, y + 0.5f, curvePolylines[band.curveIndex], curves[band.curveIndex].closed,
                        ) * band.side
                        val edgeStart = band.feather - band.overlap
                        if (signed < edgeStart) {
                            weight = min(weight, smoothstep(-band.overlap, edgeStart, signed))
                        }
                    }
                } else {
                    weight = 0f
                    for (band in bands) {
                        if (band.overlap <= 0.01f) continue
                        if (x < band.minX || x > band.maxX || y < band.minY || y > band.maxY) continue
                        if (owner in regionCurveSides.indices && regionCurveSides[owner][band.curveIndex] != -band.side) continue
                        val signed = SplitCutCurve.signedDistanceToPolyline(
                            x + 0.5f, y + 0.5f, curvePolylines[band.curveIndex], curves[band.curveIndex].closed,
                        ) * band.side
                        if (signed > -band.overlap) {
                            val w = if (band.feather <= 0.01f) 1f
                            else smoothstep(-band.overlap, band.feather - band.overlap, signed)
                            weight = max(weight, w)
                        }
                    }
                }
                if (weight > 1e-3f) {
                    out[p] = srcRgba[p]
                    out[p + 1] = srcRgba[p + 1]
                    out[p + 2] = srcRgba[p + 2]
                    out[p + 3] = (srcAlpha * weight).roundToInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }

    /**
     * Builds a [SourcePartitionGeometry.Plan] for all split pieces, supporting:
     * - [SplitMeshRebuildMode.LOCAL_REBUILD] (default): preserves unaffected original interior vertices verbatim
     *   and locally retriangulates only the cut seam boundary with [ConstrainedTriangulator].
     * - [SplitMeshRebuildMode.CLIP_ONLY]: assigns/clips existing triangles without remeshing.
     * - [SplitMeshRebuildMode.FULL_REBUILD]: generates a fresh triangulated mesh per piece from its extended contour.
     */
    fun buildPartitionPlan(
        mesh: DrawableMesh,
        canvasCoords: FloatArray,
        analysis: ArtMeshSplitAnalysis,
        mode: SplitMeshRebuildMode = SplitMeshRebuildMode.LOCAL_REBUILD,
        pinnedVertices: Set<Int> = emptySet(),
        checkpoint: () -> Unit = {},
    ): SourcePartitionGeometry.Plan {
        val count = analysis.regionCount
        require(count >= 2)
        val layer = analysis.layer
        val invTransform = layer.transform.inverse()
        val srcW = max(1, layer.raster.width)
        val srcH = max(1, layer.raster.height)
        val bw = max(1, layer.bounds.width).toFloat()
        val bh = max(1, layer.bounds.height).toFloat()

        fun canvasToGrid(cx: Float, cy: Float): Pair<Float, Float> {
            val lx = invTransform.x(cx, cy)
            val ly = invTransform.y(cx, cy)
            val gx = (lx - layer.bounds.left) * srcW / bw * analysis.scaleX
            val gy = (ly - layer.bounds.top) * srcH / bh * analysis.scaleY
            return gx to gy
        }

        fun gridToCanvas(gx: Float, gy: Float): Pair<Float, Float> {
            val lx = layer.bounds.left + (gx / analysis.scaleX) * bw / srcW
            val ly = layer.bounds.top + (gy / analysis.scaleY) * bh / srcH
            return layer.transform.x(lx, ly) to layer.transform.y(lx, ly)
        }

        fun ownerAtCanvas(cx: Float, cy: Float): Int {
            val (gx, gy) = canvasToGrid(cx, cy)
            val ix = gx.roundToInt().coerceIn(0, analysis.gridWidth - 1)
            val iy = gy.roundToInt().coerceIn(0, analysis.gridHeight - 1)
            val o = analysis.ownerGrid[iy * analysis.gridWidth + ix]
            return if (o in 0 until count) o else 0
        }

        val owners = IntArray(mesh.vertexCount) { v ->
            ownerAtCanvas(canvasCoords[v * 2], canvasCoords[v * 2 + 1])
        }

        val curvePolysCanvas = analysis.curves.map { it.flatten(tolerancePx = 1f) }
        val avgEdge = averageEdgeLength(canvasCoords, mesh.indices)
        val seamBuffer = max(avgEdge * 0.35f, 4f)
        val affineCanvasToRest = fitAffine(canvasCoords, mesh.positions, mesh.indices)

        val pieces = (0 until count).map { pieceIdx ->
            checkpoint()
            when (mode) {
                SplitMeshRebuildMode.CLIP_ONLY -> buildClipOnlyPiece(
                    mesh, canvasCoords, analysis, pieceIdx, owners, curvePolysCanvas, ::ownerAtCanvas,
                )
                SplitMeshRebuildMode.LOCAL_REBUILD -> buildLocalPreservingPiece(
                    mesh, canvasCoords, analysis, pieceIdx, owners, curvePolysCanvas, avgEdge, seamBuffer,
                    pinnedVertices, affineCanvasToRest, ::canvasToGrid, ::gridToCanvas, ::ownerAtCanvas, checkpoint,
                ) ?: buildClipOnlyPiece(mesh, canvasCoords, analysis, pieceIdx, owners, curvePolysCanvas, ::ownerAtCanvas)
                SplitMeshRebuildMode.FULL_REBUILD -> buildFullRebuildPiece(
                    mesh, canvasCoords, analysis, pieceIdx, owners, avgEdge,
                    affineCanvasToRest, ::gridToCanvas, checkpoint,
                ) ?: buildClipOnlyPiece(mesh, canvasCoords, analysis, pieceIdx, owners, curvePolysCanvas, ::ownerAtCanvas)
            }
        }

        return SourcePartitionGeometry.Plan(pieces, owners)
    }

    /**
     * Local-preserving mesh rebuild:
     * Keeps every original vertex inside piece [pieceIdx] whose distance to all cut curves >= [seamBuffer]
     * (plus any [pinnedVertices] owned by this piece) at its exact original position & [VertexSource.FromOld],
     * then triangulates the new cut contour + kept interior vertices via [ConstrainedTriangulator].
     */
    private fun buildLocalPreservingPiece(
        mesh: DrawableMesh,
        canvasCoords: FloatArray,
        analysis: ArtMeshSplitAnalysis,
        pieceIdx: Int,
        owners: IntArray,
        curvePolysCanvas: List<List<Pair<Float, Float>>>,
        avgEdge: Float,
        seamBuffer: Float,
        pinnedVertices: Set<Int>,
        affineCanvasToRest: Affine2D?,
        canvasToGrid: (Float, Float) -> Pair<Float, Float>,
        gridToCanvas: (Float, Float) -> Pair<Float, Float>,
        ownerAtCanvas: (Float, Float) -> Int,
        checkpoint: () -> Unit,
    ): SourcePartitionGeometry.Piece? {
        val contourCanvas = extractPieceContourCanvas(analysis, pieceIdx, avgEdge, gridToCanvas, checkpoint)
            ?: return null
        if (contourCanvas.size < 3) return null

        val sides = analysis.regionCurveSides[pieceIdx]
        val keptOld = ArrayList<Int>()
        for (v in 0 until mesh.vertexCount) {
            val vx = canvasCoords[v * 2]
            val vy = canvasCoords[v * 2 + 1]
            val insideContour = pointInPolygon(vx, vy, contourCanvas)
            if (!insideContour) continue
            val isPinned = v in pinnedVertices && owners[v] == pieceIdx
            if (!isPinned) {
                val distToBoundary = distanceToClosedPolygon(vx, vy, contourCanvas)
                if (distToBoundary < max(avgEdge * 0.25f, 2.5f)) continue
                var nearCut = false
                for (cIdx in analysis.curves.indices) {
                    val side = sides[cIdx]
                    if (side == 0) continue
                    val overlap = if (side > 0) analysis.curves[cIdx].leftOverlapPx else analysis.curves[cIdx].rightOverlapPx
                    val sd = SplitCutCurve.signedDistanceToPolyline(vx, vy, curvePolysCanvas[cIdx], analysis.curves[cIdx].closed) * side
                    if (sd < seamBuffer - overlap) {
                        nearCut = true
                        break
                    }
                }
                if (nearCut) continue
            }
            keptOld += v
        }

        val allPoints = ArrayList<Point>(contourCanvas.size + keptOld.size)
        for ((x, y) in contourCanvas) allPoints += Point(x.toDouble(), y.toDouble())
        val oldToLocal = HashMap<Int, Int>(keptOld.size)
        for (v in keptOld) {
            oldToLocal[v] = allPoints.size
            allPoints += Point(canvasCoords[v * 2].toDouble(), canvasCoords[v * 2 + 1].toDouble())
        }
        val loop = IntArray(contourCanvas.size) { it }

        // Preserve original interior edges between pairs of kept unaffected vertices when they stay inside.
        val keptConstraints = ArrayList<Edge>()
        for (edge in MeshTopology.uniqueEdges(mesh.indices)) {
            val la = oldToLocal[edge.endpointLow] ?: continue
            val lb = oldToLocal[edge.endpointHigh] ?: continue
            val mx = (allPoints[la].x + allPoints[lb].x).toFloat() * 0.5f
            val my = (allPoints[la].y + allPoints[lb].y).toFloat() * 0.5f
            if (pointInPolygon(mx, my, contourCanvas)) {
                keptConstraints += edgeOf(la, lb)
            }
        }

        val tri = ConstrainedTriangulator.attempt(allPoints, listOf(loop), keptConstraints, checkpoint).mesh
            ?: ConstrainedTriangulator.attempt(allPoints, listOf(loop), emptyList(), checkpoint).mesh
            ?: return null
        if (tri.triangles.isEmpty()) return null

        val vertCount = allPoints.size
        val positions = FloatArray(vertCount * 2)
        val uvs = FloatArray(vertCount * 2)
        val sources = ArrayList<VertexSource>(vertCount)
        val oldToNew = IntArray(mesh.vertexCount) { -1 }

        for (i in 0 until contourCanvas.size) {
            val cx = contourCanvas[i].first
            val cy = contourCanvas[i].second
            uvs[i * 2] = cx
            uvs[i * 2 + 1] = cy
            val (rx, ry, src) = mapCanvasToRestAndSource(mesh, canvasCoords, affineCanvasToRest, cx, cy)
            positions[i * 2] = rx
            positions[i * 2 + 1] = ry
            sources += src
        }
        for ((offset, oldIdx) in keptOld.withIndex()) {
            val i = contourCanvas.size + offset
            positions[i * 2] = mesh.positions[oldIdx * 2]
            positions[i * 2 + 1] = mesh.positions[oldIdx * 2 + 1]
            uvs[i * 2] = canvasCoords[oldIdx * 2]
            uvs[i * 2 + 1] = canvasCoords[oldIdx * 2 + 1]
            sources += VertexSource.FromOld(oldIdx)
            oldToNew[oldIdx] = i
        }

        val indices = IntArray(tri.triangles.size * 3)
        tri.triangles.forEachIndexed { tIdx, t ->
            indices[tIdx * 3] = t.a
            indices[tIdx * 3 + 1] = t.b
            indices[tIdx * 3 + 2] = t.c
        }
        val pieceMesh = DrawableMesh(positions, uvs, indices)
        return try {
            RasterMeshJournal.validateMesh(pieceMesh)
            SourcePartitionGeometry.Piece(pieceMesh, sources, oldToNew)
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildFullRebuildPiece(
        mesh: DrawableMesh,
        canvasCoords: FloatArray,
        analysis: ArtMeshSplitAnalysis,
        pieceIdx: Int,
        owners: IntArray,
        avgEdge: Float,
        affineCanvasToRest: Affine2D?,
        gridToCanvas: (Float, Float) -> Pair<Float, Float>,
        checkpoint: () -> Unit,
    ): SourcePartitionGeometry.Piece? {
        val contourCanvas = extractPieceContourCanvas(analysis, pieceIdx, avgEdge, gridToCanvas, checkpoint)
            ?: return null
        if (contourCanvas.size < 3) return null
        val step = max(avgEdge, 16f)
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for ((x, y) in contourCanvas) {
            minX = min(minX, x); maxX = max(maxX, x)
            minY = min(minY, y); maxY = max(maxY, y)
        }
        val allPoints = ArrayList<Point>(contourCanvas.size + 64)
        for ((x, y) in contourCanvas) allPoints += Point(x.toDouble(), y.toDouble())
        var y = minY + step * 0.5f
        while (y < maxY) {
            var x = minX + step * 0.5f
            while (x < maxX) {
                if (pointInPolygon(x, y, contourCanvas) && distanceToClosedPolygon(x, y, contourCanvas) >= step * 0.35f) {
                    allPoints += Point(x.toDouble(), y.toDouble())
                }
                x += step
            }
            y += step
        }
        val loop = IntArray(contourCanvas.size) { it }
        val tri = ConstrainedTriangulator.attempt(allPoints, listOf(loop), emptyList(), checkpoint).mesh ?: return null
        if (tri.triangles.isEmpty()) return null
        val positions = FloatArray(allPoints.size * 2)
        val uvs = FloatArray(allPoints.size * 2)
        val sources = ArrayList<VertexSource>(allPoints.size)
        val oldToNew = IntArray(mesh.vertexCount) { -1 }
        for (i in allPoints.indices) {
            val cx = allPoints[i].x.toFloat()
            val cy = allPoints[i].y.toFloat()
            uvs[i * 2] = cx
            uvs[i * 2 + 1] = cy
            val (rx, ry, src) = mapCanvasToRestAndSource(mesh, canvasCoords, affineCanvasToRest, cx, cy)
            positions[i * 2] = rx
            positions[i * 2 + 1] = ry
            sources += src
        }
        val indices = IntArray(tri.triangles.size * 3)
        tri.triangles.forEachIndexed { tIdx, t ->
            indices[tIdx * 3] = t.a; indices[tIdx * 3 + 1] = t.b; indices[tIdx * 3 + 2] = t.c
        }
        val pieceMesh = DrawableMesh(positions, uvs, indices)
        return try {
            RasterMeshJournal.validateMesh(pieceMesh)
            SourcePartitionGeometry.Piece(pieceMesh, sources, oldToNew)
        } catch (_: Throwable) {
            null
        }
    }

    /** Fallback & CLIP_ONLY: keeps all original triangles intersecting this piece's extended region. */
    private fun buildClipOnlyPiece(
        mesh: DrawableMesh,
        canvasCoords: FloatArray,
        analysis: ArtMeshSplitAnalysis,
        pieceIdx: Int,
        owners: IntArray,
        curvePolysCanvas: List<List<Pair<Float, Float>>>,
        ownerAtCanvas: (Float, Float) -> Int,
    ): SourcePartitionGeometry.Piece {
        val sides = analysis.regionCurveSides[pieceIdx]
        val maxOverlap = analysis.curves.indices.maxOfOrNull { cIdx ->
            val s = sides[cIdx]
            if (s > 0) analysis.curves[cIdx].leftOverlapPx else if (s < 0) analysis.curves[cIdx].rightOverlapPx else 0f
        } ?: 0f

        val oldToNew = IntArray(mesh.vertexCount) { -1 }
        val positions = ArrayList<Float>()
        val uvs = ArrayList<Float>()
        val sources = ArrayList<VertexSource>()
        val indices = ArrayList<Int>()

        fun addOld(v: Int): Int {
            val existing = oldToNew[v]
            if (existing >= 0) return existing
            val idx = sources.size
            oldToNew[v] = idx
            positions += mesh.positions[v * 2]; positions += mesh.positions[v * 2 + 1]
            uvs += canvasCoords[v * 2]; uvs += canvasCoords[v * 2 + 1]
            sources += VertexSource.FromOld(v)
            return idx
        }

        for (offset in mesh.indices.indices step 3) {
            val a = mesh.indices[offset]; val b = mesh.indices[offset + 1]; val c = mesh.indices[offset + 2]
            val cx = (canvasCoords[a * 2] + canvasCoords[b * 2] + canvasCoords[c * 2]) / 3f
            val cy = (canvasCoords[a * 2 + 1] + canvasCoords[b * 2 + 1] + canvasCoords[c * 2 + 1]) / 3f
            val centroidIn = ownerAtCanvas(cx, cy) == pieceIdx
            val touches = owners[a] == pieceIdx || owners[b] == pieceIdx || owners[c] == pieceIdx
            val inOverlap = maxOverlap > 0.5f && analysis.curves.indices.any { cIdx ->
                val s = sides[cIdx]
                if (s == 0) false else {
                    val o = if (s > 0) analysis.curves[cIdx].leftOverlapPx else analysis.curves[cIdx].rightOverlapPx
                    o > 0.5f && SplitCutCurve.signedDistanceToPolyline(cx, cy, curvePolysCanvas[cIdx], analysis.curves[cIdx].closed) * s > -o
                }
            }
            if (centroidIn || (touches && maxOverlap > 0.5f) || inOverlap) {
                indices += addOld(a); indices += addOld(b); indices += addOld(c)
            }
        }
        // Guarantee at least one triangle if a small piece fell between coarse mesh vertices.
        if (indices.isEmpty() && mesh.indices.size >= 3) {
            val region = analysis.regions[pieceIdx]
            var bestTri = 0
            var bestDist = Float.MAX_VALUE
            for (offset in mesh.indices.indices step 3) {
                val a = mesh.indices[offset]; val b = mesh.indices[offset + 1]; val c = mesh.indices[offset + 2]
                val cx = (canvasCoords[a * 2] + canvasCoords[b * 2] + canvasCoords[c * 2]) / 3f
                val cy = (canvasCoords[a * 2 + 1] + canvasCoords[b * 2 + 1] + canvasCoords[c * 2 + 1]) / 3f
                val d = hypot(cx - region.centroidCanvasX, cy - region.centroidCanvasY)
                if (d < bestDist) { bestDist = d; bestTri = offset }
            }
            indices += addOld(mesh.indices[bestTri])
            indices += addOld(mesh.indices[bestTri + 1])
            indices += addOld(mesh.indices[bestTri + 2])
        }
        val pieceMesh = DrawableMesh(positions.toFloatArray(), uvs.toFloatArray(), indices.toIntArray())
        return SourcePartitionGeometry.Piece(pieceMesh, sources, oldToNew)
    }

    /** Extracts a clean simplified outer contour polygon in canvas coordinates for piece [pieceIdx]'s extended mask. */
    private fun extractPieceContourCanvas(
        analysis: ArtMeshSplitAnalysis,
        pieceIdx: Int,
        targetSpacingCanvas: Float,
        gridToCanvas: (Float, Float) -> Pair<Float, Float>,
        checkpoint: () -> Unit,
    ): List<Pair<Float, Float>>? {
        val rgba = composePieceRgba(
            srcRgba = analysis.previewRgba,
            width = analysis.gridWidth,
            height = analysis.gridHeight,
            ownerGrid = analysis.ownerGrid,
            curves = analysis.curves,
            curvePolylines = analysis.curvePolylinesGrid,
            regionCurveSides = analysis.regionCurveSides,
            regionIndex = pieceIdx,
            pxScale = (analysis.scaleX + analysis.scaleY) * 0.5f,
            checkpoint = checkpoint,
        )
        val gw = analysis.gridWidth
        val gh = analysis.gridHeight
        val mask = BooleanArray(gw * gh) { idx -> (rgba[idx * 4 + 3].toInt() and 0xFF) > 8 }

        // Dilate mask by 2px so mesh contour comfortably wraps semi-transparent anti-aliased edge pixels.
        val dilated = BooleanArray(gw * gh)
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                if (!mask[y * gw + x]) continue
                for (dy in -2..2) {
                    val ny = y + dy
                    if (ny !in 0 until gh) continue
                    for (dx in -2..2) {
                        val nx = x + dx
                        if (nx in 0 until gw) dilated[ny * gw + nx] = true
                    }
                }
            }
        }

        // Collect boundary pixel centers and trace outer loop via Moore-neighbor tracing.
        val traced = traceOuterBoundary(dilated, gw, gh) ?: return null
        if (traced.size < 3) return null
        val canvasPoly = traced.map { (gx, gy) -> gridToCanvas(gx, gy) }
        val simplifyEps = max(2.0f, targetSpacingCanvas * 0.12f)
        val simplified = simplifyClosedPolygon(canvasPoly, simplifyEps)
        return resampleClosedPolygon(simplified, max(targetSpacingCanvas, 10f))
    }

    private fun traceOuterBoundary(mask: BooleanArray, w: Int, h: Int): List<Pair<Float, Float>>? {
        var startX = -1; var startY = -1
        outer@ for (y in 0 until h) {
            for (x in 0 until w) {
                if (mask[y * w + x]) { startX = x; startY = y; break@outer }
            }
        }
        if (startX < 0) return null
        val dx = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)
        val dy = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
        val contour = ArrayList<Pair<Float, Float>>(256)
        var cx = startX; var cy = startY
        var backDir = 4 // entered from West
        val maxSteps = w * h * 4
        var steps = 0
        do {
            contour += (cx + 0.5f) to (cy + 0.5f)
            var found = false
            val startDir = (backDir + 1) and 7
            for (i in 0 until 8) {
                val dir = (startDir + i) and 7
                val nx = cx + dx[dir]
                val ny = cy + dy[dir]
                if (nx in 0 until w && ny in 0 until h && mask[ny * w + nx]) {
                    cx = nx; cy = ny
                    backDir = (dir + 4) and 7
                    found = true
                    break
                }
            }
            if (!found) break
            steps++
        } while ((cx != startX || cy != startY) && steps < maxSteps)
        return contour.takeIf { it.size >= 3 }
    }

    private fun simplifyClosedPolygon(poly: List<Pair<Float, Float>>, eps: Float): List<Pair<Float, Float>> {
        if (poly.size <= 4) return poly
        fun rdp(points: List<Pair<Float, Float>>, start: Int, end: Int, out: MutableList<Pair<Float, Float>>) {
            var maxDist = 0f
            var split = start
            val a = points[start]; val b = points[end]
            val dx = b.first - a.first; val dy = b.second - a.second
            val len = hypot(dx, dy)
            for (i in start + 1 until end) {
                val p = points[i]
                val d = if (len < 1e-6f) hypot(p.first - a.first, p.second - a.second)
                else abs((p.first - a.first) * dy - (p.second - a.second) * dx) / len
                if (d > maxDist) { maxDist = d; split = i }
            }
            if (maxDist > eps && split > start && split < end) {
                rdp(points, start, split, out)
                rdp(points, split, end, out)
            } else {
                out += a
            }
        }
        val half = poly.size / 2
        val out = ArrayList<Pair<Float, Float>>()
        rdp(poly, 0, half, out)
        rdp(poly, half, poly.lastIndex, out)
        return out.takeIf { it.size >= 3 } ?: poly
    }

    private fun resampleClosedPolygon(poly: List<Pair<Float, Float>>, maxSegLen: Float): List<Pair<Float, Float>> {
        val out = ArrayList<Pair<Float, Float>>(poly.size * 2)
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            val len = hypot(b.first - a.first, b.second - a.second)
            if (len < 1e-3f) continue
            val divs = max(1, ceil(len / maxSegLen).toInt())
            for (d in 0 until divs) {
                val t = d.toFloat() / divs
                out += (a.first + (b.first - a.first) * t) to (a.second + (b.second - a.second) * t)
            }
        }
        return out
    }

    private fun pointInPolygon(x: Float, y: Float, poly: List<Pair<Float, Float>>): Boolean {
        var inside = false
        var j = poly.lastIndex
        for (i in poly.indices) {
            val xi = poly[i].first; val yi = poly[i].second
            val xj = poly[j].first; val yj = poly[j].second
            val intersects = ((yi > y) != (yj > y)) && (x < (xj - xi) * (y - yi) / ((yj - yi).takeIf { abs(it) > 1e-9f } ?: 1e-9f) + xi)
            if (intersects) inside = !inside
            j = i
        }
        return inside
    }

    private fun distanceToClosedPolygon(x: Float, y: Float, poly: List<Pair<Float, Float>>): Float {
        var best = Float.MAX_VALUE
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[(i + 1) % poly.size]
            val dx = b.first - a.first; val dy = b.second - a.second
            val len2 = dx * dx + dy * dy
            val t = if (len2 < 1e-8f) 0f else (((x - a.first) * dx + (y - a.second) * dy) / len2).coerceIn(0f, 1f)
            val d = hypot(x - (a.first + dx * t), y - (a.second + dy * t))
            if (d < best) best = d
        }
        return best
    }

    private fun averageEdgeLength(coords: FloatArray, indices: IntArray): Float {
        var sum = 0.0
        var count = 0
        for (i in indices.indices step 3) {
            val a = indices[i]; val b = indices[i + 1]; val c = indices[i + 2]
            sum += hypot(coords[b * 2] - coords[a * 2], coords[b * 2 + 1] - coords[a * 2 + 1])
            sum += hypot(coords[c * 2] - coords[b * 2], coords[c * 2 + 1] - coords[b * 2 + 1])
            sum += hypot(coords[a * 2] - coords[c * 2], coords[a * 2 + 1] - coords[c * 2 + 1])
            count += 3
        }
        return if (count == 0) 24f else (sum / count).toFloat().coerceIn(8f, 128f)
    }

    private class Affine2D(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
        fun map(x: Float, y: Float): Pair<Float, Float> = (a * x + b * y + c).toFloat() to (d * x + e * y + f).toFloat()
    }

    private fun fitAffine(src: FloatArray, dst: FloatArray, indices: IntArray): Affine2D? {
        for (i in indices.indices step 3) {
            val i0 = indices[i]; val i1 = indices[i + 1]; val i2 = indices[i + 2]
            val x0 = src[i0 * 2].toDouble(); val y0 = src[i0 * 2 + 1].toDouble()
            val x1 = src[i1 * 2].toDouble(); val y1 = src[i1 * 2 + 1].toDouble()
            val x2 = src[i2 * 2].toDouble(); val y2 = src[i2 * 2 + 1].toDouble()
            val det = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0)
            if (abs(det) < 1e-6) continue
            val u0 = dst[i0 * 2].toDouble(); val v0 = dst[i0 * 2 + 1].toDouble()
            val du1 = dst[i1 * 2].toDouble() - u0; val du2 = dst[i2 * 2].toDouble() - u0
            val dv1 = dst[i1 * 2 + 1].toDouble() - v0; val dv2 = dst[i2 * 2 + 1].toDouble() - v0
            val a = (du1 * (y2 - y0) - du2 * (y1 - y0)) / det
            val b = ((x1 - x0) * du2 - (x2 - x0) * du1) / det
            val c = u0 - a * x0 - b * y0
            val d = (dv1 * (y2 - y0) - dv2 * (y1 - y0)) / det
            val e = ((x1 - x0) * dv2 - (x2 - x0) * dv1) / det
            val f = v0 - d * x0 - e * y0
            return Affine2D(a, b, c, d, e, f)
        }
        return null
    }

    private fun mapCanvasToRestAndSource(
        mesh: DrawableMesh,
        canvasCoords: FloatArray,
        affine: Affine2D?,
        cx: Float,
        cy: Float,
    ): Triple<Float, Float, VertexSource> {
        val bound = runCatching { DeformPathTools.bind(canvasCoords, mesh.indices, cx, cy) }.getOrNull()
        if (bound != null && minOf(bound.wa, bound.wb, bound.wc) >= -1e-4f) {
            val wa = bound.wa.coerceAtLeast(0f)
            val wb = bound.wb.coerceAtLeast(0f)
            val wc = bound.wc.coerceAtLeast(0f)
            val sum = wa + wb + wc
            if (sum > 1e-6f) {
                val na = wa / sum; val nb = wb / sum; val nc = wc / sum
                val rx = mesh.positions[bound.a * 2] * na + mesh.positions[bound.b * 2] * nb + mesh.positions[bound.c * 2] * nc
                val ry = mesh.positions[bound.a * 2 + 1] * na + mesh.positions[bound.b * 2 + 1] * nb + mesh.positions[bound.c * 2 + 1] * nc
                return Triple(rx, ry, VertexSource.BarycentricOf(bound.a, bound.b, bound.c, na, nb, nc))
            }
        }
        var nearest = 0
        var bestDist = Float.MAX_VALUE
        for (i in 0 until mesh.vertexCount) {
            val d = hypot(canvasCoords[i * 2] - cx, canvasCoords[i * 2 + 1] - cy)
            if (d < bestDist) { bestDist = d; nearest = i }
        }
        val (rx, ry) = affine?.map(cx, cy) ?: (mesh.positions[nearest * 2] to mesh.positions[nearest * 2 + 1])
        return Triple(rx, ry, VertexSource.FromOld(nearest))
    }

    private fun rasterizeBarrierSegment(barrier: BooleanArray, w: Int, h: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val steps = max(1, ceil(hypot(x1 - x0, y1 - y0) * 2f).toInt())
        var prevX = x0.roundToInt()
        var prevY = y0.roundToInt()
        fun mark(x: Int, y: Int) {
            if (x in 0 until w && y in 0 until h) barrier[y * w + x] = true
        }
        mark(prevX, prevY)
        for (i in 1..steps) {
            val t = i.toFloat() / steps
            val x = (x0 + (x1 - x0) * t).roundToInt()
            val y = (y0 + (y1 - y0) * t).roundToInt()
            // 4-connected thickening: if moving diagonally, also mark an orthogonal bridge pixel so 4-BFS never leaks.
            if (x != prevX && y != prevY) mark(x, prevY)
            mark(x, y)
            prevX = x; prevY = y
        }
    }

    /** Marches a 4-connected barrier ray from `(startX, startY)` along `(dirX, dirY)` until hitting the box edge or another barrier. */
    private fun extendBarrierRay(barrier: BooleanArray, w: Int, h: Int, startX: Float, startY: Float, dirX: Float, dirY: Float) {
        val len = hypot(dirX, dirY)
        if (len < 1e-4f) return
        val ux = dirX / len
        val uy = dirY / len
        val maxSteps = (w + h) * 2
        var prevX = startX.roundToInt()
        var prevY = startY.roundToInt()
        var leftStart = false
        for (step in 1..maxSteps) {
            val fx = startX + ux * (step * 0.5f)
            val fy = startY + uy * (step * 0.5f)
            val x = fx.roundToInt()
            val y = fy.roundToInt()
            if (x == prevX && y == prevY) continue
            if (x !in 0 until w || y !in 0 until h) break
            // Stop cleanly if this ray meets another curve's barrier (e.g. T-junction), after stepping away from our own endpoint.
            if (leftStart && barrier[y * w + x]) break
            if (step > 4) leftStart = true
            if (x != prevX && y != prevY && x in 0 until w && prevY in 0 until h) {
                barrier[prevY * w + x] = true
            }
            barrier[y * w + x] = true
            prevX = x; prevY = y
        }
    }

    private fun downsampleRgba(src: ByteArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int, checkpoint: () -> Unit): ByteArray {
        val out = ByteArray(dstW * dstH * 4)
        for (y in 0 until dstH) {
            if (y % 64 == 0) checkpoint()
            val sy = min(srcH - 1, (y * srcH.toLong() / dstH).toInt())
            val dstRow = y * dstW
            val srcRow = sy * srcW
            for (x in 0 until dstW) {
                val sx = min(srcW - 1, (x * srcW.toLong() / dstW).toInt())
                val sp = (srcRow + sx) * 4
                val dp = (dstRow + x) * 4
                out[dp] = src[sp]; out[dp + 1] = src[sp + 1]; out[dp + 2] = src[sp + 2]; out[dp + 3] = src[sp + 3]
            }
        }
        return out
    }

    internal fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (abs(edge1 - edge0) < 1e-5f) return if (x >= edge1) 1f else 0f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
