/** Deterministic separable premultiplied-alpha RGBA8888 raster resampling and resizing. */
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
	public fun resize(
		rgba: ByteArray, width: Int, height: Int, newWidth: Int, newHeight: Int,
		caller: Thread = Thread.currentThread(),
		allowParallel: Boolean = true,
	): ByteArray {
		if (newWidth == width && newHeight == height) return rgba
		return resample(rgba, width, height, newWidth, newHeight,
			0.0, width.toDouble() / newWidth, 0.0, height.toDouble() / newHeight,
			caller = caller, allowParallel = allowParallel)
	}

	/**
	 * Resizes [rgba] ([width] x [height]) onto [newWidth] x [newHeight] and writes packed `TYPE_INT_ARGB`
	 * pixels directly into [dst] at ([dstX], [dstY]) with stride [dstStride], avoiding an intermediate
	 * RGBA [ByteArray] allocation and second pass. Produces bit-exact identical pixels to [resize].
	 */
	public fun resizeIntoArgb(
		rgba: ByteArray, width: Int, height: Int,
		newWidth: Int, newHeight: Int,
		dst: IntArray, dstStride: Int, dstX: Int, dstY: Int,
		caller: Thread = Thread.currentThread(),
		allowParallel: Boolean = true,
	) {
		require(width >= 0 && height >= 0 && newWidth >= 0 && newHeight >= 0) { "Raster sizes must not be negative" }
		require(rgba.size.toLong() == width.toLong() * height * 4) { "RGBA buffer does not match its size" }
		if (width == 0 || height == 0 || newWidth == 0 || newHeight == 0) return
		if (newWidth == width && newHeight == height) {
			for (row in 0 until height) {
				if ((row and 63) == 0 && (caller.isInterrupted || Thread.currentThread().isInterrupted)) throw InterruptedException()
				var src = row * width * 4
				var d = (dstY + row) * dstStride + dstX
				val dEnd = d + width
				while (d < dEnd) {
					dst[d++] = ((rgba[src + 3].toInt() and 0xff) shl 24) or ((rgba[src].toInt() and 0xff) shl 16) or
						((rgba[src + 1].toInt() and 0xff) shl 8) or (rgba[src + 2].toInt() and 0xff)
					src += 4
				}
			}
			return
		}
		// Resampling writes zero for fully transparent output pixels, as resize() returns; clear the target
		// rectangle first so stale pixels in a reused buffer cannot show through.
		for (row in 0 until newHeight) {
			val start = (dstY + row) * dstStride + dstX
			java.util.Arrays.fill(dst, start, start + newWidth, 0)
		}
		resampleInto(
			rgba, width, height, newWidth, newHeight,
			0.0, width.toDouble() / newWidth, 0.0, height.toDouble() / newHeight,
			outBytes = null, outArgb = dst, argbStride = dstStride, argbX = dstX, argbY = dstY,
			caller = caller, allowParallel = allowParallel,
		)
	}

	/**
	 * A [newWidth] x [newHeight] raster whose pixel (i, j) covers the source rectangle starting at
	 * ([originX] + i * [stepX], [originY] + j * [stepY]) of size [stepX] x [stepY] source pixels.
	 */
	public fun resample(
		rgba: ByteArray, width: Int, height: Int, newWidth: Int, newHeight: Int,
		originX: Double, stepX: Double, originY: Double, stepY: Double,
		caller: Thread = Thread.currentThread(),
		allowParallel: Boolean = true,
	): ByteArray {
		require(width >= 0 && height >= 0 && newWidth >= 0 && newHeight >= 0) { "Raster sizes must not be negative" }
		require(rgba.size.toLong() == width.toLong() * height * 4) { "RGBA buffer does not match its size" }
		require(stepX.isFinite() && stepY.isFinite() && stepX > 0.0 && stepY > 0.0) { "Resample step must be positive" }
		val out = ByteArray(Math.multiplyExact(Math.multiplyExact(newWidth, newHeight), 4))
		if (width == 0 || height == 0 || newWidth == 0 || newHeight == 0) return out
		resampleInto(rgba, width, height, newWidth, newHeight, originX, stepX, originY, stepY, outBytes = out,
			caller = caller, allowParallel = allowParallel)
		return out
	}

	private fun resampleInto(
		rgba: ByteArray, width: Int, height: Int, newWidth: Int, newHeight: Int,
		originX: Double, stepX: Double, originY: Double, stepY: Double,
		outBytes: ByteArray? = null,
		outArgb: IntArray? = null,
		argbStride: Int = 0,
		argbX: Int = 0,
		argbY: Int = 0,
		caller: Thread = Thread.currentThread(),
		allowParallel: Boolean = true,
	) {
		val columns = buildWeights(width, newWidth, originX, stepX)
		val rows = buildWeights(height, newHeight, originY, stepY)
		var maxRowCount = 1
		for (c in rows.counts) if (c > maxRowCount) maxRowCount = c
		val rowStride = Math.multiplyExact(newWidth, 4)
		val parallel = allowParallel &&
			(width.toLong() * height >= 262_144L || newWidth.toLong() * newHeight >= 262_144L) && newHeight >= 64

		fun writePixel(j: Int, i: Int, rByte: Int, gByte: Int, bByte: Int, aByte: Int) {
			if (outBytes != null) {
				val o = (j * newWidth + i) * 4
				outBytes[o] = rByte.toByte()
				outBytes[o + 1] = gByte.toByte()
				outBytes[o + 2] = bByte.toByte()
				outBytes[o + 3] = aByte.toByte()
			} else if (outArgb != null) {
				outArgb[(argbY + j) * argbStride + argbX + i] = (aByte shl 24) or (rByte shl 16) or (gByte shl 8) or bByte
			}
		}

		fun processVerticalStripe(jStart: Int, jEnd: Int) {
			// Streaming ring buffer of at most maxRowCount horizontal rows (typically 2-4 rows = ~100 KB, L2-cache resident)
			// instead of allocating a giant FloatArray(newWidth * height * 4) per tile.
			val ringSlots = maxRowCount
			val ring = FloatArray(ringSlots * rowStride)
			val ringRowId = IntArray(ringSlots) { -1 }
			val ringEmpty = BooleanArray(ringSlots)
			val line = FloatArray(width * 4)
			val cStarts = columns.starts
			val cCounts = columns.counts
			val cOffsets = columns.weightOffsets
			val cWeights = columns.weights
			val rStarts = rows.starts
			val rCounts = rows.counts
			val rOffsets = rows.weightOffsets
			val rWeights = rows.weights

			fun ensureHorizontalRow(y: Int): Int {
				val slot = y % ringSlots
				if (ringRowId[slot] == y) return slot
				if (caller.isInterrupted || Thread.currentThread().isInterrupted) throw InterruptedException()
				ringRowId[slot] = y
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
				if (maxX < minX) {
					ringEmpty[slot] = true
					return slot
				}
				ringEmpty[slot] = false
				val target = slot * rowStride
				for (i in 0 until newWidth) {
					val count = cCounts[i]
					val o = target + i * 4
					if (count == 0) {
						ring[o] = 0f; ring[o + 1] = 0f; ring[o + 2] = 0f; ring[o + 3] = 0f
						continue
					}
					val first = cStarts[i]
					if (first > maxX || first + count - 1 < minX) {
						ring[o] = 0f; ring[o + 1] = 0f; ring[o + 2] = 0f; ring[o + 3] = 0f
						continue
					}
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
					ring[o] = r; ring[o + 1] = g; ring[o + 2] = b; ring[o + 3] = a
				}
				return slot
			}

			val slotOffsets = IntArray(ringSlots)
			for (j in jStart until jEnd) {
				val count = rCounts[j]
				if (count == 0) continue
				val first = rStarts[j]
				val wOff = rOffsets[j]
				var allEmpty = true
				for (k in 0 until count) {
					val slot = ensureHorizontalRow(first + k)
					slotOffsets[k] = if (ringEmpty[slot]) -1 else slot * rowStride
					if (!ringEmpty[slot]) allEmpty = false
				}
				if (allEmpty) continue
				if (count == 1) {
					val s0 = slotOffsets[0]
					val weight = rWeights[wOff]
					for (i in 0 until newWidth) {
						val src = s0 + i * 4
						val a = ring[src + 3] * weight
						if (a <= 0f) continue
						val alpha = if (a > 1f) 1f else a
						val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
						if (alphaByte == 0) continue
						writePixel(
							j, i,
							((ring[src] * weight) / a).roundToInt().coerceIn(0, 255),
							((ring[src + 1] * weight) / a).roundToInt().coerceIn(0, 255),
							((ring[src + 2] * weight) / a).roundToInt().coerceIn(0, 255),
							alphaByte,
						)
					}
					continue
				}
				if (count == 2) {
					val s0 = slotOffsets[0]; val s1 = slotOffsets[1]
					val w0 = rWeights[wOff]; val w1 = rWeights[wOff + 1]
					when {
						s0 >= 0 && s1 >= 0 -> {
							for (i in 0 until newWidth) {
								val i4 = i * 4
								val p0 = s0 + i4; val p1 = s1 + i4
								val a = ring[p0 + 3] * w0 + ring[p1 + 3] * w1
								if (a <= 0f) continue
								val alpha = if (a > 1f) 1f else a
								val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
								if (alphaByte == 0) continue
								val r = ring[p0] * w0 + ring[p1] * w1
								val g = ring[p0 + 1] * w0 + ring[p1 + 1] * w1
								val b = ring[p0 + 2] * w0 + ring[p1 + 2] * w1
								writePixel(
									j, i,
									(r / a).roundToInt().coerceIn(0, 255),
									(g / a).roundToInt().coerceIn(0, 255),
									(b / a).roundToInt().coerceIn(0, 255),
									alphaByte,
								)
							}
						}
						s0 >= 0 -> {
							for (i in 0 until newWidth) {
								val i4 = i * 4
								val p0 = s0 + i4
								val a = ring[p0 + 3] * w0
								if (a <= 0f) continue
								val alpha = if (a > 1f) 1f else a
								val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
								if (alphaByte == 0) continue
								writePixel(
									j, i,
									((ring[p0] * w0) / a).roundToInt().coerceIn(0, 255),
									((ring[p0 + 1] * w0) / a).roundToInt().coerceIn(0, 255),
									((ring[p0 + 2] * w0) / a).roundToInt().coerceIn(0, 255),
									alphaByte,
								)
							}
						}
						else -> {
							for (i in 0 until newWidth) {
								val i4 = i * 4
								val p1 = s1 + i4
								val a = ring[p1 + 3] * w1
								if (a <= 0f) continue
								val alpha = if (a > 1f) 1f else a
								val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
								if (alphaByte == 0) continue
								writePixel(
									j, i,
									((ring[p1] * w1) / a).roundToInt().coerceIn(0, 255),
									((ring[p1 + 1] * w1) / a).roundToInt().coerceIn(0, 255),
									((ring[p1 + 2] * w1) / a).roundToInt().coerceIn(0, 255),
									alphaByte,
								)
							}
						}
					}
					continue
				}
				for (i in 0 until newWidth) {
					val i4 = i * 4
					var r = 0f; var g = 0f; var b = 0f; var a = 0f
					for (k in 0 until count) {
						val sOff = slotOffsets[k]
						if (sOff < 0) continue
						val src = sOff + i4
						val weight = rWeights[wOff + k]
						r += ring[src] * weight
						g += ring[src + 1] * weight
						b += ring[src + 2] * weight
						a += ring[src + 3] * weight
					}
					if (a <= 0f) continue
					val alpha = if (a > 1f) 1f else a
					val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
					if (alphaByte == 0) continue
					writePixel(
						j, i,
						(r / a).roundToInt().coerceIn(0, 255),
						(g / a).roundToInt().coerceIn(0, 255),
						(b / a).roundToInt().coerceIn(0, 255),
						alphaByte,
					)
				}
			}
		}

		if (parallel) {
			val stripe = 64
			val stripes = (newHeight + stripe - 1) / stripe
			java.util.stream.IntStream.range(0, stripes).parallel().forEach { s ->
				val start = s * stripe
				processVerticalStripe(start, min(newHeight, start + stripe))
			}
		} else {
			processVerticalStripe(0, newHeight)
		}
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
