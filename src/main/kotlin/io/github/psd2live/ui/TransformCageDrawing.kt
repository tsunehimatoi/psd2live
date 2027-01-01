/** DrawScope renderer for the unified transform-warp Bezier cage overlay and handles. */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.ui.theme.ToolColors

/**
 * Renders the unified Transform-Warp Cage with unambiguous shape grammar:
 * - Outer 4 Bezier curves with full-edge highlight -> single-edge translate (no redundant mid-edge pills)
 * - Circular anchors -> live bicubic Bezier control points
 * - Hover/selection-revealed diamond stems -> Bezier tangent handles
 * - Top rotate grip + outer corner turn arcs -> whole-cage rotation
 * - Central crosshair ring -> pivot anchor (auto-yielded when an even grid's center anchor occupies the centroid)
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
        geom.innerHorizontalCurves.forEach { drawTransformPolyline(it, innerColor, innerStroke) }
        geom.innerVerticalCurves.forEach { drawTransformPolyline(it, innerColor, innerStroke) }
    }

    // 2. Four outer Bezier curves (hovered/active edge lights up cleanly along its entire length)
    val baseStrokeWidth = if (localVertexBox) 1.05f * unit else 1.15f * unit
    for (edge in CageEdge.entries) {
        val curve = geom.edgeCurve(edge)
        val edgeLit = hovered == CageHandle.Edge(edge)
        val edgeAlpha = if (edgeLit) 1f else if (active && hovered != CageHandle.Body) 0.55f else if (localVertexBox) 0.78f else 0.95f
        val haloW = if (edgeLit) 3.4f * unit else 2.1f * unit
        val strokeW = if (edgeLit) 2.1f * unit else baseStrokeWidth
        drawTransformPolyline(curve, TRANSFORM_HALO.copy(alpha = TRANSFORM_HALO.alpha * edgeAlpha), Stroke(haloW, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawTransformPolyline(curve, colors.accent.copy(alpha = edgeAlpha), Stroke(strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }

    // 3. Top rotate stem + circular grip
    run {
        val lit = hovered == CageHandle.Rotate && turnCorner == null
        val alpha = alphaOf(lit)
        val dir = geom.rotateGrip - geom.rotateStemFrom
        val len = dir.getDistance()
        if (len > 6f * unit) {
            val stemTo = geom.rotateGrip - (dir / len) * (5.5f * unit)
            drawTransformHaloLine(geom.rotateStemFrom, stemTo, colors.accent, unit, alpha)
        }
        drawTransformRotateGrip(geom.rotateGrip, lit, alpha, unit, colors)
    }

    // 4. Outer corner turn hint + live rotate spoke
    turnCorner?.let { corner ->
        drawTransformTurnHint(corner, geom.pivot, unit, colors)
    }
    if (active && hovered == CageHandle.Rotate && pointer != null) {
        drawTransformHaloLine(geom.anchor, pointer, colors.accent.copy(alpha = 0.82f), unit)
    }

    // 5. Revealed Bezier tangent stems & diamond handles (WYSIWYG with stem hover corridor)
    if (revealedAnchors.isNotEmpty()) {
        for ((key, hp) in geom.handles) {
            val owner = key.first to key.second
            if (owner !in revealedAnchors) continue
            val ap = geom.anchors[owner] ?: continue
            val lit = hovered == CageHandle.BezierTangent(key.first, key.second, key.third)
            val alpha = alphaOf(lit)
            drawTransformHaloLine(
                start = ap,
                end = hp,
                color = if (lit) colors.accent else colors.accent.copy(alpha = 0.72f),
                u = unit,
                alpha = alpha,
                haloWidth = 2.0f,
                strokeWidth = 1.05f,
            )
            drawTransformDiamondHandle(hp, lit, alpha, unit, colors)
        }
    }

    // 6. Circular Bezier control anchors (corners + subdivided grid intersections)
    for ((key, ap) in geom.anchors) {
        val lit = hovered == CageHandle.BezierAnchor(key.first, key.second) || selectedAnchor == key
        val isCorner = cage.isCorner(key.first, key.second)
        val alpha = alphaOf(lit)
        drawTransformAnchorDot(ap, isCorner, lit, alpha, unit, colors)
    }

    // 7. Pivot anchor (crosshair ring; omitted when an even grid's center Bezier anchor sits on the default centroid)
    val anchorOffPivot = (geom.anchor - geom.pivot).getDistance() >= 0.5f
    val pivotOverlapsBezierAnchor = !anchorOffPivot && geom.anchors.values.any { (it - geom.anchor).getDistance() <= 4f * unit }
    if (!pivotOverlapsBezierAnchor && ((geom.widthPx >= 40f * unit && geom.heightPx >= 40f * unit) || anchorOffPivot)) {
        drawTransformAnchor(geom.anchor, hovered == CageHandle.Anchor, unit, colors)
    }

    // 8. Axis-lock guide
    drawTransformAxisGuide(geom.pivot, axis, colors)
}
