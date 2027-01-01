/**
 * Verifies live composited hole lifecycle, Skia cache recovery, pose channel precedence, and formatting helpers.
 */
package io.github.psd2live.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.psd2live.rig.live.INVALID_SLOT
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.state.LivePoseChannel
import io.github.psd2live.ui.state.MotionEditorState
import io.github.psd2live.ui.views.CompositedDraw
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.SkiaStaticLayerCache
import io.github.psd2live.ui.views.compositeOverArgb
import io.github.psd2live.ui.views.formatCompactParamValue
import io.github.psd2live.ui.views.formatFixedDecimalValue
import org.jetbrains.skia.Surface
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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

	@Test
	fun rekeyingViewIdOrOrderDoesNotCloseRememberedCloseablesUntilRemoval() = io.github.psd2live.testing.onEdt {
		var viewId by mutableStateOf("hole-a")
		var order by mutableStateOf(0)
		var mounted by mutableStateOf(true)
		var lastRenderedViewId: String? = null
		val closeCount = AtomicInteger(0)

		val scene = ImageComposeScene(width = 32, height = 32, density = Density(1f))
		try {
			scene.setContent {
				if (mounted) {
					lastRenderedViewId = viewId
					val resource = remember { AutoCloseable { closeCount.incrementAndGet() } }
					LiveCompositedHole(
						modifier = Modifier.size(16.dp, 16.dp),
						gpu = null,
						viewId = viewId,
						order = order,
						closeables = resource,
						onFallbackDraw = { drawRect(Color.Red) },
						onSkiaDraw = { _, _, _, _, _ -> },
					)
				}
			}
			scene.render(0L).close()
			assertEquals("hole-a", lastRenderedViewId)
			assertEquals(0, closeCount.get())

			// Changing viewId and order recreates LiveHoleHolder; closeables must remain open.
			viewId = "hole-b"
			order = 2
			Snapshot.sendApplyNotifications()
			scene.render(16_000_000L).close()
			assertEquals("hole-b", lastRenderedViewId)
			assertEquals(0, closeCount.get())

			// Leaving composition disposes closeables exactly once.
			mounted = false
			Snapshot.sendApplyNotifications()
			scene.render(32_000_000L).close()
			assertEquals(1, closeCount.get())
		} finally {
			scene.close()
		}
	}

	@Test
	fun skiaStaticLayerCacheRecoversAfterExceptionDuringRecord() {
		val cache = SkiaStaticLayerCache()
		try {
			var shouldThrow = true
			var drawCalls = 0
			assertFailsWith<IllegalStateException> {
				cache.ensurePicture(64f, 64f, 1f, 1f, "key-1") {
					drawCalls++
					if (shouldThrow) throw IllegalStateException("transient draw error")
				}
			}
			assertEquals(1, drawCalls)

			// Same structuralKey must NOT return a cached broken picture; it must re-record and succeed.
			shouldThrow = false
			val pic = cache.ensurePicture(64f, 64f, 1f, 1f, "key-1") {
				drawCalls++
				drawRect(Color.Blue)
			}
			assertNotNull(pic)
			assertEquals(2, drawCalls)

			// Subsequent call with the same key hits the cache.
			val cached = cache.ensurePicture(64f, 64f, 1f, 1f, "key-1") {
				drawCalls++
			}
			assertNotNull(cached)
			assertEquals(2, drawCalls)
		} finally {
			cache.close()
		}
	}

	@Test
	fun compositedDrawRecoversPictureRecorderAfterDrawException() {
		var shouldThrow = true
		var invocations = 0
		val draw = CompositedDraw(
			gpu = null,
			viewId = "test-canvas",
			order = 0,
			clear = true,
			layer = null,
			draw = mutableStateOf({
				invocations++
				if (shouldThrow) throw IllegalStateException("transient overlay error")
				drawRect(Color.Green)
			}),
			enabled = mutableStateOf(true),
			origin = mutableStateOf(Offset.Zero),
			liveVersion = mutableStateOf(null),
		)
		draw.start()
		try {
			Surface.makeRasterN32Premul(64, 64).use { surface ->
				assertFailsWith<IllegalStateException> {
					draw.paint(surface.canvas, Density(1f), LayoutDirection.Ltr, Size(64f, 64f))
				}
				assertEquals(1, invocations)

				// Reused PictureRecorder must recover cleanly and draw on the next frame.
				shouldThrow = false
				draw.paint(surface.canvas, Density(1f), LayoutDirection.Ltr, Size(64f, 64f))
				assertEquals(2, invocations)

				// Cached picture replays without re-recording when not stale.
				draw.paint(surface.canvas, Density(1f), LayoutDirection.Ltr, Size(64f, 64f))
				assertEquals(2, invocations)
			}
		} finally {
			draw.dispose()
		}
	}
}
