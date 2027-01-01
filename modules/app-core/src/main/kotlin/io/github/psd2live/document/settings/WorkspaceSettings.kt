/** Configurable history compaction thresholds and evaluation status snapshots. */
package io.github.psd2live.document.settings
/**
 * Configurable thresholds controlling non-blocking history compaction prompts and GC retention.
 *
 * A threshold of `0` disables that trigger while keeping the other trigger active.
 */
data class HistoryCompactionSettings(
	val historyCompactionEnabled: Boolean = DEFAULT_ENABLED,
	val historyStepThreshold: Int = DEFAULT_STEP_THRESHOLD,
	val historySizeThresholdMb: Int = DEFAULT_SIZE_THRESHOLD_MB,
	val historyHotKeepSteps: Int = DEFAULT_HOT_KEEP_STEPS,
	val historyReflogRetentionDays: Int = DEFAULT_REFLOG_RETENTION_DAYS,
	val persistFullHistoryOnSave: Boolean = false,
) {
	init {
		require(historyStepThreshold in STEP_THRESHOLD_RANGE) {
			"historyStepThreshold must be in $STEP_THRESHOLD_RANGE, got $historyStepThreshold"
		}
		require(historySizeThresholdMb in SIZE_THRESHOLD_MB_RANGE) {
			"historySizeThresholdMb must be in $SIZE_THRESHOLD_MB_RANGE, got $historySizeThresholdMb"
		}
		require(historyHotKeepSteps in HOT_KEEP_STEPS_RANGE) {
			"historyHotKeepSteps must be in $HOT_KEEP_STEPS_RANGE, got $historyHotKeepSteps"
		}
		require(historyReflogRetentionDays in REFLOG_RETENTION_DAYS_RANGE) {
			"historyReflogRetentionDays must be in $REFLOG_RETENTION_DAYS_RANGE, got $historyReflogRetentionDays"
		}
	}

	/** Evaluate whether an open workspace currently exceeds either configured compaction threshold. */
	fun evaluate(nodeCount: Int, estimatedSizeBytes: Long): HistoryCompactionStatus {
		val safeNodes = nodeCount.coerceAtLeast(0)
		val safeBytes = estimatedSizeBytes.coerceAtLeast(0L)
		val exceedsSteps = historyStepThreshold > 0 && safeNodes >= historyStepThreshold
		val thresholdBytes = historySizeThresholdMb.toLong() * BYTES_PER_MB
		val exceedsSize = historySizeThresholdMb > 0 && safeBytes >= thresholdBytes
		return HistoryCompactionStatus(
			exceedsStepThreshold = exceedsSteps,
			exceedsSizeThreshold = exceedsSize,
			shouldPrompt = historyCompactionEnabled && (exceedsSteps || exceedsSize),
			nodeCount = safeNodes,
			estimatedSizeBytes = safeBytes,
			settings = this,
		)
	}

	companion object {
		const val DEFAULT_ENABLED = true
		const val DEFAULT_STEP_THRESHOLD = 500
		const val DEFAULT_SIZE_THRESHOLD_MB = 200
		const val DEFAULT_HOT_KEEP_STEPS = 200
		const val DEFAULT_REFLOG_RETENTION_DAYS = 30

		const val BYTES_PER_MB = 1024L * 1024L

		val STEP_THRESHOLD_RANGE = 0..100_000
		val SIZE_THRESHOLD_MB_RANGE = 0..100_000
		val HOT_KEEP_STEPS_RANGE = 1..100_000
		val REFLOG_RETENTION_DAYS_RANGE = 0..3650

		val Default = HistoryCompactionSettings()
	}
}

/** Snapshot of whether a workspace currently exceeds configured history compaction thresholds. */
data class HistoryCompactionStatus(
	val exceedsStepThreshold: Boolean,
	val exceedsSizeThreshold: Boolean,
	val shouldPrompt: Boolean,
	val nodeCount: Int,
	val estimatedSizeBytes: Long,
	val settings: HistoryCompactionSettings,
)
