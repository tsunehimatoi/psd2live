/** Verifies tightly spaced step-switch keyform keys resolve without collapsing during bracket lookup and compiled sampling. */
package io.github.psd2live.rig

import io.github.psd2live.format.model.ChannelValue as IrChannelValue
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Parameter as IrParameter
import io.github.psd2live.rig.live.CompiledScalarChannel
import io.github.psd2live.rig.live.ParameterSlotTable
import io.github.psd2live.rig.model.bindBracket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class StepSwitchKeyformSamplingTest {
	@Test
	fun tightStepKeysResolveWithoutCollapsing() {
		val keys = floatArrayOf(0f, 1.499f, 1.5f, 3f)
		val atLow = assertNotNull(bindBracket(keys, 1.499f))
		assertEquals(1, atLow.index)
		assertEquals(0f, atLow.fraction)

		val atHigh = assertNotNull(bindBracket(keys, 1.5f))
		assertEquals(2, atHigh.index)
		assertEquals(0f, atHigh.fraction)

		val slots = ParameterSlotTable.fromParameters(listOf(IrParameter("ParamToggle", "Toggle", 0f, 3f, 0f)))
		val grid = KeyGrid<IrChannelValue>(
			axes = listOf(KeyAxis("ParamToggle", Floats.wrap(keys))),
			cells = listOf(
				KeyCell(Ints.wrap(intArrayOf(0)), IrChannelValue.Scalar(0f)),
				KeyCell(Ints.wrap(intArrayOf(1)), IrChannelValue.Scalar(0f)),
				KeyCell(Ints.wrap(intArrayOf(2)), IrChannelValue.Scalar(1f)),
				KeyCell(Ints.wrap(intArrayOf(3)), IrChannelValue.Scalar(1f)),
			),
		)
		val compiled = assertNotNull(CompiledScalarChannel.compile(grid, slots, null))
		val corners = IntArray(4)
		val weights = FloatArray(4)
		assertEquals(0f, compiled.sampleOrStatic(-1f, floatArrayOf(1.499f), corners, weights))
		assertEquals(1f, compiled.sampleOrStatic(-1f, floatArrayOf(1.5f), corners, weights))
	}
}
