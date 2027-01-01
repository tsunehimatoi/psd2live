/** Viewport coordinate transforms and 2D render point helpers for canvas and Cubism rendering. */
package io.github.psd2live.document

data class CanvasViewport(
    val scale: Double,
    val offsetX: Double,
    val offsetY: Double,
    val canvasWidth: Float,
    val canvasHeight: Float,
) {
    fun x(canvasX: Float): Double = offsetX + canvasX * scale
    fun yFromWorld(worldY: Float): Double = offsetY - worldY * scale
    fun canvasX(screenX: Int): Float = canvasX(screenX.toFloat())
    fun canvasY(screenY: Int): Float = canvasY(screenY.toFloat())
    /** The float form the paint tips use: a stroke belongs between two pixels, not on one of them. */
    fun canvasX(screenX: Float): Float = ((screenX - offsetX) / scale).toFloat()
    fun canvasY(screenY: Float): Float = ((screenY - offsetY) / scale).toFloat()
}

/** Normalized viewport passed to the native Cubism renderer. */
data class CubismViewport(val scale: Float, val offsetX: Float, val offsetY: Float)

data class RenderPoint(val x: Float, val y: Float) {
    operator fun plus(other: RenderPoint) = RenderPoint(x + other.x, y + other.y)
    operator fun minus(other: RenderPoint) = RenderPoint(x - other.x, y - other.y)
    operator fun times(scale: Float) = RenderPoint(x * scale, y * scale)
}
