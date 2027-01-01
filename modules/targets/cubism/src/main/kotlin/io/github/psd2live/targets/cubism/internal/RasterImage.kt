/** Straight-alpha RGBA8888 raster image model with alpha-bounds analysis, cropping, and area-averaged thumbnail fitting. */
package io.github.psd2live.targets.cubism.internal

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

public const val DEFAULT_ALPHA_THRESHOLD: Int = 1

public data class LayerBounds(
	val left: Int,
	val top: Int,
	val width: Int,
	val height: Int,
)

public class AlphaAnalysis(
	public val opaqueBounds: LayerBounds,
	public val opaquePixelCount: Int,
)

public class RasterImage(
	public val width: Int,
	public val height: Int,
	public val rgba: ByteArray,
)

internal fun analyzeAlpha(
	width: Int,
	height: Int,
	rgba: ByteArray,
	alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD,
): AlphaAnalysis? {
	if (width <= 0 || height <= 0) return null
	require(rgba.size.toLong() == width.toLong() * height.toLong() * 4L) {
		"rgba size ${rgba.size} does not match $width x $height x 4"
	}
	require(alphaThreshold in 1..255) {
		"alphaThreshold must be in 1..255: $alphaThreshold"
	}
	var opaquePixelCount = 0
	var minRow = Int.MAX_VALUE
	var maxRow = -1
	var minColumn = Int.MAX_VALUE
	var maxColumn = -1
	var pixelIndex = 0
	for (rowIndex in 0 until height) {
		for (columnIndex in 0 until width) {
			val alpha = rgba[pixelIndex * 4 + 3].toInt() and 0xFF
			if (alpha >= alphaThreshold) {
				opaquePixelCount++
				if (rowIndex < minRow) minRow = rowIndex
				if (rowIndex > maxRow) maxRow = rowIndex
				if (columnIndex < minColumn) minColumn = columnIndex
				if (columnIndex > maxColumn) maxColumn = columnIndex
			}
			pixelIndex++
		}
	}
	if (opaquePixelCount == 0) return null
	return AlphaAnalysis(
		LayerBounds(minColumn, minRow, maxColumn - minColumn + 1, maxRow - minRow + 1),
		opaquePixelCount,
	)
}

internal fun RasterImage.analyzeAlpha(alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD): AlphaAnalysis? =
	analyzeAlpha(width, height, rgba, alphaThreshold)

internal fun RasterImage.fittedInto(size: Int): RasterImage {
	require(size > 0) { "a thumbnail needs a positive size, not $size" }
	val square = ByteArray(size * size * 4)
	if (width <= 0 || height <= 0) {
		return RasterImage(size, size, square)
	}
	val scale = size.toDouble() / maxOf(width, height)
	val fittedWidth = (width * scale).roundToInt().coerceIn(1, size)
	val fittedHeight = (height * scale).roundToInt().coerceIn(1, size)
	val offsetX = (size - fittedWidth) / 2
	val offsetY = (size - fittedHeight) / 2
	val columnSpans = axisSpans(width, fittedWidth)
	val rowSpans = axisSpans(height, fittedHeight)
	for (destinationRow in 0 until fittedHeight) {
		val rowSpan = rowSpans[destinationRow]
		for (destinationColumn in 0 until fittedWidth) {
			val columnSpan = columnSpans[destinationColumn]
			var red = 0.0
			var green = 0.0
			var blue = 0.0
			var alpha = 0.0
			var coverage = 0.0
			for (rowTap in 0 until rowSpan.count) {
				val sourceRow = rowSpan.first + rowTap
				val rowWeight = rowSpan.weights[rowTap]
				for (columnTap in 0 until columnSpan.count) {
					val sourceColumn = columnSpan.first + columnTap
					val weight = rowWeight * columnSpan.weights[columnTap]
					val offset = (sourceRow * width + sourceColumn) * 4
					val sourceAlpha = (rgba[offset + 3].toInt() and 0xFF).toDouble()
					red += (rgba[offset].toInt() and 0xFF) * sourceAlpha * weight
					green += (rgba[offset + 1].toInt() and 0xFF) * sourceAlpha * weight
					blue += (rgba[offset + 2].toInt() and 0xFF) * sourceAlpha * weight
					alpha += sourceAlpha * weight
					coverage += weight
				}
			}
			if (coverage <= 0.0 || alpha <= 0.0) continue
			val destinationOffset = ((offsetY + destinationRow) * size + offsetX + destinationColumn) * 4
			square[destinationOffset] = (red / alpha).roundToInt().coerceIn(0, 255).toByte()
			square[destinationOffset + 1] = (green / alpha).roundToInt().coerceIn(0, 255).toByte()
			square[destinationOffset + 2] = (blue / alpha).roundToInt().coerceIn(0, 255).toByte()
			square[destinationOffset + 3] = (alpha / coverage).roundToInt().coerceIn(0, 255).toByte()
		}
	}
	return RasterImage(size, size, square)
}

private class AxisSpan(val first: Int, val count: Int, val weights: DoubleArray)

private fun axisSpans(sourceLength: Int, destinationLength: Int): Array<AxisSpan> {
	val ratio = sourceLength.toDouble() / destinationLength
	return Array(destinationLength) { destinationIndex ->
		val start = destinationIndex * ratio
		val end = ((destinationIndex + 1) * ratio).coerceAtMost(sourceLength.toDouble())
		val first = floor(start).toInt().coerceIn(0, sourceLength - 1)
		val last = (ceil(end).toInt() - 1).coerceIn(first, sourceLength - 1)
		val weights = DoubleArray(last - first + 1) { tap ->
			val sourceIndex = first + tap
			(minOf(end, sourceIndex + 1.0) - maxOf(start, sourceIndex.toDouble())).coerceAtLeast(0.0)
		}
		AxisSpan(first, weights.size, weights)
	}
}

internal fun RasterImage.cropped(bounds: LayerBounds): RasterImage {
	if (bounds.left == 0 && bounds.top == 0 && bounds.width == width && bounds.height == height) {
		return this
	}
	val out = ByteArray(bounds.width * bounds.height * 4)
	for (rowIndex in 0 until bounds.height) {
		val sourceOffset = ((bounds.top + rowIndex) * width + bounds.left) * 4
		rgba.copyInto(out, rowIndex * bounds.width * 4, sourceOffset, sourceOffset + bounds.width * 4)
	}
	return RasterImage(bounds.width, bounds.height, out)
}
