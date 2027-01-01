/**
 * Verifies DesktopHostNative symbol validation and missing-library handling, plus exact
 * command-word encoding and buffer growth in DesktopOverlayEncoder.
 */
package io.github.psd2live.render

import java.io.File
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopHostNativeContractTest {
	private fun lookupOf(symbols: Collection<String>): SymbolLookup {
		val present = symbols.toSet()
		return SymbolLookup { name ->
			if (name in present) Optional.of(MemorySegment.ofAddress(1L)) else Optional.empty()
		}
	}

	@Test
	fun validateLookupRequiresAllDesktopHostSymbols() {
		assertTrue(DesktopHostNative.validateLookup(lookupOf(DesktopHostNative.REQUIRED_SYMBOLS)))
		for (missing in DesktopHostNative.REQUIRED_SYMBOLS) {
			val partial = lookupOf(DesktopHostNative.REQUIRED_SYMBOLS.filter { it != missing })
			assertFalse(
				DesktopHostNative.validateLookup(partial),
				"Expected lookup missing $missing to be rejected",
			)
		}
	}

	@Test
	fun loadReturnsNullForMissingOrInvalidLibrary() {
		assertNull(DesktopHostNative.load(null))
		assertNull(DesktopHostNative.load(File("definitely-missing-psd2live-desktop-host.invalid")))
	}

	@Test
	fun desktopOverlayEncoderEncodesExactCommandWordsAndGrowsBuffer() {
		DesktopOverlayEncoder(initialWords = 256).use { enc ->
			assertEquals(0, enc.wordCount)

			enc.lineBatch(0xFF112233.toInt(), 2.5f, floatArrayOf(1f, 2f, 3f, 4f))
			enc.pointBatch(0xFF445566.toInt(), 0xFF778899.toInt(), 3.0f, 1.25f, floatArrayOf(5f, 6f))
			enc.polylineBatch(0x80AABBCC.toInt(), 1.5f, closed = true, floatArrayOf(7f, 8f, 9f, 10f, 11f, 12f))
			enc.fillBatch(
				0x40DDEEFF.toInt(),
				listOf(
					floatArrayOf(0f, 0f, 1f, 1f), // < 3 vertices: ignored
					floatArrayOf(10f, 20f, 30f, 20f, 30f, 40f),
				),
			)

			// LineBatch: 4 + 4 = 8 words
			// PointBatch: 6 + 2 = 8 words
			// PolylineBatch: 5 + 6 = 11 words
			// FillBatch: 3 + (1 + 6) = 10 words
			assertEquals(37, enc.wordCount)
			val seg = enc.bufferSegment()
			fun i(word: Int): Int = seg.get(ValueLayout.JAVA_INT, word.toLong() * 4L)
			fun f(word: Int): Float = seg.get(ValueLayout.JAVA_FLOAT, word.toLong() * 4L)

			// LineBatch
			assertEquals(DesktopOverlayEncoder.CMD_LINE_BATCH, i(0))
			assertEquals(0xFF112233.toInt(), i(1))
			assertEquals(2.5f, f(2))
			assertEquals(1, i(3))
			assertEquals(1f, f(4))
			assertEquals(4f, f(7))

			// PointBatch
			assertEquals(DesktopOverlayEncoder.CMD_POINT_BATCH, i(8))
			assertEquals(0xFF445566.toInt(), i(9))
			assertEquals(0xFF778899.toInt(), i(10))
			assertEquals(3.0f, f(11))
			assertEquals(1.25f, f(12))
			assertEquals(1, i(13))
			assertEquals(5f, f(14))
			assertEquals(6f, f(15))

			// PolylineBatch
			assertEquals(DesktopOverlayEncoder.CMD_POLYLINE_BATCH, i(16))
			assertEquals(0x80AABBCC.toInt(), i(17))
			assertEquals(1.5f, f(18))
			assertEquals(1, i(19))
			assertEquals(3, i(20))
			assertEquals(7f, f(21))
			assertEquals(12f, f(26))

			// FillBatch
			assertEquals(DesktopOverlayEncoder.CMD_FILL_BATCH, i(27))
			assertEquals(0x40DDEEFF.toInt(), i(28))
			assertEquals(1, i(29))
			assertEquals(3, i(30))
			assertEquals(10f, f(31))
			assertEquals(40f, f(36))

			// Growth beyond initial 256 words preserves earlier words.
			val bigSegments = FloatArray(1024) { it.toFloat() }
			enc.lineBatch(0xFFFFFFFF.toInt(), 1f, bigSegments)
			assertEquals(37 + 4 + 1024, enc.wordCount)
			assertEquals(DesktopOverlayEncoder.CMD_LINE_BATCH, enc.bufferSegment().get(ValueLayout.JAVA_INT, 0L))
			assertEquals(1023f, enc.bufferSegment().get(ValueLayout.JAVA_FLOAT, (37 + 4 + 1023).toLong() * 4L))

			enc.reset()
			assertEquals(0, enc.wordCount)
		}
	}
}
