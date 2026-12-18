package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.DeformPathTools
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.rig.model.*
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.eval.DrawableSpaceMapping
import io.github.psd2live.rig.model.buildRigDeformerWorlds
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Probe the actual parent cascade, rather than drawing undeformed rectangles. */
internal object RigInformationOverlay {
    /**
     * Active deformer hierarchy chain for the current selection: the selected deformer (if any),
     * the parent deformer(s) of any selected drawables, and all of their ancestor deformers up to root.
     */
    fun activeHierarchyDeformerIds(
        model: PuppetModel,
        selectedDeformerId: String?,
        selectedDrawableIds: Set<String> = emptySet(),
        parentOverrides: Map<String, String?> = emptyMap(),
        layerParentDeformers: Set<String> = emptySet(),
    ): Set<String> {
        if (selectedDeformerId == null && selectedDrawableIds.isEmpty() && layerParentDeformers.isEmpty()) {
            return emptySet()
        }
        val deformerParentById = model.deformers.associate { d ->
            val parent = if (d.id.raw in parentOverrides) parentOverrides[d.id.raw] else d.parent?.raw
            d.id.raw to parent
        }
        val result = LinkedHashSet<String>()
        fun addAncestors(startId: String) {
            var cur: String? = startId
            while (cur != null && cur in deformerParentById && result.add(cur)) {
                cur = deformerParentById[cur]
            }
        }
        if (selectedDeformerId != null) addAncestors(selectedDeformerId)
        for (parentId in layerParentDeformers) addAncestors(parentId)
        if (selectedDrawableIds.isNotEmpty()) {
            val drawablesById = model.drawables.associateBy { it.id.raw }
            for (drawableId in selectedDrawableIds) {
                val parent = if (drawableId in parentOverrides) {
                    parentOverrides[drawableId]
                } else {
                    drawablesById[drawableId]?.parentDeformerId?.raw
                }
                if (parent != null) addAncestors(parent)
            }
        }
        return result
    }

    fun warpPoints(model: PuppetModel, parameters: Map<ParameterId, Float>, ids: Set<String>): Map<String, FloatArray> {
        val warps = model.deformers.filterIsInstance<Deformer.Warp>().filter { it.id.raw in ids }
        if (warps.isEmpty()) return emptyMap()
        val probes = warps.map { w ->
            val points = FloatArray((w.rows+1)*(w.columns+1)*2)
            for(r in 0..w.rows) for(c in 0..w.columns) { val i=(r*(w.columns+1)+c)*2; points[i]=c.toFloat()/w.columns; points[i+1]=r.toFloat()/w.rows }
            Drawable(DrawableId("__overlay_${w.id.raw}"), w.name, w.id, BlendMode.Normal, emptyList(),
                DrawableMesh(points, FloatArray(points.size), intArrayOf()), null)
        }
        val geometry = RigDeformationEvaluator().evaluate(model.copy(drawables=probes, glues=emptyList()).withDerivedRenderRoot(), parameters)
        return warps.zip(probes).mapNotNull { (warp,probe) -> geometry.worldPositions[probe.id]?.let { warp.id.raw to it } }.toMap()
    }

    /** Each shown warp's lattice and the look it is drawn in; the Java2D and GPU guides both draw from this. */
    fun warpLayers(
        model: PuppetModel,
        points: Map<String, FloatArray>,
        ids: Set<String>,
        selectedDeformerId: String?,
        hoveredDeformerId: String?,
        dimUnselected: Boolean,
    ): List<WarpLayer> {
        return model.deformers.filterIsInstance<Deformer.Warp>().filter { it.id.raw in ids }.mapNotNull { w ->
            val p = points[w.id.raw] ?: return@mapNotNull null
            val isSelected = selectedDeformerId != null && w.id.raw == selectedDeformerId
            val isHovered = hoveredDeformerId != null && w.id.raw == hoveredDeformerId && !isSelected
            // Nothing selected means every warp is "unselected", so the whole rig guide fades to a
            // background hint instead of covering the artwork.
            val isDimmed = dimUnselected && !isSelected && !isHovered
            val baseColor = ComponentPalette.strong(w.id.raw)
            WarpLayer(
                warp = w,
                points = p,
                baseColor = baseColor,
                wireColor = when {
                    isSelected -> baseColor.brighter()
                    // Hover is white across the canvas: the thing a click would take.
                    isHovered -> Color(255, 255, 255, 235)
                    // The faded guide was faint enough to read as absent, which made an unselected rig
                    // look like it had no deformers at all. It stays a background hint, just a legible one.
                    isDimmed -> Color(baseColor.red, baseColor.green, baseColor.blue, 90)
                    else -> baseColor
                },
                strokeWidth = when {
                    isSelected -> 2.2f
                    isHovered -> 1.8f
                    isDimmed -> 0.7f
                    else -> 1.3f
                },
                pointRadius = if (isSelected || isHovered) 3 else if (isDimmed) 1 else 2,
                isActive = isSelected || isHovered,
                isDimmed = isDimmed,
            )
        }
    }

    fun paint(
        g: Graphics2D,
        model: PuppetModel,
        parameters: Map<ParameterId, Float>,
        viewport: CanvasViewport,
        ids: Set<String>,
        labels: Boolean = true,
        pointIndices: Boolean = false,
        selectedDeformerId: String? = null,
        hoveredDeformerId: String? = null,
        dimUnselected: Boolean = false,
        pointsById: Map<String, FloatArray>? = null,
    ) {
        if (ids.isEmpty()) return
        val points = pointsById ?: warpPoints(model, parameters, ids)
        // Laid out once for the whole pass, because a mark's size depends on what else shares its corner.
        val corners = RigCanvasSupport.deformerCorners(RigCanvasSupport.deformerOutlines(model, points), viewport)
        val layers = warpLayers(model, points, ids, selectedDeformerId, hoveredDeformerId, dimUnselected)

        // Pass 1: the rig itself - every lattice, every control point, every corner mark.
        for (layer in layers) {
            val w = layer.warp
            val p = layer.points
            fun x(i: Int) = viewport.x(p[i * 2]).toInt()
            fun y(i: Int) = viewport.yFromWorld(p[i * 2 + 1]).toInt()
            g.color = layer.wireColor
            g.stroke = BasicStroke(layer.strokeWidth)
            for (r in 0..w.rows) for (c in 0..w.columns) {
                val i = r * (w.columns + 1) + c
                if (c < w.columns) g.drawLine(x(i), y(i), x(i + 1), y(i + 1))
                if (r < w.rows) g.drawLine(x(i), y(i), x(i + w.columns + 1), y(i + w.columns + 1))
                g.fillOval(x(i) - layer.pointRadius, y(i) - layer.pointRadius, layer.pointRadius * 2, layer.pointRadius * 2)
            }

            // The deformer's own corner mark, drawn here — in the same pass, off the same points, under
            // the same colour and the same dimming as the lattice above. That is the whole of what makes
            // it part of the deformer rather than a layer sitting on top of it: it has no lifecycle of its
            // own to fall out of step, so it cannot outlive the deformer it belongs to or stay bright
            // while the deformer it belongs to fades.
            corners[w.id.raw]?.let {
                RigCanvasSupport.paintDeformerCorner(g, it, layer.accent(), layer.isDimmed)
            }
        }

        // Pass 2: all of the text, after all of the rig. Drawn inside the loop above - which is where it
        // used to be - a label is covered by the NEXT deformer's lattice, so a deformer's own name could
        // sit under the very lines it names and a rig with labels switched on would still read as
        // unlabelled. Text is a tier above the geometry, not a part of it.
        for (layer in layers) {
            if (layer.isDimmed) continue
            val w = layer.warp
            val p = layer.points
            fun x(i: Int) = viewport.x(p[i * 2]).toInt()
            fun y(i: Int) = viewport.yFromWorld(p[i * 2 + 1]).toInt()

            g.color = layer.wireColor
            if (pointIndices) {
                for (r in 0..w.rows) for (c in 0..w.columns) {
                    val i = r * (w.columns + 1) + c
                    g.drawString(i.toString(), x(i) + 3, y(i) - 3)
                }
            }
            if (labels) {
                val label = "${w.name} [${w.id.raw}] ${w.columns}×${w.rows}"
                val left = x(0).coerceAtLeast(0)
                val baseline = y(0).coerceAtLeast(16)
                g.color = Color(20, 20, 24, 220)
                g.fillRect(left, baseline - 14, g.fontMetrics.stringWidth(label) + 6, 17)
                g.color = layer.wireColor
                g.drawString(label, left + 3, baseline)
            }
        }
    }

    /**
     * One deformer's resolved appearance for a paint pass: its geometry, the colour every part of it is
     * drawn in, and the flags that decide whether the text above it is drawn at all.
     *
     * Derived once and reused by both passes, so that the label cannot end up under a different colour or
     * a different dimming than the lattice it belongs to - the two would then be able to disagree about
     * which deformer is selected.
     */
    typealias WarpLayer = io.github.psd2live.rig.model.WarpLayer

    /**
     * Global rotation-deformer channel: pivot→tip needles in the same parent-composed space the
     * deform-mode overlay uses. Bounding boxes of descendant meshes are not a rotation guide.
     */
    fun paintRotations(
        g: Graphics2D,
        model: PuppetModel,
        parameters: Map<ParameterId, Float>,
        viewport: CanvasViewport,
        ids: Set<String>,
        labels: Boolean = true,
        selectedDeformerId: String? = null,
        hoveredDeformerId: String? = null,
        dimUnselected: Boolean = false,
    ) {
        if (ids.isEmpty()) return
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        for (needle in rotationNeedles(model, parameters, viewport, ids, selectedDeformerId, hoveredDeformerId, dimUnselected)) {
            paintRotationNeedle(g, needle.pivot.x, needle.pivot.y, needle.tip.x, needle.tip.y, needle.color, needle.dimmed)
            if (labels && !needle.dimmed) {
                val label = "${needle.rotation.name} [${needle.rotation.id.raw}]"
                val left = needle.pivot.x.toInt().coerceAtLeast(0)
                val baseline = (needle.pivot.y - 10f).toInt().coerceAtLeast(16)
                g.color = Color(20, 20, 24, 220)
                g.fillRect(left, baseline - 14, g.fontMetrics.stringWidth(label) + 6, 17)
                g.color = needle.color
                g.drawString(label, left + 3, baseline)
            }
        }
    }

    /** One rotation guide: its pivot and tip on screen and the colour it is drawn in. */
    typealias RotationNeedle = io.github.psd2live.rig.model.RotationNeedle

    /** The rotation needles [paintRotations] draws, for the GPU guides to draw alike. */
    fun rotationNeedles(
        model: PuppetModel,
        parameters: Map<ParameterId, Float>,
        viewport: CanvasViewport,
        ids: Set<String>,
        selectedDeformerId: String?,
        hoveredDeformerId: String?,
        dimUnselected: Boolean,
    ): List<RotationNeedle> {
        if (ids.isEmpty()) return emptyList()
        val pose = parameters.mapKeys { it.key.raw }
        val defaults = model.parameters.associate { it.id to it.default }
        val paramValue: (ParameterId) -> Float = { id -> parameters[id] ?: defaults[id] ?: 0f }
        val worlds = buildRigDeformerWorlds(model.deformers, paramValue, { defaults[it] ?: 0f })
        val out = ArrayList<RotationNeedle>()
        for (rotation in model.deformers.filterIsInstance<Deformer.Rotation>()) {
            if (rotation.id.raw !in ids) continue
            val geo = runCatching { RigGeometryTools.geometry(model, "rotation", rotation.id.raw, pose) }.getOrNull()
                ?: continue
            val local = geo.points
            if (local.size < 4) continue
            val mapping = DrawableSpaceMapping(rotation.parent?.let { worlds[it] })
            val projection = RotationGuideFrame(RenderPoint(local[0], local[1]), mapping) { x, y ->
                RenderPoint(viewport.x(x).toFloat(), viewport.yFromWorld(y).toFloat())
            }
            val pivot = projection.toScreen(RenderPoint(local[0], local[1]))
            val tip = projection.toScreen(RenderPoint(local[2], local[3]))

            val isSelected = selectedDeformerId != null && rotation.id.raw == selectedDeformerId
            val isHovered = hoveredDeformerId != null && rotation.id.raw == hoveredDeformerId && !isSelected
            val isDimmed = dimUnselected && !isSelected && !isHovered
            val baseColor = ComponentPalette.strong(rotation.id.raw)
            val color = when {
                isSelected -> baseColor.brighter()
                isHovered -> Color(0, 210, 255, 230)
                isDimmed -> Color(baseColor.red, baseColor.green, baseColor.blue, 90)
                else -> baseColor
            }
            out += RotationNeedle(rotation, pivot, tip, color, isDimmed)
        }
        return out
    }

    /** Compact Graphics2D stand-in for the Compose deform-mode needle. */
    private fun paintRotationNeedle(
        g: Graphics2D,
        px: Float,
        py: Float,
        tx: Float,
        ty: Float,
        color: Color,
        dimmed: Boolean,
    ) {
        val dx = tx - px
        val dy = ty - py
        val length = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1e-3f)
        val ux = dx / length
        val uy = dy / length
        val rootR = min(11f, max(8.5f, length * 0.10f))
        val tipR = min(4.5f, max(3.2f, rootR * 0.45f))
        val angle = atan2(dy.toDouble(), dx.toDouble())
        val perpX = (-sin(angle)).toFloat()
        val perpY = cos(angle).toFloat()

        val needle = Path2D.Float().apply {
            moveTo(tx + perpX * tipR, ty + perpY * tipR)
            lineTo(px + perpX * rootR, py + perpY * rootR)
            lineTo(px - perpX * rootR, py - perpY * rootR)
            lineTo(tx - perpX * tipR, ty - perpY * tipR)
            closePath()
        }
        // Caps at both ends so the taper reads as a capsule rather than a diamond.
        val tipCap = Ellipse2D.Float(tx - tipR, ty - tipR, tipR * 2f, tipR * 2f)
        val rootCap = Ellipse2D.Float(px - rootR, py - rootR, rootR * 2f, rootR * 2f)

        val fill = if (dimmed) color else Color(color.red, color.green, color.blue, 224)
        g.color = Color(0, 0, 0, if (dimmed) 20 else 64)
        g.translate(0.0, 1.2)
        g.fill(needle); g.fill(tipCap); g.fill(rootCap)
        g.translate(0.0, -1.2)

        g.color = fill
        g.fill(needle); g.fill(tipCap); g.fill(rootCap)
        g.color = Color(255, 255, 255, if (dimmed) 40 else 200)
        g.stroke = BasicStroke(1.1f)
        g.draw(needle); g.draw(tipCap); g.draw(rootCap)

        // Pivot hub
        val hub = if (dimmed) 2.2f else 4.2f
        g.color = Color(0, 0, 0, if (dimmed) 30 else 90)
        g.fill(Ellipse2D.Float(px - hub * 0.55f, py - hub * 0.55f + 0.8f, hub * 1.1f, hub * 1.1f))
        g.color = Color.WHITE
        g.fill(Ellipse2D.Float(px - hub * 0.5f, py - hub * 0.5f, hub, hub))
        g.color = color
        g.fill(Ellipse2D.Float(px - hub * 0.28f, py - hub * 0.28f, hub * 0.56f, hub * 0.56f))
    }

    /**
     * One deform path as the guides draw it: its points and curve on screen, which points are corners, and the
     * look its selection, hover and dimming give it. Shared by the Java2D and GPU guides.
     */
    typealias DeformPathLook = io.github.psd2live.rig.model.DeformPathLook

    fun deformPathLooks(
        model: PuppetModel,
        geometry: RigDeformedGeometry?,
        viewport: CanvasViewport,
        pathIds: Set<String>,
        showWidth: Boolean = false,
        showHardness: Boolean = false,
        showRadius: Boolean = false,
        selectedPathId: String? = null,
        selectedPathIds: Set<String> = emptySet(),
        hoveredPathId: String? = null,
        hoveredPathIds: Set<String> = emptySet(),
        dimUnselected: Boolean = false,
    ): List<DeformPathLook> {
        if (pathIds.isEmpty()) return emptyList()
        val allPaths = model.deformPaths
        val targets = if (pathIds.contains("*")) {
            allPaths
        } else {
            allPaths.filter { path ->
                path.id in pathIds ||
                    (pathIds.contains("L2") && path.editLevel == 2) ||
                    (pathIds.contains("L3") && path.editLevel == 3) ||
                    (pathIds.contains("level:2") && path.editLevel == 2) ||
                    (pathIds.contains("level:3") && path.editLevel == 3)
            }
        }
        val out = ArrayList<DeformPathLook>()
        for (path in targets) {
            val drawable = model.drawables.firstOrNull { it.id == path.drawableId } ?: continue
            val mesh = drawable.mesh ?: continue
            val positions = geometry?.worldPositions?.get(path.drawableId) ?: mesh.positions
            val points = try {
                DeformPathTools.positions(path, positions)
            } catch (e: Exception) {
                continue
            }
            if (points.size < 2) continue

            val isSelected = selectedPathIds.contains(path.id) || (selectedPathId != null && path.id == selectedPathId)
            val isHovered = hoveredPathIds.contains(path.id) || (hoveredPathId != null && path.id == hoveredPathId && !isSelected)
            val isDimmed = dimUnselected && !isSelected && !isHovered

            val baseColor = ComponentPalette.strong("path_${path.id}")
            val curveColor = when {
                isSelected -> Color(0, 230, 118)
                isHovered -> Color(0, 220, 255)
                isDimmed -> Color(baseColor.red, baseColor.green, baseColor.blue, 45)
                else -> baseColor
            }
            val strokeWidth = when {
                isSelected -> 2.8f
                isHovered -> 2.2f
                isDimmed -> 0.8f
                else -> 1.8f
            }
            val screenPoints = points.map { (wx, wy) ->
                viewport.x(wx).toFloat() to viewport.yFromWorld(wy).toFloat()
            }
            val curvePoints = DeformPathTools.curve(screenPoints, path.points.map { it.corner }, path.closed)
            val drawWidth = (showWidth || showRadius) && path.width > 0f && !isDimmed
            val drawHardness = (showHardness || showRadius) && path.width > 0f && path.hardness > 0f && !isDimmed
            val outerRadiusPx = (path.safeWidth * viewport.scale).toFloat()
            out += DeformPathLook(path, screenPoints, curvePoints, isSelected, isHovered, isDimmed, curveColor, strokeWidth,
                drawWidth, drawHardness, outerRadiusPx, outerRadiusPx * (path.safeHardness / 100f))
        }
        return out
    }

    fun paintDeformPaths(
        g: Graphics2D,
        model: PuppetModel,
        geometry: RigDeformedGeometry?,
        viewport: CanvasViewport,
        pathIds: Set<String>,
        labels: Boolean = false,
        pointIndices: Boolean = false,
        showWidth: Boolean = false,
        showHardness: Boolean = false,
        showRadius: Boolean = false,
        selectedPathId: String? = null,
        selectedPathIds: Set<String> = emptySet(),
        hoveredPathId: String? = null,
        hoveredPathIds: Set<String> = emptySet(),
        dimUnselected: Boolean = false,
    ): List<String> {
        val looks = deformPathLooks(model, geometry, viewport, pathIds, showWidth, showHardness, showRadius,
            selectedPathId, selectedPathIds, hoveredPathId, hoveredPathIds, dimUnselected)
        if (looks.isEmpty()) return emptyList()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)

        for (look in looks) {
            val path = look.path
            val curvePoints = look.curvePoints
            if (curvePoints.size >= 2) {
                val curvePath = Path2D.Float()
                curvePath.moveTo(curvePoints[0].first, curvePoints[0].second)
                for (i in 1 until curvePoints.size) {
                    curvePath.lineTo(curvePoints[i].first, curvePoints[i].second)
                }
                if (path.closed) curvePath.closePath()

                g.color = look.haloColor
                g.stroke = BasicStroke(look.strokeWidth + 2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g.draw(curvePath)

                g.color = look.curveColor
                g.stroke = BasicStroke(look.strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g.draw(curvePath)
            }

            if (look.drawWidth || look.drawHardness) {
                val outerRadiusPx = look.outerRadiusPx
                val innerRadiusPx = look.innerRadiusPx
                for (pt in look.screenPoints) {
                    if (look.drawHardness && innerRadiusPx > 1f) {
                        val innerBoundary = Ellipse2D.Float(pt.first - innerRadiusPx, pt.second - innerRadiusPx,
                            innerRadiusPx * 2, innerRadiusPx * 2)
                        g.color = Color(33, 150, 243, 35)
                        g.fill(innerBoundary)
                        g.color = Color(33, 150, 243, 160)
                        g.stroke = BasicStroke(1.2f)
                        g.draw(innerBoundary)
                    }
                    if (look.drawWidth && outerRadiusPx > 1f) {
                        g.color = Color(244, 67, 54, 180)
                        g.stroke = BasicStroke(1.4f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0f, floatArrayOf(4f, 4f), 0f)
                        g.draw(Ellipse2D.Float(pt.first - outerRadiusPx, pt.second - outerRadiusPx,
                            outerRadiusPx * 2, outerRadiusPx * 2))
                    }
                }
            }

            val isDimmed = look.isDimmed
            val curveColor = look.curveColor
            for (i in look.screenPoints.indices) {
                val pt = look.screenPoints[i]
                if (look.isCorner(i)) {
                    val d = look.diamondSize()
                    val diamond = Path2D.Float().apply {
                        moveTo(pt.first, pt.second - d)
                        lineTo(pt.first + d, pt.second)
                        lineTo(pt.first, pt.second + d)
                        lineTo(pt.first - d, pt.second)
                        closePath()
                    }
                    g.color = if (isDimmed) Color(180, 150, 50, 60) else Color(255, 202, 40)
                    g.fill(diamond)
                    g.color = if (isDimmed) Color(20, 20, 24, 40) else Color(20, 20, 24, 220)
                    g.stroke = BasicStroke(1.2f)
                    g.draw(diamond)
                } else {
                    val r = look.pointRadius()
                    g.color = if (isDimmed) Color(curveColor.red, curveColor.green, curveColor.blue, 50) else curveColor
                    g.fillOval((pt.first - r).toInt(), (pt.second - r).toInt(), r * 2, r * 2)
                    g.color = if (isDimmed) Color(20, 20, 24, 40) else Color.WHITE
                    g.stroke = BasicStroke(1.2f)
                    g.drawOval((pt.first - r).toInt(), (pt.second - r).toInt(), r * 2, r * 2)
                }

                if (pointIndices && (!isDimmed || look.isSelected || look.isHovered)) {
                    val idx = i.toString()
                    val ix = (pt.first + 6).toInt()
                    val iy = (pt.second - 4).toInt()
                    val w = g.fontMetrics.stringWidth(idx) + 4
                    g.color = Color(20, 20, 24, 200)
                    g.fillRoundRect(ix - 2, iy - 11, w, 14, 4, 4)
                    g.color = Color.WHITE
                    g.drawString(idx, ix, iy)
                }
            }
        }
        return looks.map { it.path.id }
    }
}
