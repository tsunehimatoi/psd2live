/** Pure-Kotlin RGBA8888 alpha-bounds analysis, premultiplied area-averaged square thumbnail fitting, and rectangle cropping. */
package io.github.psd2live.format.compile.codec

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

public const val DEFAULT_ALPHA_THRESHOLD: Int = 1

/** Integer pixel rectangle inside a raster. */
public data class PixelBounds(
	public val left: Int,
	public val top: Int,
	public val width: Int,
	public val height: Int,
)

/** Summary of non-transparent pixels in a straight-alpha RGBA8888 raster. */
public class AlphaStats(
	public val opaqueBounds: PixelBounds,
	public val opaquePixelCount: Int,
)

/** Finds the tight bounding box and count of pixels with alpha `>= alphaThreshold`, or null if empty. */
public fun analyzeRgbaAlpha(
	width: Int,
	height: Int,
	rgba: ByteArray,
	alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD,
): AlphaStats? {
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
	return AlphaStats(
		PixelBounds(minColumn, minRow, maxColumn - minColumn + 1, maxRow - minRow + 1),
		opaquePixelCount,
	)
}

/**
 * Scales a straight-alpha RGBA8888 buffer so its longer edge equals [size] and centers it in a
 * transparent [size] x [size] square using premultiplied area averaging.
 */
public fun fitRgbaIntoSquare(
	width: Int,
	height: Int,
	rgba: ByteArray,
	size: Int,
): ByteArray {
	require(size > 0) { "a thumbnail needs a positive size, not $size" }
	val square = ByteArray(size * size * 4)
	if (width <= 0 || height <= 0) {
		return square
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
	return square
}

/** Extracts a rectangle from a straight-alpha RGBA8888 buffer, returning [rgba] itself if unchanged. */
public fun cropRgba(
	srcWidth: Int,
	srcHeight: Int,
	rgba: ByteArray,
	left: Int,
	top: Int,
	width: Int,
	height: Int,
): ByteArray {
	if (left == 0 && top == 0 && width == srcWidth && height == srcHeight) {
		return rgba
	}
	val out = ByteArray(width * height * 4)
	for (rowIndex in 0 until height) {
		val sourceOffset = ((top + rowIndex) * srcWidth + left) * 4
		rgba.copyInto(out, rowIndex * width * 4, sourceOffset, sourceOffset + width * 4)
	}
	return out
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
