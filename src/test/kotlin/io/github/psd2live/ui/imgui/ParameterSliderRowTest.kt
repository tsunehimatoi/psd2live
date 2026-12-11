package io.github.psd2live.ui.imgui

import io.github.psd2live.ui.imgui.kit.ParameterSliderMath
import io.github.psd2live.ui.imgui.kit.ParameterSliderModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParameterSliderRowTest {

	@Test
	fun `computes bidirectional vs unidirectional fill ranges and zero ticks accurately`() {
		// Bipolar [-30, 30]
		assertEquals(150f, ParameterSliderMath.zeroTickX(100f, 100f, -30f, 30f))
		val (posA, posB) = ParameterSliderMath.fillRangeX(100f, 100f, 15f, -30f, 30f)
		assertEquals(150f, posA, 1e-3f)
		assertEquals(175f, posB, 1e-3f)

		val (negA, negB) = ParameterSliderMath.fillRangeX(100f, 100f, -15f, -30f, 30f)
		assertEquals(125f, negA, 1e-3f)
		assertEquals(150f, negB, 1e-3f)

		// Unipolar [0, 1]
		assertNull(ParameterSliderMath.zeroTickX(100f, 100f, 0f, 1f))
		val (uniA, uniB) = ParameterSliderMath.fillRangeX(100f, 100f, 0.4f, 0f, 1f)
		assertEquals(100f, uniA, 1e-3f)
		assertEquals(140f, uniB, 1e-3f)
	}

	@Test
	fun `hits nearest grid or blend key within snap radius`() {
		val gridKeys = floatArrayOf(-30f, 0f, 30f)
		val blendKeys = floatArrayOf(15f)
		// Track [100, 200] -> -30 at 100, 0 at 150, 15 at 175, 30 at 200
		assertEquals(0f, ParameterSliderMath.hitTestKey(152f, 100f, 100f, -30f, 30f, gridKeys, blendKeys, 5f))
		assertEquals(15f, ParameterSliderMath.hitTestKey(173f, 100f, 100f, -30f, 30f, gridKeys, blendKeys, 5f))
		assertNull(ParameterSliderMath.hitTestKey(162f, 100f, 100f, -30f, 30f, gridKeys, blendKeys, 5f))
		assertTrue(ParameterSliderMath.isOnKey(15f, gridKeys, blendKeys))
	}

	@Test
	fun `200-parameter hot-path math benchmark completes well below 2ms frame budget`() {
		val items = Array(200) { i ->
			ParameterSliderModel(
				id = "p_$i",
				name = "Param $i",
				value = ((i % 60) - 30).toFloat(),
				min = -30f,
				max = 30f,
				defaultValue = 0f,
				gridKeys = floatArrayOf(-30f, 0f, 30f),
				blendKeys = floatArrayOf(-15f, 15f),
			)
		}

		// Warmup
		var sink = 0f
		repeat(50) {
			for (p in items) {
				val (a, b) = ParameterSliderMath.fillRangeX(100f, 180f, p.value, p.min, p.max)
				val zero = ParameterSliderMath.zeroTickX(100f, 180f, p.min, p.max) ?: 0f
				val onKey = if (ParameterSliderMath.isOnKey(p.value, p.gridKeys, p.blendKeys)) 1f else 0f
				sink += a + b + zero + onKey
			}
		}

		val iterations = 1000
		val t0 = System.nanoTime()
		repeat(iterations) {
			for (p in items) {
				val (a, b) = ParameterSliderMath.fillRangeX(100f, 180f, p.value, p.min, p.max)
				val zero = ParameterSliderMath.zeroTickX(100f, 180f, p.min, p.max) ?: 0f
				val onKey = if (ParameterSliderMath.isOnKey(p.value, p.gridKeys, p.blendKeys)) 1f else 0f
				sink += a + b + zero + onKey
			}
		}
		val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
		val perFrameMs = elapsedMs / iterations
		assertNotNull(sink)
		assertTrue(perFrameMs < 2.0, "200-param math frame cost too high: $perFrameMs ms")
	}
}
