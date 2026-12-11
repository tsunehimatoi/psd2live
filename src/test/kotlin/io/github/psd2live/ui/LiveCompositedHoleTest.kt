package io.github.psd2live.ui

import io.github.psd2live.rig.live.INVALID_SLOT
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.state.LivePoseChannel
import io.github.psd2live.ui.state.MotionEditorState
import io.github.psd2live.ui.views.compositeOverArgb
import io.github.psd2live.ui.views.formatCompactParamValue
import io.github.psd2live.ui.views.formatFixedDecimalValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LiveCompositedHoleTest {
	@Test
	fun compactFormattingMatchesParamRules() {
		assertEquals("—", formatCompactParamValue(Float.NaN))
		assertEquals("—", formatCompactParamValue(Float.POSITIVE_INFINITY))
		assertEquals("0.00", formatCompactParamValue(0f))
		assertEquals("1.25", formatCompactParamValue(1.25f))
		assertEquals("-9.99", formatCompactParamValue(-9.99f))
		assertEquals("10.0", formatCompactParamValue(10f))
		assertEquals("-30.0", formatCompactParamValue(-30f))
	}

	@Test
	fun fixedDecimalFormattingWithOptionalSuffix() {
		assertEquals("—", formatFixedDecimalValue(Float.NaN, 2, "s"))
		assertEquals("0.00s", formatFixedDecimalValue(0f, 2, "s"))
		assertEquals("12.35", formatFixedDecimalValue(12.346f, 2, ""))
	}

	@Test
	fun compositeOverArgbBlendsCorrectly() {
		val opaqueBg = 0xFF2B2D30.toInt()
		assertEquals(opaqueBg, compositeOverArgb(0x00FFFFFF, opaqueBg))
		assertEquals(0xFF123456.toInt(), compositeOverArgb(0xFF123456.toInt(), opaqueBg))
		val tinted = compositeOverArgb(0x80FFFFFF.toInt(), 0xFF000000.toInt())
		val r = (tinted ushr 16) and 0xFF
		assertTrue(r in 127..129, "Expected ~50% gray, got channel $r")
		assertEquals(0xFF, (tinted ushr 24) and 0xFF)
	}

	@Test
	fun motionEditorLivePlayheadDecouplesAndSyncsSnapshot() {
		val editor = MotionEditorState()
		assertEquals(0f, editor.playhead)
		assertEquals(0f, editor.livePlayhead)

		editor.setLivePlayheadOnly(1.75f)
		assertEquals(1.75f, editor.livePlayhead)
		assertEquals(0f, editor.playhead)
		assertTrue(editor.livePlayheadVersion > 0L)

		editor.syncPlayheadSnapshot()
		assertEquals(1.75f, editor.playhead)

		editor.playhead = 2.5f
		assertEquals(2.5f, editor.livePlayhead)
		assertEquals(2.5f, editor.playhead)
	}

	@Test
	fun livePoseChannelRespectsPrecedenceAndSlotReads() {
		val channel = LivePoseChannel()
		val px = ParameterId("ParamAngleX")
		val py = ParameterId("ParamAngleY")
		val params = listOf(
			Parameter(id = px, name = "Angle X", min = -30f, max = 30f, default = 0f),
			Parameter(id = py, name = "Angle Y", min = -30f, max = 30f, default = 1f),
		)
		channel.syncParameters(params)
		val slotX = channel.slotOf(px)
		val slotY = channel.slotOf(py)
		assertNotEquals(INVALID_SLOT, slotX)
		assertNotEquals(INVALID_SLOT, slotY)

		assertEquals(0f, channel.readValueAtSlot(slotX, px, 0f))
		assertEquals(1f, channel.readValueAtSlot(slotY, py, 1f))

		// Authored overrides default.
		channel.syncAuthored(mapOf(px to 5f))
		assertEquals(5f, channel.readValueAtSlot(slotX, px, 0f))

		// Live overrides authored while active, and restores authored on clear.
		channel.publishLivePose(mapOf(px to 12.5f, py to -4f))
		assertTrue(channel.liveActive)
		assertEquals(12.5f, channel.readValueAtSlot(slotX, px, 0f))
		assertEquals(-4f, channel.readValueAtSlot(slotY, py, 1f))

		// Scrub overrides live.
		channel.setScrubValues(mapOf(px to -15f), mapOf(px to -15f))
		assertEquals(-15f, channel.readValueAtSlot(slotX, px, 0f))

		channel.clearScrubValues()
		assertEquals(12.5f, channel.readValueAtSlot(slotX, px, 0f))

		channel.publishLivePose(emptyMap())
		assertFalse(channel.liveActive)
		assertEquals(5f, channel.readValueAtSlot(slotX, px, 0f))
		assertEquals(1f, channel.readValueAtSlot(slotY, py, 1f))
	}
}
