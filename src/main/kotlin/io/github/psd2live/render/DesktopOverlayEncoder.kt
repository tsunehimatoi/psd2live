/** Reusable off-heap binary command encoder for native GPU/software editor vector overlays. */
package io.github.psd2live.render

import io.github.psd2live.util.closeQuietly
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/**
 * Reusable zero-GC off-heap binary command encoder for `psd2live_desktop_host`'s native GPU/software
 * editor vector overlay renderer (`psd2live_overlay_draw` / `psd2live_overlay_draw_software`).
 *
 * Every encoded word is 4-byte aligned in native byte order; array payloads copy via bulk [MemorySegment.copy].
 */
internal class DesktopOverlayEncoder(initialWords: Int = 4096) : AutoCloseable {
	private var arena: Arena = Arena.ofShared()
	private var capacityWords: Int = initialWords.coerceAtLeast(256)
	private var segment: MemorySegment = arena.allocate(INT, capacityWords.toLong())

	var wordCount: Int = 0
		private set

	internal fun bufferSegment(): MemorySegment = segment

	fun reset() {
		wordCount = 0
	}

	private fun ensureExtra(words: Int) {
		val needed = wordCount + words
		if (needed <= capacityWords) return
		var nextCap = capacityWords
		while (nextCap < needed) nextCap = nextCap shl 1
		val nextArena = Arena.ofShared()
		val nextSeg = nextArena.allocate(INT, nextCap.toLong())
		if (wordCount > 0) {
			MemorySegment.copy(segment, 0L, nextSeg, 0L, wordCount.toLong() * 4L)
		}
		val oldArena = arena
		arena = nextArena
		segment = nextSeg
		capacityWords = nextCap
		oldArena.close()
	}

	private fun putInt(v: Int) {
		segment.set(INT, wordCount.toLong() * 4L, v)
		wordCount++
	}

	private fun putFloat(v: Float) {
		segment.set(FLOAT, wordCount.toLong() * 4L, v)
		wordCount++
	}

	private fun putFloats(values: FloatArray, count: Int = values.size) {
		if (count <= 0) return
		MemorySegment.copy(values, 0, segment, FLOAT, wordCount.toLong() * 4L, count)
		wordCount += count
	}

	fun lineBatch(argb: Int, width: Float, segments: FloatArray) {
		val segCount = segments.size / 4
		if (segCount <= 0) return
		val floats = segCount * 4
		ensureExtra(4 + floats)
		putInt(CMD_LINE_BATCH)
		putInt(argb)
		putFloat(width)
		putInt(segCount)
		putFloats(segments, floats)
	}

	fun pointBatch(fillArgb: Int, strokeArgb: Int, radius: Float, ring: Float, centers: FloatArray) {
		val ptCount = centers.size / 2
		if (ptCount <= 0) return
		val floats = ptCount * 2
		ensureExtra(6 + floats)
		putInt(CMD_POINT_BATCH)
		putInt(fillArgb)
		putInt(strokeArgb)
		putFloat(radius)
		putFloat(ring)
		putInt(ptCount)
		putFloats(centers, floats)
	}

	fun polylineBatch(argb: Int, width: Float, closed: Boolean, points: FloatArray) {
		val ptCount = points.size / 2
		if (ptCount < 2) return
		val floats = ptCount * 2
		ensureExtra(5 + floats)
		putInt(CMD_POLYLINE_BATCH)
		putInt(argb)
		putFloat(width)
		putInt(if (closed) 1 else 0)
		putInt(ptCount)
		putFloats(points, floats)
	}

	fun fillBatch(argb: Int, contours: List<FloatArray>) {
		var validContours = 0
		var totalWords = 3
		for (c in contours) {
			val v = c.size / 2
			if (v >= 3) {
				validContours++
				totalWords += 1 + v * 2
			}
		}
		if (validContours == 0) return
		ensureExtra(totalWords)
		putInt(CMD_FILL_BATCH)
		putInt(argb)
		putInt(validContours)
		for (c in contours) {
			val v = c.size / 2
			if (v >= 3) {
				putInt(v)
				putFloats(c, v * 2)
			}
		}
	}

	override fun close() {
		wordCount = 0
		arena.closeQuietly()
	}

	companion object {
		private val INT = ValueLayout.JAVA_INT
		private val FLOAT = ValueLayout.JAVA_FLOAT

		const val CMD_LINE_BATCH: Int = 4
		const val CMD_POINT_BATCH: Int = 5
		const val CMD_POLYLINE_BATCH: Int = 6
		const val CMD_FILL_BATCH: Int = 7
	}
}
