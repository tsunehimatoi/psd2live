/** Pure screen-space projection, segment distance, and box-selection hit-testing helpers. */
package io.github.psd2live.rig.eval

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Screen-space hit-testing and region enclosure over an interleaved (x, y) positions array, projected
 * through a ViewportCamera - the geometry seam the Edit-mode gizmo overlays use for element picking,
 * box select, and the circle brush, and that a UV editor can reuse verbatim by projecting through its
 * own camera.  Everything here is pure and Compose-free: points are plain floats, sizes are plain ints,
 * and results are ORDINALS - vertex indices, edge ordinals into the caller's edge array, and triangle
 * ordinals - so this module never depends on any UI element type.
 *
 * Edges come in as an interleaved endpoint array (two vertex indices per edge, the caller's edge order);
 * the point-in-triangle test is shared with the world-space picker (pointInTriangle in Picker.kt),
 * which is coordinate-space agnostic.
 *
 * 画面空間のヒットテストと範囲選択。カメラで投影する純粋な幾何で、UI 型に依存しない（結果は序数）。
 * UV エディタも同じ関数を自分のカメラで再利用できる。
 */

/**
 * Maps a world x to its screen pixel x through [camera].
 *
 * @param Float worldX The world-space x.
 * @param ViewportCamera camera The projecting camera.
 * @param Int viewportWidth The viewport width in pixels.
 * @return Float The screen x in pixels.
 */
fun worldToScreenX(worldX: Float, camera: ViewportCamera, viewportWidth: Int): Float =
	(worldX - camera.centerX) * camera.zoom + viewportWidth / 2f

/**
 * Maps a world y to its screen pixel y through [camera].  The Y axis flips: screen y grows downward,
 * world y grows upward.
 *
 * @param Float worldY The world-space y.
 * @param ViewportCamera camera The projecting camera.
 * @param Int viewportHeight The viewport height in pixels.
 * @return Float The screen y in pixels.
 */
fun worldToScreenY(worldY: Float, camera: ViewportCamera, viewportHeight: Int): Float =
	(camera.centerY - worldY) * camera.zoom + viewportHeight / 2f

/**
 * The distance from a point to the segment start-end: the point is projected onto the segment's line
 * with the projection parameter clamped into [0, 1], so endpoints measure correctly.  Space-agnostic
 * (the gizmos use it in screen pixels).
 *
 * @param Float pointX The point x.
 * @param Float pointY The point y.
 * @param Float startX The segment start x.
 * @param Float startY The segment start y.
 * @param Float endX The segment end x.
 * @param Float endY The segment end y.
 * @return Float The distance.
 */
fun distanceToSegment(pointX: Float, pointY: Float, startX: Float, startY: Float, endX: Float, endY: Float): Float {
	val segmentX = endX - startX
	val segmentY = endY - startY
	val lengthSquared = segmentX * segmentX + segmentY * segmentY
	// A degenerate (zero-length) segment measures as the distance to its single point.
	if (lengthSquared <= 1e-6f) {
		val deltaX = pointX - startX
		val deltaY = pointY - startY
		return sqrt(deltaX * deltaX + deltaY * deltaY)
	}
	val projection = ((pointX - startX) * segmentX + (pointY - startY) * segmentY) / lengthSquared
	val clamped = projection.coerceIn(0f, 1f)
	val nearestX = startX + segmentX * clamped
	val nearestY = startY + segmentY * clamped
	val deltaX = pointX - nearestX
	val deltaY = pointY - nearestY
	return sqrt(deltaX * deltaX + deltaY * deltaY)
}

/**
 * The set of vertices whose screen projection lies inside the rectangle spanned by the two corners
 * (a rubber-band box select).
 *
 * @param FloatArray positions The interleaved (x, y) world positions.
 * @param Float cornerAx One box corner's x in screen pixels.
 * @param Float cornerAy One box corner's y in screen pixels.
 * @param Float cornerBx The opposite corner's x.
 * @param Float cornerBy The opposite corner's y.
 * @param ViewportCamera camera The projecting camera.
 * @param Int viewportWidth The viewport width in pixels.
 * @param Int viewportHeight The viewport height in pixels.
 * @return Set<Int> The enclosed vertex indices.
 */
fun verticesInBox(
	positions: FloatArray,
	cornerAx: Float,
	cornerAy: Float,
	cornerBx: Float,
	cornerBy: Float,
	camera: ViewportCamera,
	viewportWidth: Int,
	viewportHeight: Int,
): Set<Int> {
	val minX = min(cornerAx, cornerBx)
	val maxX = max(cornerAx, cornerBx)
	val minY = min(cornerAy, cornerBy)
	val maxY = max(cornerAy, cornerBy)
	val result = HashSet<Int>()
	val vertexCount = positions.size / 2
	for (vertexIndex in 0 until vertexCount) {
		val screenX = worldToScreenX(positions[vertexIndex * 2], camera, viewportWidth)
		val screenY = worldToScreenY(positions[vertexIndex * 2 + 1], camera, viewportHeight)
		if (screenX in minX..maxX && screenY in minY..maxY) {
			result.add(vertexIndex)
		}
	}
	return result
}