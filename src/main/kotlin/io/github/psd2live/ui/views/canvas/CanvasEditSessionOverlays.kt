/**
 * Canvas overlays and floating bars for the ArtMesh Bezier split edit session.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.SplitCutCurve
import io.github.psd2live.core.SplitMeshRebuildMode
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.SplitPenHit
import io.github.psd2live.ui.commitSplitSession
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.discardSplitSession
import io.github.psd2live.ui.splitCanvasToScreen
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarDivider
import io.github.psd2live.ui.views.texture.FloatingBar
import kotlin.math.max
import kotlin.math.roundToInt

private val SplitLeftRibbonColor = Color(0xFF5B8DEF)
private val SplitRightRibbonColor = Color(0xFFE07A3D)

// ─── 1. ArtMesh Bezier Split Session Canvas Overlay ─────────────────────────

internal fun DrawScope.drawArtMeshSplitOverlay(
    editor: CanvasEditor,
    viewport: CanvasViewport,
    colors: ToolColors,
    textMeasurer: TextMeasurer,
) {
    val session = editor.splitSession ?: return
    val bounds = session.sourceLayer.bounds
    val lt = session.layerTransform
    val tl = editor.splitCanvasToScreen(lt.x(bounds.left.toFloat(), bounds.top.toFloat()), lt.y(bounds.left.toFloat(), bounds.top.toFloat()), viewport)
    val br = editor.splitCanvasToScreen(lt.x((bounds.left + bounds.width).toFloat(), (bounds.top + bounds.height).toFloat()), lt.y((bounds.left + bounds.width).toFloat(), (bounds.top + bounds.height).toFloat()), viewport)
    val dstOffset = IntOffset(minOf(tl.x, br.x).roundToInt(), minOf(tl.y, br.y).roundToInt())
    val dstSize = IntSize(max(1, kotlin.math.abs(br.x - tl.x).roundToInt()), max(1, kotlin.math.abs(br.y - tl.y).roundToInt()))

    val soloIdx = session.soloRegionIndex
    if (soloIdx != null) {
        // Dim the underlying full artwork so the isolated feathered/overlapped piece stands out clearly.
        drawRect(Color.Black.copy(alpha = 0.30f), topLeft = tl, size = Size(dstSize.width.toFloat(), dstSize.height.toFloat()))
        session.soloPieceImage?.let { img ->
            drawImage(image = img, dstOffset = dstOffset, dstSize = dstSize, alpha = 1f)
        }
    } else if (session.showRegionColors) {
        session.regionColorOverlay?.let { overlay ->
            drawImage(image = overlay, dstOffset = dstOffset, dstSize = dstSize, alpha = 0.45f)
        }
    }

    // Optional preview of local-rebuilt split meshes.
    if (session.showPreviewMesh) {
        val plan = session.previewMeshPlan
        if (plan != null) {
            val indicesToDraw = if (soloIdx != null && soloIdx in plan.pieces.indices) listOf(soloIdx) else plan.pieces.indices.toList()
            for (pIdx in indicesToDraw) {
                val piece = plan.pieces[pIdx]
                val tone = session.regions.getOrNull(pIdx)?.let { Color(it.colorArgb) } ?: MeshLook.Structure
                val uv = piece.mesh.uvs // canvas coordinates in plan
                val segs = ArrayList<Offset>(piece.mesh.indices.size * 2)
                for (i in piece.mesh.indices.indices step 3) {
                    val a = piece.mesh.indices[i]; val b = piece.mesh.indices[i + 1]; val c = piece.mesh.indices[i + 2]
                    val pa = editor.splitCanvasToScreen(uv[a * 2], uv[a * 2 + 1], viewport)
                    val pb = editor.splitCanvasToScreen(uv[b * 2], uv[b * 2 + 1], viewport)
                    val pc = editor.splitCanvasToScreen(uv[c * 2], uv[c * 2 + 1], viewport)
                    segs += pa; segs += pb; segs += pb; segs += pc; segs += pc; segs += pa
                }
                drawMeshWires(segs, tone, width = 1f, alpha = 0.72f)
            }
        }
    }

    // Draw region index badges when in color-overlay mode.
    if (soloIdx == null && session.showRegionColors && session.regions.size >= 2) {
        for (region in session.regions) {
            val center = editor.splitCanvasToScreen(region.centroidCanvasX, region.centroidCanvasY, viewport)
            val label = "#${region.index + 1} ${session.pieceName(region.index)}"
            val layout = textMeasurer.measure(
                label,
                TextStyle(color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
            )
            val padX = 6f; val padY = 3f
            val boxW = layout.size.width + padX * 2f
            val boxH = layout.size.height + padY * 2f
            val origin = Offset(center.x - boxW * 0.5f, center.y - boxH * 0.5f)
            drawRoundRect(Color.Black.copy(alpha = 0.72f), origin, Size(boxW, boxH), CornerRadius(4f))
            drawRoundRect(Color(region.colorArgb), origin, Size(boxW, boxH), CornerRadius(4f), style = Stroke(1.2f))
            drawText(layout, topLeft = Offset(origin.x + padX, origin.y + padY))
        }
    }

    // Draw all Bezier cut curves, L/R overlap & feather bands, handles, and anchors.
    val hit = editor.splitHoverTarget
    for (curve in session.curves) {
        val isSelected = curve.id == session.selectedCurveId
        if (isSelected && curve.anchors.size >= 2) {
            drawSplitCurveRibbons(editor, curve, viewport, textMeasurer)
        }
        drawSplitCurveGeometry(editor, curve, isSelected, hit, viewport, colors)
    }

    // Live dashed rubber-band while drawing a curve, or segment insert-point indicator when hovering a curve.
    val active = session.selectedCurve
    val hover = editor.splitHoverScreen
    if (session.drawingCurve && active != null && active.anchors.isNotEmpty() && hover != null) {
        val last = active.anchors.last()
        val lastScreen = editor.splitCanvasToScreen(last.x, last.y, viewport)
        drawMeshDashedWires(listOf(lastScreen, hover), colors.accent.copy(alpha = 0.8f), width = 1.2f, dashOn = 5f, dashOff = 4f)
    } else if (hit is SplitPenHit.Segment) {
        val pt = editor.splitCanvasToScreen(hit.canvasPos.first, hit.canvasPos.second, viewport)
        drawCircle(Color.Black.copy(alpha = 0.7f), 5.2f, pt)
        drawCircle(colors.accent, 3.8f, pt)
    }
}

private fun DrawScope.drawSplitCurveRibbons(
    editor: CanvasEditor,
    curve: SplitCutCurve,
    viewport: CanvasViewport,
    textMeasurer: TextMeasurer,
) {
    fun drawRibbon(side: Int, dist: Float, color: Color, dashOn: Float, dashOff: Float, alpha: Float) {
        if (dist <= 0.25f) return
        val pts = curve.offsetRibbon(side, dist, tolerancePx = 2f)
        if (pts.size < 2) return
        val path = Path()
        val first = editor.splitCanvasToScreen(pts[0].first, pts[0].second, viewport)
        path.moveTo(first.x, first.y)
        for (i in 1 until pts.size) {
            val p = editor.splitCanvasToScreen(pts[i].first, pts[i].second, viewport)
            path.lineTo(p.x, p.y)
        }
        val dash = PathEffect.dashPathEffect(floatArrayOf(dashOn, dashOff), 0f)
        drawPath(path, Color.Black.copy(alpha = 0.4f * alpha), style = Stroke(2.2f, pathEffect = dash))
        drawPath(path, color.copy(alpha = alpha), style = Stroke(1.2f, pathEffect = dash))
    }

    // Left piece extends into Right side (-1) by leftOverlapPx, and feathers inward (+1) by leftFeatherPx from that edge.
    drawRibbon(side = -1, dist = curve.leftOverlapPx, color = SplitLeftRibbonColor, dashOn = 6f, dashOff = 3f, alpha = 0.85f)
    if (curve.leftFeatherPx > 0.25f) {
        val featherEdge = curve.leftFeatherPx - curve.leftOverlapPx
        if (featherEdge > 0.25f) {
            drawRibbon(side = 1, dist = featherEdge, color = SplitLeftRibbonColor, dashOn = 2.5f, dashOff = 3.5f, alpha = 0.7f)
        }
    }
    // Right piece extends into Left side (+1) by rightOverlapPx, and feathers inward (-1) by rightFeatherPx.
    drawRibbon(side = 1, dist = curve.rightOverlapPx, color = SplitRightRibbonColor, dashOn = 6f, dashOff = 3f, alpha = 0.85f)
    if (curve.rightFeatherPx > 0.25f) {
        val featherEdge = curve.rightFeatherPx - curve.rightOverlapPx
        if (featherEdge > 0.25f) {
            drawRibbon(side = -1, dist = featherEdge, color = SplitRightRibbonColor, dashOn = 2.5f, dashOff = 3.5f, alpha = 0.7f)
        }
    }

    // Compact L / R side markers at curve midpoint so the user immediately knows Left vs Right side.
    val poly = curve.flatten(2f)
    if (poly.size >= 2) {
        val midIdx = poly.size / 2
        val (nx, ny) = SplitCutCurve.vertexLeftNormal(poly, midIdx, curve.closed)
        val mid = poly[midIdx]
        val offsetCanvas = (16f / viewport.scale).toFloat().coerceIn(8f, 48f)
        val lPos = editor.splitCanvasToScreen(mid.first + nx * offsetCanvas, mid.second + ny * offsetCanvas, viewport)
        val rPos = editor.splitCanvasToScreen(mid.first - nx * offsetCanvas, mid.second - ny * offsetCanvas, viewport)
        for ((tag, pos, tone) in listOf(Triple("L", lPos, SplitLeftRibbonColor), Triple("R", rPos, SplitRightRibbonColor))) {
            val layout = textMeasurer.measure(tag, TextStyle(color = Color.White, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace))
            val r = 8f
            drawCircle(Color.Black.copy(alpha = 0.65f), r + 1f, pos)
            drawCircle(tone.copy(alpha = 0.9f), r, pos)
            drawText(layout, topLeft = Offset(pos.x - layout.size.width * 0.5f, pos.y - layout.size.height * 0.5f))
        }
    }
}

private fun DrawScope.drawSplitCurveGeometry(
    editor: CanvasEditor,
    curve: SplitCutCurve,
    selected: Boolean,
    hit: SplitPenHit?,
    viewport: CanvasViewport,
    colors: ToolColors,
) {
    if (curve.anchors.size >= 2) {
        val path = Path()
        val first = editor.splitCanvasToScreen(curve.anchors[0].x, curve.anchors[0].y, viewport)
        path.moveTo(first.x, first.y)
        for (seg in 0 until curve.segmentCount) {
            val (a, b) = curve.segmentEndpoints(seg)
            val c1 = editor.splitCanvasToScreen(a.handleOutX, a.handleOutY, viewport)
            val c2 = editor.splitCanvasToScreen(b.handleInX, b.handleInY, viewport)
            val p2 = editor.splitCanvasToScreen(b.x, b.y, viewport)
            path.cubicTo(c1.x, c1.y, c2.x, c2.y, p2.x, p2.y)
        }
        val lineColor = if (selected) colors.accent else Color.White.copy(alpha = 0.78f)
        val width = if (selected) 2f else 1.4f
        drawPath(path, Color.Black.copy(alpha = 0.6f), style = Stroke(width + 2f))
        drawPath(path, lineColor, style = Stroke(width))
    }

    // Draw Bezier handles for the selected curve.
    if (selected) {
        for ((idx, a) in curve.anchors.withIndex()) {
            val ap = editor.splitCanvasToScreen(a.x, a.y, viewport)
            val hIn = editor.splitCanvasToScreen(a.handleInX, a.handleInY, viewport)
            val hOut = editor.splitCanvasToScreen(a.handleOutX, a.handleOutY, viewport)
            if ((hIn - ap).getDistance() > 2f) {
                val lit = hit is SplitPenHit.HandleIn && hit.curveId == curve.id && hit.anchorIndex == idx
                drawLine(Color.White.copy(alpha = if (lit) 1f else 0.72f), ap, hIn, 1.1f)
                drawCircle(Color.Black.copy(alpha = 0.65f), if (lit) 5.5f else 4.2f, hIn)
                if (lit) drawCircle(colors.accent, 4f, hIn)
                else drawCircle(Color.White, 3f, hIn, style = Stroke(1.3f))
            }
            if ((hOut - ap).getDistance() > 2f) {
                val lit = hit is SplitPenHit.HandleOut && hit.curveId == curve.id && hit.anchorIndex == idx
                drawLine(Color.White.copy(alpha = if (lit) 1f else 0.72f), ap, hOut, 1.1f)
                drawCircle(Color.Black.copy(alpha = 0.65f), if (lit) 5.5f else 4.2f, hOut)
                if (lit) drawCircle(colors.accent, 4f, hOut)
                else drawCircle(Color.White, 3f, hOut, style = Stroke(1.3f))
            }
        }
    }

    // Draw PS-style square anchors.
    for ((idx, a) in curve.anchors.withIndex()) {
        val ap = editor.splitCanvasToScreen(a.x, a.y, viewport)
        val isHovered = hit is SplitPenHit.Anchor && hit.curveId == curve.id && hit.anchorIndex == idx
        val r = if (isHovered) 4.8f else if (selected) 3.8f else 3f
        drawRect(Color.Black.copy(alpha = 0.7f), Offset(ap.x - r - 1.2f, ap.y - r - 1.2f), Size((r + 1.2f) * 2f, (r + 1.2f) * 2f))
        drawRect(if (isHovered || selected) colors.accent else Color.White, Offset(ap.x - r, ap.y - r), Size(r * 2f, r * 2f))
        if (!isHovered) {
            drawRect(Color.White, Offset(ap.x - r + 1.1f, ap.y - r + 1.1f), Size((r - 1.1f) * 2f, (r - 1.1f) * 2f))
        }
    }
}

// ─── 2. Top Session Bar (matching PaintSessionBar) ──────────────────────────

@Composable
internal fun BoxScope.ArtMeshSplitSessionBar(
    editor: CanvasEditor,
    modeBarWidth: Int,
    endBarWidth: Int,
    focus: () -> Unit,
) {
    val session = editor.splitSession
    val visible = editor.hierarchyMode == EditHierarchyMode.EDIT &&
        editor.tool == CanvasTool.ARTMESH_SPLIT &&
        session != null &&
        (session.isDirty || session.canRedo)
    val canApply = session != null && session.regions.size >= 2 && !editor.busy
    val keymap = editor.state.keymap
    val density = LocalDensity.current
    SessionTopBar(
        visible = visible,
        summary = session?.let { s ->
            tr("editor.split.sessionSummary", s.layerName, s.curves.size, s.regions.size)
        } ?: "",
        badge = "${session?.regions?.size ?: 0}",
        undo = SessionAction(
            tr("editor.undo"),
            { session?.undo(); focus() },
            session?.canUndo == true,
            tr("editor.paint.undoHint", keymap.labelFor(ShortcutAction.UNDO)),
        ),
        redo = SessionAction(
            tr("editor.redo"),
            { session?.redo(); focus() },
            session?.canRedo == true,
            tr("editor.paint.redoHint", keymap.labelFor(ShortcutAction.REDO)),
        ),
        discard = SessionAction(
            tr("texture.session.discard"),
            { editor.discardSplitSession(); focus() },
            session?.isDirty == true,
            tr("editor.split.discardHint"),
        ),
        apply = SessionAction(
            tr("editor.split.applyLocalRebuild"),
            { editor.commitSplitSession(SplitMeshRebuildMode.LOCAL_REBUILD); focus() },
            canApply,
            tr("editor.split.applyLocalRebuildHint"),
        ),
        applyOptions = SessionApplyOptions(
            tr("editor.split.applyOptions"),
            SessionAction(
                tr("editor.split.applyFullRebuild"),
                { editor.commitSplitSession(SplitMeshRebuildMode.FULL_REBUILD); focus() },
                canApply,
                tr("editor.split.applyFullRebuildHint"),
            ),
        ),
        startInset = with(density) { (modeBarWidth + 8.dp.roundToPx()).toDp() },
        endInset = with(density) { if (endBarWidth > 0) (endBarWidth + 8.dp.roundToPx()).toDp() else 0.dp },
    )
}

/**
 * Non-modal floating strip at the bottom of the canvas during ArtMesh Split:
 * lets the artist switch between color-coded full preview and solo preview of any split ArtMesh,
 * and rename the solo-selected piece inline.
 */
@Composable
internal fun BoxScope.ArtMeshSplitRegionStrip(
    editor: CanvasEditor,
    focus: () -> Unit,
) {
    val session = editor.splitSession
    if (editor.hierarchyMode != EditHierarchyMode.EDIT || editor.tool != CanvasTool.ARTMESH_SPLIT ||
        session == null || session.regions.size < 2
    ) return
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    FloatingBar(
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 4.dp),
        ) {
            BarChip(
                label = tr("editor.split.previewAll"),
                selected = session.soloRegionIndex == null,
                onClick = { session.selectSoloRegion(null); focus() },
            )
            BarDivider()
            for (region in session.regions) {
                val solo = session.soloRegionIndex == region.index
                BarChip(
                    label = "#${region.index + 1} ${session.pieceName(region.index)}",
                    selected = solo,
                    onClick = {
                        session.selectSoloRegion(if (solo) null else region.index)
                        focus()
                    },
                    icon = {
                        androidx.compose.foundation.layout.Box(
                            Modifier.size(8.dp).background(Color(region.colorArgb), RoundedCornerShape(2.dp)),
                        )
                    },
                )
            }
            val activeSolo = session.soloRegionIndex
            if (activeSolo != null && activeSolo in session.regions.indices) {
                BarDivider()
                CompactTextField(
                    value = session.pieceName(activeSolo),
                    onValueChange = { session.setPieceName(activeSolo, it) },
                    modifier = Modifier.width(110.dp),
                    placeholder = tr("editor.split.pieceNamePlaceholder"),
                )
            }
        }
    }
}
