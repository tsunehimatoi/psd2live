/**
 * Interactive wireframe canvas for the Mesh step: pan/zoom camera, layer isolation rendering,
 * semantic edge/vertex overlays, floating toolbar, and role legend capsule.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.GuideOtherLayersMode
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.ToolTypography
import io.github.psd2live.ui.utils.rgbaImageBitmap
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarDivider
import io.github.psd2live.ui.views.texture.FloatingBar
import io.github.psd2live.ui.views.texture.canvasChrome
import kotlin.math.roundToInt

private val MeshFraming = GuideFraming(inset = 14.dp, margin = 0.42f, maxZoom = 20f)

private fun projectSegments(edges: FloatArray, viewport: GuideViewport): List<Offset> {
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
    viewport: GuideViewport,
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

@Composable
internal fun MeshGuideCanvas(
    state: PsdGuideState,
    source: WorkspacePsdGuide.Candidate,
    image: ImageBitmap,
    layers: List<MeshGuideLayerGeometry>,
    keymap: Keymap,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val density = LocalDensity.current.density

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
        val r = hl.raster
        if (r.width <= 0 || r.height <= 0) null else rgbaImageBitmap(r.width, r.height, r.rgba)
    }
    val totalVertices = remember(layers) { layers.sumOf { it.vertexCount } }

    var canvasOwnsHover by remember { mutableStateOf(false) }
    val camera = rememberGuideCamera(source.model.analysis.anchors.character, MeshFraming, focusedLayer?.bounds)
    val canvasFocus = remember { FocusRequester() }

    fun runNavCommand(action: ShortcutAction): Boolean = when (action) {
        ShortcutAction.CANCEL -> {
            if (state.meshFocus != null) {
                state.selectMeshLayer(null)
                true
            } else false
        }
        ShortcutAction.FRAME_VIEW -> { camera.frame(focusedLayer?.bounds); true }
        ShortcutAction.RESET_CAMERA -> {
            if (state.meshFocus != null) state.selectMeshLayer(null) else camera.frame(null)
            true
        }
        else -> false
    }

    LaunchedEffect(focusedLayer?.layerId) { camera.frame(focusedLayer?.bounds) }
    LaunchedEffect(focusedLayer?.bounds) { camera.follow(focusedLayer?.bounds) } // Another alpha threshold changes them.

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
                .guideCanvasInput(
                    camera = camera,
                    keymap = keymap,
                    overTarget = hoveredLayer != null,
                    onHover = { at ->
                        if (at != null) {
                            val nextHover = hitTestMeshLayer(at, camera.viewport, layers)?.layerId
                            canvasOwnsHover = nextHover != null
                            state.meshHoveredLayerId = nextHover
                        } else if (canvasOwnsHover) {
                            canvasOwnsHover = false
                            state.meshHoveredLayerId = null
                        }
                    },
                    onClick = { at ->
                        val stack = hitTestMeshLayers(at, camera.viewport, layers).map { it.layerId }
                        val focusedId = focusedLayer?.layerId
                        // A second click on the only layer there clears the focus.
                        state.selectMeshLayer(if (stack == listOf(focusedId)) null else RigCanvasSupport.nextLayer(stack, focusedId))
                    },
                    onCommand = { runNavCommand(it) },
                    focus = canvasFocus,
                ),
        ) {
            drawGuideChecker(
                light = colors.checkerLight,
                dark = colors.checkerDark,
            )
            val vp = camera.viewport ?: return@Canvas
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
                        GuideOtherLayersMode.SHOW -> {
                            drawImage(
                                image = image,
                                dstOffset = IntOffset(imgTopLeft.x.roundToInt(), imgTopLeft.y.roundToInt()),
                                dstSize = IntSize(imgW, imgH),
                                filterQuality = filterQuality,
                            )
                        }
                        GuideOtherLayersMode.DIM -> {
                            drawImage(
                                image = image,
                                dstOffset = IntOffset(imgTopLeft.x.roundToInt(), imgTopLeft.y.roundToInt()),
                                dstSize = IntSize(imgW, imgH),
                                alpha = GUIDE_DIMMED_ALPHA,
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
                        GuideOtherLayersMode.HIDE -> {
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
                    if (state.meshShowAllWireframes && state.meshOtherLayersMode != GuideOtherLayersMode.HIDE) {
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
                        if (state.meshOtherLayersMode != GuideOtherLayersMode.SHOW) {
                            hoveredLayerBitmap?.let { hBmp ->
                                val hTL = vp.toCanvas(hoveredLayer.rasterLeft, hoveredLayer.rasterTop)
                                val hW = (hoveredLayer.rasterWidth * vp.scale).roundToInt().coerceAtLeast(1)
                                val hH = (hoveredLayer.rasterHeight * vp.scale).roundToInt().coerceAtLeast(1)
                                drawImage(
                                    image = hBmp,
                                    dstOffset = IntOffset(hTL.x.roundToInt(), hTL.y.roundToInt()),
                                    dstSize = IntSize(hW, hH),
                                    alpha = GUIDE_HOVERED_ALPHA,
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
                .padding(Spacing.Margin)
                .returnsFocusTo(canvasFocus),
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
                onClick = { camera.frame(focusedLayer?.bounds) },
            )
            if (focusedLayer != null) {
                BarDivider()
                GuideOtherLayersChips(state.meshOtherLayersMode) { state.meshOtherLayersMode = it }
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

        val canvasWidth by remember { derivedStateOf { camera.viewport?.canvasSize?.width ?: 0 } }
        val showLegend = (focusedLayer != null || state.meshShowAllWireframes) &&
            canvasWidth >= (260f * density).roundToInt()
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
    typography: ToolTypography,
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
