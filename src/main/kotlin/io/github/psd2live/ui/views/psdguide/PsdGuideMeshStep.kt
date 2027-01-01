/**
 * Mesh step workspace entrypoints and geometry helpers: layer wireframe extraction, hit testing,
 * split-pane preview container, and searchable layer list sidebar.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.WorkspacePartitionEdits
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.application.renderVisibleLayers
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.toImageBitmapFast
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem
import kotlin.math.abs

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
    if (abs((x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0)) < 1e-8f) return false
    val c0 = (x1 - x0) * (py - y0) - (y1 - y0) * (px - x0)
    val c1 = (x2 - x1) * (py - y1) - (y2 - y1) * (px - x1)
    val c2 = (x0 - x2) * (py - y2) - (y0 - y2) * (px - x2)
    val hasNeg = (c0 < -1e-4f) || (c1 < -1e-4f) || (c2 < -1e-4f)
    val hasPos = (c0 > 1e-4f) || (c1 > 1e-4f) || (c2 > 1e-4f)
    return !(hasNeg && hasPos)
}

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

/**
 * Layers under screen [position], front-most first (matching [RigCanvasSupport.hitLayers]).
 * Prefers layers whose actual visible artwork pixels (`alpha >= 8`) are under the cursor,
 * falling back to mesh-triangle containment for outer-margin edges.
 */
internal fun hitTestMeshLayers(
    position: Offset,
    viewport: GuideViewport?,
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

internal fun hitTestMeshLayer(
    position: Offset,
    viewport: GuideViewport?,
    layers: List<MeshGuideLayerGeometry>,
): MeshGuideLayerGeometry? = hitTestMeshLayers(position, viewport, layers).firstOrNull()

/**
 * Left + Center workspace for the Mesh step:
 * - Left module: searchable layer list with real rendered layer thumbnails and hover-to-highlight sync.
 * - Center module: interactive full-canvas wireframe preview with click-to-focus, hover highlight, and pan/zoom.
 */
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
                GuideLayerThumbnail(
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
                                GuideLayerThumbnail(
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
