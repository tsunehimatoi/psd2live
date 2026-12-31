package io.github.psd2live.ui.state

import androidx.compose.runtime.Immutable
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.settings.HistoryCompactionSettings
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.migration.ProjectMigrationRecomputePreview
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.nio.file.Path

/**
 * User-configurable history compaction thresholds and retention policy (Settings -> Project & History).
 * Field names and defaults mirror `io.github.psd2live.document.settings.HistoryCompactionSettings`.
 */
@Immutable
data class HistoryCompactionPreferences(
	val historyCompactionEnabled: Boolean = true,
	val historyStepThreshold: Int = DEFAULT_STEP_THRESHOLD,
	val historySizeThresholdMb: Int = DEFAULT_SIZE_THRESHOLD_MB,
	val historyHotKeepSteps: Int = DEFAULT_HOT_KEEP_STEPS,
	val historyReflogRetentionDays: Int = DEFAULT_REFLOG_RETENTION_DAYS,
	val persistFullHistoryOnSave: Boolean = false,
) {
	fun normalized(): HistoryCompactionPreferences = copy(
		historyStepThreshold = historyStepThreshold.coerceIn(0, MAX_STEP_THRESHOLD),
		historySizeThresholdMb = historySizeThresholdMb.coerceIn(0, MAX_SIZE_THRESHOLD_MB),
		historyHotKeepSteps = historyHotKeepSteps.coerceIn(MIN_HOT_KEEP_STEPS, MAX_HOT_KEEP_STEPS),
		historyReflogRetentionDays = historyReflogRetentionDays.coerceIn(0, MAX_REFLOG_RETENTION_DAYS),
	)

	/**
	 * Evaluates whether the open project's history exceeds configured step or size thresholds.
	 * Returns null when compaction reminders are disabled or neither threshold is exceeded.
	 */
	fun evaluate(nodeCount: Int, estimatedSizeBytes: Long): HistoryCompactionAlert? {
		if (!historyCompactionEnabled) return null
		val safeNodes = nodeCount.coerceAtLeast(0)
		val safeBytes = estimatedSizeBytes.coerceAtLeast(0L)
		val exceedsSteps = historyStepThreshold > 0 && safeNodes >= historyStepThreshold
		val thresholdBytes = historySizeThresholdMb.toLong() * BYTES_PER_MB
		val exceedsSize = historySizeThresholdMb > 0 && safeBytes >= thresholdBytes
		if (!exceedsSteps && !exceedsSize) return null
		return HistoryCompactionAlert(
			nodeCount = safeNodes,
			estimatedSizeBytes = safeBytes,
			exceedsSteps = exceedsSteps,
			exceedsSize = exceedsSize,
			preferences = this,
		)
	}

	fun toDocumentSettings(): HistoryCompactionSettings {
		val safe = normalized()
		return HistoryCompactionSettings(
			historyCompactionEnabled = safe.historyCompactionEnabled,
			historyStepThreshold = safe.historyStepThreshold,
			historySizeThresholdMb = safe.historySizeThresholdMb,
			historyHotKeepSteps = safe.historyHotKeepSteps,
			historyReflogRetentionDays = safe.historyReflogRetentionDays,
			persistFullHistoryOnSave = safe.persistFullHistoryOnSave,
		)
	}

	companion object {
		const val DEFAULT_STEP_THRESHOLD = 500
		const val DEFAULT_SIZE_THRESHOLD_MB = 200
		const val DEFAULT_HOT_KEEP_STEPS = 200
		const val DEFAULT_REFLOG_RETENTION_DAYS = 30

		const val MAX_STEP_THRESHOLD = 100_000
		const val MAX_SIZE_THRESHOLD_MB = 100_000
		const val MIN_HOT_KEEP_STEPS = 1
		const val MAX_HOT_KEEP_STEPS = 100_000
		const val MAX_REFLOG_RETENTION_DAYS = 3650
		const val BYTES_PER_MB = 1024L * 1024L

		fun fromDocumentSettings(settings: HistoryCompactionSettings): HistoryCompactionPreferences =
			HistoryCompactionPreferences(
				historyCompactionEnabled = settings.historyCompactionEnabled,
				historyStepThreshold = settings.historyStepThreshold,
				historySizeThresholdMb = settings.historySizeThresholdMb,
				historyHotKeepSteps = settings.historyHotKeepSteps,
				historyReflogRetentionDays = settings.historyReflogRetentionDays,
				persistFullHistoryOnSave = settings.persistFullHistoryOnSave,
			).normalized()
	}
}

/** Non-blocking threshold alert evaluated for the currently open project. */
@Immutable
data class HistoryCompactionAlert(
	val nodeCount: Int,
	val estimatedSizeBytes: Long,
	val exceedsSteps: Boolean,
	val exceedsSize: Boolean,
	val preferences: HistoryCompactionPreferences,
) {
	val estimatedSizeMb: Double get() = estimatedSizeBytes.toDouble() / HistoryCompactionPreferences.BYTES_PER_MB
}

/** Four-ledger storage breakdown displayed by the docked Project Storage inspector. */
@Immutable
data class ProjectStorageLedgerSnapshot(
	val formatVersion: Int,
	val archiveSizeBytes: Long,
	val headStateBytes: Long,
	val embeddedPluginBytes: Long,
	val embeddedPluginCount: Int,
	val persistedHistoryBytes: Long,
	val historyNodeCount: Int,
	val milestoneCount: Int,
	val historicalRasterCount: Int,
	val historicalRasterBytes: Long,
	val cacheBytes: Long,
	val cacheEntryCount: Int,
	val packCount: Int,
	val looseObjectCount: Int,
	val branchCount: Int,
	val tagCount: Int,
)

/** Compaction actions offered by the non-blocking compaction strip, Project Storage panel, and Settings -> Project & History. */
enum class HistoryCompactionAction {
	REPACK,
	PRUNE_BRANCHES,
	SQUASH_COLD,
	SHALLOW_SAVE,
	PURGE_TO_MILESTONES,
	CLEAR_CACHE,
}

data class HistoryCompactionActionResult(
	val action: HistoryCompactionAction,
	val message: String,
	val reclaimedBytes: Long = 0L,
)

/**
 * UI-to-backend bridge for history compaction and Project Storage ledger operations.
 * Connects directly to `ProjectRepository.repack/gc/clearCache/saveShallow` and `WorkspaceHost` Git history ops.
 */
interface HistoryCompactionActionBridge {
	fun inspectHistorySizeBytes(projectFile: Path?): Long =
		projectFile?.let { runCatching { if (Files.isRegularFile(it)) Files.size(it) else 0L }.getOrDefault(0L) } ?: 0L

	fun inspectStorageLedger(projectFile: Path?): ProjectStorageLedgerSnapshot? = null

	suspend fun repack(projectFile: Path?): HistoryCompactionActionResult
	suspend fun pruneUnusedBranches(): HistoryCompactionActionResult
	suspend fun squashColdHistory(hotKeepSteps: Int): HistoryCompactionActionResult
	suspend fun saveShallowCopy(targetPath: Path): HistoryCompactionActionResult
	suspend fun purgeToMilestones(projectFile: Path?): HistoryCompactionActionResult =
		HistoryCompactionActionResult(HistoryCompactionAction.PURGE_TO_MILESTONES, "")
	suspend fun clearAccelerationCache(projectFile: Path?): HistoryCompactionActionResult =
		HistoryCompactionActionResult(HistoryCompactionAction.CLEAR_CACHE, "")
}

internal object DefaultHistoryCompactionActionBridge : HistoryCompactionActionBridge {
	override fun inspectStorageLedger(projectFile: Path?): ProjectStorageLedgerSnapshot? {
		val path = projectFile?.takeIf { Files.isRegularFile(it) } ?: return null
		val stats = io.github.psd2live.project.ProjectFormatV3.inspectStats(path) ?: return null
		return stats.toLedgerSnapshot()
	}

	override suspend fun repack(projectFile: Path?): HistoryCompactionActionResult =
		HistoryCompactionActionResult(HistoryCompactionAction.REPACK, "")

	override suspend fun pruneUnusedBranches(): HistoryCompactionActionResult =
		HistoryCompactionActionResult(HistoryCompactionAction.PRUNE_BRANCHES, "")

	override suspend fun squashColdHistory(hotKeepSteps: Int): HistoryCompactionActionResult =
		HistoryCompactionActionResult(HistoryCompactionAction.SQUASH_COLD, "")

	override suspend fun saveShallowCopy(targetPath: Path): HistoryCompactionActionResult =
		HistoryCompactionActionResult(HistoryCompactionAction.SHALLOW_SAVE, targetPath.fileName?.toString().orEmpty())
}

internal fun io.github.psd2live.project.ProjectStorageStats.toLedgerSnapshot(): ProjectStorageLedgerSnapshot =
	ProjectStorageLedgerSnapshot(
		formatVersion = formatVersion,
		archiveSizeBytes = archiveSizeBytes,
		headStateBytes = headStateBytes,
		embeddedPluginBytes = embeddedPluginBytes,
		embeddedPluginCount = embeddedPluginCount,
		persistedHistoryBytes = persistedHistoryBytes,
		historyNodeCount = historyNodeCount,
		milestoneCount = milestoneCount,
		historicalRasterCount = historicalRasterCount,
		historicalRasterBytes = historicalRasterBytes,
		cacheBytes = cacheBytes,
		cacheEntryCount = cacheEntryCount,
		packCount = packCount,
		looseObjectCount = looseObjectCount,
		branchCount = branchCount,
		tagCount = tagCount,
	)

/** State for the open-time explicit project migration gateway dialog (Paths A / B / C / D). */
@Immutable
data class LegacyMigrationPromptState(
	val file: Path,
	val detectedVersion: Int,
	val requiresSolidification: Boolean = false,
	val selectedPath: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
	val recomputePreview: ProjectMigrationRecomputePreview? = null,
	val recomputePreviewLoading: Boolean = false,
	val inProgress: Boolean = false,
	val progress: Float = 0f,
	val errorMessage: String? = null,
) {
	val fileName: String get() = file.fileName?.toString() ?: file.toString()

	val isLegacyContainer: Boolean get() = detectedVersion in 1..2

	val backupFileName: String
		get() {
			val name = fileName
			val suffix = ".psd2live"
			val stem = if (name.endsWith(suffix, ignoreCase = true)) name.dropLast(suffix.length) else name
			return if (detectedVersion in 1..2) "$stem.v$detectedVersion$suffix" else "$stem.bak$suffix"
		}

	val canonicalBakFileName: String
		get() {
			val name = fileName
			val suffix = ".psd2live"
			val stem = if (name.endsWith(suffix, ignoreCase = true)) name.dropLast(suffix.length) else name
			return "$stem.bak$suffix"
		}
}

data class LegacyMigrationActionResult(
	val targetFile: Path,
	val backupFile: Path? = null,
	val migratedRevisionCount: Int = 0,
	val path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
	val readOnly: Boolean = false,
)

/**
 * UI-to-storage bridge for open-time legacy project format detection and explicit 4-path migration gateway.
 */
interface LegacyProjectMigrationBridge {
	/** Returns 1, 2, or 3 when [file] requires explicit conversion; null for clean v3 or non-project files. */
	suspend fun detectLegacyVersion(file: Path): Int?

	/** True when an opened v3 [document] still requires Base IR solidification or legacy-binding migration. */
	fun requiresDocumentSolidification(document: WorkspaceDocument): Boolean =
		ProjectMigrationGateway.requiresDocumentSolidification(document)

	/** Computes dry-run Path B recompute impact summary for an archive offline (zero `COMPATIBILITY_ONLY` open). */
	suspend fun previewRecomputeArchive(file: Path): ProjectMigrationRecomputePreview? =
		ProjectMigrationGateway.previewRecomputeArchive(file)

	/** Computes dry-run Path B recompute impact summary for an opened [document] + [model]. */
	fun previewRecompute(
		document: WorkspaceDocument,
		model: RigPreviewModel,
	): ProjectMigrationRecomputePreview = ProjectMigrationGateway.previewRecompute(document, model)

	/** Converts [file] to v3 in place (with backup or verified cleanup according to [keepBackup]). */
	suspend fun migrateToV3(
		file: Path,
		keepBackup: Boolean,
		onProgress: (Float) -> Unit = {},
	): LegacyMigrationActionResult

	/** Executes explicit migration [path] (A: lossless solidify, B: modern recompute, C: pure IR, D: read-only). */
	suspend fun executeMigration(
		file: Path,
		path: ProjectMigrationPath,
		keepBackup: Boolean,
		onProgress: (Float) -> Unit = {},
	): LegacyMigrationActionResult = migrateToV3(file, keepBackup, onProgress).copy(
		path = path,
		readOnly = path == ProjectMigrationPath.READ_ONLY_INSPECT,
	)
}

internal object DefaultLegacyProjectMigrationBridge : LegacyProjectMigrationBridge {
	override suspend fun detectLegacyVersion(file: Path): Int? {
		val detected = io.github.psd2live.project.ProjectFormatDetector.detect(file) ?: return null
		if (detected.isLegacy && detected.containerVersion in 1..2) return detected.containerVersion
		if (detected.hasRetiredLegacySchemas) return detected.containerVersion
		val report = try {
			ProjectMigrationGateway.inspectLegacyArchive(file)
		} catch (_: io.github.psd2live.project.UnsupportedProjectFormatException) {
			// Genuine future/unknown format: let normal open surface the "Please upgrade PSD2Live" error.
			return null
		} catch (_: Exception) {
			return null
		}
		return if (report.needsConversion) report.containerVersion else null
	}

	override suspend fun migrateToV3(
		file: Path,
		keepBackup: Boolean,
		onProgress: (Float) -> Unit,
	): LegacyMigrationActionResult = executeMigration(
		file = file,
		path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
		keepBackup = keepBackup,
		onProgress = onProgress,
	)

	override suspend fun executeMigration(
		file: Path,
		path: ProjectMigrationPath,
		keepBackup: Boolean,
		onProgress: (Float) -> Unit,
	): LegacyMigrationActionResult {
		val caller = currentCoroutineContext()
		val converted = ProjectMigrationGateway.convertLegacyArchive(
			source = file,
			keepBackup = keepBackup,
			path = path,
			checkCancelled = { caller.ensureActive() },
			progress = onProgress,
		)
		return LegacyMigrationActionResult(
			targetFile = converted.targetFile,
			backupFile = converted.backupFile,
			migratedRevisionCount = if (converted.converted) 1 else 0,
			path = path,
			readOnly = path == ProjectMigrationPath.READ_ONLY_INSPECT,
		)
	}
}
