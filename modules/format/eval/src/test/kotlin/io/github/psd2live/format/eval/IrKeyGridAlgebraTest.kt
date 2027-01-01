/** Verifies key-grid seeding, capture, move, compaction, multi-axis blending, and axis collapsing algebra. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Parameter
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IrKeyGridAlgebraTest {
	private val angleX = "ParamAngleX"
	private val angleY = "ParamAngleY"

	private fun scalarGrid(axes: List<KeyAxis>, value: (IntArray) -> Float): KeyGrid<ChannelValue> {
		val cells = ArrayList<KeyCell<ChannelValue>>()
		val coordinate = IntArray(axes.size)
		while (true) {
			cells += KeyCell(Ints.of(coordinate), ChannelValue.Scalar(value(coordinate)))
			var axisIndex = 0
			while (axisIndex < axes.size && ++coordinate[axisIndex] == axes[axisIndex].keys.size) {
				coordinate[axisIndex] = 0
				axisIndex++
			}
			if (axisIndex == axes.size) return KeyGrid(axes, cells)
		}
	}

	private fun assertRefinesBack(original: KeyGrid<ChannelValue>, reduced: KeyGrid<ChannelValue>) {
		val restored = reduced.refinedToUnion(
			original.axes.associate { it.parameter to it.keys.shared() },
			emptyMap(),
			ChannelValueInterpolator,
		)
		assertEquals(original.cells.size, restored.cells.size)
		val byIdx = cellsByLinearIndex(restored)
		for (cell in original.cells) {
			val counterpart = assertNotNull(byIdx[original.linearIndexOf(cell.coordinate)])
			assertEquals(cell.form, counterpart.form)
		}
	}

	@Test
	fun seedInsertMoveCaptureAndCollapseWorkAndPreserveInvariants() {
		val p1 = Parameter("P1", "P1", -1f, 1f, 0f)
		val seeded = (null as KeyGrid<MeshOffsets>?).withAxisSeeded(p1, MeshOffsets(Floats.values(1f, 2f)))
		assertNotNull(seeded)
		assertTrue(seeded.isDense)
		assertEquals(0, seeded.axisIndexOf("P1"))
		assertEquals(listOf(-1f, 0f, 1f), seeded.axes.single().keys.shared().toList())

		// Insert key at 0.5 and capture a new form
		val captured = seeded.withFormCaptured(
			pose = { 0.5f },
			form = MeshOffsets(Floats.values(9f, 10f)),
			interpolator = MeshOffsetsInterpolator,
		)
		assertEquals(4, captured.axes.single().keys.size)
		assertEquals(2, captured.keyIndexAt("P1", 0.5f))
		assertEquals(Floats.values(9f, 10f), cellsByLinearIndex(captured)[2]?.form?.deltas)

		// Move key 2 past key 3 (1.5f)
		val moved = captured.withKeyMoved("P1", 2, 1.5f)
		assertEquals(listOf(-1f, 0f, 1f, 1.5f), moved.axes.single().keys.shared().toList())
		assertEquals(Floats.values(9f, 10f), cellsByLinearIndex(moved)[3]?.form?.deltas)

		// Remove keys until axis collapses to null
		val r1 = moved.withKeyRemoved("P1", 3)
		assertNotNull(r1)
		val r2 = r1.withKeyRemoved("P1", 2)
		assertNotNull(r2)
		assertNull(r2.withKeyRemoved("P1", 1))
	}

	@Test
	fun sparseGridIsDetected() {
		val sparse = KeyGrid(
			listOf(KeyAxis("P1", Floats.values(0f, 1f))),
			listOf(KeyCell(Ints.values(0), ChannelValue.Scalar(1f))),
		)
		assertFalse(sparse.isDense)
	}

	@Test
	fun droppedKeysRefineBackBitExactAndCloseKeysStay() {
		val axis = KeyAxis(angleX, Floats.values(0.5f, 2f, 2.999f, 3f, 4f, 4.999f, 5f, 8f))
		val original = scalarGrid(listOf(axis)) { 810f }
		val result = original.compacted(ChannelValueInterpolator, axisSpansRange = { false })
		val reduced = assertIs<CompactionResult.Reduced<ChannelValue>>(result).grid
		assertRefinesBack(original, reduced)
		assertTrue(reduced.axes.single().keys.size < axis.keys.size)

		val axes2 = listOf(
			KeyAxis(angleX, Floats.of(FloatArray(40) { it * 0.75f })),
			KeyAxis(angleY, Floats.of(FloatArray(30) { it * 1.5f - 20f })),
		)
		val original2 = scalarGrid(axes2) { c -> (c[0] / 7) * 3.1f + (c[1] / 4) * 0.37f + if (c[0] % 11 == 5) 0.01f else 0f }
		val reduced2 = assertIs<CompactionResult.Reduced<ChannelValue>>(original2.compacted(ChannelValueInterpolator)).grid
		assertRefinesBack(original2, reduced2)
		assertTrue(reduced2.cells.size < original2.cells.size)
	}

	@Test
	fun fiveFractionalAxesBlendWithoutCapping() {
		val params = List(5) { "Param$it" }
		val axes = listOf(
			KeyAxis(params[0], Floats.values(-1f, 0f, 1f)),
			KeyAxis(params[1], Floats.values(-1f, 0f, 1f)),
			KeyAxis(params[2], Floats.values(0f, 1f)),
			KeyAxis(params[3], Floats.values(0f, 1f, 2f, 3f)),
			KeyAxis(params[4], Floats.values(0f, 1f)),
		)
		val pose = params.zip(listOf(0.3f, -0.4f, 0.45f, 1.55f, 0.85f)).toMap()
		val separable = scalarGrid(axes) { c -> c.indices.sumOf { i -> axes[i].keys[c[i]].toDouble() * (i + 1) }.toFloat() }
		val expected = pose.values.withIndex().sumOf { (i, v) -> v.toDouble() * (i + 1) }.toFloat()
		val corners = assertNotNull(gridCorners(separable) { pose.getValue(it) })
		val cells = cellsByLinearIndex(separable)
		val actual = corners.sumOf { (cells.getValue(it.linearIndex).form as ChannelValue.Scalar).value.toDouble() * it.weight }.toFloat()
		assertTrue(abs(actual - expected) < 1e-4f)
	}

	@Test
	fun collapsingChannelsLiftsConstants() {
		val grid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("P", Floats.values(-1f, 0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(0.2f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(0.75f)),
				KeyCell(Ints.values(2), ChannelValue.Scalar(1.0f)),
			),
		)
		val collapsed = mapOf(Channel.OPACITY to grid).withAxisCollapsedLifting("P", 0f)
		assertTrue(collapsed.channels.isEmpty())
		assertEquals(ChannelValue.Scalar(0.75f), collapsed.lifted[Channel.OPACITY])
	}

	@Test
	fun retainingConstantCollapsePreservesLastAxisInterpolatesMidpointsAndClampsOutOfSpan() {
		val p1 = KeyAxis("P1", Floats.values(-1f, 0f, 1f))
		val left = LatticePoints(Floats.values(0f, 0f, 10f, 0f))
		val mid = LatticePoints(Floats.values(2f, 4f, 12f, 4f))
		val right = LatticePoints(Floats.values(6f, 8f, 16f, 8f))
		val oneAxis = KeyGrid(
			listOf(p1),
			listOf(
				KeyCell(Ints.values(0), left),
				KeyCell(Ints.values(1), mid),
				KeyCell(Ints.values(2), right),
			),
		)
		// Exact key hit slices bit-identically into a 0-axis constant grid.
		val exact = oneAxis.withAxisCollapsedRetainingConstant("P1", 0f, LatticePointsInterpolator)
		assertTrue(exact.axes.isEmpty())
		assertEquals(1, exact.cells.size)
		assertEquals(0, exact.cells.single().coordinate.size)
		assertEquals(mid.points, exact.cells.single().form.points)

		// Default strictly between two keys blends with the interpolator.
		val twoKey = KeyGrid(
			listOf(KeyAxis("P1", Floats.values(-1f, 1f))),
			listOf(KeyCell(Ints.values(0), left), KeyCell(Ints.values(1), right)),
		)
		val interpolated = twoKey.withAxisCollapsedRetainingConstant("P1", 0f, LatticePointsInterpolator)
		assertTrue(interpolated.axes.isEmpty())
		assertEquals(Floats.values(3f, 4f, 13f, 4f), interpolated.cells.single().form.points)

		// Out-of-span keep value clamps to the nearest endpoint key.
		val clampedGrid = KeyGrid(
			listOf(KeyAxis("P1", Floats.values(0.25f, 1f))),
			listOf(KeyCell(Ints.values(0), mid), KeyCell(Ints.values(1), right)),
		)
		val clamped = clampedGrid.withAxisCollapsedRetainingConstant("P1", 0f, LatticePointsInterpolator)
		assertTrue(clamped.axes.isEmpty())
		assertEquals(mid.points, clamped.cells.single().form.points)

		// Multi-axis collapse interpolates every remaining slice along the removed axis.
		val p2 = KeyAxis("P2", Floats.values(0f, 1f))
		val twoAxes = KeyGrid(
			listOf(KeyAxis("P1", Floats.values(-1f, 1f)), p2),
			listOf(
				KeyCell(Ints.values(0, 0), left),
				KeyCell(Ints.values(1, 0), right),
				KeyCell(Ints.values(0, 1), mid),
				KeyCell(Ints.values(1, 1), right),
			),
		)
		val remaining = twoAxes.withAxisCollapsedRetainingConstant("P1", 0f, LatticePointsInterpolator)
		assertEquals(listOf("P2"), remaining.axes.map { it.parameter })
		assertEquals(Floats.values(3f, 4f, 13f, 4f), cellsByLinearIndex(remaining).getValue(0).form.points)
		assertEquals(Floats.values(4f, 6f, 14f, 6f), cellsByLinearIndex(remaining).getValue(1).form.points)

		// Removing 1 of 2 keys with retainConstant=true yields a 0-axis constant grid holding the surviving key.
		val survived = assertNotNull(twoKey.withKeyRemoved("P1", 1, retainConstant = true))
		assertTrue(survived.axes.isEmpty())
		assertEquals(left.points, survived.cells.single().form.points)
		assertNull(twoKey.withKeyRemoved("P1", 1))
	}
}
