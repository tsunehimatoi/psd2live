/**
 * Shared canvas overlay drawing primitives and caches: cursor pills, target contour paths,
 * haloed rings, diamonds, mesh weight washes/heat ramps, dash effects, and vertex handles.
 */
package io.github.psd2live.ui.views

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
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
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import io.github.psd2live.ui.WeightPaintMode
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshTopology
import org.jetbrains.skia.BlendMode as SkiaBlendMode
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.VertexMode as SkiaVertexMode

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

/** Cached dash effects so draw loops never allocate `PathEffect.dashPathEffect` per frame. */
internal val OverlayDash6_4: PathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))
internal val OverlayDash5_4: PathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f))
internal val OverlayDash5_3: PathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 3f))
internal val OverlayDash4_4: PathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
internal val OverlayDash4_3: PathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))
internal val OverlayDash2_3: PathEffect = PathEffect.dashPathEffect(floatArrayOf(2f, 3f))

/** Projects a document/world point `(x, y)` into canvas screen pixels. */
internal fun CanvasViewport.screenPoint(x: Float, y: Float): Offset =
    Offset(x(x).toFloat(), (offsetY + y * scale).toFloat())

/** Draws a high-contrast haloed ring (dark outer halo + colored inner stroke) shared by brush/cursor rings. */
internal fun DrawScope.drawHaloRing(
    center: Offset,
    radius: Float,
    color: Color,
    outerWidth: Float = 2.6f,
    innerWidth: Float = 1.2f,
    haloAlpha: Float = 0.55f,
) {
    drawCircle(Color.Black.copy(alpha = haloAlpha), radius, center, style = Stroke(outerWidth))
    drawCircle(color, radius, center, style = Stroke(innerWidth))
}

/** Draws a filled (and optionally stroked) diamond centered at [center]. */
internal fun DrawScope.drawDiamond(
    center: Offset,
    radius: Float,
    fillColor: Color,
    strokeColor: Color? = null,
    strokeWidth: Float = 1.2f,
) {
    val path = Path().apply {
        moveTo(center.x, center.y - radius)
        lineTo(center.x + radius, center.y)
        lineTo(center.x, center.y + radius)
        lineTo(center.x - radius, center.y)
        close()
    }
    drawPath(path, fillColor)
    if (strokeColor != null) drawPath(path, strokeColor, style = Stroke(strokeWidth))
}

internal fun DrawScope.drawColoredMeshTriangles(
    pts: List<Offset>,
    indices: IntArray,
    skipZeroAlpha: Boolean,
    vertexColorArgb: (Int) -> Int,
) {
    val vertexCount = pts.size
    if (vertexCount == 0 || indices.isEmpty()) return
    val positions = FloatArray(vertexCount * 2)
    val vertexColors = IntArray(vertexCount)
    for (i in 0 until vertexCount) {
        positions[i * 2] = pts[i].x
        positions[i * 2 + 1] = pts[i].y
        vertexColors[i] = vertexColorArgb(i)
    }
    val corners = ArrayList<Short>()
    for (tri in 0 until indices.size / 3) {
        val a = indices[tri * 3]
        val b = indices[tri * 3 + 1]
        val c = indices[tri * 3 + 2]
        if (a >= vertexCount || b >= vertexCount || c >= vertexCount) continue
        if (skipZeroAlpha && vertexColors[a] == 0 && vertexColors[b] == 0 && vertexColors[c] == 0) continue
        corners += a.toShort(); corners += b.toShort(); corners += c.toShort()
    }
    if (corners.isEmpty()) return
    drawIntoCanvas { canvas ->
        val paint = SkiaPaint().apply { isAntiAlias = true }
        try {
            canvas.skiaCanvas.drawVertices(
                SkiaVertexMode.TRIANGLES,
                positions,
                vertexColors,
                null,
                ShortArray(corners.size) { corners[it] },
                SkiaBlendMode.DST,
                paint,
            )
        } finally {
            paint.close()
        }
    }
}

/**
 * Tints the artwork under a mesh by a per-vertex weight, interpolated across each triangle, so the wash
 * moves with the mesh. Only triangles with a weighted corner are drawn. [alpha] maps a vertex to 0..1.
 */
internal fun DrawScope.drawWeightWash(pts: List<Offset>, indices: IntArray, color: Color, alpha: (Int) -> Float) {
    val red = (color.red * 255f + 0.5f).toInt()
    val green = (color.green * 255f + 0.5f).toInt()
    val blue = (color.blue * 255f + 0.5f).toInt()
    drawColoredMeshTriangles(pts, indices, skipZeroAlpha = true) { i ->
        val a = (alpha(i).coerceIn(0f, 1f) * 255f).toInt()
        if (a > 0) (a shl 24) or ((a * red / 255) shl 16) or ((a * green / 255) shl 8) or (a * blue / 255) else 0
    }
}

internal val BrushWeightColor = Color(0xFFF81818)

/** Blender's weight ramp: 0 blue, 0.25 cyan, 0.5 green, 0.75 yellow, 1 red. */
internal fun weightHeatColor(weight: Float): Color {
    val w = weight.coerceIn(0f, 1f)
    val stops = WeightRamp
    val scaled = w * (stops.size - 1)
    val at = scaled.toInt().coerceAtMost(stops.size - 2)
    val t = scaled - at
    val a = stops[at]
    val b = stops[at + 1]
    return Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)
}

internal val WeightRamp = listOf(
    Color(0xFF2A48E0), Color(0xFF22B8D8), Color(0xFF3CC84A), Color(0xFFE8D030), Color(0xFFE83A2A),
)

/** The ring and hover colour of each weight mode, so what a press will do shows before it is made. */
internal fun weightModeColor(mode: WeightPaintMode, colors: io.github.psd2live.ui.theme.ToolColors): Color = when (mode) {
    WeightPaintMode.ADD -> Color.White
    WeightPaintMode.SUBTRACT -> colors.error
    WeightPaintMode.SET -> colors.accent
    WeightPaintMode.SMOOTH -> Color(0xFF7FD4F0)
}

/**
 * Washes a mesh in [weightHeatColor]: every vertex in its own colour, blended across the triangles, over
 * the art like the other weight washes.
 */
internal fun DrawScope.drawWeightHeat(pts: List<Offset>, indices: IntArray, weights: FloatArray) {
    val a = (0.58f * 255f).toInt()
    drawColoredMeshTriangles(pts, indices, skipZeroAlpha = false) { i ->
        val c = weightHeatColor(weights.getOrElse(i) { 0f })
        (a shl 24) or ((c.red * a).toInt() shl 16) or ((c.green * a).toInt() shl 8) or (c.blue * a).toInt()
    }
}

/**
 * The tip's own falloff fill while Alt + right-drag retunes a deform brush. Kept faint, so the wash of
 * what the brush would really pull on the mesh underneath still reads through it.
 */
internal const val RETUNE_TIP_ALPHA = 0.3f

/** A glued point: a diamond, so it never reads as an ordinary vertex. */
internal fun DrawScope.drawGluePoint(color: Color, radius: Float, center: Offset) =
    drawDiamond(center, radius, fillColor = color)

/** [MeshTopology.uniqueEdges] of each index array the overlay draws, kept while that array is alive. */
internal val uniqueEdgeCache = java.util.WeakHashMap<IntArray, List<io.github.psd2live.rig.edit.MeshElement.Edge>>()

internal fun cachedUniqueEdges(indices: IntArray): List<io.github.psd2live.rig.edit.MeshElement.Edge> =
    synchronized(uniqueEdgeCache) { uniqueEdgeCache.getOrPut(indices) { MeshTopology.uniqueEdges(indices) } }

internal val edgeRoleCache = java.util.WeakHashMap<IntArray, Pair<io.github.psd2live.rig.model.MeshMeshing?, Map<io.github.psd2live.rig.edit.MeshElement.Edge, MeshEdgeRole>>>()

internal fun cachedEdgeRoles(
    indices: IntArray,
    meshing: io.github.psd2live.rig.model.MeshMeshing?,
): Map<io.github.psd2live.rig.edit.MeshElement.Edge, MeshEdgeRole> = synchronized(edgeRoleCache) {
    val cached = edgeRoleCache[indices]
    if (cached != null && cached.first === meshing) {
        cached.second
    } else {
        MeshMeshingOps.classifyEdges(indices, meshing).also { edgeRoleCache[indices] = meshing to it }
    }
}

/**
 * Element Focus & Rest Topology vertex handle:
 * - Unselected: crisp hollow ring/square over a dark halo so artwork remains unobstructed.
 * - Selected: solid high-contrast accent core cased in white over a dark halo.
 * - Hovered: crisp white outer ring around the handle.
 */
internal fun DrawScope.drawElementVertexHandle(
    center: Offset,
    tone: Color,
    accent: Color,
    selected: Boolean,
    hovered: Boolean,
    shape: HandleShape = HandleShape.ROUND,
) {
    if (hovered) {
        drawCircle(MeshLook.Halo, MeshLook.HOVER_RING, center, style = Stroke(3.2f))
        drawCircle(Color.White, MeshLook.HOVER_RING, center, style = Stroke(1.5f))
    }
    if (selected) {
        val r = MeshLook.POINT_SELECTED
        val outerR = r + MeshLook.CASING + MeshLook.HALO_RIM
        val casingR = r + MeshLook.CASING
        when (shape) {
            HandleShape.ROUND -> {
                drawCircle(MeshLook.Halo.copy(alpha = 0.85f), outerR, center)
                drawCircle(Color.White, casingR, center)
                drawCircle(accent, r, center)
            }
            HandleShape.SQUARE -> {
                drawRect(MeshLook.Halo.copy(alpha = 0.85f), Offset(center.x - outerR, center.y - outerR), Size(outerR * 2f, outerR * 2f))
                drawRect(Color.White, Offset(center.x - casingR, center.y - casingR), Size(casingR * 2f, casingR * 2f))
                drawRect(accent, Offset(center.x - r, center.y - r), Size(r * 2f, r * 2f))
            }
        }
    } else {
        val r = if (hovered) MeshLook.POINT_HOVERED else MeshLook.POINT + 0.6f
        val strokeTone = if (hovered) Color.White else tone
        when (shape) {
            HandleShape.ROUND -> {
                drawCircle(MeshLook.Halo.copy(alpha = 0.72f), r, center, style = Stroke(3.0f))
                drawCircle(strokeTone, r, center, style = Stroke(1.4f))
            }
            HandleShape.SQUARE -> {
                val tl = Offset(center.x - r, center.y - r)
                val sz = Size(r * 2f, r * 2f)
                drawRect(MeshLook.Halo.copy(alpha = 0.72f), tl, sz, style = Stroke(3.0f))
                drawRect(strokeTone, tl, sz, style = Stroke(1.4f))
            }
        }
    }
}
