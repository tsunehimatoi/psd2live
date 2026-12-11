package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR

/** Neutral shape/form constructors preserving legacy Umamo defaults (`drawOrder = 500f`, `opacity = 1f`, identity tints). */
internal fun meshShape(
	deltas: FloatArray,
	drawOrder: Float = RigIR.DEFAULT_DRAW_ORDER.toFloat(),
	opacity: Float = 1f,
	multiply: Rgb = Rgb.White,
	screen: Rgb = Rgb.Black,
): MeshShape = MeshShape(Floats.wrap(deltas), drawOrder, opacity, multiply, screen)

internal fun partShape(
	drawOrder: Float,
	opacity: Float = 1f,
	multiply: Rgb = Rgb.White,
	screen: Rgb = Rgb.Black,
): PartShape = PartShape(drawOrder, opacity, multiply, screen)

internal fun latticeShape(
	points: FloatArray,
	opacity: Float = 1f,
	multiply: Rgb = Rgb.White,
	screen: Rgb = Rgb.Black,
): LatticeShape = LatticeShape(Floats.wrap(points), opacity, multiply, screen)

internal fun pivotShape(
	x: Float,
	y: Float,
	angle: Float,
	scale: Float,
	flipX: Boolean,
	flipY: Boolean,
	opacity: Float = 1f,
	multiply: Rgb = Rgb.White,
	screen: Rgb = Rgb.Black,
): PivotShape = PivotShape(x, y, angle, scale, flipX, flipY, opacity, multiply, screen)

internal fun meshOffsets(deltas: FloatArray): MeshOffsets = MeshOffsets(Floats.wrap(deltas))

internal fun latticePoints(points: FloatArray): LatticePoints = LatticePoints(Floats.wrap(points))
