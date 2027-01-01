/**
 * Tests history compaction settings defaults, threshold evaluation,
 * codec round-trips, backward compatibility, and strict JSON merging.
 */
package io.github.psd2live.application

import io.github.psd2live.document.settings.HistoryCompactionSettings
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.*

class WorkspaceHistoryCompactionSettingsTest {
	@Test
	fun defaultsAndThresholdEvaluationBehaveCorrectly() {
		val defaults = HistoryCompactionSettings()
		assertTrue(defaults.historyCompactionEnabled)
		assertEquals(500, defaults.historyStepThreshold)
		assertEquals(200, defaults.historySizeThresholdMb)
		assertEquals(200, defaults.historyHotKeepSteps)
		assertEquals(30, defaults.historyReflogRetentionDays)

		val under = defaults.evaluate(nodeCount = 100, estimatedSizeBytes = 50L * 1024 * 1024)
		assertFalse(under.exceedsStepThreshold)
		assertFalse(under.exceedsSizeThreshold)
		assertFalse(under.shouldPrompt)

		val overSteps = defaults.evaluate(nodeCount = 500, estimatedSizeBytes = 10L * 1024 * 1024)
		assertTrue(overSteps.exceedsStepThreshold)
		assertFalse(overSteps.exceedsSizeThreshold)
		assertTrue(overSteps.shouldPrompt)

		val overSize = defaults.evaluate(nodeCount = 10, estimatedSizeBytes = 200L * 1024 * 1024)
		assertFalse(overSize.exceedsStepThreshold)
		assertTrue(overSize.exceedsSizeThreshold)
		assertTrue(overSize.shouldPrompt)

		// Setting a threshold to 0 disables that trigger
		val stepDisabled = defaults.copy(historyStepThreshold = 0).evaluate(nodeCount = 9999, estimatedSizeBytes = 1024L)
		assertFalse(stepDisabled.exceedsStepThreshold)
		assertFalse(stepDisabled.shouldPrompt)

		// Disabling compaction suppresses prompt even when thresholds are exceeded
		val disabled = defaults.copy(historyCompactionEnabled = false).evaluate(nodeCount = 9999, estimatedSizeBytes = 999L * 1024 * 1024)
		assertTrue(disabled.exceedsStepThreshold)
		assertTrue(disabled.exceedsSizeThreshold)
		assertFalse(disabled.shouldPrompt)
	}

	@Test
	fun settingsCodecRoundTripsAndRemainsBackwardCompatible() {
		// Legacy settings JSON without compaction keys decodes to defaults
		val legacyJson = buildJsonObject {
			put("atlasSize", 4096)
			put("meshSpacing", 40)
		}
		assertEquals(HistoryCompactionSettings.Default, WorkspaceSettingsCodec.decodeHistoryCompaction(legacyJson))

		val custom = HistoryCompactionSettings(
			historyCompactionEnabled = false,
			historyStepThreshold = 750,
			historySizeThresholdMb = 350,
			historyHotKeepSteps = 120,
			historyReflogRetentionDays = 14,
		)
		val encoded = WorkspaceSettingsCodec.encodeHistoryCompaction(custom)
		assertEquals(custom, WorkspaceSettingsCodec.decodeHistoryCompaction(encoded))

		val wrapped = buildJsonObject {
			put(WorkspaceSettingsCodec.HISTORY_COMPACTION, encoded)
		}
		assertEquals(custom, WorkspaceSettingsCodec.decodeHistoryCompaction(wrapped))

		val merged = WorkspaceSettingsCodec.mergeHistoryCompaction(
			custom,
			buildJsonObject {
				put("historyCompactionEnabled", true)
				put("historyHotKeepSteps", 250)
			},
		)
		assertTrue(merged.historyCompactionEnabled)
		assertEquals(250, merged.historyHotKeepSteps)
		assertEquals(750, merged.historyStepThreshold)

		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsCodec.mergeHistoryCompaction(custom, buildJsonObject { put("historyHotKeepSteps", 0) })
		}
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsCodec.mergeHistoryCompaction(custom, buildJsonObject { put("unknownField", 1) })
		}
	}

	@Test
	fun mergeProjectSettingsAcceptsTopLevelAndNestedCompactionSettings() {
		val base = buildJsonObject { put("atlasSize", 4096) }
		val updatedTop = mergeProjectSettings(
			base,
			buildJsonObject {
				put("historyCompactionEnabled", false)
				put("historyStepThreshold", 600)
				put("historySizeThresholdMb", 250)
				put("historyHotKeepSteps", 150)
				put("historyReflogRetentionDays", 45)
			},
		)
		val decodedTop = WorkspaceSettingsCodec.decodeHistoryCompaction(updatedTop)
		assertEquals(false, decodedTop.historyCompactionEnabled)
		assertEquals(600, decodedTop.historyStepThreshold)
		assertEquals(250, decodedTop.historySizeThresholdMb)
		assertEquals(150, decodedTop.historyHotKeepSteps)
		assertEquals(45, decodedTop.historyReflogRetentionDays)

		val updatedNested = mergeProjectSettings(
			base,
			buildJsonObject {
				putJsonObject(WorkspaceSettingsCodec.HISTORY_COMPACTION) {
					put("historyStepThreshold", 800)
				}
			},
		)
		assertEquals(800, WorkspaceSettingsCodec.decodeHistoryCompaction(updatedNested).historyStepThreshold)
		assertEquals(JsonPrimitive(4096), updatedNested["atlasSize"])

		// Updating nested historyCompaction after top-level keys must not be shadowed by stale top-level values.
		val nestedAfterTop = mergeProjectSettings(
			updatedTop,
			buildJsonObject {
				putJsonObject(WorkspaceSettingsCodec.HISTORY_COMPACTION) {
					put("historyStepThreshold", 950)
					put("historyCompactionEnabled", true)
				}
			},
		)
		val decodedAfterTop = WorkspaceSettingsCodec.decodeHistoryCompaction(nestedAfterTop)
		assertEquals(950, decodedAfterTop.historyStepThreshold)
		assertTrue(decodedAfterTop.historyCompactionEnabled)
		assertEquals(250, decodedAfterTop.historySizeThresholdMb)

		// Strict JSON typing: reject stringified numbers/booleans and overflow values.
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsCodec.mergeHistoryCompaction(
				HistoryCompactionSettings.Default,
				buildJsonObject { put("historyStepThreshold", "500") },
			)
		}
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsCodec.mergeHistoryCompaction(
				HistoryCompactionSettings.Default,
				buildJsonObject { put("historyCompactionEnabled", "true") },
			)
		}
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsCodec.mergeHistoryCompaction(
				HistoryCompactionSettings.Default,
				buildJsonObject { put("historyStepThreshold", 1e20) },
			)
		}
	}
}
