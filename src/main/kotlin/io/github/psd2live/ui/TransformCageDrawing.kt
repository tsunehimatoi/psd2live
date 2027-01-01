package io.github.psd2live.ui

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.ui.theme.ToolColors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Renders the unified Transform-Warp Cage with unambiguous shape grammar:
 * - Outer 4 Bezier curves + slim mid-edge capsules (1x1) / full-edge highlight -> single-edge translate
 * - Circular anchors -> live bicubic Bezier control points
 * - Hover/selection-revealed diamond stems -> Bezier tangent handles
 * - Top rotate grip + outer corner turn arcs -> whole-cage rotation
 * - Central crosshair ring -> pivot anchor
 */
internal fun DrawScope.drawTransformCage(
    cage: TransformCage,
    viewport: CanvasViewport,
    hovered: CageHandle,
    selectedAnchor: Pair<Int, Int>?,
    revealedAnchors: Set<Pair<Int, Int>>,
    colors: ToolColors,
    axis: String? = null,
    pointer: Offset? = null,
    active: Boolean = false,
    localVertexBox: Boolean = false,
    unit: Float = 1f,
) {
    val geom = cage.screenGeometry(viewport, unit)
    val turnCorner = if (hovered == CageHandle.Rotate) pointer?.let { cage.turnCornerScreen(it, geom, unit) } else null
    fun alphaOf(lit: Boolean) = if (lit || !active) 1f else 0.45f

    // 1. Subtle interior subdivision curves (2x2+)
    if (geom.innerHorizontalCurves.isNotEmpty() || geom.innerVerticalCurves.isNotEmpty()) {
        val innerAlpha = if (active) 0.24f else 0.34f
        val innerStroke = Stroke(0.95f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val innerColor = colors.accent.copy(alpha = innerAlpha)
        geom.innerHorizontalCurves.forEach { drawPolyline(it, innerColor, innerStroke) }
        geom.innerVerticalCurves.forEach { drawPolyline(it, innerColor, innerStroke) }
    }

    // 2. Four outer Bezier curves (hovered/active edge lights up cleanly along its entire length)
    val baseStrokeWidth = if (localVertexBox) 1.05f * unit else 1.15f * unit
    for (edge in CageEdge.entries) {
        val curve = geom.edgeCurve(edge)
        val edgeLit = hovered == CageHandle.Edge(edge)
        val edgeAlpha = if (edgeLit) 1f else if (active && hovered != CageHandle.Body) 0.55f else if (localVertexBox) 0.78f else 0.95f
        val haloW = if (edgeLit) 3.4f * unit else 2.1f * unit
        val strokeW = if (edgeLit) 2.1f * unit else baseStrokeWidth
        drawPolyline(curve, CAGE_HALO.copy(alpha = CAGE_HALO.alpha * edgeAlpha), Stroke(haloW, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPolyline(curve, colors.accent.copy(alpha = edgeAlpha), Stroke(strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }

    // 3. Top rotate stem + circular grip
    run {
        val lit = hovered == CageHandle.Rotate && turnCorner == null
        val alpha = alphaOf(lit)
        val dir = geom.rotateGrip - geom.rotateStemFrom
        val len = dir.getDistance()
        if (len > 6f * unit) {
            val stemTo = geom.rotateGrip - (dir / len) * (5.5f * unit)
            drawLine(CAGE_HALO.copy(alpha = CAGE_HALO.alpha * alpha), geom.rotateStemFrom, stemTo, 2.2f * unit, StrokeCap.Round)
            drawLine(colors.accent.copy(alpha = alpha), geom.rotateStemFrom, stemTo, 1.1f * unit, StrokeCap.Round)
        }
        drawCageRotateGrip(geom.rotateGrip, lit, alpha, unit, colors)
    }

    // 4. Edge translate capsules (always shown on 1x1 mid-edges; on 2x2+ shown when hovering/dragging that edge)
    val showCapsulesByDefault = cage.rows == 1 && cage.cols == 1
    for (edge in CageEdge.entries) {
        val edgeLit = hovered == CageHandle.Edge(edge)
        val spanPx = if (edge == CageEdge.TOP || edge == CageEdge.BOTTOM) geom.widthPx else geom.heightPx
        if (spanPx < 24f * unit) continue
        if (!showCapsulesByDefault && !edgeLit) continue
        val curve = geom.edgeCurve(edge)
        // On 1x1 place at curve midpoint; on 2x2+ when hovered, place on the curve nearest pointer (or 1/4 segment) so it never covers the midpoint anchor.
        val sampleIdx = if (showCapsulesByDefault) {
            curve.size / 2
        } else {
            val p = pointer
            if (p != null) curve.indices.minByOrNull { (curve[it] - p).getDistance() }?.coerceIn(2, curve.lastIndex - 2) ?: (curve.size / 4)
            else curve.size / 4
        }
        val at = curve[sampleIdx]
        val prev = curve[(sampleIdx - 1).coerceAtLeast(0)]
        val next = curve[(sampleIdx + 1).coerceAtMost(curve.lastIndex)]
        val tangentDeg = atan2((next.y - prev.y).toDouble(), (next.x - prev.x).toDouble()).toFloat() * 180f / PI.toFloat()
        val grow = if (edgeLit) 1.2f else 1f
        val extent = Size(11f * unit * grow, 3.8f * unit * grow)
        val alpha = alphaOf(edgeLit)
        rotate(tangentDeg, at) {
            drawCageCapsule(at, extent, edgeLit, alpha, unit, colors)
        }
    }

    // 5. Outer corner turn hint + live rotate spoke
    turnCorner?.let { corner ->
        drawCageTurnHint(corner, geom.pivot, unit, colors)
    }
    if (active && hovered == CageHandle.Rotate && pointer != null) {
        drawLine(CAGE_HALO, geom.anchor, pointer, 2.2f * unit, cap = StrokeCap.Round)
        drawLine(colors.accent.copy(alpha = 0.82f), geom.anchor, pointer, 1.1f * unit, cap = StrokeCap.Round)
    }

    // 6. Revealed Bezier tangent stems & diamond handles (WYSIWYG with stem hover corridor)
    if (revealedAnchors.isNotEmpty()) {
        for ((key, hp) in geom.handles) {
            val owner = key.first to key.second
            if (owner !in revealedAnchors) continue
            val ap = geom.anchors[owner] ?: continue
            val lit = hovered == CageHandle.BezierTangent(key.first, key.second, key.third)
            val alpha = alphaOf(lit)
            drawLine(
                color = CAGE_HALO.copy(alpha = CAGE_HALO.alpha * alpha),
                start = ap,
                end = hp,
                strokeWidth = 2.0f * unit,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = (if (lit) colors.accent else colors.accent.copy(alpha = 0.72f)).copy(alpha = alpha),
                start = ap,
                end = hp,
                strokeWidth = 1.05f * unit,
                cap = StrokeCap.Round,
            )
            drawCageDiamond(hp, lit, alpha, unit, colors)
        }
    }

    // 7. Circular Bezier control anchors (corners + subdivided grid intersections)
    for ((key, ap) in geom.anchors) {
        val lit = hovered == CageHandle.BezierAnchor(key.first, key.second) || selectedAnchor == key
        val isCorner = cage.isCorner(key.first, key.second)
        val alpha = alphaOf(lit)
        drawCageAnchorDot(ap, isCorner, lit, alpha, unit, colors)
    }

    // 8. Pivot anchor (crosshair ring; omitted when an even grid's center Bezier anchor sits on the default centroid)
    val anchorOffPivot = (geom.anchor - geom.pivot).getDistance() >= 0.5f
    val pivotOverlapsBezierAnchor = !anchorOffPivot && geom.anchors.values.any { (it - geom.anchor).getDistance() <= 4f * unit }
    if (!pivotOverlapsBezierAnchor && ((geom.widthPx >= 40f * unit && geom.heightPx >= 40f * unit) || anchorOffPivot)) {
        drawCagePivot(geom.anchor, hovered == CageHandle.Anchor, unit, colors)
    }

    // 9. Axis-lock guide
    if (axis != null) {
        val span = size.width + size.height
        val center = geom.pivot
        val from = if (axis == "x") Offset(center.x - span, center.y) else Offset(center.x, center.y - span)
        val to = if (axis == "x") Offset(center.x + span, center.y) else Offset(center.x, center.y + span)
        drawLine(colors.warning.copy(alpha = 0.7f), from, to, 1.2f)
    }
}

private val CAGE_HALO = Color.Black.copy(alpha = 0.24f)

private fun DrawScope.drawPolyline(pts: List<Offset>, color: Color, stroke: Stroke) {
    if (pts.size < 2) return
    val path = Path().apply {
        moveTo(pts[0].x, pts[0].y)
        for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
    }
    drawPath(path, color, style = stroke)
}

private fun DrawScope.drawCageCapsule(at: Offset, extent: Size, lit: Boolean, alpha: Float, u: Float, colors: ToolColors) {
    val radius = minOf(extent.width, extent.height) / 2f
    val topLeft = at - Offset(extent.width / 2f, extent.height / 2f)
    val shadow = 1.0f * u
    drawRoundRect(
        Color.Black.copy(alpha = 0.26f * alpha),
        topLeft - Offset(shadow, shadow - 0.5f * u),
        Size(extent.width + shadow * 2f, extent.height + shadow * 2f),
        CornerRadius(radius + shadow),
    )
    drawRoundRect((if (lit) colors.accent else Color.White).copy(alpha = alpha), topLeft, extent, CornerRadius(radius))
    drawRoundRect((if (lit) Color.White else colors.accent).copy(alpha = alpha), topLeft, extent, CornerRadius(radius), style = Stroke(1.2f * u))
}

private fun DrawScope.drawCageAnchorDot(at: Offset, corner: Boolean, lit: Boolean, alpha: Float, u: Float, colors: ToolColors) {
    val baseR = if (corner) 4.4f else 3.9f
    val r = (if (lit) baseR + 1.0f else baseR) * u
    drawCircle(Color.Black.copy(alpha = 0.28f * alpha), r + 1.0f * u, at + Offset(0f, 0.5f * u))
    drawCircle((if (lit) colors.accent else Color.White).copy(alpha = alpha), r, at)
    drawCircle((if (lit) Color.White else colors.accent).copy(alpha = alpha), r, at, style = Stroke(1.25f * u))
}

private fun DrawScope.drawCageDiamond(at: Offset, lit: Boolean, alpha: Float, u: Float, colors: ToolColors) {
    val r = (if (lit) 4.8f else 3.9f) * u
    val diamond = Path().apply {
        moveTo(at.x, at.y - r)
        lineTo(at.x + r, at.y)
        lineTo(at.x, at.y + r)
        lineTo(at.x - r, at.y)
        close()
    }
    drawPath(diamond, Color.Black.copy(alpha = 0.26f * alpha), style = Stroke(2.2f * u, join = StrokeJoin.Round))
    drawPath(diamond, (if (lit) colors.accent else Color.White).copy(alpha = alpha))
    drawPath(diamond, (if (lit) Color.White else colors.accent).copy(alpha = alpha), style = Stroke(1.15f * u, join = StrokeJoin.Round))
}

private fun DrawScope.drawCageRotateGrip(at: Offset, lit: Boolean, alpha: Float, u: Float, colors: ToolColors) {
    val r = (if (lit) 6.5f else 5.5f) * u
    drawCircle(Color.Black.copy(alpha = 0.26f * alpha), r + 1.0f * u, at + Offset(0f, 0.5f * u))
    drawCircle((if (lit) colors.accent else Color.White).copy(alpha = alpha), r, at)
    drawCircle((if (lit) Color.White else colors.accent).copy(alpha = alpha), r, at, style = Stroke(1.15f * u))
    val glyph = (if (lit) Color.White else colors.accent).copy(alpha = alpha)
    val g = r * 0.48f
    drawArc(glyph, -60f, 270f, false, at - Offset(g, g), Size(g * 2f, g * 2f), style = Stroke(1.1f * u, cap = StrokeCap.Round))
    val end = (210f * PI / 180f).toFloat()
    val out = Offset(cos(end), sin(end))
    val along = Offset(-sin(end), cos(end))
    val tip = at + out * g
    drawPath(Path().apply {
        (tip + along * (2.2f * u)).let { moveTo(it.x, it.y) }
        (tip - along * (0.5f * u) + out * (1.8f * u)).let { lineTo(it.x, it.y) }
        (tip - along * (0.5f * u) - out * (1.8f * u)).let { lineTo(it.x, it.y) }
        close()
    }, glyph)
}

private fun DrawScope.drawCagePivot(at: Offset, hovered: Boolean, u: Float, colors: ToolColors) {
    val ring = (if (hovered) 5.2f else 4.2f) * u
    val arm = ring + 2.4f * u
    fun layer(color: Color, width: Float) {
        drawCircle(color, ring, at, style = Stroke(width))
        drawLine(color, at - Offset(arm, 0f), at - Offset(ring, 0f), width, StrokeCap.Round)
        drawLine(color, at + Offset(ring, 0f), at + Offset(arm, 0f), width, StrokeCap.Round)
        drawLine(color, at - Offset(0f, arm), at - Offset(0f, ring), width, StrokeCap.Round)
        drawLine(color, at + Offset(0f, ring), at + Offset(0f, arm), width, StrokeCap.Round)
    }
    drawCircle(colors.windowBackground.copy(alpha = 0.25f), ring, at)
    layer(Color.Black.copy(alpha = 0.36f), 2.6f * u)
    layer(Color.White.copy(alpha = 0.9f), 1.8f * u)
    layer(colors.accent, 1.15f * u)
    val dot = (if (hovered) 2.2f else 1.5f) * u
    drawCircle(Color.White, dot + 0.8f * u, at)
    drawCircle(colors.accent, dot, at)
}

private fun DrawScope.drawCageTurnHint(corner: Offset, centre: Offset, u: Float, colors: ToolColors) {
    val radius = 19f * u
    val outward = atan2(corner.y - centre.y, corner.x - centre.x) * 180f / PI.toFloat()
    val sweep = 100f
    val start = outward - sweep / 2f
    val topLeft = corner - Offset(radius, radius)
    val size = Size(radius * 2f, radius * 2f)
    fun head(deg: Float, clockwise: Boolean): Path {
        val r = deg * PI.toFloat() / 180f
        val radial = Offset(cos(r), sin(r))
        val tangent = Offset(-sin(r), cos(r)) * (if (clockwise) 1f else -1f)
        val at = corner + radial * radius
        return Path().apply {
            (at + tangent * (6.5f * u)).let { moveTo(it.x, it.y) }
            (at - tangent * (1.5f * u) + radial * (5f * u)).let { lineTo(it.x, it.y) }
            (at - tangent * (1.5f * u) - radial * (5f * u)).let { lineTo(it.x, it.y) }
            close()
        }
    }
    val heads = listOf(head(start, clockwise = false), head(start + sweep, clockwise = true))
    fun layer(color: Color, width: Float) {
        drawArc(color, start, sweep, false, topLeft, size, style = Stroke(width, cap = StrokeCap.Round))
        heads.forEach { drawPath(it, color); drawPath(it, color, style = Stroke(width - 1.8f * u, join = StrokeJoin.Round)) }
    }
    layer(CAGE_HALO, 5.8f * u)
    layer(Color.White, 3.8f * u)
    layer(colors.accent, 1.9f * u)
}
