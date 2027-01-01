/** Renders canvas overlay gizmos for rotation arrows, deform paths, brushes, and active tool previews. */
package io.github.psd2live.ui.views

import io.github.psd2live.document.*


import io.github.psd2live.document.CanvasViewport

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import kotlin.math.*
import io.github.psd2live.core.*
import io.github.psd2live.ui.*
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.ToolColors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.ui.views.simulation.drawSimulationObstacles
import io.github.psd2live.ui.views.simulation.drawSimulationCollisionPaint
import io.github.psd2live.ui.views.simulation.drawSimulationTextureDirections

/**
 * Clean, minimalistic rotation deformer: tapered rounded needle (capsule-like),
 * larger root pivot, single solid color without gradient or arrowhead,
 * and a compact rotation indicator.
 */
internal val OVERLAY_SHAPED_BRUSH_TOOLS = setOf(
    CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE, CanvasTool.WEIGHT_PAINT,
)

internal fun DrawScope.drawRotationArrow(
    pivot: Offset,
    tip: Offset,
    color: Color,
    tipColor: Color,
    hoveredTip: Boolean = false,
    hoveredPivot: Boolean = false,
    isAltHeld: Boolean = false,
) {
    val delta = tip - pivot
    val length = delta.getDistance().coerceAtLeast(1e-3f)
    val dir = delta / length

    // Refined DCC needle dimensions: sleek root at pivot, tapering to a clean rounded tip
    val rootR = minOf(8.5f, maxOf(6.5f, length * 0.08f))
    val tipR = minOf(3.5f, maxOf(2.6f, rootR * 0.42f))
    val angleDeg = Math.toDegrees(atan2(delta.y.toDouble(), delta.x.toDouble())).toFloat()

    // 1. Tapered needle with rounded ends at both sides (no arrow wings)
    val tipCapRect = Rect(tip.x - tipR, tip.y - tipR, tip.x + tipR, tip.y + tipR)
    val rootCapRect = Rect(pivot.x - rootR, pivot.y - rootR, pivot.x + rootR, pivot.y + rootR)
    val needlePath = Path().apply {
        arcTo(tipCapRect, angleDeg - 90f, 180f, false)
        arcTo(rootCapRect, angleDeg + 90f, 180f, false)
        close()
    }

    // Subtle drop shadow for contrast
    translate(left = 0f, top = 1.2f) {
        drawPath(needlePath, Color.Black.copy(alpha = 0.25f))
    }

    // Single solid color fill (no gradient)
    drawPath(needlePath, color.copy(alpha = 0.88f))

    // Crisp white hairline outline
    drawPath(needlePath, Color.White.copy(alpha = 0.85f), style = Stroke(width = 1.2f, join = StrokeJoin.Round))

    // 2. Handle 1: Pivot Origin (Root)
    if (hoveredPivot) {
        // Soft glowing halo on hover/drag
        drawCircle(color.copy(alpha = 0.22f), radius = rootR + 5f, center = pivot)
        drawCircle(color.copy(alpha = 0.80f), radius = rootR + 5f, center = pivot, style = Stroke(width = 1.2f))
    }
    // Concentric root hub
    drawCircle(Color.Black.copy(alpha = 0.35f), radius = 4.8f, center = pivot + Offset(0f, 0.8f))
    drawCircle(Color.White, radius = 4.2f, center = pivot)
    drawCircle(color, radius = 2.6f, center = pivot)
    drawCircle(Color.White, radius = 1.2f, center = pivot)

    // 3. Handle 2: Tip Direction (Rotate & Scale Indicator)
    if (hoveredTip) {
        // Soft glowing halo on hover/drag
        drawCircle(tipColor.copy(alpha = 0.22f), radius = tipR + 5f, center = tip)
        drawCircle(tipColor.copy(alpha = 0.85f), radius = tipR + 5f, center = tip, style = Stroke(width = 1.2f))

        if (isAltHeld) {
            // Alt-key compact stretch indicator (<--->)
            val stretchSpan = 10f
            val sStart = tip - dir * stretchSpan
            val sEnd = tip + dir * stretchSpan
            drawLine(Color.Black.copy(alpha = 0.45f), sStart, sEnd, strokeWidth = 2.4f, cap = StrokeCap.Round)
            drawLine(Color.White, sStart, sEnd, strokeWidth = 1.4f, cap = StrokeCap.Round)

            fun drawStretchHead(tipP: Offset, headDir: Offset) {
                val hPerp = Offset(-headDir.y, headDir.x)
                val sh = Path().apply {
                    moveTo(tipP.x + headDir.x * 1.5f, tipP.y + headDir.y * 1.5f)
                    lineTo(tipP.x - headDir.x * 3.5f + hPerp.x * 2.5f, tipP.y - headDir.y * 3.5f + hPerp.y * 2.5f)
                    lineTo(tipP.x - headDir.x * 3.5f - hPerp.x * 2.5f, tipP.y - headDir.y * 3.5f - hPerp.y * 2.5f)
                    close()
                }
                drawPath(sh, tipColor)
                drawPath(sh, Color.White, style = Stroke(0.8f, join = StrokeJoin.Round))
            }
            drawStretchHead(sStart, -dir)
            drawStretchHead(sEnd, dir)
        } else {
            // Compact rotation arc: sweep shortened by half (from 72° to 36°)
            val orbitR = length

            if (orbitR >= 24f) {
                val sweepAngle = 36f
                val startAngle = angleDeg - sweepAngle / 2f
                val arcRect = Rect(pivot.x - orbitR, pivot.y - orbitR, pivot.x + orbitR, pivot.y + orbitR)
                val orbitArc = Path().apply {
                    arcTo(arcRect, startAngle, sweepAngle, false)
                }

                // Arc stroke
                drawPath(orbitArc, Color.Black.copy(alpha = 0.35f), style = Stroke(width = 3.0f, cap = StrokeCap.Round))
                drawPath(orbitArc, Color.White.copy(alpha = 0.70f), style = Stroke(width = 2.0f, cap = StrokeCap.Round))
                drawPath(orbitArc, tipColor, style = Stroke(width = 1.4f, cap = StrokeCap.Round))

                // Compact bidirectional arrowheads at arc ends
                fun drawOrbitHead(headAngleDeg: Float, isClockwise: Boolean) {
                    val rad = Math.toRadians(headAngleDeg.toDouble())
                    val endP = pivot + Offset((orbitR * cos(rad)).toFloat(), (orbitR * sin(rad)).toFloat())
                    val sign = if (isClockwise) 1f else -1f
                    val tx = (-sin(rad) * sign).toFloat()
                    val ty = (cos(rad) * sign).toFloat()
                    val nx = -ty
                    val ny = tx
                    val aLen = 4.2f
                    val aHalf = 2.6f

                    val head = Path().apply {
                        moveTo(endP.x + tx * aLen, endP.y + ty * aLen)
                        lineTo(endP.x + nx * aHalf, endP.y + ny * aHalf)
                        lineTo(endP.x - nx * aHalf, endP.y - ny * aHalf)
                        close()
                    }
                    drawPath(head, Color.Black.copy(alpha = 0.35f), style = Stroke(1.8f, join = StrokeJoin.Round))
                    drawPath(head, tipColor)
                    drawPath(head, Color.White, style = Stroke(0.8f, join = StrokeJoin.Round))
                }

                drawOrbitHead(startAngle, false)
                drawOrbitHead(startAngle + sweepAngle, true)
            } else {
                // Fallback for very short distance: compact arc around tip
                val arcR = 10f
                val sweep = 90f
                val arcRect = Rect(tip.x - arcR, tip.y - arcR, tip.x + arcR, tip.y + arcR)
                val orbitArc = Path().apply {
                    arcTo(arcRect, angleDeg - 45f, sweep, false)
                }
                drawPath(orbitArc, Color.Black.copy(alpha = 0.35f), style = Stroke(width = 2.8f, cap = StrokeCap.Round))
                drawPath(orbitArc, tipColor, style = Stroke(width = 1.5f, cap = StrokeCap.Round))
            }
        }
    }
    // Tip center target
    drawCircle(Color.Black.copy(alpha = 0.35f), radius = 2.8f, center = tip + Offset(0f, 0.8f))
    drawCircle(Color.White, radius = 2.2f, center = tip)
}

internal fun DrawScope.drawDeformPathCurve(screenPoints: List<Offset>, stroke: Color) {
    if (screenPoints.size < 2) return
    screenPoints.zipWithNext().forEach { (a, b) ->
        drawLine(Color.Black.copy(alpha = 0.7f), a, b, 5f)
        drawLine(stroke, a, b, 2f)
    }
}

/** A path's control point, in the shared point look ([MeshLook]). */
internal fun DrawScope.drawDeformPathHandle(p: Offset, colors: ToolColors, hovered: Boolean, active: Boolean) =
    drawMeshHandle(p, MeshLook.Structure, colors.accent, selected = active, hovered = hovered)

/** Live width (outer dashed) / hardness (inner) rings while placing a deform path. */
internal fun DrawScope.drawDeformPathInfluencePreview(
    centers: List<Offset>,
    canvasWidth: Float,
    hardness: Float,
    viewport: CanvasViewport,
    colors: ToolColors,
    alphaScale: Float = 1f,
) {
    if (centers.isEmpty() || canvasWidth <= 0f) return
    val outerR = (canvasWidth * viewport.scale).toFloat()
    val hard = hardness.coerceIn(0f, 100f) / 100f
    val innerR = outerR * hard
    val dash = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
    centers.forEach { p ->
        if (hard > 0.02f && innerR > 1f) {
            drawCircle(Color(0xFF2196F3).copy(alpha = 0.12f * alphaScale), innerR, p)
            drawCircle(
                color = Color(0xFF2196F3).copy(alpha = 0.7f * alphaScale),
                radius = innerR,
                center = p,
                style = Stroke(1.2f),
            )
        }
        drawCircle(
            color = Color(0xFFF44336).copy(alpha = 0.75f * alphaScale),
            radius = outerR,
            center = p,
            style = Stroke(width = 1.4f, pathEffect = dash),
        )
        drawCircle(colors.accent.copy(alpha = 0.35f * alphaScale), 2f, p)
    }
}

internal fun DrawScope.drawCanvasOverlayToolGizmos(
    editor: CanvasEditor,
    viewModel: PSD2LiveViewModel,
    viewport: CanvasViewport,
    colors: io.github.psd2live.ui.theme.ToolColors,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    target: CanvasTarget?,
    currentTarget: CanvasTarget?,
    pathEditable: Boolean,
) {
    // Where Create glue would weld: each mark is one point both meshes will share.
    if (editor.tool == CanvasTool.GLUE) {
        editor.gluePreviewMarks(viewport).forEach { mark ->
            drawCircle(Color.Black.copy(alpha = 0.5f), 4.2f, mark, style = Stroke(2.2f))
            drawCircle(GlueColorWeld, 3.4f, mark, style = Stroke(1.3f))
        }
    }

    // What a structure remesh of the selected mesh would follow, while its options are being tuned.
    viewModel.structureMesh.takeIf { it.showLines }?.preview?.let { preview ->
        drawStructurePreview(preview) { x, y -> Offset(viewport.x(x).toFloat(), (viewport.offsetY + y * viewport.scale).toFloat()) }
    }

    // The interior tool's surface, propagation and guide handles on the selected mesh.
    if (editor.tool == CanvasTool.INTERIOR) drawInteriorHandles(editor.interiorTool, viewport, colors)
    // The fitted features' handles.
    if (editor.tool == CanvasTool.FEATURE) drawFeatureHandles(editor.featureTool, editor.state.recipe, viewport, colors)
    // Simulation capsule obstacles, ArtMesh openings, and freehand walls.
    if (editor.tool == CanvasTool.SIM_OBSTACLE) drawSimulationObstacles(editor.simObstacleTool, viewport, colors)
    // Simulation cloth per-vertex collision paint brush overlay.
    if (editor.tool == CanvasTool.SIM_COLLISION_PAINT) drawSimulationCollisionPaint(editor.simCollisionPaintTool, viewport, colors)
    // Simulation cloth texture direction field overlay.
    if (editor.tool == CanvasTool.SIM_TEXTURE_DIRECTION) drawSimulationTextureDirections(editor.simTextureDirectionTool, viewport, colors)

    // 3c-3e. Paint mode: the shape being drawn, the tip, the colour pick and the tip being retuned.
    drawPaintOverlays(editor, viewport, colors, textMeasurer)

    // Place-then-confirm ghost (Blender-style)
    editor.placement?.let { place ->
        when (place.kind) {
            CreatePlacementKind.WARP -> {
                editor.placementScreenRect(viewport)?.let { r ->
                    drawRect(colors.accent.copy(alpha = 0.14f), r.topLeft, r.size)
                    drawRect(colors.accent, r.topLeft, r.size, style = Stroke(2f))
                    // Conversion lattice (solid) — matches created warp.rows × columns
                    val rows = place.rows.coerceAtLeast(1)
                    val cols = place.cols.coerceAtLeast(1)
                    for (row in 1 until rows) {
                        val y = r.top + r.height * (row.toFloat() / rows)
                        drawLine(colors.accent.copy(alpha = 0.55f), Offset(r.left, y), Offset(r.right, y), 1.2f)
                    }
                    for (col in 1 until cols) {
                        val x = r.left + r.width * (col.toFloat() / cols)
                        drawLine(colors.accent.copy(alpha = 0.55f), Offset(x, r.top), Offset(x, r.bottom), 1.2f)
                    }
                    // Bezier edit subdivision (fine low-alpha solid lines) when it differs from conversion
                    val bRows = place.bezierRows.coerceAtLeast(1)
                    val bCols = place.bezierCols.coerceAtLeast(1)
                    if (bRows != rows || bCols != cols) {
                        for (row in 1 until bRows) {
                            val y = r.top + r.height * (row.toFloat() / bRows)
                            drawLine(colors.accent.copy(alpha = 0.26f), Offset(r.left, y), Offset(r.right, y), 0.75f, cap = StrokeCap.Round)
                        }
                        for (col in 1 until bCols) {
                            val x = r.left + r.width * (col.toFloat() / bCols)
                            drawLine(colors.accent.copy(alpha = 0.26f), Offset(x, r.top), Offset(x, r.bottom), 0.75f, cap = StrokeCap.Round)
                        }
                    }
                }
                // The same box the Transform tool draws; a ghost is an upright rectangle, so it has no turn.
                editor.placementFrame(viewport)?.let { frame ->
                    drawTransformBox(frame, editor.placementHover, colors, PLACEMENT_HANDLES, outline = false, active = editor.inGesture)
                }
            }
            CreatePlacementKind.ROTATION -> {
                editor.placementPivotScreen(viewport)?.let { (pivot, tip) ->
                    drawRotationArrow(pivot, tip, colors.accent, colors.success)
                }
            }
            else -> {}
        }
    }

    // Swing session: the rest outline, both extremes with their centerlines, the pinned edge and the handles.
    viewModel.swingSession?.gizmo?.let { gizmo ->
        fun path(points: List<Pair<Float, Float>>, closed: Boolean) = Path().apply {
            points.forEachIndexed { i, p -> val o = editor.swingScreen(p, viewport); if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y) }
            if (closed) close()
        }
        val dash = PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f)
        drawPath(path(gizmo.outline(0f), true), colors.textMuted.copy(alpha = 0.7f), style = Stroke(1.2f, pathEffect = dash))
        drawPath(path(gizmo.outline(-1f), true), colors.accent.copy(alpha = 0.35f), style = Stroke(1.2f))
        drawPath(path(gizmo.centerline(-1f), false), colors.accent.copy(alpha = 0.35f), style = Stroke(1f))
        drawPath(path(gizmo.outline(1f), true), colors.accent.copy(alpha = 0.9f), style = Stroke(1.6f))
        drawPath(path(gizmo.centerline(1f), false), colors.accent.copy(alpha = 0.9f), style = Stroke(1.4f))
        drawPath(path(gizmo.pinnedEdge, false), colors.accent, style = Stroke(4f, cap = StrokeCap.Round))
        drawPath(path(gizmo.axis, false), colors.accent.copy(alpha = 0.6f), style = Stroke(1.2f, pathEffect = dash))
        val lit = editor.swingHandle ?: editor.swingHover
        for ((handle, o) in editor.swingHandles(viewport)) {
            // Hover and drag read like every other canvas handle: an accent fill inside a white outer ring.
            val hot = handle == lit
            fun square(side: Float) {
                val half = Offset(side / 2f, side / 2f)
                drawRect(Color.White, o - half - Offset(2.5f, 2.5f), Size(side + 5f, side + 5f), style = Stroke(1.8f))
                drawRect(colors.accent, o - half, Size(side, side))
            }
            when (handle) {
                SwingGizmo.Handle.TIP -> {
                    drawCircle(colors.accent, 7f, o)
                    drawCircle(Color.White, if (hot) 10f else 7f, o, style = Stroke(if (hot) 2f else 1.5f))
                }
                SwingGizmo.Handle.MID -> {
                    fun diamond(r: Float) = Path().apply { moveTo(o.x, o.y - r); lineTo(o.x + r, o.y); lineTo(o.x, o.y + r); lineTo(o.x - r, o.y); close() }
                    drawPath(diamond(6f), colors.accent)
                    if (hot) drawPath(diamond(9.5f), Color.White, style = Stroke(1.8f))
                    else drawPath(diamond(6f), Color.White, style = Stroke(1.2f))
                }
                SwingGizmo.Handle.MOVE -> {
                    // A filled dot with a cross: it moves the whole rectangle.
                    drawCircle(colors.accent, 6f, o)
                    drawCircle(Color.White, if (hot) 9.5f else 6f, o, style = Stroke(if (hot) 1.8f else 1.2f))
                    drawLine(Color.White, o - Offset(3.5f, 0f), o + Offset(3.5f, 0f), 1.2f)
                    drawLine(Color.White, o - Offset(0f, 3.5f), o + Offset(0f, 3.5f), 1.2f)
                }
                SwingGizmo.Handle.AXIS -> {
                    // A hollow ring: it turns the axis rather than posing the art.
                    drawCircle(colors.panelElevated.copy(alpha = 0.85f), 5.5f, o)
                    drawCircle(colors.accent, 5.5f, o, style = Stroke(2f))
                    if (hot) drawCircle(Color.White, 9f, o, style = Stroke(1.8f))
                }
                SwingGizmo.Handle.CORNER_START, SwingGizmo.Handle.CORNER_END -> {
                    if (hot) square(8f)
                    else {
                        drawRect(colors.accent, Offset(o.x - 4f, o.y - 4f), Size(8f, 8f))
                        drawRect(Color.White, Offset(o.x - 4f, o.y - 4f), Size(8f, 8f), style = Stroke(1f))
                    }
                }
                else -> {
                    // Pivot choices: the pinned edge is already drawn; the others are hollow squares to click.
                    if (handle.name.removePrefix("PIVOT_") == gizmo.fulcrum.name) continue
                    if (hot) square(10f)
                    else {
                        drawRect(colors.panelElevated.copy(alpha = 0.85f), Offset(o.x - 5f, o.y - 5f), Size(10f, 10f))
                        drawRect(colors.accent.copy(alpha = 0.8f), Offset(o.x - 5f, o.y - 5f), Size(10f, 10f), style = Stroke(1.2f))
                    }
                }
            }
        }
    }

    // Rotation create scope: highlight every drawable the root wrap would affect
    if (editor.tool == CanvasTool.CREATE_ROTATION) {
        val (_, drawableIds) = editor.rotationScopeIds()
        val source = editor.preview ?: editor.model
        val layerByDrawable = editor.state.previewModel?.rig?.layerIdByDrawableId.orEmpty()
        for (drawableId in drawableIds) {
            val layerId = layerByDrawable[drawableId] ?: continue
            val meshTarget = editor.target(source, layerId, null) ?: continue
            val pts = editor.screen(meshTarget.geometry.points, meshTarget, viewport)
            if (pts.size < 2 || meshTarget.indices.isEmpty()) continue
            val outline = Path()
            for (t in 0 until meshTarget.indices.size / 3) {
                val i0 = meshTarget.indices[t * 3]
                val i1 = meshTarget.indices[t * 3 + 1]
                val i2 = meshTarget.indices[t * 3 + 2]
                if (i0 !in pts.indices || i1 !in pts.indices || i2 !in pts.indices) continue
                outline.moveTo(pts[i0].x, pts[i0].y)
                outline.lineTo(pts[i1].x, pts[i1].y)
                outline.lineTo(pts[i2].x, pts[i2].y)
                outline.close()
            }
            drawPath(outline, colors.warning.copy(alpha = 0.18f))
            drawPath(outline, colors.warning.copy(alpha = 0.55f), style = Stroke(1.2f))
        }
    }

    if (editor.tool == CanvasTool.BRUSH_SELECT || editor.tool == CanvasTool.SUBDIVIDE || editor.tool == CanvasTool.GLUE) {
        editor.cursor?.let { center ->
            drawHaloRing(center, (editor.radius * viewport.scale).toFloat(), colors.accent, outerWidth = 2.5f, innerWidth = 1.2f, haloAlpha = 0.5f)
        }
    }

    // 3g. The point tool's line: the anchors placed so far, the red rubber band that shows where the line
    //     would run to the pointer, and a ring that turns red and grows where a click would snap to a
    //     vertex or an edge instead of dropping a new point.
    if (editor.knifing && currentTarget != null && currentTarget.kind == "mesh") {
        val placed = editor.knifeDraft.mapNotNull { editor.knifeAnchorScreen(it, currentTarget, viewport) }
        for (index in 0 until placed.size - 1) {
            drawLine(Color.Black.copy(alpha = 0.45f), placed[index], placed[index + 1], 2.5f)
            drawLine(colors.accent, placed[index], placed[index + 1], 1.4f)
        }
        editor.knifeHover?.let { cursor ->
            // Snapped: the ring grows and turns red, so lock-on reads as a change in size as well as colour.
            val snapped = editor.knifeSnapKind != null
            drawCircle(if (snapped) colors.error else colors.textPrimary, if (snapped) 9f else 6f, cursor, style = Stroke(1.5f))
            placed.lastOrNull()?.let { last ->
                drawLine(colors.error.copy(alpha = 0.75f), last, cursor, 1.2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f)))
            }
        }
        placed.forEachIndexed { index, point ->
            val isLast = index == placed.lastIndex
            drawCircle(if (isLast) colors.accent else colors.textPrimary, 3.5f, point)
        }
    }

    // 3g'. Pure Add Vertex & Connect Edge tool: live rubber-band preview from drag start or chain anchor
    //      (SOLID when dragging, dashed when chaining, RED if crossing a Boundary or User edge).
    if (editor.tool == CanvasTool.MESH_POINT && currentTarget != null && currentTarget.kind == "mesh") {
        val pts = editor.screen(currentTarget.geometry.points, currentTarget, viewport)
        val dragStart = editor.meshAddDragStartVertex?.let { pts.getOrNull(it) }
        val chainStart = editor.meshAddChainVertex?.let { pts.getOrNull(it) }
        val endPt = editor.knifeHover ?: editor.meshAddDragCurrent ?: editor.cursor
        val blocked = editor.meshAddPreviewBlocked
        val lineColor = if (blocked) colors.error else MeshLook.StructureEdge
        if (dragStart != null && endPt != null) {
            drawLine(Color.Black.copy(alpha = 0.5f), dragStart, endPt, 3.0f, cap = StrokeCap.Round)
            drawLine(lineColor, dragStart, endPt, 1.8f, cap = StrokeCap.Round)
            drawMeshHandle(dragStart, MeshLook.StructureEdge, colors.accent, selected = true)
        } else if (editor.meshAddAutoChain && chainStart != null && endPt != null) {
            drawLine(Color.Black.copy(alpha = 0.4f), chainStart, endPt, 2.4f, pathEffect = OverlayDash5_4)
            drawLine(lineColor.copy(alpha = 0.85f), chainStart, endPt, 1.3f, pathEffect = OverlayDash5_4)
            drawMeshHandle(chainStart, MeshLook.StructureEdge, colors.accent, selected = true)
        }
        editor.knifeHover?.let { at ->
            val snapColor = if (blocked) colors.error else colors.accent
            drawMeshHandle(at, MeshLook.Structure, snapColor, hovered = true)
        }
    }

    // 3g'''. Dedicated Mesh Delete / Eraser tool: red vertex/edge target preview or red eraser brush circle.
    if (editor.tool == CanvasTool.MESH_DELETE && currentTarget != null && currentTarget.kind == "mesh") {
        val pts = editor.screen(currentTarget.geometry.points, currentTarget, viewport)
        if (editor.meshDeleteSubTool == MeshDeleteSubTool.ERASER) {
            editor.cursor?.let { center ->
                drawHaloRing(center, (editor.radius * viewport.scale).toFloat(), colors.error, outerWidth = 2.5f, innerWidth = 1.3f, haloAlpha = 0.5f)
            }
            editor.meshEraserEdges.forEach { edge ->
                val a = pts.getOrNull(edge.endpointLow); val b = pts.getOrNull(edge.endpointHigh)
                if (a != null && b != null) drawLine(colors.error.copy(alpha = 0.85f), a, b, 2.2f, cap = StrokeCap.Round)
            }
            editor.meshEraserVertices.forEach { idx ->
                pts.getOrNull(idx)?.let { p ->
                    drawCircle(Color.Black.copy(alpha = 0.5f), 5.5f, p, style = Stroke(2.2f))
                    drawCircle(colors.error, 5.5f, p, style = Stroke(1.5f))
                }
            }
        } else {
            editor.meshDeleteHoveredVertex?.let { idx ->
                pts.getOrNull(idx)?.let { p ->
                    drawCircle(Color.Black.copy(alpha = 0.55f), 8.2f, p, style = Stroke(3.0f))
                    drawCircle(colors.error, 8.2f, p, style = Stroke(1.8f))
                }
            }
            editor.meshDeleteHoveredEdge?.let { edge ->
                val a = pts.getOrNull(edge.endpointLow); val b = pts.getOrNull(edge.endpointHigh)
                if (a != null && b != null) {
                    val isAuto = editor.meshDeleteHoveredEdgeRole == MeshEdgeRole.AUTOMATIC
                    val tint = if (isAuto) colors.textMuted.copy(alpha = 0.55f) else colors.error
                    drawLine(Color.Black.copy(alpha = 0.5f), a, b, 3.4f, cap = StrokeCap.Round)
                    drawLine(tint, a, b, 2.0f, cap = StrokeCap.Round)
                }
            }
        }
    }

    // 3g''. PS-pen ArtMesh Bezier split session (color overlay / solo preview, L/R ribbons, curves & handles).
    if (editor.tool == CanvasTool.ARTMESH_SPLIT) {
        drawArtMeshSplitOverlay(editor, viewport, colors, textMeasurer)
    }

    // 3h. The weight gradient: the drag from full to empty, with the two lines the ramp runs between.
    editor.weightGradient?.let { (from, to) ->
        val axis = to - from
        val length = axis.getDistance()
        if (length > 1f) {
            val normal = Offset(-axis.y / length, axis.x / length) * 36f
            val full = weightHeatColor(editor.strength)
            drawLine(Color.Black.copy(alpha = 0.55f), from, to, 3.2f, cap = StrokeCap.Round)
            drawLine(Color.White.copy(alpha = 0.9f), from, to, 1.4f, cap = StrokeCap.Round)
            drawLine(full, from - normal, from + normal, 2f, pathEffect = OverlayDash6_4)
            drawLine(weightHeatColor(0f), to - normal, to + normal, 2f, pathEffect = OverlayDash6_4)
            drawCircle(Color.Black.copy(alpha = 0.7f), 5.2f, from)
            drawCircle(full, 4f, from)
            drawCircle(Color.Black.copy(alpha = 0.7f), 5.2f, to, style = Stroke(2.8f))
            drawCircle(weightHeatColor(0f), 5.2f, to, style = Stroke(1.4f))
        }
    }

    // 4. BRUSH / SMOOTH / INFLATE / weight brush: Shape-aware brush outline following cursor,
    //    or clean solid fixed-point radial gizmo when INFLATE is in PIN mode.
    if (editor.tool == CanvasTool.INFLATE && editor.inflateMode == InflateMode.PIN) {
        val pinCenter = editor.inflatePinScreenCenter(viewport)
        if (pinCenter != null) {
            val sr = (editor.inflatePinRadius * viewport.scale).toFloat().coerceAtLeast(4f)
            val pinTone = if (editor.inflatePinStrength < 0f) colors.warning else colors.accent
            val ringHover = editor.hoveredInflatePinHandle == InflatePinHandle.RADIUS_RING ||
                editor.inflatePinDragHandle == InflatePinHandle.RADIUS_RING
            val centerHover = editor.hoveredInflatePinHandle == InflatePinHandle.CENTER ||
                editor.inflatePinDragHandle == InflatePinHandle.CENTER
            val strengthHover = editor.hoveredInflatePinHandle == InflatePinHandle.STRENGTH_HANDLE ||
                editor.inflatePinDragHandle == InflatePinHandle.STRENGTH_HANDLE

            // Outer solid radius ring with subtle halo for contrast over any artwork.
            drawCircle(MeshLook.Halo, sr, pinCenter, style = Stroke(if (ringHover) 3.4f else 2.6f))
            drawCircle(pinTone.copy(alpha = if (ringHover) 0.95f else 0.78f), sr, pinCenter, style = Stroke(if (ringHover) 1.8f else 1.25f))

            // Subtle inner strength magnitude ring.
            val strengthFraction = abs(editor.inflatePinStrength).coerceIn(0f, 1f)
            if (strengthFraction > 0.02f) {
                drawCircle(pinTone.copy(alpha = 0.35f), sr * strengthFraction, pinCenter, style = Stroke(1f))
            }

            // Fixed center pin point.
            val centerR = if (centerHover) 5.5f else 4.2f
            drawCircle(MeshLook.Halo, centerR + MeshLook.HALO_RIM, pinCenter)
            drawCircle(pinTone, centerR, pinCenter)

            // Top strength drag handle on the radius ring.
            val strengthHandle = editor.inflatePinStrengthHandleScreen(viewport)
            if (strengthHandle != null) {
                val handleR = if (strengthHover) 6f else 4.8f
                drawCircle(MeshLook.Halo, handleR + MeshLook.HALO_RIM, strengthHandle)
                drawCircle(colors.panelElevated, handleR, strengthHandle)
                drawCircle(pinTone, handleR, strengthHandle, style = Stroke(1.6f))
            }
        } else {
            // Unplanted PIN mode preview ring at cursor.
            editor.cursor?.let { cur ->
                val sr = (editor.inflatePinRadius * viewport.scale).toFloat().coerceAtLeast(4f)
                val tone = if (editor.shrinks) colors.warning else colors.accent
                drawCircle(MeshLook.Halo, sr, cur, style = Stroke(2.4f))
                drawCircle(tone.copy(alpha = 0.72f), sr, cur, style = Stroke(1.2f))
                drawCircle(MeshLook.Halo, 3.8f, cur)
                drawCircle(tone, 2.6f, cur)
            }
        }
    } else if (editor.tool in OVERLAY_SHAPED_BRUSH_TOOLS) {
        val center = editor.cursor ?: editor.activeBrushCenter
        center?.let { center ->
            val r = (editor.radius * viewport.scale).toFloat()
            val ring = when {
                editor.tool == CanvasTool.WEIGHT_PAINT -> weightModeColor(editor.weightStrokeModeShown(), colors)
                editor.tool == CanvasTool.INFLATE && editor.shrinks -> colors.warning
                else -> colors.textPrimary
            }

            when (editor.brushShape) {
                BrushShape.CIRCLE -> {
                    if (editor.adjustingBrush) {
                        val samples = 24
                        val stops = Array(samples + 1) { i ->
                            val t = i / samples.toFloat()
                            t to Color.Red.copy(alpha = brushWeight(t * r, r, editor.hardness, editor.brushFalloff, i) * RETUNE_TIP_ALPHA)
                        }
                        drawCircle(
                            brush = Brush.radialGradient(colorStops = stops, center = center, radius = r.coerceAtLeast(1f)),
                            radius = r,
                            center = center,
                        )
                    }
                    drawCircle(Color.Black.copy(alpha = 0.7f), r, center, style = Stroke(3f))
                    drawCircle(ring, r, center, style = Stroke(1.2f))
                    drawCircle(colors.accent.copy(alpha = 0.6f), r * editor.hardness, center, style = Stroke(1f))
                }

                BrushShape.LINE -> {
                    // Infinite line spanning across the entire canvas with influence band width 2 * r
                    val rad = Math.toRadians(editor.brushAngle.toDouble())
                    val cosA = kotlin.math.cos(rad).toFloat()
                    val sinA = kotlin.math.sin(rad).toFloat()
                    val u = Offset(cosA, sinA)
                    val v = Offset(-sinA, cosA)

                    val span = (size.width + size.height) * 2f
                    val p1 = center - u * span
                    val p2 = center + u * span

                    val p1Plus = p1 + v * r; val p2Plus = p2 + v * r
                    val p1Minus = p1 - v * r; val p2Minus = p2 - v * r

                    if (editor.adjustingBrush) {
                        val samples = 24
                        val stops = Array(samples + 1) { i ->
                            val t = i / samples.toFloat()
                            val dist = kotlin.math.abs(t * 2f - 1f) * r
                            t to Color.Red.copy(alpha = brushWeight(dist, r, editor.hardness, editor.brushFalloff, i) * RETUNE_TIP_ALPHA)
                        }
                        val bandBrush = Brush.linearGradient(
                            colorStops = stops,
                            start = center - v * r,
                            end = center + v * r,
                        )
                        val bandPath = Path().apply {
                            moveTo(p1Minus.x, p1Minus.y)
                            lineTo(p1Plus.x, p1Plus.y)
                            lineTo(p2Plus.x, p2Plus.y)
                            lineTo(p2Minus.x, p2Minus.y)
                            close()
                        }
                        drawPath(bandPath, bandBrush)
                    }

                    // Outer influence band boundary lines at distance +r and -r
                    drawLine(Color.Black.copy(alpha = 0.5f), p1Plus, p2Plus, strokeWidth = 2.5f)
                    drawLine(ring.copy(alpha = 0.5f), p1Plus, p2Plus, strokeWidth = 1.2f)
                    drawLine(Color.Black.copy(alpha = 0.5f), p1Minus, p2Minus, strokeWidth = 2.5f)
                    drawLine(ring.copy(alpha = 0.5f), p1Minus, p2Minus, strokeWidth = 1.2f)

                    // Hardness core zone boundary lines
                    if (editor.hardness > 0.05f) {
                        val hr = r * editor.hardness
                        drawLine(colors.accent.copy(alpha = 0.45f), p1 + v * hr, p2 + v * hr, strokeWidth = 1f)
                        drawLine(colors.accent.copy(alpha = 0.45f), p1 - v * hr, p2 - v * hr, strokeWidth = 1f)
                    }

                    // Central infinite axis line
                    drawLine(Color.Black.copy(alpha = 0.8f), p1, p2, strokeWidth = 3f)
                    drawLine(ring, p1, p2, strokeWidth = 1.5f)

                    // Center point & angle pointer
                    drawCircle(ring, 3.5f, center)
                    drawCircle(colors.accent, 2f, center)
                    val dirPointer = center + u * (r.coerceAtLeast(30f) + 12f)
                    drawLine(colors.accent, center, dirPointer, strokeWidth = 1.8f)
                }

                BrushShape.RECTANGLE -> {
                    val h = editor.hardness.coerceIn(0f, 0.95f)
                    val halfW = r.coerceAtLeast(1f)
                    val halfH = (r * editor.brushAspect.coerceIn(0.1f, 10f)).coerceAtLeast(1f)
                    val coreW = halfW * h
                    val coreH = halfH * h
                    val falloff = halfW * (1f - h)

                    rotate(degrees = editor.brushAngle, pivot = center) {
                        val topLeft = Offset(center.x - halfW, center.y - halfH)
                        val rectSize = Size(halfW * 2f, halfH * 2f)
                        val cornerRadius = CornerRadius(falloff, falloff)

                        if (editor.adjustingBrush) {
                            // Real hardness preview: solid red core + the chosen falloff around it
                            val steps = 16
                            for (step in steps downTo 1) {
                                val t = step / steps.toFloat()
                                val curDist = falloff * t
                                val w = coreW + curDist
                                val hStep = coreH + curDist
                                val alpha = editor.brushFalloff.weight(1f - t, step) * RETUNE_TIP_ALPHA
                                drawRoundRect(
                                    color = Color.Red.copy(alpha = alpha),
                                    topLeft = Offset(center.x - w, center.y - hStep),
                                    size = Size(w * 2f, hStep * 2f),
                                    cornerRadius = CornerRadius(curDist, curDist),
                                )
                            }
                            if (h > 0.02f) {
                                drawRect(
                                    color = Color.Red.copy(alpha = RETUNE_TIP_ALPHA),
                                    topLeft = Offset(center.x - coreW, center.y - coreH),
                                    size = Size(coreW * 2f, coreH * 2f),
                                )
                            }
                        }

                        // Outer influence boundary
                        drawRoundRect(Color.Black.copy(alpha = 0.7f), topLeft, rectSize, cornerRadius, style = Stroke(3f))
                        drawRoundRect(ring, topLeft, rectSize, cornerRadius, style = Stroke(1.2f))

                        // Inner core boundary (when hardness > 0)
                        if (h > 0.05f) {
                            drawRect(
                                color = colors.accent.copy(alpha = 0.6f),
                                topLeft = Offset(center.x - coreW, center.y - coreH),
                                size = Size(coreW * 2f, coreH * 2f),
                                style = Stroke(1f),
                            )
                        }
                    }
                    drawCircle(colors.accent, 2.5f, center)
                }
            }
        }
    }

    // 5. PATH_DEFORM: live Catmull-Rom curves + control points (create, select binding, deform)
    if (pathEditable && target != null && target.kind == "mesh") {
        editor.paths().forEach { path ->
            if (editor.drawingPath && path.id == editor.draftPathId) return@forEach
            val local = DeformPathTools.positions(path, target.geometry.points)
            val selected = path.id == editor.activePath
            drawDeformPathCurve(
                screenPoints = editor.screen(
                    DeformPathTools.curve(local, path.points.map { it.corner }, path.closed)
                        .flatMap { listOf(it.first, it.second) }.toFloatArray(),
                    target,
                    viewport,
                ),
                stroke = if (selected) colors.accent else colors.textPrimary,
            )
            editor.screen(local.flatMap { listOf(it.first, it.second) }.toFloatArray(), target, viewport).forEachIndexed { i, p ->
                drawDeformPathHandle(
                    p = p,
                    colors = colors,
                    hovered = i == editor.hoveredPathPoint,
                    active = selected && i == editor.pathPoint,
                )
            }
        }
        // Creation / extend draft: real curve + live width/hardness influence preview
        if (editor.draft.isNotEmpty()) {
            val extending = editor.draftPathId?.let { id -> editor.model.deformPaths.firstOrNull { it.id == id } }
            val rubber = if (editor.drawingPath) {
                editor.cursor?.let { editor.local(it, target, viewport, editor.draft.last()) }
            } else null
            val previewPts = if (rubber != null) editor.draft + rubber else editor.draft
            val closedPreview = editor.pathClosed && previewPts.size >= 3
            if (previewPts.size >= 2) {
                val corners = previewPts.indices.map { i -> extending?.points?.getOrNull(i)?.corner ?: false }
                drawDeformPathCurve(
                    screenPoints = editor.screen(
                        DeformPathTools.curve(previewPts, corners, closedPreview)
                            .flatMap { listOf(it.first, it.second) }.toFloatArray(),
                        target,
                        viewport,
                    ),
                    stroke = colors.accent.copy(alpha = if (rubber != null) 0.9f else 1f),
                )
            }
            val draftScreen = editor.screen(editor.draft.flatMap { listOf(it.first, it.second) }.toFloatArray(), target, viewport)
            val canvasWidth = (extending?.width ?: editor.pathWidth).coerceAtLeast(0f)
            drawDeformPathInfluencePreview(
                centers = draftScreen,
                canvasWidth = canvasWidth,
                hardness = extending?.hardness ?: editor.pathHardness,
                viewport = viewport,
                colors = colors,
            )
            draftScreen.forEach { drawCircle(colors.accent, 4f, it) }
            if (rubber != null) {
                editor.screen(floatArrayOf(rubber.first, rubber.second), target, viewport)
                    .firstOrNull()?.let { tip ->
                        drawDeformPathInfluencePreview(
                            centers = listOf(tip),
                            canvasWidth = canvasWidth,
                            hardness = extending?.hardness ?: editor.pathHardness,
                            viewport = viewport,
                            colors = colors,
                            alphaScale = 0.55f,
                        )
                        drawCircle(colors.accent.copy(alpha = 0.45f), 3.5f, tip)
                    }
            }
        }
    }

    // 6. Marquee selection box / lasso
    if (editor.marquee.isNotEmpty()) {
        val points = editor.marquee
        if (editor.selectionStyle == SelectionStyle.LASSO) {
            val path = Path().apply { moveTo(points[0].x, points[0].y); points.drop(1).forEach { lineTo(it.x, it.y) }; close() }
            drawPath(path, colors.accent.copy(alpha = 0.15f))
            drawPath(path, colors.accent, style = Stroke(1.2f))
        } else {
            val a = points.first(); val b = points.last()
            val origin = Offset(minOf(a.x, b.x), minOf(a.y, b.y))
            val extent = Size(kotlin.math.abs(a.x - b.x), kotlin.math.abs(a.y - b.y))
            drawRect(colors.accent.copy(alpha = 0.15f), origin, extent)
            drawRect(colors.accent, origin, extent, style = Stroke(1.2f))
        }
    }

    // No floating readouts over the artwork. The brush gesture's numbers and the object under the
    // pointer were both drawn here as chips beside the cursor, and both covered the art they were
    // describing — the brush outline and the hovered part's own highlight already say the same
    // thing without a box in the way.
}
