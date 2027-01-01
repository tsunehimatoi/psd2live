package io.github.psd2live.ui.views

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.application.WorkspacePartitionEdits
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.document.Bounds
import io.github.psd2live.ui.theme.Corners

/** Precomputed mesh triangles and outer boundary edges in source canvas coordinates. */
internal class GuideLayerMesh(
	val triangles: FloatArray,
	val boundaryEdges: FloatArray,
)

/** Extracts triangles and outer silhouette edges of a single layer's authored mesh in source canvas space. */
internal fun buildGuideLayerMesh(model: RigPreviewModel, layerId: String): GuideLayerMesh? {
	val (authored, drawable) = WorkspacePartitionEdits.authoredDrawable(model, layerId) ?: return null
	val mesh = drawable.mesh ?: return null
	val canvasCoords = Cmo3ModelImport.textureCanvas(model, drawable, authored)
	if (canvasCoords.size < mesh.vertexCount * 2) return null

	val indices = mesh.indices
	if (indices.size < 3) return null
	val tris = ArrayList<Float>(indices.size * 2)
	val edgeCounts = HashMap<Long, Int>(indices.size)

	fun addEdge(u: Int, v: Int) {
		val lo = minOf(u, v).toLong()
		val hi = maxOf(u, v).toLong()
		val key = (lo shl 32) or (hi and 0xffffffffL)
		edgeCounts[key] = (edgeCounts[key] ?: 0) + 1
	}

	for (t in 0 until indices.size - 2 step 3) {
		val a = indices[t]
		val b = indices[t + 1]
		val c = indices[t + 2]
		if (a !in 0 until mesh.vertexCount || b !in 0 until mesh.vertexCount || c !in 0 until mesh.vertexCount) continue
		tris.add(canvasCoords[a * 2])
		tris.add(canvasCoords[a * 2 + 1])
		tris.add(canvasCoords[b * 2])
		tris.add(canvasCoords[b * 2 + 1])
		tris.add(canvasCoords[c * 2])
		tris.add(canvasCoords[c * 2 + 1])
		addEdge(a, b)
		addEdge(b, c)
		addEdge(c, a)
	}

	val edges = ArrayList<Float>()
	edgeCounts.forEach { (key, freq) ->
		if (freq == 1) {
			val u = (key ushr 32).toInt()
			val v = (key and 0xffffffffL).toInt()
			edges.add(canvasCoords[u * 2])
			edges.add(canvasCoords[u * 2 + 1])
			edges.add(canvasCoords[v * 2])
			edges.add(canvasCoords[v * 2 + 1])
		}
	}
	return GuideLayerMesh(tris.toFloatArray(), edges.toFloatArray())
}

/**
 * Full-image camera viewport shared across PSD guide previews (Split & Binding): maps source-image
 * coordinates to canvas pixels without cropping surrounding artwork, enabling smooth animated framing
 * and consistent pan/zoom gestures.
 */
internal data class GuideCameraViewport(
	val canvasSize: IntSize,
	val centerX: Float,
	val centerY: Float,
	val scale: Float,
) {
	fun toCanvas(x: Float, y: Float): Offset = Offset(
		canvasSize.width * 0.5f + (x - centerX) * scale,
		canvasSize.height * 0.5f + (y - centerY) * scale,
	)

	fun toImage(pos: Offset): Offset = Offset(
		centerX + (pos.x - canvasSize.width * 0.5f) / scale,
		centerY + (pos.y - canvasSize.height * 0.5f) / scale,
	)

	fun toCanvasRect(bounds: Bounds): Rect {
		val topLeft = toCanvas(bounds.left, bounds.top)
		return Rect(topLeft, Size(bounds.width * scale, bounds.height * scale))
	}
}

internal data class GuideCameraTarget(
	val centerX: Float,
	val centerY: Float,
	val zoom: Float,
)

internal fun computeGuideBaseScale(
	canvasSize: IntSize,
	frameBounds: Bounds,
	imageWidth: Int,
	imageHeight: Int,
	insetPx: Float,
): Float {
	if (canvasSize.width <= 0 || canvasSize.height <= 0 || imageWidth <= 0 || imageHeight <= 0) return 1f
	val w = frameBounds.width.coerceAtLeast(1f)
	val h = frameBounds.height.coerceAtLeast(1f)
	val availW = (canvasSize.width - 2f * insetPx).coerceAtLeast(1f)
	val availH = (canvasSize.height - 2f * insetPx).coerceAtLeast(1f)
	return minOf(availW / w, availH / h)
}

internal fun computeGuideFocusTarget(
	canvasSize: IntSize,
	baseScale: Float,
	bounds: Bounds,
	insetPx: Float,
	marginRatio: Float = 0.55f,
): GuideCameraTarget {
	val cx = (bounds.left + bounds.right) * 0.5f
	val cy = (bounds.top + bounds.bottom) * 0.5f
	if (canvasSize.width <= 0 || canvasSize.height <= 0 || baseScale <= 0f) {
		return GuideCameraTarget(cx, cy, 1f)
	}
	val margin = maxOf(bounds.width, bounds.height, 44f) * marginRatio
	val framedW = (bounds.width + 2f * margin).coerceAtLeast(1f)
	val framedH = (bounds.height + 2f * margin).coerceAtLeast(1f)
	val availW = (canvasSize.width - 2f * insetPx).coerceAtLeast(1f)
	val availH = (canvasSize.height - 2f * insetPx).coerceAtLeast(1f)
	val targetScale = minOf(availW / framedW, availH / framedH)
	val targetZoom = (targetScale / baseScale).coerceIn(1f, 16f)
	return GuideCameraTarget(cx, cy, targetZoom)
}

/**
 * Tints the actual mesh triangles (when [fillColor] has alpha > 0) and draws only the outer boundary
 * edges of the layer/component, matching the Split step & editor's mesh-selection highlight style.
 * Falls back to rounded bounds only if mesh geometry is absent.
 */
internal fun DrawScope.drawGuideMeshHighlight(
	mesh: GuideLayerMesh?,
	fallbackRect: Rect,
	viewport: GuideCameraViewport,
	fillColor: Color,
	contourColor: Color,
	contourWidth: Float,
	pathEffect: PathEffect? = null,
) {
	if (mesh == null || mesh.triangles.isEmpty()) {
		val corner = CornerRadius(Corners.Control.toPx())
		if (fillColor.alpha > 0f) {
			drawRoundRect(fillColor, fallbackRect.topLeft, fallbackRect.size, corner)
		}
		if (contourColor.alpha > 0f && contourWidth > 0f) {
			drawRoundRect(
				contourColor,
				fallbackRect.topLeft,
				fallbackRect.size,
				corner,
				style = Stroke(contourWidth, pathEffect = pathEffect),
			)
		}
		return
	}
	if (fillColor.alpha > 0f) {
		val tris = mesh.triangles
		val path = Path()
		var i = 0
		while (i + 5 < tris.size) {
			val a = viewport.toCanvas(tris[i], tris[i + 1])
			val b = viewport.toCanvas(tris[i + 2], tris[i + 3])
			val c = viewport.toCanvas(tris[i + 4], tris[i + 5])
			path.moveTo(a.x, a.y)
			path.lineTo(b.x, b.y)
			path.lineTo(c.x, c.y)
			path.close()
			i += 6
		}
		drawPath(path, fillColor)
	}
	if (contourColor.alpha > 0f && contourWidth > 0f) {
		val edges = mesh.boundaryEdges
		var e = 0
		while (e + 3 < edges.size) {
			val p1 = viewport.toCanvas(edges[e], edges[e + 1])
			val p2 = viewport.toCanvas(edges[e + 2], edges[e + 3])
			drawLine(
				color = contourColor,
				start = p1,
				end = p2,
				strokeWidth = contourWidth,
				cap = StrokeCap.Round,
				pathEffect = pathEffect,
			)
			e += 4
		}
	}
}

internal fun closestPointOnRect(rect: Rect, point: Offset): Offset = Offset(
	point.x.coerceIn(rect.left, rect.right),
	point.y.coerceIn(rect.top, rect.bottom),
)

internal fun placeGuideLabel(
	regionRect: Rect,
	allRegions: List<Rect>,
	placed: List<Rect>,
	labelSize: Size,
	canvasSize: Size,
	edge: Float,
	gap: Float,
): Rect {
	val maxX = (canvasSize.width - labelSize.width - edge).coerceAtLeast(edge)
	val maxY = (canvasSize.height - labelSize.height - edge).coerceAtLeast(edge)
	fun clamp(x: Float, y: Float) = Rect(Offset(x.coerceIn(edge, maxX), y.coerceIn(edge, maxY)), labelSize)

	val primary = listOf(
		clamp(regionRect.center.x - labelSize.width * 0.5f, regionRect.top - labelSize.height - gap),
		clamp(regionRect.center.x - labelSize.width * 0.5f, regionRect.bottom + gap),
		clamp(regionRect.left, regionRect.top - labelSize.height - gap),
		clamp(regionRect.left, regionRect.bottom + gap),
		clamp(regionRect.right - labelSize.width, regionRect.top - labelSize.height - gap),
		clamp(regionRect.right - labelSize.width, regionRect.bottom + gap),
		clamp(regionRect.right + gap, regionRect.top),
		clamp(regionRect.left - labelSize.width - gap, regionRect.top),
	)
	val fallback = listOf(
		clamp(regionRect.left + gap, regionRect.top + gap),
		clamp(regionRect.left + gap, regionRect.bottom - labelSize.height - gap),
	)
	val nudges = placed.flatMap { other ->
		listOf(
			clamp(other.right + gap, other.top),
			clamp(other.left - labelSize.width - gap, other.top),
			clamp(other.left, other.bottom + gap),
			clamp(other.left, other.top - labelSize.height - gap),
		)
	}

	fun overlapsAny(rect: Rect, others: List<Rect>, padding: Float): Boolean {
		val padded = Rect(rect.left - padding, rect.top - padding, rect.right + padding, rect.bottom + padding)
		return others.any { it.overlaps(padded) }
	}

	return primary.firstOrNull { !overlapsAny(it, placed, gap) && !overlapsAny(it, allRegions, 0f) }
		?: primary.firstOrNull { !overlapsAny(it, placed, gap) }
		?: nudges.firstOrNull { !overlapsAny(it, placed, gap) && !overlapsAny(it, allRegions, 0f) }
		?: nudges.firstOrNull { !overlapsAny(it, placed, gap) }
		?: fallback.firstOrNull { !overlapsAny(it, placed, gap) }
		?: (primary + nudges + fallback).minBy { candidate ->
			placed.sumOf { guideLabelOverlapArea(candidate, it).toDouble() }
		}
}

private fun guideLabelOverlapArea(a: Rect, b: Rect): Float {
	val w = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
	val h = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
	return w * h
}
