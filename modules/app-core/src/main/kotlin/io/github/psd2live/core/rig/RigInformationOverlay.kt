/**
 * Builds and paints deformer warp lattices, rotation-deformer needles, and deform paths
 * in parent-composed space for both Java2D and GPU canvas guides.
 */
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
object RigInformationOverlay {
    const val MAX_DEFORMER_LABEL_CHARS = 24
    private val MODIFIER_TAG_REGEX = Regex("\\s*\\[modifier:[^\\]]*\\]")
    private val DEFORMER_ACCENT_COLOR = Color(92, 168, 255)
    private val DEFORMER_HOVER_COLOR = Color(224, 236, 250, 215)
    private val DEFORMER_OUTLINE_DIMMED = Color(186, 198, 214, 76)

    /** Calm desaturated per-warp tint so overlapping warps stay distinct without neon clutter. */
    private fun calmWarpTone(id: String): Color {
        val strong = ComponentPalette.strong(id)
        val r = (186 * 0.68f + strong.red * 0.32f).toInt().coerceIn(0, 255)
        val g = (198 * 0.68f + strong.green * 0.32f).toInt().coerceIn(0, 255)
        val b = (214 * 0.68f + strong.blue * 0.32f).toInt().coerceIn(0, 255)
        return Color(r, g, b)
    }

    /**
     * Clean human-readable canvas label for a deformer: strips any internal `[modifier:...]` tag
     * and truncates with `…` if longer than [maxChars]. Never appends raw internal IDs.
     */
    fun cleanDeformerLabel(name: String, maxChars: Int = MAX_DEFORMER_LABEL_CHARS): String {
        val cleaned = MODIFIER_TAG_REGEX.replace(name, "").trim()
        if (cleaned.isEmpty()) return ""
        return if (cleaned.length <= maxChars) cleaned else cleaned.take((maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
    }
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
            val isDimmed = dimUnselected && !isSelected && !isHovered
            val baseColor = if (isSelected) DEFORMER_ACCENT_COLOR else calmWarpTone(w.id.raw)
            val wireColor = when {
                isSelected -> Color(DEFORMER_ACCENT_COLOR.red, DEFORMER_ACCENT_COLOR.green, DEFORMER_ACCENT_COLOR.blue, 232)
                isHovered -> DEFORMER_HOVER_COLOR
                isDimmed -> Color(baseColor.red, baseColor.green, baseColor.blue, 76)
                else -> Color(baseColor.red, baseColor.green, baseColor.blue, 142)
            }
            val innerWireColor = when {
                isSelected -> Color(DEFORMER_ACCENT_COLOR.red, DEFORMER_ACCENT_COLOR.green, DEFORMER_ACCENT_COLOR.blue, 88)
                isHovered -> Color(210, 224, 242, 68)
                isDimmed -> Color(baseColor.red, baseColor.green, baseColor.blue, 28)
                else -> Color(baseColor.red, baseColor.green, baseColor.blue, 56)
            }
            WarpLayer(
                warp = w,
                points = p,
                baseColor = baseColor,
                wireColor = wireColor,
                strokeWidth = when {
                    isSelected -> 1.25f
                    isHovered -> 1.25f
                    else -> 1.0f
                },
                pointRadius = if (isSelected) 2 else 0,
                isActive = isSelected || isHovered,
                isDimmed = isDimmed,
                isSelected = isSelected,
                isHovered = isHovered,
                innerWireColor = innerWireColor,
                innerStrokeWidth = if (isSelected || isHovered) 0.75f else 0.7f,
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

        // Pass 1: every visible warp renders a subtle solid inner lattice + refined solid outer border so
        // overlapping warps stay cleanly readable without neon clutter or triangular corner wedges.
        for (layer in layers) {
            val w = layer.warp
            val p = layer.points
            val stride = w.columns + 1
            fun x(i: Int) = viewport.x(p[i * 2]).toInt()
            fun y(i: Int) = viewport.yFromWorld(p[i * 2 + 1]).toInt()

            // 1a. Subtle inner grid lines
            g.color = layer.innerWireColor
            g.stroke = BasicStroke(layer.innerStrokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            for (r in 1 until w.rows) for (c in 0 until w.columns) {
                val i = r * stride + c
                g.drawLine(x(i), y(i), x(i + 1), y(i + 1))
            }
            for (c in 1 until w.columns) for (r in 0 until w.rows) {
                val i = r * stride + c
                g.drawLine(x(i), y(i), x(i + stride), y(i + stride))
            }

            // 1b. Refined solid outer border
            g.color = layer.wireColor
            g.stroke = BasicStroke(layer.strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            for (c in 0 until w.columns) {
                val top = c
                val bot = w.rows * stride + c
                g.drawLine(x(top), y(top), x(top + 1), y(top + 1))
                g.drawLine(x(bot), y(bot), x(bot + 1), y(bot + 1))
            }
            for (r in 0 until w.rows) {
                val left = r * stride
                val right = r * stride + w.columns
                g.drawLine(x(left), y(left), x(left + stride), y(left + stride))
                g.drawLine(x(right), y(right), x(right + stride), y(right + stride))
            }

            // 1c. Control points for selected warp only
            if (layer.isSelected && layer.pointRadius > 0) {
                for (r in 0..w.rows) for (c in 0..w.columns) {
                    val i = r * stride + c
                    g.fillOval(x(i) - layer.pointRadius, y(i) - layer.pointRadius, layer.pointRadius * 2, layer.pointRadius * 2)
                }
            }
        }

        // Pass 2: labels, after all geometry, only for active (selected/hovered) deformers with clean rounded pill.
        for (layer in layers) {
            if (!layer.isActive) continue
            val w = layer.warp
            val p = layer.points
            fun x(i: Int) = viewport.x(p[i * 2]).toInt()
            fun y(i: Int) = viewport.yFromWorld(p[i * 2 + 1]).toInt()

            g.color = layer.wireColor
            if (pointIndices && layer.isSelected) {
                for (r in 0..w.rows) for (c in 0..w.columns) {
                    val i = r * (w.columns + 1) + c
                    g.drawString(i.toString(), x(i) + 3, y(i) - 3)
                }
            }
            if (labels) {
                val label = cleanDeformerLabel(w.name)
                if (label.isNotEmpty()) {
                    val left = x(0).coerceAtLeast(0)
                    val baseline = y(0).coerceAtLeast(16)
                    val pillW = g.fontMetrics.stringWidth(label) + 10
                    val pillH = 18
                    val pillY = baseline - 14
                    g.color = Color(28, 30, 36, 228)
                    g.fillRoundRect(left, pillY, pillW, pillH, 6, 6)
                    g.color = Color(layer.wireColor.red, layer.wireColor.green, layer.wireColor.blue, 140)
                    g.stroke = BasicStroke(1f)
                    g.drawRoundRect(left, pillY, pillW, pillH, 6, 6)
                    g.color = Color(236, 240, 246, 240)
                    g.drawString(label, left + 5, baseline)
                }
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
                val label = cleanDeformerLabel(needle.rotation.name)
                if (label.isNotEmpty()) {
                    val left = needle.pivot.x.toInt().coerceAtLeast(0)
                    val baseline = (needle.pivot.y - 10f).toInt().coerceAtLeast(16)
                    g.color = Color(20, 20, 24, 210)
                    g.fillRect(left, baseline - 14, g.fontMetrics.stringWidth(label) + 6, 17)
                    g.color = needle.color
                    g.drawString(label, left + 3, baseline)
                }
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
            val color = when {
                isSelected -> Color(DEFORMER_ACCENT_COLOR.red, DEFORMER_ACCENT_COLOR.green, DEFORMER_ACCENT_COLOR.blue, 235)
                isHovered -> DEFORMER_HOVER_COLOR
                isDimmed -> DEFORMER_OUTLINE_DIMMED
                else -> Color(200, 212, 228, 120)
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
