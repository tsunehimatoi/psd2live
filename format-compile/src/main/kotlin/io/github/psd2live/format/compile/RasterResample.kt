package io.github.psd2live.format.compile

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Deterministic resampling of straight-alpha RGBA8888 rasters, separable per axis and done on
 * premultiplied values so transparent pixels never bleed their colour into the result.
 *
 * Each output pixel `i` covers the source interval `[origin + i * step, origin + (i + 1) * step)`.
 * Where the step is at least one source pixel (shrinking) the pixel is the area average of that
 * interval; where it is smaller (enlarging) the pixel is the bilinear sample at its centre. Source
 * pixels outside the raster read as transparent, so an interval hanging over the edge fades out.
 * The arithmetic is plain float math in a fixed order, so equal inputs give equal bytes on every JVM.
 */
public object RasterResample {
	/** [rgba] ([width] x [height]) stretched onto [newWidth] x [newHeight]. Returns [rgba] itself when the size is unchanged. */
	public fun resize(rgba: ByteArray, width: Int, height: Int, newWidth: Int, newHeight: Int): ByteArray {
		if (newWidth == width && newHeight == height) return rgba
		return resample(rgba, width, height, newWidth, newHeight,
			0.0, width.toDouble() / newWidth, 0.0, height.toDouble() / newHeight)
	}

	/**
	 * A [newWidth] x [newHeight] raster whose pixel (i, j) covers the source rectangle starting at
	 * ([originX] + i * [stepX], [originY] + j * [stepY]) of size [stepX] x [stepY] source pixels.
	 */
	public fun resample(
		rgba: ByteArray, width: Int, height: Int, newWidth: Int, newHeight: Int,
		originX: Double, stepX: Double, originY: Double, stepY: Double,
	): ByteArray {
		require(width >= 0 && height >= 0 && newWidth >= 0 && newHeight >= 0) { "Raster sizes must not be negative" }
		require(rgba.size.toLong() == width.toLong() * height * 4) { "RGBA buffer does not match its size" }
		require(stepX.isFinite() && stepY.isFinite() && stepX > 0.0 && stepY > 0.0) { "Resample step must be positive" }
		val out = ByteArray(Math.multiplyExact(Math.multiplyExact(newWidth, newHeight), 4))
		if (width == 0 || height == 0 || newWidth == 0 || newHeight == 0) return out
		val columns = buildWeights(width, newWidth, originX, stepX)
		val rows = buildWeights(height, newHeight, originY, stepY)
		val horizontal = FloatArray(Math.multiplyExact(Math.multiplyExact(newWidth, height), 4))
		val caller = Thread.currentThread()
		val parallel = width.toLong() * height >= 262_144L || newWidth.toLong() * newHeight >= 262_144L

		fun horizontalRow(y: Int, line: FloatArray) {
			if (caller.isInterrupted) throw InterruptedException()
			val base = y * width * 4
			var minX = width
			var maxX = -1
			for (x in 0 until width) {
				val offset = base + x * 4
				val aByte = rgba[offset + 3].toInt() and 0xff
				val lo = x * 4
				if (aByte == 0) {
					line[lo] = 0f; line[lo + 1] = 0f; line[lo + 2] = 0f; line[lo + 3] = 0f
				} else {
					if (x < minX) minX = x
					maxX = x
					val alpha = aByte / 255f
					line[lo] = (rgba[offset].toInt() and 0xff) * alpha
					line[lo + 1] = (rgba[offset + 1].toInt() and 0xff) * alpha
					line[lo + 2] = (rgba[offset + 2].toInt() and 0xff) * alpha
					line[lo + 3] = alpha
				}
			}
			if (maxX < minX) return // Entire row is transparent; horizontal is already zeroed.
			val target = y * newWidth * 4
			val cStarts = columns.starts
			val cCounts = columns.counts
			val cOffsets = columns.weightOffsets
			val cWeights = columns.weights
			for (i in 0 until newWidth) {
				val count = cCounts[i]
				if (count == 0) continue
				val first = cStarts[i]
				if (first > maxX || first + count - 1 < minX) continue
				val wOff = cOffsets[i]
				var r = 0f; var g = 0f; var b = 0f; var a = 0f
				var src = first * 4
				for (k in 0 until count) {
					val weight = cWeights[wOff + k]
					r += line[src] * weight
					g += line[src + 1] * weight
					b += line[src + 2] * weight
					a += line[src + 3] * weight
					src += 4
				}
				val o = target + i * 4
				horizontal[o] = r; horizontal[o + 1] = g; horizontal[o + 2] = b; horizontal[o + 3] = a
			}
		}

		fun verticalRow(j: Int) {
			if (caller.isInterrupted) throw InterruptedException()
			val count = rows.counts[j]
			if (count == 0) return
			val first = rows.starts[j]
			val wOff = rows.weightOffsets[j]
			val rWeights = rows.weights
			val rowStride = newWidth * 4
			val outRow = j * rowStride
			if (count == 1) {
				val weight = rWeights[wOff]
				val srcRow = first * rowStride
				for (i in 0 until newWidth) {
					val src = srcRow + i * 4
					val a = horizontal[src + 3] * weight
					if (a <= 0f) continue
					val alpha = if (a > 1f) 1f else a
					val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
					if (alphaByte == 0) continue
					val o = outRow + i * 4
					out[o] = ((horizontal[src] * weight) / a).roundToInt().coerceIn(0, 255).toByte()
					out[o + 1] = ((horizontal[src + 1] * weight) / a).roundToInt().coerceIn(0, 255).toByte()
					out[o + 2] = ((horizontal[src + 2] * weight) / a).roundToInt().coerceIn(0, 255).toByte()
					out[o + 3] = alphaByte.toByte()
				}
				return
			}
			if (count == 2) {
				val w0 = rWeights[wOff]; val w1 = rWeights[wOff + 1]
				val s0 = first * rowStride; val s1 = (first + 1) * rowStride
				for (i in 0 until newWidth) {
					val i4 = i * 4
					val p0 = s0 + i4; val p1 = s1 + i4
					val a = horizontal[p0 + 3] * w0 + horizontal[p1 + 3] * w1
					if (a <= 0f) continue
					val alpha = if (a > 1f) 1f else a
					val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
					if (alphaByte == 0) continue
					val r = horizontal[p0] * w0 + horizontal[p1] * w1
					val g = horizontal[p0 + 1] * w0 + horizontal[p1 + 1] * w1
					val b = horizontal[p0 + 2] * w0 + horizontal[p1 + 2] * w1
					val o = outRow + i4
					out[o] = (r / a).roundToInt().coerceIn(0, 255).toByte()
					out[o + 1] = (g / a).roundToInt().coerceIn(0, 255).toByte()
					out[o + 2] = (b / a).roundToInt().coerceIn(0, 255).toByte()
					out[o + 3] = alphaByte.toByte()
				}
				return
			}
			val baseRow = first * rowStride
			for (i in 0 until newWidth) {
				var r = 0f; var g = 0f; var b = 0f; var a = 0f
				var src = baseRow + i * 4
				for (k in 0 until count) {
					val weight = rWeights[wOff + k]
					r += horizontal[src] * weight
					g += horizontal[src + 1] * weight
					b += horizontal[src + 2] * weight
					a += horizontal[src + 3] * weight
					src += rowStride
				}
				if (a <= 0f) continue
				val alpha = if (a > 1f) 1f else a
				val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
				if (alphaByte == 0) continue
				val o = outRow + i * 4
				out[o] = (r / a).roundToInt().coerceIn(0, 255).toByte()
				out[o + 1] = (g / a).roundToInt().coerceIn(0, 255).toByte()
				out[o + 2] = (b / a).roundToInt().coerceIn(0, 255).toByte()
				out[o + 3] = alphaByte.toByte()
			}
		}

		if (parallel && height >= 64) {
			val stripe = 32
			val stripes = (height + stripe - 1) / stripe
			java.util.stream.IntStream.range(0, stripes).parallel().forEach { s ->
				val line = FloatArray(width * 4)
				val start = s * stripe
				val end = min(height, start + stripe)
				for (y in start until end) horizontalRow(y, line)
			}
		} else {
			val line = FloatArray(width * 4)
			for (y in 0 until height) horizontalRow(y, line)
		}

		if (parallel && newHeight >= 64) {
			val stripe = 32
			val stripes = (newHeight + stripe - 1) / stripe
			java.util.stream.IntStream.range(0, stripes).parallel().forEach { s ->
				val start = s * stripe
				val end = min(newHeight, start + stripe)
				for (j in start until end) verticalRow(j)
			}
		} else {
			for (j in 0 until newHeight) verticalRow(j)
		}
		return out
	}

	private class FlatWeights(
		val starts: IntArray,
		val counts: IntArray,
		val weightOffsets: IntArray,
		val weights: FloatArray,
	)

	private fun buildWeights(size: Int, count: Int, origin: Double, step: Double): FlatWeights {
		val starts = IntArray(count)
		val counts = IntArray(count)
		val offsets = IntArray(count)
		val list = ArrayList<Float>(count * (if (step >= 1.0) (step.toInt() + 2) else 2))
		for (i in 0 until count) {
			offsets[i] = list.size
			val start = origin + i * step
			val end = start + step
			if (step >= 1.0) {
				val first = max(0, floor(start).toInt())
				val last = min(size - 1, floor(end - 1e-9).toInt())
				if (last >= first) {
					starts[i] = first
					counts[i] = last - first + 1
					for (p in first..last) {
						val pd = p.toDouble()
						list.add(((min(end, pd + 1.0) - max(start, pd)) / step).toFloat())
					}
				}
			} else {
				val centre = (start + end) * 0.5
				if (centre >= 0.0 && centre <= size) {
					val position = (centre - 0.5).coerceIn(0.0, (size - 1).toDouble())
					val left = floor(position).toInt()
					val right = min(size - 1, left + 1)
					val fraction = (position - left).toFloat()
					starts[i] = left
					if (right == left || fraction == 0f) {
						counts[i] = 1
						list.add(1f)
					} else {
						counts[i] = 2
						list.add(1f - fraction)
						list.add(fraction)
					}
				}
			}
		}
		val arr = FloatArray(list.size) { list[it] }
		return FlatWeights(starts, counts, offsets, arr)
	}
}
