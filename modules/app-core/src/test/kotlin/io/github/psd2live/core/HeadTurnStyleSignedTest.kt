/**
 * Unit tests verifying symmetric (unsigned) versus asymmetric (signed) [TurnStyle] evaluation.
 */
package io.github.psd2live.core

import io.github.psd2live.core.fit.TurnStyle
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A style may hold one course over the turn - mirrored, so both sides follow the same moves - or each side's own: a
 * signed face must keep the left and right halves apart, where the default (unsigned) one folds them together.
 */
class HeadTurnStyleSignedTest {
	private fun styleBytes(): ByteArray =
		checkNotNull(TurnStyle::class.java.getResourceAsStream("/rig/head-turn-style.bin")).use { it.readBytes() }

	/** The default style with only its face's signed flag turned on: the same coefficients, read as each side's own. */
	private fun signedCopy(bytes: ByteArray): ByteArray {
		require(bytes.size > 6 && String(bytes, 0, 4, Charsets.US_ASCII) == "P2LT") { "Not a head-turn style" }
		val inflater = Inflater().apply { setInput(bytes, 6, bytes.size - 6) }
		val body = ByteArrayOutputStream().also { out ->
			val buf = ByteArray(1 shl 16)
			while (!inflater.finished()) { val n = inflater.inflate(buf); if (n == 0 && inflater.needsInput()) break; out.write(buf, 0, n) }
			inflater.end()
		}.toByteArray()
		var o = 2 + 0
		val names = (body[0].toInt() and 0xff) or ((body[1].toInt() and 0xff) shl 8)
		repeat(names) { o += 1 + (body[o].toInt() and 0xff) }
		o += 2 // the face's two degrees
		body[o] = 1
		val deflater = Deflater().apply { setInput(body); finish() }
		val packed = ByteArrayOutputStream().also { out ->
			val buf = ByteArray(1 shl 16)
			while (!deflater.finished()) { val n = deflater.deflate(buf); if (n > 0) out.write(buf, 0, n) }
			deflater.end()
		}.toByteArray()
		return bytes.copyOf(6) + packed
	}

	@Test
	fun `the default style folds the turn`() {
		val style = TurnStyle.DEFAULT
		val ends = style.ends(TurnStyle.Setting())
		val right = style.at(ends, 0.6f, 0.25f)
		val left = style.at(ends, -0.6f, 0.25f)
		assertEquals(right["slide_x"], left["slide_x"])
		assertEquals(right["slide_y"], left["slide_y"])
	}

	@Test
	fun `a signed style keeps its sides apart`() {
		val style = TurnStyle.read(signedCopy(styleBytes()))
		val ends = style.ends(TurnStyle.Setting())
		val right = style.at(ends, 0.6f, 0.25f)
		val left = style.at(ends, -0.6f, 0.25f)
		assertTrue(
			right["slide_x"] != left["slide_x"] || right["slide_y"] != left["slide_y"],
			"a signed face must evaluate each side on its own terms",
		)
	}

	@Test
	fun `a signed surface's turn term keeps its sign`() {
		val surface = TurnStyle.Surface(1, 1, true)
		val coefficients = arrayOf(floatArrayOf(1f), floatArrayOf(0f), floatArrayOf(0f))
		assertEquals(0.5, surface.at(coefficients, 0.5f, 0f)[0].toDouble(), 1e-6)
		assertEquals(-0.5, surface.at(coefficients, -0.5f, 0f)[0].toDouble(), 1e-6)
	}
}
