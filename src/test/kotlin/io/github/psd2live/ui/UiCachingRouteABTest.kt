/**
 * Verifies UI caching and fast-path contracts: `LivePoseChannel` per-slot versioning,
 * `SkiaMonoValuePainter` quantization, hierarchy row hit-testing/scrolling, and fallback ticks.
 */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.testing.onEdt
import io.github.psd2live.ui.state.LivePoseChannel
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.HierarchyFixedRowMath
import io.github.psd2live.ui.views.HierarchyRowHitMetrics
import io.github.psd2live.ui.views.HierarchyScrollController
import io.github.psd2live.ui.views.SkiaMonoValuePainter
import io.github.psd2live.ui.views.texture.AtlasLiveState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UiCachingRouteABTest {

	@Test
	fun `LivePoseChannel increments slotVersion only for the 10 percent active parameters`() {
		val channel = LivePoseChannel()
		val params = (0 until 100).map { i ->
			Parameter(
				id = ParameterId("Param_$i"),
				name = "Param $i",
				min = -30f,
				max = 30f,
				default = 0f,
				repeat = false,
				kind = ParameterKind.NORMAL,
			)
		}
		channel.syncParameters(params)
		val slots = IntArray(100) { i -> channel.slotOf(params[i].id) }

		// Initial pose: all 100 parameters set to 0f.
		val basePose = params.associate { it.id to 0f }
		channel.publishLivePose(basePose)
		val beforeVersions = LongArray(100) { i -> channel.slotVersionAt(slots[i]) }

		// Next frame: only 10 parameters move; 90 stay stationary.
		val nextPose = params.mapIndexed { idx, p ->
			p.id to if (idx < 10) (idx + 1) * 0.5f else 0f
		}.toMap()
		channel.publishLivePose(nextPose)

		var changedCount = 0
		var unchangedCount = 0
		for (i in 0 until 100) {
			val after = channel.slotVersionAt(slots[i])
			if (after != beforeVersions[i]) changedCount++ else unchangedCount++
		}
		assertEquals(10, changedCount)
		assertEquals(90, unchangedCount)

		// Scrubbing one slot bumps only that slot.
		val scrubBefore = LongArray(100) { i -> channel.slotVersionAt(slots[i]) }
		channel.setScrubValues(mapOf(params[42].id to 12.5f), mapOf(params[42].id to 12.5f))
		for (i in 0 until 100) {
			if (i == 42) assertNotEquals(scrubBefore[i], channel.slotVersionAt(slots[i]))
			else assertEquals(scrubBefore[i], channel.slotVersionAt(slots[i]))
		}
		channel.commitScrubValues(mapOf(params[42].id to 12.5f))
		assertEquals(12.5f, channel.readValueAtSlot(slots[42], params[42].id, 0f))
	}

	@Test
	fun `SkiaMonoValuePainter quantizedKey coalesces sub-display float jitter`() {
		val painter = SkiaMonoValuePainter(fontSizeSp = 11.5f)
		try {
			// Both format to "0.12" -> identical quantized key (no redraw needed).
			assertEquals(painter.quantizedKey(0.121f), painter.quantizedKey(0.124f))
			// "0.13" -> different quantized key (triggers redraw).
			assertNotEquals(painter.quantizedKey(0.124f), painter.quantizedKey(0.126f))
			// >= 10 switches to 1-decimal mode ("12.3").
			assertEquals(painter.quantizedKey(12.31f), painter.quantizedKey(12.34f))
			assertNotEquals(painter.quantizedKey(12.34f), painter.quantizedKey(12.36f))
		} finally {
			painter.close()
		}
	}

	@Test
	fun `HierarchyFixedRowMath and HierarchyScrollController provide exact O(1) hit-testing and scrolling`() {
		val rowH = 20f
		val topPad = 2f
		val rowCount = 1000
		val controller = HierarchyScrollController()
		controller.updateBounds(viewportHeightPx = 400f, contentHeightPx = topPad + rowCount * rowH + 60f)

		assertEquals(0, HierarchyFixedRowMath.rowIndexAt(5f, rowCount, topPad, rowH, 0f))
		assertEquals(10, HierarchyFixedRowMath.rowIndexAt(topPad + 10f * rowH + 1f, rowCount, topPad, rowH, 0f))
		assertEquals(0..20, HierarchyFixedRowMath.visibleRange(400f, rowCount, topPad, rowH, 0f))

		assertTrue(controller.scrollBy(500.0))
		assertEquals(500.0, controller.offsetPx, 1e-4)
		val hitIdx = HierarchyFixedRowMath.rowIndexAt(10f, rowCount, topPad, rowH, controller.offsetPx.toFloat())
		assertEquals(25, hitIdx)

		controller.ensureRowVisible(900, topPad, rowH)
		val visAfter = HierarchyFixedRowMath.visibleRange(400f, rowCount, topPad, rowH, controller.offsetPx.toFloat())
		assertTrue(900 in visAfter)

		// Compact-chain segment hit resolution.
		val metrics = HierarchyRowHitMetrics().apply {
			segmentIds = arrayOf("def_root", "def_mid", "def_leaf")
			segmentLefts = floatArrayOf(20f, 80f, 140f)
			segmentRights = floatArrayOf(70f, 130f, 210f)
		}
		assertEquals("def_root", metrics.resolveSegment(45f, "def_leaf"))
		assertEquals("def_mid", metrics.resolveSegment(105f, "def_leaf"))
		assertEquals("def_leaf", metrics.resolveSegment(180f, "def_leaf"))
		assertEquals("def_leaf", metrics.resolveSegment(5f, "def_leaf"))
		assertFalse(controller.scrollBy(0.0))
	}

	@Test
	fun `CanvasEditor non-composited fallback coalesces hover and flushes without recursive tick`() {
		onEdt {
			val vm = PSD2LiveViewModel()
			try {
				val editor = CanvasEditor(vm)
				editor.canvasComposited = false
				editor.hasFallbackFrameDriver = true
				var flushed = 0
				editor.onHoverFlushed = { flushed++ }
				val vp = CanvasViewport(scale = 1.0, offsetX = 0.0, offsetY = 0.0, canvasWidth = 800f, canvasHeight = 600f)

				val tickBefore = editor.observeLiveDrawFallback()
				editor.updateHover(Offset(100f, 120f), vp)
				editor.updateHover(Offset(140f, 160f), vp)
				assertTrue(editor.hasCoalescedHover, "Pointer hover must coalesce while non-composited fallback driver is active")
				val tickQueued = editor.observeLiveDrawFallback()
				assertTrue(tickQueued > tickBefore, "Non-composited hover must bump fallbackTick to schedule Compose draw")

				editor.onFrameBegin()
				assertFalse(editor.hasCoalescedHover, "onFrameBegin must flush pending coalesced hover")
				assertEquals(1, flushed)
				assertEquals(
					tickQueued,
					editor.observeLiveDrawFallback(),
					"Flushing inside onFrameBegin must suppress redraw requests to avoid recursive draw loops",
				)
			} finally {
				vm.close()
			}
		}
	}

	@Test
	fun `AtlasLiveState advances fallbackTick when compositing is inactive`() {
		onEdt {
			val live = AtlasLiveState()
			val tick0 = live.fallbackTick.value
			live.notifyChange(gpu = null)
			assertEquals(1L, live.version)
			assertTrue(live.fallbackTick.value > tick0, "Uncached atlas changes must bump fallbackTick")
		}
	}
}
