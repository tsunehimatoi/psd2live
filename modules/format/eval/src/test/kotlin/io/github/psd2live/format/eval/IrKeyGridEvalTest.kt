/** Verifies key-grid bracket binding, empty-channel fallbacks, channel sampling, and geometry grid blending. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class IrKeyGridEvalTest {
	@Test
	fun constantsMatchContract() {
		assertEquals(0.001f, EPS_KEY)
		assertEquals(0.0015f, EPS_SPAN)
	}

	@Test
	fun bindBracketHandlesEmptySingleMultiAndNarrowSpans() {
		assertEquals(AxisBracket(0, 0f), bindBracket(Floats.Empty, 42f))

		val single = Floats.values(0.5f)
		assertEquals(AxisBracket(0, 0f), bindBracket(single, 0.5f))
		assertEquals(AxisBracket(0, 0f), bindBracket(single, 0.5005f))
		assertNull(bindBracket(single, 0.502f))
		assertNull(bindBracket(single, 0.498f))

		val multi = Floats.values(-1f, 0f, 1f)
		assertNull(bindBracket(multi, -1.002f))
		assertNull(bindBracket(multi, 1.001f))
		assertEquals(AxisBracket(0, 0f), bindBracket(multi, -1.0005f))
		assertEquals(AxisBracket(0, 0f), bindBracket(multi, -0.9995f))
		assertEquals(AxisBracket(1, 0f), bindBracket(multi, 0.0005f))
		assertEquals(AxisBracket(2, 0f), bindBracket(multi, 0.9995f))
		val mid = assertNotNull(bindBracket(multi, 0.25f))
		assertEquals(1, mid.index)
		assertEquals(0.25f, mid.fraction, 1e-6f)

		val narrow = Floats.values(0f, 0.0014f, 1f)
		val narrowMid = assertNotNull(bindBracket(narrow, 0.0011f))
		// Value >= keys[0]+EPS_KEY and <= keys[1]-EPS_KEY cannot occur for span 0.0014, test narrow interior:
		val narrow2 = Floats.values(0f, 0.5f, 0.5012f, 1f)
		assertEquals(AxisBracket(2, 0f), bindBracket(narrow2, 0.5011f))
		assertNotNull(narrowMid)
	}

	@Test
	fun emptyChannelTracksFallBackToStatics() {
		val grid = KeyGrid<ChannelValue>(listOf(KeyAxis("Angle", Floats.values(0f, 1f))), emptyList())
		val channels = mapOf(Channel.MULTIPLY_COLOR to grid)
		val staticColor = Rgb(0.2f, 0.4f, 0.6f)
		assertEquals(staticColor, channels.colorAt(Channel.MULTIPLY_COLOR, staticColor, { 0f }))

		val scalarGrid = KeyGrid<ChannelValue>(listOf(KeyAxis("Angle", Floats.values(0f))), emptyList())
		val scalarChannels = mapOf(Channel.OPACITY to scalarGrid)
		assertNull(scalarChannels.scalarOrNull(Channel.OPACITY, { 0f }))
		assertEquals(0.5f, scalarChannels.scalarAt(Channel.OPACITY, 0.5f, { 0f }))
	}

	@Test
	fun channelSamplingCoversScalarColorFlagOverrideAndAllAxes() {
		val opacityGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("P1", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(0.2f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(0.8f)),
			),
		)
		val colorGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("P1", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Color(Rgb(0f, 0f, 1f))),
				KeyCell(Ints.values(1), ChannelValue.Color(Rgb(1f, 0f, 0f))),
			),
		)
		val flagGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("P2", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Flag(true)),
				KeyCell(Ints.values(1), ChannelValue.Flag(false)),
			),
		)
		val channels = mapOf(
			Channel.OPACITY to opacityGrid,
			Channel.MULTIPLY_COLOR to colorGrid,
			Channel.FLIP_X to flagGrid,
		)
		val pose = mapOf("P1" to 0.5f, "P2" to 0.9f)
		assertEquals(0.5f, channels.scalarAt(Channel.OPACITY, 1f, { pose.getValue(it) }), 1e-6f)
		val c = channels.colorAt(Channel.MULTIPLY_COLOR, Rgb.White, { pose.getValue(it) })
		assertEquals(0.5f, c.red, 1e-6f)
		assertEquals(0f, c.green, 1e-6f)
		assertEquals(0.5f, c.blue, 1e-6f)
		// Flag snaps to floor corner (index 0 -> true)
		assertEquals(true, channels.flagAt(Channel.FLIP_X, false, { pose.getValue(it) }))
		// Override wins
		assertEquals(0.123f, channels.scalarAt(Channel.OPACITY, 1f, { pose.getValue(it) }, ChannelValue.Scalar(0.123f)))
		assertEquals(listOf("P1", "P1", "P2"), channels.allAxes().map { it.parameter })
	}

	@Test
	fun geometryGridHelpersBlendCorrectly() {
		val mesh = Mesh(
			id = "m",
			name = "m",
			parent = null,
			geometry = null,
			offsets = KeyGrid(
				listOf(KeyAxis("P", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(10f, 20f))),
				),
			),
		)
		val deltas = assertNotNull(meshGridDefaultDeltas(mesh) { 0.25f })
		assertContentEquals(floatArrayOf(2.5f, 5f), deltas)

		val latticeGrid = KeyGrid(
			listOf(KeyAxis("P", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), LatticePoints(Floats.values(0f, 0f, 10f, 0f))),
				KeyCell(Ints.values(1), LatticePoints(Floats.values(0f, 10f, 10f, 10f))),
			),
		)
		val cp = assertNotNull(warpControlPointsAt(latticeGrid) { 0.5f })
		assertContentEquals(floatArrayOf(0f, 5f, 10f, 5f), cp)

		val pivotGrid = KeyGrid(
			listOf(KeyAxis("P", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), Pivot(0f, 0f, 0f, 1f)),
				KeyCell(Ints.values(1), Pivot(10f, 20f, 90f, 2f)),
			),
		)
		val pivot = assertNotNull(rotationFormAt(pivotGrid) { 0.5f })
		assertTrue(abs(pivot.x - 5f) < 1e-6f)
		assertTrue(abs(pivot.y - 10f) < 1e-6f)
		assertTrue(abs(pivot.angle - 45f) < 1e-6f)
		assertTrue(abs(pivot.scale - 1.5f) < 1e-6f)
	}

	private fun assertTrue(cond: Boolean) {
		kotlin.test.assertTrue(cond)
	}
}
