/** Compose DrawScope rendering for the shared transform box and its guides. */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import io.github.psd2live.ui.theme.ToolColors

/**
 * The shared transform box: the rectangle, the rotate stem and its grip, the scale handles, the anchor,
 * and the axis-lock guide. Every control that frames something draws it here, so they look and answer alike.
 *
 * The box is drawn inside the frame it was measured in, so an oriented box is still just a rectangle
 * here — the rotation lives in this one [rotate], not in the geometry drawn inside it. [outline] false
 * leaves the rectangle to a caller that already draws the thing's own outline. [pointer], the screen point the
 * pointer is at, lights the turn zone of the corner it is over; [active] says [hovered] is held by a live drag.
 *
 * Every part sits on a dark halo and wears white and the accent, so the box reads over light, dark and busy
 * artwork alike; a lit handle swaps the two and grows a size.
 */
internal fun DrawScope.drawTransformBox(
    frame: TransformFrame,
    hovered: BoundingHandle,
    colors: ToolColors,
    handles: TransformHandles = TransformHandles.ALL,
    axis: String? = null,
    outline: Boolean = true,
    pointer: Offset? = null,
    active: Boolean = false,
) {
    val bounds = frame.bounds
    val u = handles.unit
    val turnCorner = if (hovered == BoundingHandle.ROTATE) pointer?.let { turnCornerAt(it, frame, handles) } else null
    // While a handle is held the others step back, so the one doing the work is the one that reads.
    fun alphaOf(handle: BoundingHandle, lit: Boolean) = if (lit || !active || handle == hovered) 1f else 0.45f
    rotate(frame.angleDeg, frame.pivot) {
        if (outline) {
            val topLeft = Offset(bounds.minX, bounds.minY)
            val size = Size(bounds.width, bounds.height)
            drawRect(TRANSFORM_HALO, topLeft, size, style = Stroke(2.0f * u, join = StrokeJoin.Round))
            drawRect(colors.accent, topLeft, size, style = Stroke(1.1f * u, join = StrokeJoin.Round))
        }

        if (handles.rotates) {
            val grip = bounds.rotateGrip(u)
            // A turn zone lights its own corner, not the grip.
            val lit = hovered == BoundingHandle.ROTATE && turnCorner == null
            val alpha = alphaOf(BoundingHandle.ROTATE, lit)
            val stemFrom = Offset(bounds.centerX, bounds.minY)
            val stemTo = grip + Offset(0f, 5.5f * u)
            drawTransformHaloLine(stemFrom, stemTo, colors.accent, u, alpha)
            drawTransformRotateGrip(grip, lit, alpha, u, colors)
        }

        bounds.handlePoints().forEach { (handle, pt) ->
            if (!handle.isCorner && !handles.showsEdge(bounds, handle)) return@forEach
            val lit = hovered == handle
            val grow = if (lit) 1.2f else 1f
            // Sleek DCC handles: refined 5.8dp corners and slim edge capsules.
            val extent = when (handle) {
                BoundingHandle.TOP, BoundingHandle.BOTTOM -> Size(10f * u, 3.8f * u)
                BoundingHandle.LEFT, BoundingHandle.RIGHT -> Size(3.8f * u, 10f * u)
                else -> Size(5.8f * u, 5.8f * u)
            } * grow
            val radius = if (handle.isCorner) 1.6f * u * grow else minOf(extent.width, extent.height) / 2f
            drawTransformHandleShape(pt, extent, radius, lit, alphaOf(handle, lit), u, colors)
        }

        turnCorner?.let { drawTransformTurnHint(it, Offset(bounds.centerX, bounds.centerY), u, colors) }
    }

    // A turn in progress: a sleek solid spoke from the anchor out to the pointer, the line the box turns with.
    if (active && hovered == BoundingHandle.ROTATE && pointer != null) {
        drawTransformHaloLine(frame.anchor, pointer, colors.accent.copy(alpha = 0.82f), u)
    }

    // The anchor: a ring with a cross through it, upright whatever the box is turned to. A box too small to grab it
    // shows it only once it has been moved off the pivot, where it still decides how the box turns.
    val anchor = frame.anchor
    if (handles.reachesAnchor(bounds) || (anchor - frame.pivot).getDistance() >= 0.5f) {
        drawTransformAnchor(anchor, hovered == BoundingHandle.ANCHOR, u, colors)
    }
    drawTransformAxisGuide(frame.pivot, axis, colors)
}
