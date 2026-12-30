package io.github.psd2live.ui.views

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.WorkspacePartitionEdits
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.application.renderVisibleLayers
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.MeshCoverage
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.MeshTrace
import io.github.psd2live.document.MeshUnits
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.MeshOtherLayersMode
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.rgbaImageBitmap
import io.github.psd2live.ui.utils.toImageBitmapFast
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarDivider
import io.github.psd2live.ui.views.texture.FloatingBar
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.canvasChrome
import io.github.psd2live.ui.views.texture.glideItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Cursor
import java.util.Locale
import kotlin.math.roundToInt

/** Precomputed source-canvas wireframe geometry split by vertex/edge semantic role for one layer. */
internal class MeshGuideLayerGeometry(
    val layerId: String,
    val name: String,
    val groupPath: String,
    val bounds: Bounds,
    val renderOrder: Int,
    val vertexCount: Int,
    val boundaryVertexCount: Int,
    val interiorVertexCount: Int,
    val triangleCount: Int,
    val overridden: Boolean,
    val visible: Boolean,
    val canvasCoords: FloatArray,
    val triangleIndices: IntArray,
    val raster: LayerRaster,
    val rasterLeft: Float,
    val rasterTop: Float,
    val rasterWidth: Float,
    val rasterHeight: Float,
    val boundaryVertices: FloatArray,
    val structureVertices: FloatArray,
    val fillVertices: FloatArray,
    val boundaryEdges: FloatArray,
    val edgeBandEdges: FloatArray = FloatArray(0),
    val structureEdges: FloatArray,
    val fillEdges: FloatArray,
) {
    /** True when the layer's actual source texture pixel at `(canvasX, canvasY)` is visibly non-transparent. */
    fun isOpaqueAt(canvasX: Float, canvasY: Float, alphaThreshold: Int = 8): Boolean {
        if (raster.width <= 0 || raster.height <= 0 || rasterWidth <= 0f || rasterHeight <= 0f) return false
        val u = (canvasX - rasterLeft) / rasterWidth
        val v = (canvasY - rasterTop) / rasterHeight
        if (u < 0f || u >= 1f || v < 0f || v >= 1f) return false
        val px = (u * raster.width).toInt().coerceIn(0, raster.width - 1)
        val py = (v * raster.height).toInt().coerceIn(0, raster.height - 1)
        val offset = (py * raster.width + px) * 4 + 3
        if (offset !in raster.rgba.indices) return false
        return (raster.rgba[offset].toInt() and 0xff) >= alphaThreshold
    }

    /** True when `(canvasX, canvasY)` lies inside any triangle of this layer's mesh (matching [RigCanvasSupport]). */
    fun containsMeshPoint(canvasX: Float, canvasY: Float): Boolean {
        var offset = 0
        while (offset + 2 < triangleIndices.size) {
            val a = triangleIndices[offset]
            val b = triangleIndices[offset + 1]
            val c = triangleIndices[offset + 2]
            if (a * 2 + 1 < canvasCoords.size && b * 2 + 1 < canvasCoords.size && c * 2 + 1 < canvasCoords.size) {
                val x0 = canvasCoords[a * 2]; val y0 = canvasCoords[a * 2 + 1]
                val x1 = canvasCoords[b * 2]; val y1 = canvasCoords[b * 2 + 1]
                val x2 = canvasCoords[c * 2]; val y2 = canvasCoords[c * 2 + 1]
                if (pointInTriangle2D(canvasX, canvasY, x0, y0, x1, y1, x2, y2)) return true
            }
            offset += 3
        }
        return false
    }
}

private fun pointInTriangle2D(
    px: Float, py: Float,
    x0: Float, y0: Float,
    x1: Float, y1: Float,
    x2: Float, y2: Float,
): Boolean {
    if (kotlin.math.abs((x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0)) < 1e-8f) return false
    val c0 = (x1 - x0) * (py - y0) - (y1 - y0) * (px - x0)
    val c1 = (x2 - x1) * (py - y1) - (y2 - y1) * (px - x1)
    val c2 = (x0 - x2) * (py - y2) - (y0 - y2) * (px - x2)
    val hasNeg = (c0 < -1e-4f) || (c1 < -1e-4f) || (c2 < -1e-4f)
    val hasPos = (c0 > 1e-4f) || (c1 > 1e-4f) || (c2 > 1e-4f)
    return !(hasNeg && hasPos)
}

internal data class MeshGuideViewport(
    val canvasSize: IntSize,
    val centerX: Float,
    val centerY: Float,
    val scale: Float,
) {
    fun toCanvas(x: Float, y: Float): Offset = Offset(
        canvasSize.width * 0.5f + (x - centerX) * scale,
        canvasSize.height * 0.5f + (y - centerY) * scale,
    )

    fun toImage(pos: Offset): Offset = Offset(
        centerX + (pos.x - canvasSize.width * 0.5f) / scale,
        centerY + (pos.y - canvasSize.height * 0.5f) / scale,
    )

    fun toCanvasRect(bounds: Bounds): Rect {
        val topLeft = toCanvas(bounds.left, bounds.top)
        return Rect(topLeft, Size(bounds.width * scale, bounds.height * scale))
    }
}

private data class MeshGuideCameraTarget(
    val centerX: Float,
    val centerY: Float,
    val zoom: Float,
)

internal fun buildMeshGuideLayers(candidate: WorkspacePsdGuide.Candidate): List<MeshGuideLayerGeometry> {
    val model = candidate.model
    val visibleIds = candidate.document.renderVisibleLayers(model)
    val overrides = candidate.document.meshOverrides
    // Visual render order matches PreviewRenderer.composite(source): later index in source.layers paints on top.
    val renderOrderById = HashMap<String, Int>(model.analysis.source.layers.size * 2)
    model.analysis.source.layers.forEachIndexed { idx, srcLayer ->
        renderOrderById[srcLayer.id.raw] = idx
    }
    return model.analysis.layers.mapIndexedNotNull { fallbackOrder, layer ->
        val id = layer.source.id.raw
        val (authored, drawable) = WorkspacePartitionEdits.authoredDrawable(model, id) ?: return@mapIndexedNotNull null
        val mesh = drawable.mesh ?: return@mapIndexedNotNull null
        val vertexCount = mesh.vertexCount
        if (vertexCount <= 0) return@mapIndexedNotNull null
        val canvasCoords = Cmo3ModelImport.textureCanvas(model, drawable, authored)
        if (canvasCoords.size < vertexCount * 2) return@mapIndexedNotNull null
        val texture = layer.source.textureLayer
        val space = LayerSpace.of(texture)

        val edgeCounts = HashMap<Long, Int>(mesh.indices.size)
        fun addEdge(u: Int, v: Int) {
            val lo = minOf(u, v).toLong()
            val hi = maxOf(u, v).toLong()
            val key = (lo shl 32) or (hi and 0xffffffffL)
            edgeCounts[key] = (edgeCounts[key] ?: 0) + 1
        }
        val indices = mesh.indices
        var triCount = 0
        var t = 0
        while (t + 2 < indices.size) {
            val a = indices[t]
            val b = indices[t + 1]
            val c = indices[t + 2]
            if (a in 0 until vertexCount && b in 0 until vertexCount && c in 0 until vertexCount) {
                addEdge(a, b)
                addEdge(b, c)
                addEdge(c, a)
                triCount++
            }
            t += 3
        }

        val isBoundaryVertex = BooleanArray(vertexCount)
        edgeCounts.forEach { (key, count) ->
            if (count == 1) {
                isBoundaryVertex[(key ushr 32).toInt()] = true
                isBoundaryVertex[(key and 0xffffffffL).toInt()] = true
            }
        }

        val rawStructure = model.rig.structureEdgesByDrawableId[drawable.id.raw]
            ?: model.authored.rig.structureEdgesByDrawableId[drawable.id.raw]
            ?: IntArray(0)
        val structureEdgeKeys = HashSet<Long>(rawStructure.size)
        val isStructureVertex = BooleanArray(vertexCount)
        var si = 0
        while (si + 1 < rawStructure.size) {
            val u = rawStructure[si]
            val v = rawStructure[si + 1]
            if (u in 0 until vertexCount && v in 0 until vertexCount) {
                val lo = minOf(u, v).toLong()
                val hi = maxOf(u, v).toLong()
                structureEdgeKeys += (lo shl 32) or (hi and 0xffffffffL)
                isStructureVertex[u] = true
                isStructureVertex[v] = true
            }
            si += 2
        }

        val rawEdgeBand = model.rig.edgeBandEdgesByDrawableId[drawable.id.raw]
            ?: model.authored.rig.edgeBandEdgesByDrawableId[drawable.id.raw]
            ?: IntArray(0)
        val edgeBandEdgeKeys = HashSet<Long>(rawEdgeBand.size)
        var ei = 0
        while (ei + 1 < rawEdgeBand.size) {
            val u = rawEdgeBand[ei]
            val v = rawEdgeBand[ei + 1]
            if (u in 0 until vertexCount && v in 0 until vertexCount) {
                val lo = minOf(u, v).toLong()
                val hi = maxOf(u, v).toLong()
                edgeBandEdgeKeys += (lo shl 32) or (hi and 0xffffffffL)
                // All multi-layer edge-band rows (outer, middle, inner) belong to the highlighted boundary band.
                isBoundaryVertex[u] = true
                isBoundaryVertex[v] = true
            }
            ei += 2
        }

        val boundary = ArrayList<Float>()
        val edgeBand = ArrayList<Float>()
        val structure = ArrayList<Float>()
        val fill = ArrayList<Float>()
        edgeCounts.forEach { (key, count) ->
            val u = (key ushr 32).toInt()
            val v = (key and 0xffffffffL).toInt()
            val dst = when {
                count == 1 -> boundary
                key in edgeBandEdgeKeys -> edgeBand
                key in structureEdgeKeys -> structure
                else -> fill
            }
            dst.add(canvasCoords[u * 2])
            dst.add(canvasCoords[u * 2 + 1])
            dst.add(canvasCoords[v * 2])
            dst.add(canvasCoords[v * 2 + 1])
        }

        val bndVerts = ArrayList<Float>()
        val structVerts = ArrayList<Float>()
        val fillVerts = ArrayList<Float>()
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until vertexCount) {
            val x = canvasCoords[i * 2]
            val y = canvasCoords[i * 2 + 1]
            when {
                isBoundaryVertex[i] -> { bndVerts.add(x); bndVerts.add(y) }
                isStructureVertex[i] -> { structVerts.add(x); structVerts.add(y) }
                else -> { fillVerts.add(x); fillVerts.add(y) }
            }
            if (x < minX) minX = x
            if (y < minY) minY = y
            if (x > maxX) maxX = x
            if (y > maxY) maxY = y
        }
        val bounds = if (minX.isFinite() && minY.isFinite() && maxX >= minX && maxY >= minY) {
            Bounds(minX, minY, maxX, maxY)
        } else {
            layer.bounds
        }

        MeshGuideLayerGeometry(
            layerId = id,
            name = layer.source.name,
            groupPath = layer.source.groupPath,
            bounds = bounds,
            renderOrder = renderOrderById[id] ?: fallbackOrder,
            vertexCount = vertexCount,
            boundaryVertexCount = bndVerts.size / 2,
            interiorVertexCount = (structVerts.size + fillVerts.size) / 2,
            triangleCount = triCount,
            overridden = id in overrides,
            visible = id in visibleIds,
            canvasCoords = canvasCoords,
            triangleIndices = indices,
            raster = texture.raster,
            rasterLeft = space.left,
            rasterTop = space.top,
            rasterWidth = space.width,
            rasterHeight = space.height,
            boundaryVertices = bndVerts.toFloatArray(),
            structureVertices = structVerts.toFloatArray(),
            fillVertices = fillVerts.toFloatArray(),
            boundaryEdges = boundary.toFloatArray(),
            edgeBandEdges = edgeBand.toFloatArray(),
            structureEdges = structure.toFloatArray(),
            fillEdges = fill.toFloatArray(),
        )
    }
}

private fun computeMeshBaseScale(
    canvasSize: IntSize,
    characterBounds: Bounds,
    imageWidth: Int,
    imageHeight: Int,
    insetPx: Float,
): Float {
    if (canvasSize.width <= 0 || canvasSize.height <= 0 || imageWidth <= 0 || imageHeight <= 0) return 1f
    val w = characterBounds.width.coerceAtLeast(1f)
    val h = characterBounds.height.coerceAtLeast(1f)
    val availW = (canvasSize.width - 2f * insetPx).coerceAtLeast(1f)
    val availH = (canvasSize.height - 2f * insetPx).coerceAtLeast(1f)
    return minOf(availW / w, availH / h)
}

private fun computeMeshFocusTarget(
    canvasSize: IntSize,
    baseScale: Float,
    bounds: Bounds,
    insetPx: Float,
): MeshGuideCameraTarget {
    val cx = (bounds.left + bounds.right) * 0.5f
    val cy = (bounds.top + bounds.bottom) * 0.5f
    if (canvasSize.width <= 0 || canvasSize.height <= 0 || baseScale <= 0f) {
        return MeshGuideCameraTarget(cx, cy, 1f)
    }
    val margin = maxOf(bounds.width, bounds.height, 44f) * 0.42f
    val framedW = (bounds.width + 2f * margin).coerceAtLeast(1f)
    val framedH = (bounds.height + 2f * margin).coerceAtLeast(1f)
    val availW = (canvasSize.width - 2f * insetPx).coerceAtLeast(1f)
    val availH = (canvasSize.height - 2f * insetPx).coerceAtLeast(1f)
    val targetScale = minOf(availW / framedW, availH / framedH)
    val targetZoom = (targetScale / baseScale).coerceIn(1f, 20f)
    return MeshGuideCameraTarget(cx, cy, targetZoom)
}

/**
 * Layers under screen [position], front-most first (matching [RigCanvasSupport.hitLayers]).
 * Prefers layers whose actual visible artwork pixels (`alpha >= 8`) are under the cursor,
 * falling back to mesh-triangle containment for outer-margin edges.
 */
internal fun hitTestMeshLayers(
    position: Offset,
    viewport: MeshGuideViewport?,
    layers: List<MeshGuideLayerGeometry>,
): List<MeshGuideLayerGeometry> {
    viewport ?: return emptyList()
    val img = viewport.toImage(position)
    val opaqueHits = ArrayList<MeshGuideLayerGeometry>()
    val meshHits = ArrayList<MeshGuideLayerGeometry>()
    for (layer in layers) {
        if (!layer.visible) continue
        val b = layer.bounds
        if (img.x < b.left || img.x > b.right || img.y < b.top || img.y > b.bottom) continue
        when {
            layer.isOpaqueAt(img.x, img.y) -> opaqueHits += layer
            layer.containsMeshPoint(img.x, img.y) -> meshHits += layer
        }
    }
    val chosen = if (opaqueHits.isNotEmpty()) opaqueHits else meshHits
    chosen.sortByDescending { it.renderOrder }
    return chosen
}

private fun hitTestMeshLayer(
    position: Offset,
    viewport: MeshGuideViewport?,
    layers: List<MeshGuideLayerGeometry>,
): MeshGuideLayerGeometry? = hitTestMeshLayers(position, viewport, layers).firstOrNull()

private fun projectSegments(edges: FloatArray, viewport: MeshGuideViewport): List<Offset> {
    if (edges.size < 4) return emptyList()
    val out = ArrayList<Offset>(edges.size / 2)
    var i = 0
    while (i + 3 < edges.size) {
        out.add(viewport.toCanvas(edges[i], edges[i + 1]))
        out.add(viewport.toCanvas(edges[i + 2], edges[i + 3]))
        i += 4
    }
    return out
}

private fun DrawScope.drawMeshVertexPoints(
    vertices: FloatArray,
    viewport: MeshGuideViewport,
    tone: Color,
    radius: Float,
    alpha: Float = 1f,
    withHalo: Boolean = true,
) {
    if (vertices.size < 2) return
    val count = vertices.size / 2
    val pts = ArrayList<Offset>(count)
    var i = 0
    while (i + 1 < vertices.size) {
        pts.add(viewport.toCanvas(vertices[i], vertices[i + 1]))
        i += 2
    }
    if (withHalo) {
        drawPoints(pts, PointMode.Points, MeshLook.Halo.copy(alpha = MeshLook.Halo.alpha * alpha), strokeWidth = (radius + MeshLook.HALO_RIM) * 2f, cap = StrokeCap.Round)
    }
    drawPoints(pts, PointMode.Points, tone.copy(alpha = tone.alpha * alpha), strokeWidth = radius * 2f, cap = StrokeCap.Round)
}

private fun DrawScope.drawMutedWires(segments: List<Offset>, tone: Color, width: Float, alpha: Float) {
    if (segments.isEmpty()) return
    drawPoints(segments, PointMode.Lines, tone.copy(alpha = tone.alpha * alpha), width)
}

/**
 * Left + Center workspace for the Mesh step:
 * - Left module: searchable layer list with real rendered layer thumbnails and hover-to-highlight sync.
 * - Center module: interactive full-canvas wireframe preview with click-to-focus, hover highlight, and pan/zoom.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun MeshGuidePreview(
    state: PsdGuideState,
    source: WorkspacePsdGuide.Candidate,
    keymap: Keymap,
) {
    val analysis = source.model.analysis
    val image = remember(analysis.preview) { analysis.preview.toImageBitmapFast() }
    val layers = remember(source) { buildMeshGuideLayers(source) }
    val density = LocalDensity.current

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val dividerWidth = Spacing.Gap
        val minList = if (maxWidth < 520.dp) 136.dp else 176.dp
        val maxList = minOf(300.dp, (maxWidth - dividerWidth - 220.dp).coerceAtLeast(minList))
        var listWidth by remember { mutableStateOf(216.dp) }
        val clampedListWidth = listWidth.coerceIn(minList, maxList)

        Row(Modifier.fillMaxSize()) {
            MeshGuideLayerListPanel(
                state = state,
                source = source,
                layers = layers,
                previewBitmap = image,
                compact = clampedListWidth < 195.dp,
                modifier = Modifier.width(clampedListWidth).fillMaxHeight(),
            )
            Box(
                Modifier
                    .panelDivider(horizontal = true) { deltaPx ->
                        val deltaDp = with(density) { deltaPx.toDp() }
                        listWidth = (clampedListWidth + deltaDp).coerceIn(minList, maxList)
                    }
                    .width(dividerWidth)
                    .fillMaxHeight(),
            )
            MeshGuideCanvas(
                state = state,
                source = source,
                image = image,
                layers = layers,
                keymap = keymap,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun MeshLayerThumbnailIcon(
    raster: LayerRaster?,
    fallbackBitmap: ImageBitmap? = null,
    selected: Boolean,
    hovered: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val rendered by produceState(
        initialValue = raster?.let { MaterialThumbnails.cached(it, 64) } ?: fallbackBitmap,
        key1 = raster,
        key2 = fallbackBitmap,
    ) {
        value = when {
            raster != null && raster.width > 0 && raster.height > 0 ->
                MaterialThumbnails.cached(raster, 64) ?: withContext(Dispatchers.Default) {
                    MaterialThumbnails.make(raster, 64)
                }
            else -> fallbackBitmap
        }
    }
    val shape = RoundedCornerShape(Corners.Control)
    val borderColor = when {
        selected -> colors.selectionText.copy(alpha = 0.78f)
        hovered -> colors.accent.copy(alpha = 0.90f)
        else -> colors.border.copy(alpha = 0.65f)
    }
    val borderWidth = if (selected || hovered) 1.dp else 0.5.dp
    Box(
        modifier = modifier
            .size(24.dp)
            .clip(shape)
            .border(borderWidth, borderColor, shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawGuideChecker(
                light = colors.checkerLight,
                dark = colors.checkerDark,
                cell = 4.dp.toPx(),
            )
        }
        rendered?.let { bmp ->
            Image(
                bitmap = bmp,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(1.5.dp),
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun MeshGuideLayerListPanel(
    state: PsdGuideState,
    source: WorkspacePsdGuide.Candidate,
    layers: List<MeshGuideLayerGeometry>,
    previewBitmap: ImageBitmap,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    var query by remember(source.model.analysis.source) { mutableStateOf("") }
    val trimmed = query.trim()
    val filtered = remember(layers, trimmed) {
        if (trimmed.isEmpty()) layers
        else layers.filter {
            it.name.contains(trimmed, ignoreCase = true) ||
                it.groupPath.contains(trimmed, ignoreCase = true)
        }
    }
    val totalVertices = remember(layers) { layers.sumOf { it.vertexCount } }
    val listState = rememberLazyListState()

    LaunchedEffect(state.meshFocus, filtered) {
        val focusId = state.meshFocus ?: return@LaunchedEffect
        val index = filtered.indexOfFirst { it.layerId == focusId }
        if (index >= 0) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val start = listState.layoutInfo.viewportStartOffset
            val end = listState.layoutInfo.viewportEndOffset
            val alreadyVisible = visible.any { it.index == index && it.offset >= start && it.offset + it.size <= end }
            if (!alreadyVisible) listState.scrollToItem(index)
        }
    }

    val panelShape = RoundedCornerShape(Corners.Control)
    val rowShape = RoundedCornerShape(Corners.Control)
    val globalSelected = state.meshFocus == null
    var listOwnsHover by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .clip(panelShape)
            .background(colors.panelBackground, panelShape)
            .border(0.5.dp, colors.divider, panelShape)
            .onPointerEvent(PointerEventType.Exit) {
                if (listOwnsHover) {
                    listOwnsHover = false
                    state.meshHoveredLayerId = null
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .background(colors.panelElevated)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = tr("psdGuide.mesh.scope.layer"),
                style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${layers.size}",
                style = typography.monoSmall,
                color = colors.textMuted,
            )
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(colors.divider))

        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (layers.size > 6 || query.isNotBlank()) {
                CompactTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = tr("psdGuide.mesh.searchLayers"),
                    enabled = !state.saving,
                    leadingIcon = { IconSearch(Modifier.size(12.dp), tint = colors.textMuted) },
                    trailingIcon = if (query.isEmpty()) null else {
                        {
                            CompactIconButton(
                                onClick = { query = "" },
                                enabled = !state.saving,
                                tooltip = tr("parameters.clearSearch"),
                                size = 16.dp,
                            ) {
                                IconClose(Modifier.size(8.dp), tint = colors.textMuted)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    height = 22.dp,
                )
            }

            // Pinned Global row with full-character thumbnail for 1-click return to global mesh defaults.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(rowShape)
                    .background(if (globalSelected) colors.selection else colors.panelElevated, rowShape)
                    .border(
                        width = 0.5.dp,
                        color = if (globalSelected) colors.selection else colors.divider,
                        shape = rowShape,
                    )
                    .onPointerEvent(PointerEventType.Enter) {
                        if (listOwnsHover) {
                            listOwnsHover = false
                            state.meshHoveredLayerId = null
                        }
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { state.selectMeshLayer(null) },
                    )
                    .handCursor()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MeshLayerThumbnailIcon(
                    raster = null,
                    fallbackBitmap = previewBitmap,
                    selected = globalSelected,
                    hovered = false,
                )
                Text(
                    text = tr("psdGuide.mesh.scope.global"),
                    style = typography.caption.copy(
                        fontWeight = if (globalSelected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (globalSelected) colors.selectionText else colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${totalVertices}v",
                    style = typography.monoSmall,
                    color = if (globalSelected) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
                    maxLines = 1,
                )
            }

            Divider(color = colors.divider, thickness = 0.5.dp)

            Box(Modifier.weight(1f).fillMaxWidth()) {
                MenuGlide(Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 1.dp, bottom = 2.dp, end = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(filtered, key = { it.layerId }) { item ->
                            val selected = item.layerId == state.meshFocus
                            val hovered = item.layerId == state.meshHoveredLayerId
                            val bg = when {
                                selected -> colors.selection
                                hovered && !listOwnsHover -> colors.controlHover
                                else -> Color.Transparent
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(bg, rowShape)
                                    .glideItem(!selected)
                                    .onPointerEvent(PointerEventType.Enter) {
                                        listOwnsHover = true
                                        state.meshHoveredLayerId = item.layerId
                                    }
                                    .onPointerEvent(PointerEventType.Exit) {
                                        if (state.meshHoveredLayerId == item.layerId) {
                                            listOwnsHover = false
                                            state.meshHoveredLayerId = null
                                        }
                                    }
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = {
                                            state.selectMeshLayer(if (selected) null else item.layerId)
                                        },
                                    )
                                    .handCursor()
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                MeshLayerThumbnailIcon(
                                    raster = item.raster,
                                    selected = selected,
                                    hovered = hovered,
                                )
                                Text(
                                    text = item.name,
                                    style = typography.caption.copy(
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = when {
                                        selected -> colors.selectionText
                                        !item.visible -> colors.textMuted
                                        else -> colors.textPrimary
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (item.overridden && !compact) {
                                    GuideBadge(
                                        text = tr("mesh.settings.overridden"),
                                        color = if (selected) colors.selectionText else colors.accent,
                                        background = (if (selected) colors.selectionText else colors.accent).copy(alpha = 0.14f),
                                    )
                                }
                                Text(
                                    text = "${item.vertexCount}v",
                                    style = typography.monoSmall,
                                    color = when {
                                        selected -> colors.selectionText.copy(alpha = 0.85f)
                                        item.overridden && compact -> colors.accent
                                        else -> colors.textMuted
                                    },
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                if (listState.canScrollForward || listState.canScrollBackward) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(5.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun MeshGuideCanvas(
    state: PsdGuideState,
    source: WorkspacePsdGuide.Candidate,
    image: ImageBitmap,
    layers: List<MeshGuideLayerGeometry>,
    keymap: Keymap,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val insetPx = with(LocalDensity.current) { 14.dp.toPx() }
    val focusRequester = remember { FocusRequester() }
    val grabbingCursor = remember { PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)) }

    val analysis = source.model.analysis
    val characterBounds = analysis.anchors.character
    val defaultCenterX = (characterBounds.left + characterBounds.right) * 0.5f
    val defaultCenterY = (characterBounds.top + characterBounds.bottom) * 0.5f

    val focusedLayer = remember(layers, state.meshFocus) {
        state.meshFocus?.let { id -> layers.firstOrNull { it.layerId == id } }
    }
    val focusedLayerBitmap = remember(focusedLayer?.raster) {
        val r = focusedLayer?.raster ?: return@remember null
        if (r.width <= 0 || r.height <= 0) null else rgbaImageBitmap(r.width, r.height, r.rgba)
    }
    val hoveredLayerId = state.meshHoveredLayerId
    val hoveredLayer = remember(hoveredLayerId, layers) {
        hoveredLayerId?.let { id -> layers.firstOrNull { it.layerId == id } }
    }
    val hoveredLayerBitmap = remember(hoveredLayer?.raster, focusedLayer?.layerId) {
        val hl = hoveredLayer ?: return@remember null
        if (hl.layerId == focusedLayer?.layerId) return@remember null
        val r = hl.raster ?: return@remember null
        if (r.width <= 0 || r.height <= 0) null else rgbaImageBitmap(r.width, r.height, r.rgba)
    }
    val totalVertices = remember(layers) { layers.sumOf { it.vertexCount } }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var canvasOwnsHover by remember { mutableStateOf(false) }

    val camCenterX = remember(source.model.analysis.source) { Animatable(defaultCenterX) }
    val camCenterY = remember(source.model.analysis.source) { Animatable(defaultCenterY) }
    val camZoom = remember(source.model.analysis.source) { Animatable(1f) }
    var cameraAnimJob by remember { mutableStateOf<Job?>(null) }
    var initializedSize by remember(source.model.analysis.source) { mutableStateOf(false) }

    var spaceHeld by remember { mutableStateOf(false) }
    var isPanning by remember { mutableStateOf(false) }
    val pointerNav = remember {
        object {
            var panFrom: Offset? = null
            var panButton: PointerButton? = null
            var zoomDragAnchor: Offset? = null
            var zoomDragLastY: Float = 0f
            var primaryDownAt: Offset? = null
            var primaryDragged: Boolean = false
        }
    }

    val baseScale = remember(canvasSize, characterBounds, image.width, image.height, insetPx) {
        computeMeshBaseScale(canvasSize, characterBounds, image.width, image.height, insetPx)
    }
    val currentBaseScale by rememberUpdatedState(baseScale)
    val currentFocusedLayer by rememberUpdatedState(focusedLayer)
    val currentDefaultCenter by rememberUpdatedState(Offset(defaultCenterX, defaultCenterY))
    val currentInsetPx by rememberUpdatedState(insetPx)
    val currentDensity by rememberUpdatedState(density)

    fun currentViewport(): MeshGuideViewport? {
        val sz = canvasSize
        if (sz.width <= 0 || sz.height <= 0) return null
        return MeshGuideViewport(
            canvasSize = sz,
            centerX = camCenterX.value,
            centerY = camCenterY.value,
            scale = (currentBaseScale * camZoom.value).coerceAtLeast(1e-4f),
        )
    }

    fun cancelCameraAnimation() {
        cameraAnimJob?.cancel()
        cameraAnimJob = null
    }

    fun animateCameraTo(target: MeshGuideCameraTarget, snap: Boolean = false) {
        cancelCameraAnimation()
        cameraAnimJob = scope.launch {
            if (snap) {
                camCenterX.snapTo(target.centerX)
                camCenterY.snapTo(target.centerY)
                camZoom.snapTo(target.zoom)
            } else {
                val spec = tween<Float>(Motion.Fold, easing = FastOutSlowInEasing)
                coroutineScope {
                    launch { camCenterX.animateTo(target.centerX, spec) }
                    launch { camCenterY.animateTo(target.centerY, spec) }
                    launch { camZoom.animateTo(target.zoom, spec) }
                }
            }
        }
    }

    fun frameCurrentView() {
        val focused = currentFocusedLayer
        if (focused != null) {
            animateCameraTo(computeMeshFocusTarget(canvasSize, currentBaseScale, focused.bounds, currentInsetPx))
        } else {
            animateCameraTo(MeshGuideCameraTarget(currentDefaultCenter.x, currentDefaultCenter.y, 1f))
        }
    }

    fun zoomAbout(anchorScreen: Offset, wheelDelta: Float) {
        val vp = currentViewport() ?: return
        cancelCameraAnimation()
        val oldZoom = camZoom.value.toDouble()
        val nextZoom = CanvasNavigation.wheelZoom(oldZoom, wheelDelta).toFloat()
        if (nextZoom == camZoom.value) return
        val anchorImage = vp.toImage(anchorScreen)
        val nextScale = (currentBaseScale * nextZoom).coerceAtLeast(1e-4f)
        val nextCenterX = anchorImage.x - (anchorScreen.x - vp.canvasSize.width * 0.5f) / nextScale
        val nextCenterY = anchorImage.y - (anchorScreen.y - vp.canvasSize.height * 0.5f) / nextScale
        scope.launch {
            camZoom.snapTo(nextZoom)
            camCenterX.snapTo(nextCenterX)
            camCenterY.snapTo(nextCenterY)
        }
    }

    fun panBy(deltaScreen: Offset) {
        val vp = currentViewport() ?: return
        cancelCameraAnimation()
        val nextCenterX = camCenterX.value - deltaScreen.x / vp.scale
        val nextCenterY = camCenterY.value - deltaScreen.y / vp.scale
        scope.launch {
            camCenterX.snapTo(nextCenterX)
            camCenterY.snapTo(nextCenterY)
        }
    }

    fun runNavCommand(action: ShortcutAction?): Boolean {
        val center = Offset(canvasSize.width * 0.5f, canvasSize.height * 0.5f)
        return when (action) {
            ShortcutAction.ZOOM_IN -> { zoomAbout(center, -1f); true }
            ShortcutAction.ZOOM_OUT -> { zoomAbout(center, 1f); true }
            ShortcutAction.CANCEL -> {
                if (state.meshFocus != null) {
                    state.selectMeshLayer(null)
                    true
                } else false
            }
            ShortcutAction.FRAME_VIEW -> { frameCurrentView(); true }
            ShortcutAction.RESET_CAMERA, ShortcutAction.ZOOM_RESET -> {
                if (state.meshFocus != null) {
                    state.selectMeshLayer(null)
                } else {
                    animateCameraTo(MeshGuideCameraTarget(defaultCenterX, defaultCenterY, 1f))
                }
                true
            }
            else -> false
        }
    }

    LaunchedEffect(focusedLayer?.layerId, canvasSize, baseScale) {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val firstLayout = !initializedSize
        initializedSize = true
        val focused = focusedLayer
        if (focused != null) {
            animateCameraTo(computeMeshFocusTarget(canvasSize, baseScale, focused.bounds, insetPx), snap = firstLayout)
        } else {
            animateCameraTo(MeshGuideCameraTarget(defaultCenterX, defaultCenterY, 1f), snap = firstLayout)
        }
    }

    val currentLayers by rememberUpdatedState(layers)
    val currentFocusedId by rememberUpdatedState(focusedLayer?.layerId)
    val currentKeymap by rememberUpdatedState(keymap)
    val currentSpace by rememberUpdatedState(spaceHeld)

    val statusLayer = hoveredLayer ?: focusedLayer
    val statusText = when {
        statusLayer != null -> tr(
            "psdGuide.mesh.status.layerDetail",
            statusLayer.name,
            statusLayer.boundaryVertexCount,
            statusLayer.interiorVertexCount,
            statusLayer.triangleCount,
        )
        else -> tr("psdGuide.mesh.status.clickHint", layers.size, totalVertices)
    }

    GuideCanvasFrame(modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .onKeyEvent { event ->
                    if (event.key == Key.Spacebar) {
                        spaceHeld = event.type == KeyEventType.KeyDown
                        return@onKeyEvent true
                    }
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    runNavCommand(currentKeymap.match(event, ShortcutScope.CANVAS))
                }
                .focusable()
                .onSizeChanged { canvasSize = it }
                .then(
                    if (isPanning || spaceHeld) Modifier.pointerHoverIcon(grabbingCursor)
                    else Modifier.handCursor(hoveredLayer != null),
                )
                .onPointerEvent(PointerEventType.Scroll) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    if (change.isConsumed) return@onPointerEvent
                    val notch = wheelBindingOf(change.scrollDelta, event.keyboardModifiers)
                    if (runNavCommand(currentKeymap.mouseCommand(notch, ShortcutScope.CANVAS))) {
                        change.consume()
                        return@onPointerEvent
                    }
                    val delta = if (change.scrollDelta.y != 0f) change.scrollDelta.y else change.scrollDelta.x
                    if (delta == 0f) return@onPointerEvent
                    zoomAbout(change.position, delta)
                    change.consume()
                }
                .onPointerEvent(PointerEventType.Press) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    if (change.isConsumed) return@onPointerEvent
                    focusRequester.requestFocus()
                    val pressed = buttonBindingOf(event.button, event.keyboardModifiers)
                    val gesture = currentKeymap.gesture(pressed)
                    if (CanvasNavigation.pans(gesture, event.button, currentSpace)) {
                        pointerNav.panFrom = change.position
                        pointerNav.panButton = event.button
                        isPanning = true
                        if (canvasOwnsHover) {
                            canvasOwnsHover = false
                            state.meshHoveredLayerId = null
                        }
                        change.consume()
                    } else if (gesture == ShortcutAction.ZOOM_DRAG) {
                        pointerNav.zoomDragAnchor = change.position
                        pointerNav.zoomDragLastY = change.position.y
                        pointerNav.panButton = event.button
                        isPanning = true
                        if (canvasOwnsHover) {
                            canvasOwnsHover = false
                            state.meshHoveredLayerId = null
                        }
                        change.consume()
                    } else if (runNavCommand(currentKeymap.mouseCommand(pressed, ShortcutScope.CANVAS))) {
                        change.consume()
                    } else if (event.button == PointerButton.Primary) {
                        pointerNav.primaryDownAt = change.position
                        pointerNav.primaryDragged = false
                        change.consume()
                    }
                }
                .onPointerEvent(PointerEventType.Move) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    val zoomAnchor = pointerNav.zoomDragAnchor
                    if (zoomAnchor != null) {
                        zoomAbout(zoomAnchor, (change.position.y - pointerNav.zoomDragLastY) / (24f * currentDensity))
                        pointerNav.zoomDragLastY = change.position.y
                        change.consume()
                        return@onPointerEvent
                    }
                    val from = pointerNav.panFrom
                    if (from != null) {
                        panBy(change.position - from)
                        pointerNav.panFrom = change.position
                        change.consume()
                        return@onPointerEvent
                    }
                    val down = pointerNav.primaryDownAt
                    if (down != null && (change.position - down).getDistance() > 4f * currentDensity) {
                        pointerNav.primaryDragged = true
                        pointerNav.panFrom = change.position
                        pointerNav.panButton = PointerButton.Primary
                        isPanning = true
                        panBy(change.position - down)
                        change.consume()
                        return@onPointerEvent
                    }
                    if (change.pressed) {
                        if (canvasOwnsHover) {
                            canvasOwnsHover = false
                            state.meshHoveredLayerId = null
                        }
                        return@onPointerEvent
                    }
                    val nextHover = hitTestMeshLayer(change.position, currentViewport(), currentLayers)?.layerId
                    canvasOwnsHover = nextHover != null
                    if (nextHover != state.meshHoveredLayerId) state.meshHoveredLayerId = nextHover
                }
                .onPointerEvent(PointerEventType.Release) { event ->
                    val change = event.changes.firstOrNull()
                    if (pointerNav.panButton != null && (event.button == null || event.button == pointerNav.panButton)) {
                        pointerNav.panFrom = null
                        pointerNav.zoomDragAnchor = null
                        pointerNav.panButton = null
                        pointerNav.primaryDownAt = null
                        pointerNav.primaryDragged = false
                        if (isPanning) isPanning = false
                        change?.consume()
                        return@onPointerEvent
                    }
                    val down = pointerNav.primaryDownAt
                    if (down != null && event.button == PointerButton.Primary) {
                        val dragged = pointerNav.primaryDragged
                        pointerNav.primaryDownAt = null
                        pointerNav.primaryDragged = false
                        if (!dragged && change != null) {
                            val stack = hitTestMeshLayers(change.position, currentViewport(), currentLayers)
                            if (stack.isNotEmpty()) {
                                val nextFocus = if (stack.size == 1 && currentFocusedId == stack[0].layerId) {
                                    null
                                } else {
                                    RigCanvasSupport.nextLayer(stack.map { it.layerId }, currentFocusedId)
                                }
                                state.selectMeshLayer(nextFocus)
                            } else if (currentFocusedId != null) {
                                state.selectMeshLayer(null)
                            }
                        }
                        change?.consume()
                    }
                }
                .onPointerEvent(PointerEventType.Exit) {
                    if (canvasOwnsHover) {
                        canvasOwnsHover = false
                        state.meshHoveredLayerId = null
                    }
                    if (pointerNav.panFrom == null && pointerNav.zoomDragAnchor == null) {
                        pointerNav.primaryDownAt = null
                        pointerNav.primaryDragged = false
                        isPanning = false
                    }
                },
        ) {
            drawGuideChecker(
                light = colors.checkerLight,
                dark = colors.checkerDark,
            )
            val vp = currentViewport() ?: return@Canvas
            val imgTopLeft = vp.toCanvas(0f, 0f)
            val imgW = (image.width * vp.scale).roundToInt().coerceAtLeast(1)
            val imgH = (image.height * vp.scale).roundToInt().coerceAtLeast(1)

            clipRect {
                val focused = focusedLayer
                val filterQuality = if (vp.scale >= 2f) FilterQuality.None else FilterQuality.Low
                if (focused == null) {
                    drawImage(
                        image = image,
                        dstOffset = IntOffset(imgTopLeft.x.roundToInt(), imgTopLeft.y.roundToInt()),
                        dstSize = IntSize(imgW, imgH),
                        filterQuality = filterQuality,
                    )
                } else {
                    when (state.meshOtherLayersMode) {
                        MeshOtherLayersMode.SHOW -> {
                            drawImage(
                                image = image,
                                dstOffset = IntOffset(imgTopLeft.x.roundToInt(), imgTopLeft.y.roundToInt()),
                                dstSize = IntSize(imgW, imgH),
                                filterQuality = filterQuality,
                            )
                        }
                        MeshOtherLayersMode.DIM -> {
                            drawImage(
                                image = image,
                                dstOffset = IntOffset(imgTopLeft.x.roundToInt(), imgTopLeft.y.roundToInt()),
                                dstSize = IntSize(imgW, imgH),
                                alpha = 0.22f,
                                filterQuality = filterQuality,
                            )
                            val bmp = focusedLayerBitmap
                            if (bmp != null) {
                                val layerTL = vp.toCanvas(focused.rasterLeft, focused.rasterTop)
                                val layerW = (focused.rasterWidth * vp.scale).roundToInt().coerceAtLeast(1)
                                val layerH = (focused.rasterHeight * vp.scale).roundToInt().coerceAtLeast(1)
                                drawImage(
                                    image = bmp,
                                    dstOffset = IntOffset(layerTL.x.roundToInt(), layerTL.y.roundToInt()),
                                    dstSize = IntSize(layerW, layerH),
                                    filterQuality = filterQuality,
                                )
                            }
                        }
                        MeshOtherLayersMode.HIDE -> {
                            val bmp = focusedLayerBitmap
                            if (bmp != null) {
                                val layerTL = vp.toCanvas(focused.rasterLeft, focused.rasterTop)
                                val layerW = (focused.rasterWidth * vp.scale).roundToInt().coerceAtLeast(1)
                                val layerH = (focused.rasterHeight * vp.scale).roundToInt().coerceAtLeast(1)
                                drawImage(
                                    image = bmp,
                                    dstOffset = IntOffset(layerTL.x.roundToInt(), layerTL.y.roundToInt()),
                                    dstSize = IntSize(layerW, layerH),
                                    filterQuality = filterQuality,
                                )
                            }
                        }
                    }
                }

                if (focused == null) {
                    if (state.meshShowAllWireframes) {
                        val drawOverviewVertices = state.meshShowVertices && totalVertices <= 5000
                        layers.forEach { layer ->
                            if (!layer.visible) return@forEach
                            val isHovered = layer.layerId == hoveredLayerId
                            drawMutedWires(projectSegments(layer.fillEdges, vp), MeshLook.FillEdge, width = 0.75f, alpha = if (isHovered) 0.45f else 0.16f)
                            drawMeshWires(
                                projectSegments(layer.edgeBandEdges, vp),
                                MeshLook.EdgeBandEdge,
                                width = if (isHovered) 1.5f else 0.95f,
                                alpha = if (isHovered) 0.92f else 0.46f,
                            )
                            drawMeshWires(
                                projectSegments(layer.boundaryEdges, vp),
                                if (isHovered) colors.accent else if (layer.overridden) colors.highlight else MeshLook.BoundaryEdge,
                                width = if (isHovered) 2.0f else 1.05f,
                                alpha = if (isHovered) 0.98f else 0.52f,
                            )
                            drawMeshWires(projectSegments(layer.structureEdges, vp), MeshLook.StructureEdge, width = if (isHovered) 1.9f else 1.25f, alpha = if (isHovered) 0.98f else 0.70f)
                            if (drawOverviewVertices || (isHovered && state.meshShowVertices && layer.vertexCount <= 4000)) {
                                drawMeshVertexPoints(layer.fillVertices, vp, MeshLook.FillVertex, radius = 1.4f, alpha = if (isHovered) 0.45f else 0.25f, withHalo = false)
                                drawMeshVertexPoints(layer.boundaryVertices, vp, MeshLook.BoundaryVertex, radius = if (isHovered) 2.4f else 1.6f)
                                drawMeshVertexPoints(layer.structureVertices, vp, MeshLook.StructureVertex, radius = if (isHovered) 2.8f else 2.0f)
                            }
                        }
                    } else if (hoveredLayer != null) {
                        // Selection-first overview: hovering on canvas or in the left layer list highlights the layer's full mesh backbone.
                        drawMutedWires(projectSegments(hoveredLayer.fillEdges, vp), MeshLook.FillEdge, width = 0.8f, alpha = 0.30f)
                        drawMeshWires(projectSegments(hoveredLayer.edgeBandEdges, vp), MeshLook.EdgeBandEdge, width = 1.4f, alpha = 0.88f)
                        drawMeshWires(projectSegments(hoveredLayer.boundaryEdges, vp), MeshLook.BoundaryEdge, width = 1.9f, alpha = 0.96f)
                        drawMeshWires(projectSegments(hoveredLayer.structureEdges, vp), MeshLook.StructureEdge, width = 1.75f, alpha = 0.94f)
                        if (state.meshShowVertices && hoveredLayer.vertexCount <= 4000) {
                            drawMeshVertexPoints(hoveredLayer.boundaryVertices, vp, MeshLook.BoundaryVertex, radius = 2.2f, alpha = 0.92f)
                            drawMeshVertexPoints(hoveredLayer.structureVertices, vp, MeshLook.StructureVertex, radius = 2.7f)
                        }
                    }
                } else {
                    if (state.meshShowAllWireframes && state.meshOtherLayersMode != MeshOtherLayersMode.HIDE) {
                        layers.forEach { other ->
                            if (!other.visible || other.layerId == focused.layerId) return@forEach
                            drawMeshWires(projectSegments(other.boundaryEdges, vp), MeshLook.Structure, width = 0.85f, alpha = 0.20f)
                        }
                    }
                    // Selected layer: muted ordinary fill lines/points, crisp multi-layer edge bands & outer contour, and bright green structure lines & vertices.
                    drawMutedWires(projectSegments(focused.fillEdges, vp), MeshLook.FillEdge, width = 0.85f, alpha = 0.34f)
                    drawMeshWires(projectSegments(focused.edgeBandEdges, vp), MeshLook.EdgeBandEdge, width = 1.35f, alpha = 0.85f)
                    drawMeshWires(projectSegments(focused.boundaryEdges, vp), MeshLook.BoundaryEdge, width = 1.60f, alpha = 0.92f)
                    drawMeshWires(projectSegments(focused.structureEdges, vp), MeshLook.StructureEdge, width = 1.95f, alpha = 0.98f)
                    if (state.meshShowVertices && focused.vertexCount <= 4000) {
                        drawMeshVertexPoints(focused.fillVertices, vp, MeshLook.FillVertex, radius = 1.6f, alpha = 0.40f, withHalo = false)
                        drawMeshVertexPoints(focused.boundaryVertices, vp, MeshLook.BoundaryVertex, radius = 2.3f, alpha = 0.92f)
                        drawMeshVertexPoints(focused.structureVertices, vp, MeshLook.StructureVertex, radius = 2.9f)
                    }
                    // Hovering another layer (from the left list or canvas) highlights it softly on top so switching targets is instant and clear.
                    if (hoveredLayer != null && hoveredLayer.layerId != focused.layerId) {
                        if (state.meshOtherLayersMode != MeshOtherLayersMode.SHOW) {
                            hoveredLayerBitmap?.let { hBmp ->
                                val hTL = vp.toCanvas(hoveredLayer.rasterLeft, hoveredLayer.rasterTop)
                                val hW = (hoveredLayer.rasterWidth * vp.scale).roundToInt().coerceAtLeast(1)
                                val hH = (hoveredLayer.rasterHeight * vp.scale).roundToInt().coerceAtLeast(1)
                                drawImage(
                                    image = hBmp,
                                    dstOffset = IntOffset(hTL.x.roundToInt(), hTL.y.roundToInt()),
                                    dstSize = IntSize(hW, hH),
                                    alpha = 0.65f,
                                    filterQuality = filterQuality,
                                )
                            }
                        }
                        drawMeshWires(projectSegments(hoveredLayer.edgeBandEdges, vp), MeshLook.EdgeBandEdge, width = 1.25f, alpha = 0.78f)
                        drawMeshWires(projectSegments(hoveredLayer.boundaryEdges, vp), colors.accent, width = 1.8f, alpha = 0.94f)
                        drawMeshWires(projectSegments(hoveredLayer.structureEdges, vp), MeshLook.StructureEdge, width = 1.5f, alpha = 0.82f)
                    }
                }
            }
        }

        FloatingBar(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(Spacing.Margin),
        ) {
            BarChip(
                label = tr("psdGuide.mesh.wireframes"),
                selected = state.meshShowAllWireframes,
                onClick = { state.meshShowAllWireframes = !state.meshShowAllWireframes },
            )
            BarChip(
                label = tr("psdGuide.mesh.vertices"),
                selected = state.meshShowVertices,
                onClick = { state.meshShowVertices = !state.meshShowVertices },
            )
            BarDivider()
            BarChip(
                label = tr("psdGuide.mesh.fitView"),
                selected = false,
                onClick = { frameCurrentView() },
            )
            if (focusedLayer != null) {
                BarDivider()
                BarChip(
                    label = tr("psdGuide.mesh.others.dim"),
                    selected = state.meshOtherLayersMode == MeshOtherLayersMode.DIM,
                    onClick = { state.meshOtherLayersMode = MeshOtherLayersMode.DIM },
                )
                BarChip(
                    label = tr("psdGuide.mesh.others.hide"),
                    selected = state.meshOtherLayersMode == MeshOtherLayersMode.HIDE,
                    onClick = { state.meshOtherLayersMode = MeshOtherLayersMode.HIDE },
                )
                BarChip(
                    label = tr("psdGuide.mesh.others.show"),
                    selected = state.meshOtherLayersMode == MeshOtherLayersMode.SHOW,
                    onClick = { state.meshOtherLayersMode = MeshOtherLayersMode.SHOW },
                )
                BarDivider()
                BarChip(
                    label = tr("psdGuide.mesh.allLayers"),
                    selected = false,
                    onClick = { state.selectMeshLayer(null) },
                )
            }
        }

        GuideStatusCapsule(
            text = statusText,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(Spacing.Margin)
                .canvasChrome(),
        )

        val showLegend = (focusedLayer != null || state.meshShowAllWireframes) &&
            canvasSize.width >= (260f * density).roundToInt()
        if (showLegend) {
            MeshRoleLegendCapsule(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(Spacing.Margin)
                    .canvasChrome(),
            )
        }
    }
}

@Composable
private fun MeshRoleLegendCapsule(modifier: Modifier = Modifier) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val shape = RoundedCornerShape(Corners.Control)
    Row(
        modifier = modifier
            .clip(shape)
            .background(colors.panelElevated.copy(alpha = 0.92f), shape)
            .border(1.dp, colors.border, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MeshRoleLegendItem(MeshLook.BoundaryVertex, tr("psdGuide.mesh.legend.boundary"), typography, colors.textPrimary)
        MeshRoleLegendItem(MeshLook.StructureVertex, tr("psdGuide.mesh.legend.structure"), typography, colors.textPrimary)
    }
}

@Composable
private fun MeshRoleLegendItem(
    swatch: Color,
    label: String,
    typography: io.github.psd2live.ui.theme.ToolTypography,
    textColor: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(swatch),
        )
        Text(
            text = label,
            style = typography.captionSmall,
            color = textColor,
            maxLines = 1,
        )
    }
}

/**
 * Right-hand parameter tuning module for the Mesh step:
 * dedicated exclusively to Global or Focused-layer mesh controls (layer selection lives in the left module).
 */
@Composable
internal fun MeshGuideControls(
    state: PsdGuideState,
    source: WorkspacePsdGuide.Candidate,
) {
    val guide = state.guide ?: return
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val layers = remember(source) { buildMeshGuideLayers(source) }
    val focusedLayer = remember(layers, state.meshFocus) {
        state.meshFocus?.let { id -> layers.firstOrNull { it.layerId == id } }
    }
    val enabled = !state.busy
    var showHints by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GuideNote(tr("psdGuide.step.mesh.desc"))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
        ) {
            if (focusedLayer != null) {
                MeshLayerThumbnailIcon(
                    raster = focusedLayer.raster,
                    selected = true,
                    hovered = false,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                text = focusedLayer?.name ?: tr("psdGuide.mesh.scope.global"),
                style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (focusedLayer != null) {
                CompactButton(
                    text = tr("psdGuide.mesh.scope.global"),
                    onClick = { state.selectMeshLayer(null) },
                    enabled = enabled,
                    height = 22.dp,
                )
            }
            MeshPanelInfoToggle(
                showHints = showHints,
                onToggle = { showHints = !showHints },
            )
            CompactButton(
                text = tr("psdGuide.mesh.resetAll"),
                onClick = state::resetAllMesh,
                enabled = enabled && state.hasCustomMeshSettings,
                height = 22.dp,
            )
        }

        if (focusedLayer == null) {
            GlobalMeshGuideEditor(
                state = state,
                guide = guide,
                source = source,
                layers = layers,
                showHints = showHints,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            SelectedLayerMeshGuideForm(
                state = state,
                guide = guide,
                source = source,
                layer = focusedLayer,
                showHints = showHints,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun GlobalMeshGuideEditor(
    state: PsdGuideState,
    guide: WorkspacePsdGuide,
    source: WorkspacePsdGuide.Candidate,
    layers: List<MeshGuideLayerGeometry>,
    showHints: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val applied = remember(source) { guide.globalMeshSettings(source) }
    var draft by remember(applied) { mutableStateOf(applied) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(draft, dragging, state.busy) {
        if (state.busy || draft == applied) return@LaunchedEffect
        delay(if (dragging) 200L else 80L)
        state.applyGlobalMesh(draft)
    }

    val scroll = rememberScrollState()
    val totalVertices = remember(layers) { layers.sumOf { it.vertexCount } }
    val totalTriangles = remember(layers) { layers.sumOf { it.triangleCount } }
    val artSource = source.model.analysis.source

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = tr("psdGuide.mesh.status.total", layers.size, totalVertices, totalTriangles),
                style = typography.captionSmall,
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.meshOverrideCount > 0) {
                GuideBadge(
                    text = tr("psdGuide.mesh.overrideCount", state.meshOverrideCount),
                    color = colors.highlight,
                    background = colors.highlight.copy(alpha = 0.14f),
                )
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MeshSettingsFields(
                    settings = draft.mesh,
                    onChange = { draft = draft.copy(mesh = it) },
                    enabled = !state.saving,
                    showHints = showHints,
                    onGestureStart = { dragging = true },
                    onGestureEnd = { dragging = false },
                    advancedExtra = {
                        MeshFormRow(label = tr("settings.alphaThreshold")) {
                            CompactNumberSpinner(
                                value = draft.alphaThreshold.toDouble(),
                                onValueChange = { draft = draft.copy(alphaThreshold = it.toInt().coerceIn(0, 255)) },
                                min = 0.0,
                                max = 255.0,
                                step = 1.0,
                                decimals = 0,
                                unit = tr("settings.unit.byte"),
                                enabled = !state.saving,
                                modifier = Modifier.weight(1f),
                                height = 22.dp,
                            )
                        }
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaThresholdHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        CompactCheckbox(
                            checked = draft.alphaCoverage,
                            onCheckedChange = { draft = draft.copy(alphaCoverage = it) },
                            label = tr("mesh.settings.alphaCoverage"),
                            enabled = !state.saving,
                        )
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaCoverageHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        Text(
                            tr("mesh.settings.unitsGroup"),
                            style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
                            color = colors.textMuted,
                        )
                        CompactCheckbox(
                            checked = draft.units == MeshUnits.DOCUMENT,
                            onCheckedChange = { draft = draft.copy(units = if (it) MeshUnits.DOCUMENT else MeshUnits.PIXELS) },
                            label = tr("mesh.settings.unitsDocument"),
                            enabled = !state.saving,
                        )
                        if (showHints || draft.units == MeshUnits.DOCUMENT) {
                            val scale = MeshResolution.unitScale(draft.units, artSource.widthPx, artSource.heightPx)
                            Text(
                                if (showHints) tr("mesh.settings.unitsHint", MeshResolution.REFERENCE_SIDE.toString())
                                else tr("mesh.settings.unitsScale", String.format(Locale.ROOT, "%.2f", scale)),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        CompactCheckbox(
                            checked = draft.trace == MeshTrace.TEXTURE,
                            onCheckedChange = { draft = draft.copy(trace = if (it) MeshTrace.TEXTURE else MeshTrace.CANVAS) },
                            label = tr("mesh.settings.traceTexture"),
                            enabled = !state.saving,
                        )
                        if (showHints) {
                            Text(
                                tr("mesh.settings.traceHint", MeshResolution.MAX_DETAIL.toInt().toString()),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                    },
                )
            }
            if (scroll.canScrollForward || scroll.canScrollBackward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
                )
            }
        }
    }
}

@Composable
private fun SelectedLayerMeshGuideForm(
    state: PsdGuideState,
    guide: WorkspacePsdGuide,
    source: WorkspacePsdGuide.Candidate,
    layer: MeshGuideLayerGeometry,
    showHints: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val layerId = layer.layerId
    val global = remember(source) { guide.globalMeshSettings(source) }
    val applied = remember(source, layerId) { guide.layerMeshSettings(source, layerId) }
    var draft by remember(layerId, applied) { mutableStateOf(applied) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(layerId, draft, dragging, state.busy) {
        if (state.busy || draft == applied) return@LaunchedEffect
        delay(if (dragging) 200L else 80L)
        state.applyLayerMesh(layerId, draft)
    }

    val scroll = rememberScrollState()
    val uncovered = remember(source, layerId) { MeshCoverage.uncovered(source.model, layerId) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = tr(
                    "psdGuide.mesh.status.layerDetail",
                    layer.name,
                    layer.boundaryVertexCount,
                    layer.interiorVertexCount,
                    layer.triangleCount,
                ),
                style = typography.caption.copy(fontSize = 9.sp),
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (layer.overridden) {
                CompactButton(
                    text = tr("psdGuide.mesh.resetLayer"),
                    onClick = { state.resetLayerMesh(layerId) },
                    enabled = !state.busy && !state.saving,
                    height = 20.dp,
                )
            }
        }
        if (uncovered != null && uncovered >= 0.005f) {
            Text(
                text = tr("mesh.settings.uncovered", String.format(Locale.ROOT, "%.0f", uncovered * 100f)),
                style = typography.caption.copy(fontSize = 9.sp),
                color = colors.warning,
            )
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MeshSettingsFields(
                    settings = draft,
                    onChange = { draft = it },
                    enabled = !state.saving,
                    showHints = showHints,
                    onGestureStart = { dragging = true },
                    onGestureEnd = { dragging = false },
                    advancedExtra = {
                        MeshFormRow(label = tr("settings.alphaThreshold")) {
                            CompactNumberSpinner(
                                value = (draft.alphaThreshold ?: global.alphaThreshold).toDouble(),
                                onValueChange = { draft = draft.copy(alphaThreshold = it.toInt().coerceIn(0, 255)) },
                                min = 0.0,
                                max = 255.0,
                                step = 1.0,
                                decimals = 0,
                                unit = tr("settings.unit.byte"),
                                enabled = !state.saving,
                                modifier = Modifier.weight(1f),
                                height = 22.dp,
                            )
                        }
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaThresholdHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        CompactCheckbox(
                            checked = draft.alphaCoverage ?: global.alphaCoverage,
                            onCheckedChange = { draft = draft.copy(alphaCoverage = it) },
                            label = tr("mesh.settings.alphaCoverage"),
                            enabled = !state.saving,
                        )
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaCoverageHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                    },
                )
            }
            if (scroll.canScrollForward || scroll.canScrollBackward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
                )
            }
        }
    }
}
