package io.github.psd2live.document

import org.umamo.runtime.model.DeformPath
import org.umamo.runtime.model.Deformer
import java.awt.Color

internal class WarpLayer(
    val warp: Deformer.Warp,
    val points: FloatArray,
    val baseColor: Color,
    val wireColor: Color,
    val strokeWidth: Float,
    val pointRadius: Int,
    /** Selected or hovered - the deformer currently being worked on. */
    val isActive: Boolean,
    val isDimmed: Boolean,
) {
    /** The colour of the corner mark: brighter while the deformer is the one being worked on. */
    fun accent(): Color = if (isActive) baseColor.brighter() else baseColor
}

internal class RotationNeedle(
    val rotation: Deformer.Rotation,
    val pivot: RenderPoint,
    val tip: RenderPoint,
    val color: Color,
    val dimmed: Boolean,
)

internal class DeformPathLook(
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
