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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.skiaCanvas
import org.jetbrains.skia.BlendMode as SkiaBlendMode
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.VertexMode as SkiaVertexMode
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import kotlin.math.*
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.*
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.MeshWireframeScope
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshTopology

internal class OverlayDrawScratch {
    val plainWireScratch = ArrayList<Offset>(256)
    val boundaryWireScratch = ArrayList<Offset>(128)
    val userWireScratch = ArrayList<Offset>(128)
    val autoWireScratch = ArrayList<Offset>(256)
    val chosenWireScratch = ArrayList<Offset>(64)
    val unselectedPointScratch = ArrayList<Offset>(256)
    val selectedPointScratch = ArrayList<Offset>(256)
    val hoverPillCache = HoverPillLayoutCache()
    val contourCache = MeshContourCache()
}

internal fun DrawScope.drawCanvasOverlayMeshAndFocus(
    editor: CanvasEditor,
    viewport: CanvasViewport,
    colors: io.github.psd2live.ui.theme.ToolColors,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    scratch: OverlayDrawScratch,
    target: CanvasTarget?,
    currentTarget: CanvasTarget?,
    selectedLayerId: String?,
    selectedLayerIds: Set<String>,
    showEditMesh: Boolean,
    meshWireframeScope: MeshWireframeScope,
    showRotation: Boolean,
    guiding: Boolean,
    guideFadeValue: Float,
    guideEnd: Offset?,
) {
    // 1. Mesh wireframe & vertices — same toggle as the global mesh channel, no mode privilege.
    //    Edit draws every mesh it is editing the same way: they are all editable, and a glued point -
    //    one point both meshes share - is drawn once, as the single handle it is.
    val primaryMesh = currentTarget?.takeIf { it.kind == "mesh" }
    val editing = editor.hierarchyMode == EditHierarchyMode.EDIT
    // Simulate holds several meshes like Edit does, and always shows the painted group on them: the
    // weights are what the mode is about, so they do not wait for the mesh toggle.
    val simulating = editor.hierarchyMode == EditHierarchyMode.SIMULATE
    val meshTargets = (when {
        simulating -> editor.weightBindingMeshTargets()
        editing || editor.inElementFocus -> editor.editMeshTargets()
        else -> emptyList()
    }).ifEmpty { listOfNotNull(primaryMesh) }
    val allowMeshWireframe = shouldRenderEditMeshWireframe(editor.hierarchyMode, editor.focusLevel, showEditMesh, meshWireframeScope)
    if ((allowMeshWireframe || simulating) && meshTargets.isNotEmpty()) {
        val screens = meshTargets.associate { it.id to editor.screen(it.geometry.points, it, viewport) }
        val selection = editor.selection
        val gluePair = if (editor.tool == CanvasTool.GLUE) editor.glueMeshPair() else null
        val meshColors = if (editing || simulating) editor.editMeshColors() else emptyMap()
        // Simulate: each mesh's group as it stands (or as the stroke in hand will leave it), and what a
        // press right here would reach - the brush's hover preview.
        val groupWeights = if (simulating) meshTargets.associate { it.id to editor.paintedWeights(it.id) } else emptyMap()
        val weightReach = if (simulating) editor.weightBrushPreview(viewport) else emptyMap()
        val weightTint = weightModeColor(editor.weightStrokeModeShown(), colors)
        val readout = if (simulating && editor.tool == CanvasTool.WEIGHT_PAINT) editor.weightUnderCursor(viewport) else null

        // 1a. Weights washed onto the artwork. The deform brush shows its falloff in red while it is
        //     live, and while Alt + right-drag retunes it, what a press right there would pull - falloff
        //     and connected-only reach included; the glue weight brush shows each side's weld weight in
        //     that side's colour.
        val retuneWeights = when {
            !editor.adjustingBrush -> emptyMap()
            editor.tool in DEFORM_BRUSH_TOOLS -> editor.brushPreviewWeights(viewport)
            editor.tool == CanvasTool.WEIGHT_PAINT -> weightReach
            else -> emptyMap()
        }
        for (t in meshTargets) {
            val pts = screens.getValue(t.id)
            if (pts.isEmpty() || t.indices.isEmpty()) continue
            val brushWeights = editor.activeMeshBrushWeights[t.id]
                ?: editor.activeBrushWeights?.takeIf { t.id == primaryMesh?.id }
                ?: retuneWeights[t.id]
            if (brushWeights != null) {
                drawWeightWash(pts.take(t.count), t.indices, BrushWeightColor) { i ->
                    val w = brushWeights.getOrNull(i) ?: 0f
                    if (w <= 0.0001f) 0f
                    else (if (editor.strength > 0.001f) (w / editor.strength).coerceIn(0f, 1f) else w.coerceIn(0f, 1f)) * 0.62f
                }
            }
            if (simulating) {
                // Blender's weight colours: blue where the group is empty, through green and yellow, to red
                // where it is full. A mesh without the group yet reads as all blue.
                val weights = groupWeights[t.id] ?: FloatArray(t.count)
                drawWeightHeat(pts.take(minOf(t.count, weights.size)), t.indices, weights)
            }
            if (editor.tool == CanvasTool.GLUE && editor.glueSubTool == GlueSubTool.WEIGHT) {
                val shown = when (editor.glueWeightMode) {
                    GlueWeightMode.A -> t.id == gluePair?.first
                    GlueWeightMode.B -> t.id == gluePair?.second
                    GlueWeightMode.BALANCE -> t.id == gluePair?.first || t.id == gluePair?.second
                }
                val weights = if (shown) editor.glueWeights(t.id) else null
                val color = editor.glueRoleColor(t.id)
                if (weights != null && color != null) {
                    drawWeightWash(pts.take(minOf(t.count, weights.size)), t.indices, color) { i -> weights[i] * 0.62f }
                }
            }
        }

        // Preview exactly the edges the brush collected and the reducer will split.
        if (primaryMesh != null && editor.tool == CanvasTool.SUBDIVIDE && editor.subdivideEdges.isNotEmpty()) {
            val pts = screens[primaryMesh.id].orEmpty()
            cachedUniqueEdges(primaryMesh.indices)
                .filter { it in editor.subdivideEdges }
                .forEach { edge ->
                    val a = pts.getOrNull(edge.endpointLow)
                    val b = pts.getOrNull(edge.endpointHigh)
                    if (a != null && b != null) {
                        drawCircle(colors.accent, 2.6f, Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f), style = Stroke(1.2f))
                    }
                }
        }

        if (primaryMesh != null && editor.elementMode == 2) {
            val pts = screens[primaryMesh.id].orEmpty()
            editor.selectedFaces.forEach { face ->
                if (face in 0 until primaryMesh.indices.size / 3) {
                    val corners = (0..2).mapNotNull { pts.getOrNull(primaryMesh.indices[face * 3 + it]) }
                    if (corners.size == 3) {
                        drawSelectedFace(corners[0], corners[1], corners[2], colors.accent)
                    }
                }
            }
        }

        // 1c. Edges. In EDIT mode, render semantic solid vs dashed roles (Boundary / User / Support SOLID;
        //     Automatic CDT fill edges DASHED so deleted cavities and unconnected inserts read instantly).
        for (t in meshTargets) {
            if (simulating && !allowMeshWireframe) continue
            val pts = screens.getValue(t.id)
            val meshColor = meshColors[t.id] ?: MeshLook.Structure
            val primary = t.id == primaryMesh?.id
            val selectedEdges = if (primary && editor.elementMode == 1) editor.selectedEdges else emptySet()
            if (editing) {
                val drawableMesh = editor.model.drawables.firstOrNull { it.id.raw == t.id }?.mesh
                val roles = cachedEdgeRoles(t.indices, drawableMesh?.meshing)
                scratch.boundaryWireScratch.clear()
                scratch.userWireScratch.clear()
                scratch.plainWireScratch.clear()
                scratch.autoWireScratch.clear()
                scratch.chosenWireScratch.clear()
                for ((edge, role) in roles) {
                    val a = pts.getOrNull(edge.endpointLow) ?: continue
                    val b = pts.getOrNull(edge.endpointHigh) ?: continue
                    if (selectedEdges.isNotEmpty() && edge in selectedEdges) {
                        scratch.chosenWireScratch.add(a); scratch.chosenWireScratch.add(b)
                    } else when (role) {
                        MeshEdgeRole.BOUNDARY -> { scratch.boundaryWireScratch.add(a); scratch.boundaryWireScratch.add(b) }
                        MeshEdgeRole.USER -> { scratch.userWireScratch.add(a); scratch.userWireScratch.add(b) }
                        MeshEdgeRole.SUPPORT -> { scratch.plainWireScratch.add(a); scratch.plainWireScratch.add(b) }
                        MeshEdgeRole.AUTOMATIC -> { scratch.autoWireScratch.add(a); scratch.autoWireScratch.add(b) }
                    }
                }
                drawMeshDashedWires(scratch.autoWireScratch, meshColor, width = 1.15f, dashOn = 5f, dashOff = 4.5f, alpha = 0.84f)
                drawMeshWires(scratch.plainWireScratch, meshColor, width = MeshLook.WIRE, alpha = 0.72f)
                drawMeshWires(scratch.userWireScratch, MeshLook.StructureEdge, width = 1.35f, alpha = 0.96f)
                drawMeshWires(scratch.boundaryWireScratch, meshColor, width = 1.45f, alpha = 0.95f)
                drawSelectedWires(scratch.chosenWireScratch, colors.accent)
            } else {
                val edges = cachedUniqueEdges(t.indices)
                scratch.plainWireScratch.clear()
                scratch.chosenWireScratch.clear()
                for (edge in edges) {
                    val a = pts.getOrNull(edge.endpointLow) ?: continue
                    val b = pts.getOrNull(edge.endpointHigh) ?: continue
                    val into = if (selectedEdges.isNotEmpty() && edge in selectedEdges) scratch.chosenWireScratch else scratch.plainWireScratch
                    into.add(a); into.add(b)
                }
                drawMeshWires(scratch.plainWireScratch, meshColor)
                drawSelectedWires(scratch.chosenWireScratch, colors.accent)
            }
        }

        // 1d. Vertices, in the shared look (MeshLook). A glued point is skipped here and drawn once in 1e.
        //     A brush shows what it would move - on hover, and while its stroke is in hand - as a ring on each
        //     point it reaches, as the weight brush does.
        val welds = if (editing) editor.weldGroups() else io.github.psd2live.core.WeldGroups.EMPTY
        val hasWelds = editing && welds.groups.isNotEmpty()
        val hovered = editor.hoveredMeshVertex
        val hoveredGroup = hovered?.let { welds.members(it) }.orEmpty()
        val hoverReach = editor.brushHoverReach(viewport)
        // Soft selection rings the points a drag of the picked ones would carry, by the share each would follow.
        val softReach = editor.softSelectionReach(viewport)
        // The selection brush rings, in the selection's colour, the points a press would take.
        val selectReach = if (editor.tool == CanvasTool.BRUSH_SELECT && !editor.inGesture)
            editor.cursor?.let { it to (editor.radius * viewport.scale).toFloat() } else null
        val useElementStyle = editor.inElementFocus || editing
        for (t in meshTargets) {
            val pts = screens.getValue(t.id)
            val selected = selection[t.id].orEmpty()
            val meshColor = meshColors[t.id] ?: MeshLook.Structure
            val primary = t.id == primaryMesh?.id
            val reach = editor.activeMeshBrushWeights[t.id] ?: editor.activeBrushWeights?.takeIf { primary } ?: hoverReach[t.id]
            val stroked = when (t.id) {
                gluePair?.first -> editor.glueStrokeA
                gluePair?.second -> editor.glueStrokeB
                else -> emptySet()
            }
            if (simulating) {
                val weights = groupWeights[t.id]
                val weightReachHere = weightReach[t.id]
                if (allowMeshWireframe && pts.isNotEmpty()) {
                    drawPoints(pts, PointMode.Points, MeshLook.Halo, (MeshLook.POINT + MeshLook.HALO_RIM) * 2f, StrokeCap.Round)
                }
                pts.forEachIndexed { i, p ->
                    if (allowMeshWireframe) {
                        drawCircle(weightHeatColor(weights?.getOrNull(i) ?: 0f), MeshLook.POINT, p)
                    }
                    if (!editor.adjustingBrush) drawReachRing(p, weightReachHere?.getOrNull(i) ?: 0f, weightTint)
                }
                continue
            }
            scratch.unselectedPointScratch.clear()
            scratch.selectedPointScratch.clear()
            var hoveredPoint: Offset? = null
            var hoveredPointSelected = false
            val hoveredIdxForMesh = when {
                hovered != null -> if (hovered.mesh == t.id) hovered.index else -1
                primary -> editor.hoveredVertex ?: -1
                else -> -1
            }
            val softHere = softReach[t.id]
            val selectCenter = selectReach?.first
            val selectRadiusSq = selectReach?.second?.let { it * it } ?: -1f
            for (i in pts.indices) {
                val p = pts[i]
                if (hasWelds) {
                    val vertex = io.github.psd2live.core.MeshVertex(t.id, i)
                    if (welds.isWelded(vertex) && welds.members(vertex).any { it.mesh in screens }) continue
                }
                val isSelected = i in selected || i in stroked
                if (i == hoveredIdxForMesh) {
                    hoveredPoint = p
                    hoveredPointSelected = isSelected
                } else if (isSelected) {
                    scratch.selectedPointScratch.add(p)
                } else {
                    scratch.unselectedPointScratch.add(p)
                }
                if (reach != null && i < reach.size) {
                    val w = reach[i]
                    if (w > 0.001f) drawReachRing(p, editor.reachShown(w), MeshLook.Reach)
                }
                if (!isSelected && softHere != null && i < softHere.size) {
                    val w = softHere[i]
                    if (w > 0.001f) drawReachRing(p, w, MeshLook.Reach)
                }
                if (selectCenter != null) {
                    val dx = p.x - selectCenter.x
                    val dy = p.y - selectCenter.y
                    if (dx * dx + dy * dy <= selectRadiusSq) drawReachRing(p, 1f, colors.accent)
                }
            }
            drawMeshHandlesRoundBatch(
                unselected = scratch.unselectedPointScratch,
                selected = scratch.selectedPointScratch,
                tone = meshColor,
                accent = colors.accent,
                elementStyle = useElementStyle,
            )
            hoveredPoint?.let { hp ->
                if (useElementStyle) {
                    drawElementVertexHandle(hp, meshColor, colors.accent, selected = hoveredPointSelected, hovered = true)
                } else {
                    drawMeshHandle(hp, meshColor, colors.accent, selected = hoveredPointSelected, hovered = true)
                }
            }
        }

        // 1e. Glued points: one diamond per point, wherever its members sit. Members that drifted
        //     apart (an older glue) are tied with a line so the pull the weld will apply is visible.
        if (editing) {
            for (group in welds.groups) {
                val points = group.mapNotNull { member -> screens[member.mesh]?.getOrNull(member.index) }
                if (points.isEmpty()) continue
                val anchor = points.first()
                points.drop(1).forEach { other ->
                    if ((other - anchor).getDistance() > 1.5f) drawLine(GlueColorWeld.copy(alpha = 0.8f), anchor, other, 1.2f)
                }
                val selected = group.any { it.index in selection[it.mesh].orEmpty() }
                val hot = group.any { it in hoveredGroup } ||
                    group.any { (it.mesh == gluePair?.first && it.index in editor.glueStrokeA) || (it.mesh == gluePair?.second && it.index in editor.glueStrokeB) }
                // The shared point look (MeshLook), in the glue's colour and a diamond's shape.
                val radius = if (selected) 5.2f else 4.2f
                if (hot) {
                    drawCircle(MeshLook.Halo, MeshLook.HOVER_RING + 1.4f, anchor, style = Stroke(3f))
                    drawCircle(Color.White, MeshLook.HOVER_RING + 1.4f, anchor, style = Stroke(1.4f))
                }
                drawGluePoint(if (selected) Color.White else MeshLook.Halo, radius + 1.4f, anchor)
                drawGluePoint(if (selected) colors.accent else GlueColorWeld, radius, anchor)
            }
        }

        // The weight under the pointer: the nearest point is ringed and its value set beside it, small,
        // so the number sits on the point it describes rather than over the art.
        readout?.let { (point, weight) ->
            drawCircle(Color.Black.copy(alpha = 0.7f), 6.2f, point, style = Stroke(3f))
            drawCircle(Color.White, 6.2f, point, style = Stroke(1.3f))
            val layout = textMeasurer.measure(
                text = "%.2f".format(weight),
                style = TextStyle(color = Color.White, fontSize = 10.sp, fontFamily = FontFamily.Monospace),
            )
            val origin = Offset(point.x + 8f, point.y - layout.size.height - 4f)
            drawRoundRect(
                Color.Black.copy(alpha = 0.62f), origin - Offset(3f, 1f),
                Size(layout.size.width + 6f, layout.size.height + 2f), CornerRadius(3f, 3f),
            )
            drawText(layout, topLeft = origin)
        }

        // Dragging guide line. Until the release's fade has frozen its end, it follows the pointer.
        val guideAlpha = if (guiding) 1f else guideFadeValue
        val end = (if (guiding) null else guideEnd) ?: editor.cursor
        if (guideAlpha > 0f && end != null) {
            drawLine(
                color = colors.accent.copy(alpha = 0.6f * guideAlpha),
                start = editor.dragStartPos,
                end = end,
                strokeWidth = 1.5f
            )
        }
    }

    // 2. Warp deformer or Rotation deformer when in DEFORM or EDIT.
    // Rotation interactive guide uses the same showRotation toggle as the global channel.
    if ((editor.hierarchyMode == EditHierarchyMode.DEFORM || editor.hierarchyMode == EditHierarchyMode.EDIT) && target != null && (target.kind == "warp" || target.kind == "rotation")) {
        val pts = editor.screen(target.geometry.points, target, viewport)
        // The warp's lattice: refined solid outer border + subtle low-alpha inner grid, with crisp small square handles.
        fun drawLattice() {
            val columns = target.geometry.columns!! + 1
            val rows = if (columns > 0) pts.size / columns else 0
            if (columns >= 2 && rows >= 2) {
                val innerPath = Path()
                for (r in 1 until rows - 1) {
                    for (c in 0 until columns - 1) {
                        val a = pts[r * columns + c]
                        val b = pts[r * columns + c + 1]
                        innerPath.moveTo(a.x, a.y); innerPath.lineTo(b.x, b.y)
                    }
                }
                for (c in 1 until columns - 1) {
                    for (r in 0 until rows - 1) {
                        val a = pts[r * columns + c]
                        val b = pts[(r + 1) * columns + c]
                        innerPath.moveTo(a.x, a.y); innerPath.lineTo(b.x, b.y)
                    }
                }
                drawPath(innerPath, colors.accent.copy(alpha = 0.34f), style = Stroke(0.75f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                val outerPath = buildWarpPerimeterPath(pts, columns, rows)
                drawSmoothContourPath(outerPath, colors.accent.copy(alpha = 0.90f), strokeWidth = 1.2f, haloAlpha = 0.26f)
            }
            val reach = editor.activeBrushWeights ?: editor.brushHoverReach(viewport)[target.id]
            val softReach = editor.softSelectionReach(viewport)[target.id]
            pts.forEachIndexed { i, p ->
                if (editor.inElementFocus || editing) {
                    drawElementVertexHandle(p, MeshLook.Structure, colors.accent, selected = i in editor.vertices,
                        hovered = i == editor.hoveredVertex, shape = HandleShape.SQUARE)
                } else {
                    drawMeshHandle(p, MeshLook.Structure, colors.accent, selected = i in editor.vertices,
                        hovered = i == editor.hoveredVertex, shape = HandleShape.SQUARE)
                }
                reach?.getOrNull(i)?.let { w -> drawReachRing(p, editor.reachShown(w), MeshLook.Reach) }
                if (i !in editor.vertices) softReach?.getOrNull(i)?.let { w -> drawReachRing(p, w, MeshLook.Reach) }
            }
        }
        if (target.kind == "rotation") {
            if (showRotation && pts.size >= 2) {
                val guide = editor.rotationGuideScreen(target, viewport)
                drawRotationArrow(
                    pivot = guide[0],
                    tip = guide[1],
                    color = colors.accent,
                    tipColor = colors.success,
                    hoveredTip = editor.hoveredVertex == 1 || (editor.inGesture && editor.vertices == setOf(1)),
                    hoveredPivot = editor.hoveredVertex == 0 || (editor.inGesture && editor.vertices.contains(0)),
                    isAltHeld = editor.altHeld,
                )
            }
        } else if (editor.hierarchyMode == EditHierarchyMode.DEFORM && 2 in editor.editLevels) {
            // LEVEL 2: Live2D Cubism-style Bezier Deformer
            editor.ensureBezierState()
            val bState = editor.bezierState
            if (bState != null) {
                if (1 in editor.editLevels) {
                    // The lattice the curves bend, its points picked and moved as at level 1.
                    drawLattice()
                } else {
                    // Subtle solid inner reference lattice: readable without cluttering the Bezier frame.
                    val columns = target.geometry.columns!! + 1
                    val lattice = colors.accent.copy(alpha = 0.28f)
                    val innerPath = Path()
                    pts.indices.forEach { i ->
                        if (i % columns < columns - 1) {
                            innerPath.moveTo(pts[i].x, pts[i].y); innerPath.lineTo(pts[i + 1].x, pts[i + 1].y)
                        }
                        if (i + columns < pts.size) {
                            innerPath.moveTo(pts[i].x, pts[i].y); innerPath.lineTo(pts[i + columns].x, pts[i + columns].y)
                        }
                    }
                    drawPath(innerPath, lattice, style = Stroke(0.75f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }

                fun screenOf(x: Float, y: Float) = editor.screen(floatArrayOf(x, y), target, viewport)[0]
                val bezierCurveColor = colors.accent.copy(alpha = 0.88f)
                val bezierStemColor = colors.textMuted
                // Smooth anti-aliased Bezier curves over a subtle dark halo.
                fun curve(p0: Offset, c0: Offset, c1: Offset, p1: Offset) {
                    val path = Path().apply { moveTo(p0.x, p0.y); cubicTo(c0.x, c0.y, c1.x, c1.y, p1.x, p1.y) }
                    drawPath(path, MeshLook.Halo.copy(alpha = 0.26f), style = Stroke(2.2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    drawPath(path, bezierCurveColor, style = Stroke(1.25f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
                for (r in 0..bState.bezierRows) {
                    for (c in 0 until bState.bezierCols) {
                        val a0 = bState.anchors[r to c] ?: continue
                        val a1 = bState.anchors[r to (c + 1)] ?: continue
                        val p0 = screenOf(a0.x, a0.y)
                        val p1 = screenOf(a1.x, a1.y)
                        val c0 = bState.handles[Triple(r, c, BezierHandleDir.RIGHT)]?.let { screenOf(it.x, it.y) } ?: (p0 + (p1 - p0) / 3f)
                        val c1 = bState.handles[Triple(r, c + 1, BezierHandleDir.LEFT)]?.let { screenOf(it.x, it.y) } ?: (p1 - (p1 - p0) / 3f)
                        curve(p0, c0, c1, p1)
                    }
                }
                for (r in 0 until bState.bezierRows) {
                    for (c in 0..bState.bezierCols) {
                        val a0 = bState.anchors[r to c] ?: continue
                        val a1 = bState.anchors[(r + 1) to c] ?: continue
                        val p0 = screenOf(a0.x, a0.y)
                        val p1 = screenOf(a1.x, a1.y)
                        val c0 = bState.handles[Triple(r, c, BezierHandleDir.BOTTOM)]?.let { screenOf(it.x, it.y) } ?: (p0 + (p1 - p0) / 3f)
                        val c1 = bState.handles[Triple(r + 1, c, BezierHandleDir.TOP)]?.let { screenOf(it.x, it.y) } ?: (p1 - (p1 - p0) / 3f)
                        curve(p0, c0, c1, p1)
                    }
                }

                // Show Bezier tangent handles for any persistently selected, active, or hover-corridor anchor
                // so handles stay visible and clickable after clicking an anchor or sliding from an anchor to its handle.
                val revealedAnchors = editor.revealedBezierAnchors()
                if (revealedAnchors.isNotEmpty()) {
                    bState.handles.forEach { (key, handle) ->
                        val owner = key.first to key.second
                        if (owner !in revealedAnchors) return@forEach
                        val anchor = bState.anchors[owner] ?: return@forEach
                        val ap = screenOf(anchor.x, anchor.y)
                        val hp = screenOf(handle.x, handle.y)
                        val lit = editor.hoveredBezierHandle == key || editor.activeBezierHandle == key
                        drawLine(
                            color = if (lit) colors.accent.copy(alpha = 0.90f) else bezierStemColor.copy(alpha = 0.65f),
                            start = ap,
                            end = hp,
                            strokeWidth = 1.0f,
                            cap = StrokeCap.Round,
                        )
                        val r = if (lit) 4.4f else 3.6f
                        val diamond = Path().apply {
                            moveTo(hp.x, hp.y - r)
                            lineTo(hp.x + r, hp.y)
                            lineTo(hp.x, hp.y + r)
                            lineTo(hp.x - r, hp.y)
                            close()
                        }
                        drawPath(diamond, MeshLook.Halo.copy(alpha = 0.35f), style = Stroke(2.0f, join = StrokeJoin.Round))
                        drawPath(diamond, if (lit) colors.accent else colors.panelElevated)
                        drawPath(diamond, if (lit) colors.textPrimary else colors.accent, style = Stroke(1.05f, join = StrokeJoin.Round))
                    }
                }

                // Anchors: crisp minimal 4.2-5dp circles with subtle 1.1dp stroke; selected anchor stays accented.
                bState.anchors.forEach { (key, anchor) ->
                    val ap = screenOf(anchor.x, anchor.y)
                    val lit = editor.hoveredBezierAnchor == key || editor.activeBezierAnchor == key || editor.selectedBezierAnchor == key
                    val r = if (lit) 5.0f else 4.2f
                    drawCircle(MeshLook.Halo.copy(alpha = 0.32f), r + 0.9f, ap)
                    drawCircle(if (lit) colors.accent else colors.panelElevated, r, ap)
                    drawCircle(if (lit) colors.textPrimary else colors.accent, r, ap, style = Stroke(1.1f))
                }
            }
        } else {
            drawLattice()
        }
    }

    // 3. Unified Transform-Warp Cage (or rigid TransformBox fallback for Rotation Deformers):
    //    replaces the old overlapping TransformBox + modal TemporaryWarp with one modeless component.
    if (editor.drawsTransformBox) {
        val localVertexBox = editor.inElementFocus || editor.hierarchyMode == EditHierarchyMode.EDIT
        val cage = editor.activeTransformCage()
        if (cage != null) {
            val activeOrHovered = if (editor.inGesture && editor.activeCageHandle != CageHandle.None) {
                editor.activeCageHandle
            } else {
                editor.hoveredCageHandle
            }
            drawTransformCage(
                cage = cage,
                viewport = viewport,
                hovered = activeOrHovered,
                selectedAnchor = editor.selectedCageAnchor,
                revealedAnchors = editor.revealedCageAnchors(),
                colors = colors,
                axis = editor.axis.takeIf { editor.inGesture },
                pointer = editor.cursor,
                active = editor.inGesture,
                localVertexBox = localVertexBox,
            )
        } else {
            editor.transformFrame(viewport)?.let { frame ->
                if (localVertexBox) {
                    val b = frame.bounds
                    rotate(frame.angleDeg, frame.pivot) {
                        val tl = Offset(b.minX, b.minY)
                        val sz = Size(b.width, b.height)
                        drawRect(MeshLook.Halo.copy(alpha = 0.24f), tl, sz, style = Stroke(2.0f, join = StrokeJoin.Round))
                        drawRect(colors.accent.copy(alpha = 0.72f), tl, sz, style = Stroke(1.1f, join = StrokeJoin.Round))
                    }
                }
                drawTransformBox(
                    frame,
                    editor.hoveredHandle,
                    colors,
                    axis = editor.axis.takeIf { editor.inGesture },
                    pointer = editor.cursor,
                    outline = !localVertexBox,
                    active = editor.inGesture,
                )
            }
        }
        // The drag's numbers beside the pointer, in the brush readout's pill.
        val readout = editor.transformReadout(viewport)
        val cur = editor.cursor
        if (readout != null && cur != null) {
            val layout = textMeasurer.measure(readout, TextStyle(color = colors.textPrimary, fontSize = 11.sp, fontFamily = FontFamily.Monospace))
            drawCursorPill(
                layout = layout,
                origin = Offset(cur.x + 18f, cur.y + 14f),
                padX = 7f,
                padY = 3f,
                cornerRadius = 5f,
                backgroundColor = colors.panelElevated.copy(alpha = 0.94f),
                borderColor = colors.divider,
                shadowAlpha = 0.3f,
            )
        }
    }

    // 3a. Object Focus & SELECT mode: smooth, crisp selection silhouette for EVERY selected object
    // (both single-select and multi-select, with primary slightly more prominent than secondary items).
    val selectedObjIds = effectiveSelectedLayerIds(
        allowSelectionChrome = true,
        mode = io.github.psd2live.ui.state.CanvasMode.EDIT,
        editorObjectMode = editor.objectMode,
        editorObjects = editor.objects,
        selectedLayerId = selectedLayerId,
        selectedLayerIds = selectedLayerIds,
    )
    if ((editor.inObjectFocus || editor.hierarchyMode == EditHierarchyMode.SELECT) && selectedObjIds.isNotEmpty()) {
        val orderedSelection = selectedObjIds.sortedBy { id -> if (id == selectedLayerId) 1 else 0 }
        for (layerId in orderedSelection) {
            val item = editor.target(editor.model, layerId, null) ?: continue
            val isPrimary = layerId == selectedLayerId || (selectedLayerId == null && selectedObjIds.size == 1)
            if (item.kind == "rotation") {
                if (!editor.drawsTransformBox) {
                    val guide = editor.rotationGuideScreen(item, viewport)
                    if (guide.size >= 2) {
                        drawRotationArrow(
                            pivot = guide[0],
                            tip = guide[1],
                            color = if (isPrimary) colors.accent else colors.accent.copy(alpha = 0.60f),
                            tipColor = colors.success,
                        )
                    }
                }
                continue
            }
            val points = editor.screen(item.geometry.points, item, viewport)
            if (points.isEmpty()) continue
            val strokeTone = if (isPrimary) colors.accent else colors.accent.copy(alpha = 0.60f)
            val fillTone = if (isPrimary) colors.accent.copy(alpha = 0.05f) else colors.accent.copy(alpha = 0.03f)
            val strokeW = if (isPrimary) 1.5f else 1.25f
            val haloA = if (isPrimary) 0.26f else 0.18f
            val glowA = if (isPrimary) 0.18f else 0.10f
            drawTargetContour(
                target = item,
                points = points,
                viewport = viewport,
                editor = editor,
                contourCache = scratch.contourCache,
                strokeColor = strokeTone,
                fillColor = fillTone,
                strokeWidth = strokeW,
                haloAlpha = haloA,
                glowAlpha = glowA,
                includeFallbackRect = true,
            )
        }
    }

    // 3a'. Object Focus hover preview & live Pick Menu candidate outline (clean solid smooth contours, never dashed).
    //      Deform brushes render their lighter contour + outside-ring name pill in 3a'' instead.
    if (editor.inObjectFocus && !editor.inGesture && editor.tool !in DEFORM_BRUSH_TOOLS) {
        val previewPick = editor.pickMenuHovered ?: editor.hoveredPick
        if (previewPick != null) {
            val fromMenu = editor.pickMenuHovered != null
            val alreadySelected = !fromMenu && previewPick.layerId != null && previewPick.layerId in selectedObjIds
            val previewTarget = if (alreadySelected) null else editor.target(editor.model, previewPick.layerId, previewPick.deformerId)
            if (previewTarget != null) {
                val pts = editor.screen(previewTarget.geometry.points, previewTarget, viewport)
                val tone = if (fromMenu) colors.accent.copy(alpha = 0.90f) else colors.accent.copy(alpha = 0.72f)
                val hoverFill = if (fromMenu) colors.accent.copy(alpha = 0.05f) else null
                val strokeW = if (fromMenu) 1.5f else 1.25f
                drawTargetContour(
                    target = previewTarget,
                    points = pts,
                    viewport = viewport,
                    editor = editor,
                    contourCache = scratch.contourCache,
                    strokeColor = tone,
                    fillColor = hoverFill,
                    strokeWidth = strokeW,
                    haloAlpha = 0.24f,
                    glowAlpha = if (fromMenu) 0.16f else 0f,
                )
            }
            val cur = editor.cursor
            val hoverInfo = if (!fromMenu && editor.pickMenu == null) editor.hoveredObjectInfo() else null
            if (cur != null && hoverInfo != null) {
                val (objName, objKind) = hoverInfo
                val kindLabel = when (objKind) {
                    PickCandidateKind.MESH -> tr("editor.pickKind.mesh")
                    PickCandidateKind.WARP -> tr("editor.pickKind.warp")
                    PickCandidateKind.ROTATION -> tr("editor.pickKind.rotation")
                }
                val layout = scratch.hoverPillCache.measure(
                    textMeasurer,
                    "$objName · $kindLabel",
                    TextStyle(color = colors.textPrimary, fontSize = 10.5.sp),
                )
                val padX = 7f; val padY = 3f
                val extent = Size(layout.size.width + padX * 2f, layout.size.height + padY * 2f)
                val ox = (cur.x + 14f).coerceIn(8f, (size.width - extent.width - 8f).coerceAtLeast(8f))
                val oy = (cur.y - extent.height - 10f).coerceIn(8f, (size.height - extent.height - 8f).coerceAtLeast(8f))
                drawCursorPill(
                    layout = layout,
                    origin = Offset(ox, oy),
                    padX = padX,
                    padY = padY,
                    cornerRadius = 4f,
                    backgroundColor = colors.panelElevated.copy(alpha = 0.92f),
                    borderColor = colors.divider,
                    shadowAlpha = 0.25f,
                )
            }
        }
    }

    // 3a''. In-edit & brush ArtMesh hover preview: smooth solid contour of another ArtMesh, plus a compact
    //       name pill cleanly outside the brush ring when using Deform / Weight / Paint brushes so in-place
    //       target switching is unmistakable.
    val brushHoverActive = !editor.inGesture && (
        editor.tool in DEFORM_BRUSH_TOOLS ||
            (editor.hierarchyMode == EditHierarchyMode.SIMULATE && editor.tool in WEIGHT_TOOLS) ||
            (editor.hierarchyMode == EditHierarchyMode.PAINT && editor.tool in PAINT_BRUSH_TOOLS)
        )
    if ((editor.inElementFocus || editor.hierarchyMode == EditHierarchyMode.EDIT || brushHoverActive) && !editor.inGesture) {
        val hoverLayerId = editor.hoveredPick?.layerId
        if (hoverLayerId != null && hoverLayerId !in editor.activeEditMeshLayerIds()) {
            val previewTarget = editor.target(editor.model, hoverLayerId, null)?.takeIf { it.kind == "mesh" }
            if (previewTarget != null) {
                val pts = editor.screen(previewTarget.geometry.points, previewTarget, viewport)
                if (pts.isNotEmpty() && previewTarget.indices.isNotEmpty()) {
                    val contour = scratch.contourCache.meshPath(previewTarget.id, previewTarget.geometry.points, previewTarget.indices, pts, viewport)
                    drawSmoothContourPath(
                        contour,
                        colors.accent.copy(alpha = if (brushHoverActive) 0.48f else 0.72f),
                        strokeWidth = if (brushHoverActive) 1.15f else 1.25f,
                        haloAlpha = if (brushHoverActive) 0.16f else 0.24f,
                    )
                    if (brushHoverActive) {
                        val cur = editor.cursor
                        val name = previewTarget.geometry.name.ifBlank { previewTarget.id }
                        if (cur != null && name.isNotBlank()) {
                            val layout = scratch.hoverPillCache.measure(
                                textMeasurer,
                                name,
                                TextStyle(color = colors.textPrimary, fontSize = 10.sp),
                            )
                            val brushScreenR = when {
                                editor.hierarchyMode == EditHierarchyMode.PAINT -> (editor.paintSize * 0.5f * viewport.scale).toFloat()
                                else -> (editor.radius * viewport.scale).toFloat()
                            }.coerceIn(12f, 96f)
                            val padX = 6f; val padY = 2.5f
                            val extent = Size(layout.size.width + padX * 2f, layout.size.height + padY * 2f)
                            val ox = (cur.x + brushScreenR + 10f).coerceIn(8f, (size.width - extent.width - 8f).coerceAtLeast(8f))
                            val oy = (cur.y - extent.height * 0.5f).coerceIn(8f, (size.height - extent.height - 8f).coerceAtLeast(8f))
                            drawCursorPill(
                                layout = layout,
                                origin = Offset(ox, oy),
                                padX = padX,
                                padY = padY,
                                cornerRadius = 4f,
                                backgroundColor = colors.panelElevated.copy(alpha = 0.88f),
                                borderColor = colors.accent.copy(alpha = 0.45f),
                                shadowAlpha = 0.22f,
                            )
                        }
                    }
                }
            }
        }
    }

    // Selection silhouettes in Object Focus / SELECT are rendered in 3a above for all selected objects.

}
