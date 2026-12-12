package io.github.psd2live.ui

import io.github.psd2live.ui.components.LiveFloatDraft
import io.github.psd2live.ui.state.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WidgetsAndPanelsPerfTest {
	@Test
	fun liveFloatDraftSkipsSnapshotChurnWhenCompositedAndUpdatesFallbackWhenNot() {
		val draft = LiveFloatDraft(1.0f)
		assertFalse(draft.active)
		assertEquals(1.0f, draft.currentOr(1.0f))
		assertEquals(0, draft.fallbackVersion)

		// Composited mode: begin/update/end never touch fallbackVersion.
		draft.begin(1.25f, composited = true)
		assertTrue(draft.active)
		assertEquals(1.25f, draft.currentOr(1.0f))
		draft.update(2.5f, composited = true)
		assertEquals(2.5f, draft.currentOr(1.0f))
		assertEquals(0, draft.fallbackVersion)
		val committed = draft.end(composited = true)
		assertEquals(2.5f, committed)
		assertFalse(draft.active)
		assertEquals(1.0f, draft.currentOr(1.0f))
		assertEquals(0, draft.fallbackVersion)

		// Software fallback mode: fallbackVersion advances so Compose redraws smoothly.
		draft.begin(1.5f, composited = false)
		val v1 = draft.fallbackVersion
		assertTrue(v1 > 0)
		draft.update(3.0f, composited = false)
		val v2 = draft.fallbackVersion
		assertTrue(v2 > v1)
		assertEquals(3.0f, draft.end(composited = false))
		assertTrue(draft.fallbackVersion > v2)
	}

	@Test
	fun appSettingsCachesParameterWidthsAndPadHeights() {
		val originalWidth = AppSettings.parameterNameWidth
		val testPairH = "__test_perf_h__"
		val testPairV = "__test_perf_v__"
		val originalPad = AppSettings.parameterPadHeight(testPairH, testPairV)
		try {
			AppSettings.parameterNameWidth = 142f
			assertEquals(142f, AppSettings.parameterNameWidth)
			// Clamping & non-finite guards
			AppSettings.parameterNameWidth = Float.NaN
			assertEquals(142f, AppSettings.parameterNameWidth)
			AppSettings.parameterNameWidth = 500f
			assertEquals(240f, AppSettings.parameterNameWidth)

			AppSettings.setParameterPadHeight(testPairH, testPairV, 160f)
			assertEquals(160f, AppSettings.parameterPadHeight(testPairH, testPairV))
			AppSettings.setParameterPadHeight(testPairH, testPairV, Float.POSITIVE_INFINITY)
			assertEquals(160f, AppSettings.parameterPadHeight(testPairH, testPairV))
			AppSettings.setParameterPadHeight(testPairH, testPairV, 10f)
			assertEquals(64f, AppSettings.parameterPadHeight(testPairH, testPairV))
		} finally {
			AppSettings.parameterNameWidth = originalWidth
			AppSettings.setParameterPadHeight(testPairH, testPairV, originalPad)
		}
	}
}
