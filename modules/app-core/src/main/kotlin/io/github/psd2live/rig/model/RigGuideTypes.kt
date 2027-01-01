/** Presentation models for warp lattice, rotation needle, and deform path visual guide overlays. */
package io.github.psd2live.rig.model

import io.github.psd2live.document.RenderPoint
import java.awt.Color

class WarpLayer(
    val warp: Deformer.Warp,
    val points: FloatArray,
    val baseColor: Color,
    val wireColor: Color,
    val strokeWidth: Float,
    val pointRadius: Int,
    /** Selected or hovered - the deformer currently being worked on. */
    val isActive: Boolean,
    val isDimmed: Boolean,
    /** Currently selected deformer (renders crisp accent border + readable inner lattice). */
    val isSelected: Boolean = false,
    /** Currently hovered deformer (renders elevated solid border + subtle inner lattice). */
    val isHovered: Boolean = false,
    /** Subtle solid inner lattice grid colour so overlapping warps remain clearly readable. */
    val innerWireColor: Color = Color(wireColor.red, wireColor.green, wireColor.blue, (wireColor.alpha * 0.36f).toInt().coerceIn(20, 120)),
    /** Stroke width for the inner lattice grid lines. */
    val innerStrokeWidth: Float = 0.75f,
) {
    /** The colour of the corner mark: brighter while the deformer is the one being worked on. */
    fun accent(): Color = if (isActive) baseColor.brighter() else baseColor
}

class RotationNeedle(
    val rotation: Deformer.Rotation,
    val pivot: RenderPoint,
    val tip: RenderPoint,
    val color: Color,
    val dimmed: Boolean,
)

class DeformPathLook(
    val path: DeformPath,
    val screenPoints: List<Pair<Float, Float>>,
    val curvePoints: List<Pair<Float, Float>>,
    val isSelected: Boolean,
    val isHovered: Boolean,
    val isDimmed: Boolean,
    val curveColor: Color,
    val strokeWidth: Float,
    val drawWidth: Boolean,
    val drawHardness: Boolean,
    val outerRadiusPx: Float,
    val innerRadiusPx: Float,
) {
    fun isCorner(i: Int) = path.points.getOrNull(i)?.corner == true
    val haloColor: Color get() = if (isDimmed) Color(20, 20, 24, 25) else Color(20, 20, 24, 180)
    fun pointRadius(): Int = if (isSelected || isHovered) 5 else if (isDimmed) 2 else 4
    fun diamondSize(): Float = if (isSelected || isHovered) 6f else if (isDimmed) 3f else 4.5f
}
