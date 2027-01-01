package io.github.psd2live.ui.views

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.CanvasTarget

/** Single-entry text layout cache for hover pills drawn next to the canvas cursor. */
internal class HoverPillLayoutCache {
    private var label: String? = null
    private var colorArgb: Int = 0
    private var fontSizeSp: Float = 0f
    private var layout: TextLayoutResult? = null

    fun measure(textMeasurer: TextMeasurer, text: String, style: TextStyle): TextLayoutResult {
        val argb = style.color.toArgb()
        val sp = style.fontSize.value
        val existing = layout
        if (existing != null && label == text && colorArgb == argb && fontSizeSp == sp) return existing
        return textMeasurer.measure(text, style).also {
            label = text
            colorArgb = argb
            fontSizeSp = sp
            layout = it
        }
    }
}

/** Per-viewport cache of continuous mesh boundary [Path]s keyed by drawable id + point-array identity. */
internal class MeshContourCache {
    private var lastViewport: CanvasViewport? = null
    private val paths = HashMap<String, Pair<FloatArray, Path>>()

    fun meshPath(id: String, points: FloatArray, indices: IntArray, screenPts: List<Offset>, vp: CanvasViewport): Path {
        if (lastViewport != vp) {
            lastViewport = vp
            paths.clear()
        }
        val existing = paths[id]
        if (existing != null && existing.first === points) return existing.second
        val built = buildMeshBoundaryPath(indices, screenPts)
        if (paths.size >= 32) paths.clear()
        paths[id] = points to built
        return built
    }
}

/** Draws a shadowed rounded pill containing [layout] at [origin], shared by transform readout & hover tags. */
internal fun DrawScope.drawCursorPill(
    layout: TextLayoutResult,
    origin: Offset,
    padX: Float,
    padY: Float,
    cornerRadius: Float,
    backgroundColor: Color,
    borderColor: Color,
    shadowAlpha: Float = 0.25f,
) {
    val extent = Size(layout.size.width + padX * 2f, layout.size.height + padY * 2f)
    val radius = CornerRadius(cornerRadius)
    drawRoundRect(Color.Black.copy(alpha = shadowAlpha), origin + Offset(0f, 1f), extent, radius)
    drawRoundRect(backgroundColor, origin, extent, radius)
    drawRoundRect(borderColor, origin, extent, radius, style = Stroke(1f))
    drawText(layout, topLeft = Offset(origin.x + padX, origin.y + padY))
}

/**
 * Draws the smooth silhouette contour (and optional fill) of a [CanvasTarget] (mesh, warp, rotation, or fallback AABB).
 * Shared by Object Focus selection highlights and hover/Pick-Menu candidate previews.
 */
internal fun DrawScope.drawTargetContour(
    target: CanvasTarget,
    points: List<Offset>,
    viewport: CanvasViewport,
    editor: CanvasEditor,
    contourCache: MeshContourCache,
    strokeColor: Color,
    fillColor: Color? = null,
    strokeWidth: Float = 1.25f,
    haloAlpha: Float = 0.24f,
    glowAlpha: Float = 0f,
    includeFallbackRect: Boolean = false,
) {
    when (target.kind) {
        "mesh" -> {
            val contour = contourCache.meshPath(target.id, target.geometry.points, target.indices, points, viewport)
            if (fillColor != null && fillColor.alpha > 0f) {
                contour.fillType = PathFillType.EvenOdd
                drawPath(contour, fillColor)
            }
            drawSmoothContourPath(contour, strokeColor, strokeWidth = strokeWidth, haloAlpha = haloAlpha, glowAlpha = glowAlpha)
        }
        "warp" -> {
            val cols = (target.geometry.columns ?: 1) + 1
            val rows = if (cols > 0) points.size / cols else 0
            if (cols >= 2 && rows >= 2) {
                val contour = buildWarpPerimeterPath(points, cols, rows)
                if (fillColor != null && fillColor.alpha > 0f) drawPath(contour, fillColor)
                drawSmoothContourPath(contour, strokeColor, strokeWidth = strokeWidth, haloAlpha = haloAlpha, glowAlpha = glowAlpha)
            }
        }
        "rotation" -> {
            val guide = editor.rotationGuideScreen(target, viewport)
            if (guide.size >= 2) {
                val linePath = Path().apply { moveTo(guide[0].x, guide[0].y); lineTo(guide[1].x, guide[1].y) }
                drawSmoothContourPath(linePath, strokeColor, strokeWidth = strokeWidth, haloAlpha = haloAlpha)
            }
        }
        else -> if (includeFallbackRect && points.isNotEmpty()) {
            val left = points.minOf { it.x }; val top = points.minOf { it.y }
            val right = points.maxOf { it.x }; val bottom = points.maxOf { it.y }
            val rectPath = Path().apply {
                moveTo(left, top); lineTo(right, top); lineTo(right, bottom); lineTo(left, bottom); close()
            }
            if (fillColor != null && fillColor.alpha > 0f) drawPath(rectPath, fillColor)
            drawSmoothContourPath(rectPath, strokeColor, strokeWidth = strokeWidth, haloAlpha = haloAlpha, glowAlpha = glowAlpha)
        }
    }
}

/**
 * Builds continuous closed [Path] contours from a mesh's boundary edges so Compose strokes
 * smooth, anti-aliased silhouettes with round joins instead of jagged disconnected segments.
 */
internal fun buildMeshBoundaryPath(indices: IntArray, pts: List<Offset>): Path {
    val path = Path()
    if (pts.isEmpty() || indices.isEmpty()) return path
    val chains = io.github.psd2live.render.MeshWireframe.boundaryChains(indices)
    for (chain in chains) {
        var moved = false
        for (v in chain.vertices) {
            val p = pts.getOrNull(v) ?: continue
            if (!moved) {
                path.moveTo(p.x, p.y)
                moved = true
            } else {
                path.lineTo(p.x, p.y)
            }
        }
        if (moved && chain.closed) path.close()
    }
    return path
}

/** Builds a continuous closed perimeter [Path] around a [rows] × [cols] Warp lattice. */
internal fun buildWarpPerimeterPath(pts: List<Offset>, cols: Int, rows: Int): Path {
    val path = Path()
    if (cols < 2 || rows < 2 || pts.size < cols * rows) return path
    path.moveTo(pts[0].x, pts[0].y)
    for (c in 1 until cols) {
        val p = pts[c]
        path.lineTo(p.x, p.y)
    }
    for (r in 1 until rows) {
        val p = pts[r * cols + (cols - 1)]
        path.lineTo(p.x, p.y)
    }
    for (c in cols - 2 downTo 0) {
        val p = pts[(rows - 1) * cols + c]
        path.lineTo(p.x, p.y)
    }
    for (r in rows - 2 downTo 1) {
        val p = pts[r * cols]
        path.lineTo(p.x, p.y)
    }
    path.close()
    return path
}

/**
 * Strokes [path] as a smooth anti-aliased solid outline with round caps/joins, optional soft outer glow,
 * and a subtle contrast halo so edges stay crisp on both light and dark artwork.
 */
internal fun DrawScope.drawSmoothContourPath(
    path: Path,
    color: Color,
    strokeWidth: Float,
    haloAlpha: Float = 0.24f,
    glowAlpha: Float = 0f,
) {
    if (glowAlpha > 0f) {
        drawPath(
            path,
            color.copy(alpha = glowAlpha),
            style = Stroke(width = strokeWidth + 2.2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
    if (haloAlpha > 0f) {
        drawPath(
            path,
            MeshLook.Halo.copy(alpha = haloAlpha),
            style = Stroke(width = strokeWidth + 1.0f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
    drawPath(
        path,
        color,
        style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}
