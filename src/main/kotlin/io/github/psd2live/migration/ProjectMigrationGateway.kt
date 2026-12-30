package io.github.psd2live.migration

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.migration.legacy.LegacyConversionReport
import io.github.psd2live.migration.legacy.LegacyConversionResult
import io.github.psd2live.migration.legacy.LegacyProjectConverter
import io.github.psd2live.migration.legacy.LegacySolidifier
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.WorkspaceDocument
import java.nio.file.Files
import java.nio.file.Path

/**
 * Explicit open-time migration path chosen by the user when opening a legacy `.psd2live` archive.
 */
enum class ProjectMigrationPath(val wire: String) {
	/** Path A (Recommended): Losslessly solidify current visual state into single-source v3. */
	LOSSLESS_SOLIDIFY("lossless_solidify"),

	/** Path B: Upgrade onto modern RigModifierStack & current mesher. */
	RECOMPUTE_MODERN("recompute_modern"),

	/** Path C: Discard legacy stack/plugins and import pure static RigIR. */
	IMPORT_PURE_IR("import_pure_ir"),

	/** Path D: Read-only inspection on an isolated temporary copy; original file on disk is untouched. */
	READ_ONLY_INSPECT("read_only_inspect"),
}

data class ProjectMigrationRecomputePreview(
	val exactMatch: Boolean,
	val affectedLayerIds: List<String>,
	val modifierCount: Int,
	val changedFields: List<String>,
	val droppedDriftCount: Int,
)

data class ProjectMigrationArchiveResult(
	val sourceFile: Path,
	val targetFile: Path,
	val backupFile: Path?,
	val path: ProjectMigrationPath,
	val readOnly: Boolean,
	val sourceContainerVersion: Int,
	val migratedRevisionCount: Int,
)

/**
 * Independent open-time migration gateway (`io.github.psd2live.migration`) isolating legacy format
 * conversion strictly out of the core evaluation engine.
 */
internal object ProjectMigrationGateway {
	private const val EXT = ".psd2live"
	private const val SHORT_EXT = ".p2l"
	private const val BAK_EXT = ".bak.psd2live"

	private fun stemFor(fileName: String): String = when {
		fileName.endsWith(EXT, ignoreCase = true) -> fileName.dropLast(EXT.length)
		fileName.endsWith(SHORT_EXT, ignoreCase = true) -> fileName.dropLast(SHORT_EXT.length)
		else -> fileName
	}

	/** Canonical `.bak.psd2live` sibling backup path for [file] (strips `.psd2live` and `.p2l`). */
	fun backupPathFor(file: Path): Path {
		val normalized = file.toAbsolutePath().normalize()
		val stem = stemFor(normalized.fileName?.toString().orEmpty())
		val bakName = "$stem$BAK_EXT"
		return normalized.parent?.resolve(bakName) ?: Path.of(bakName)
	}

	/**
	 * Allocates a backup path for [source]: reuses an existing `.bak.psd2live` only if its bytes are identical
	 * to [source]; otherwise picks a fresh `.bak2.psd2live`, `.bak3.psd2live`, ...
	 */
	internal fun resolveBackupPath(source: Path): Path {
		val normalized = source.toAbsolutePath().normalize()
		val preferred = backupPathFor(normalized)
		if (!Files.exists(preferred) || filesIdentical(normalized, preferred)) return preferred
		val parent = preferred.parent
		val stem = stemFor(normalized.fileName?.toString().orEmpty())
		var index = 2
		while (true) {
			val candidateName = "$stem.bak$index$EXT"
			val candidate = parent?.resolve(candidateName) ?: Path.of(candidateName)
			if (!Files.exists(candidate) || filesIdentical(normalized, candidate)) return candidate
			index++
		}
	}

	private fun filesIdentical(a: Path, b: Path): Boolean =
		Files.isRegularFile(a) && Files.isRegularFile(b) &&
			Files.size(a) == Files.size(b) && Files.mismatch(a, b) == -1L

	/** Detects legacy v1/v2 container versions requiring open-time migration; returns null for v3+ or missing files. */
	fun detectLegacyContainerVersion(file: Path): Int? {
		val detected = ProjectFormatDetector.detect(file) ?: return null
		return detected.containerVersion.takeIf { detected.isLegacy && it in 1..2 }
	}

	/** Offline dry-run Path B recompute preview (zero `COMPATIBILITY_ONLY` open). */
	suspend fun previewRecomputeArchive(
		archivePath: Path,
		checkCancelled: () -> Unit = {},
	): ProjectMigrationRecomputePreview? = LegacyProjectConverter.previewRecomputeArchive(archivePath, checkCancelled)

	/** Read-only legacy inspection delegating to the isolated [LegacyProjectConverter] boundary. */
	suspend fun inspectLegacyArchive(
		archivePath: Path,
		repository: ProjectRepository = ProjectRepository(),
	): LegacyConversionReport = LegacyProjectConverter.inspect(archivePath, repository)

	/** Explicit one-shot legacy archive conversion delegating to the isolated [LegacyProjectConverter] boundary. */
	suspend fun convertLegacyArchive(
		source: Path,
		keepBackup: Boolean = true,
		path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
		repository: ProjectRepository = ProjectRepository(),
		checkCancelled: () -> Unit = {},
		author: MutationAuthor = MutationAuthor.USER,
		progress: (Float) -> Unit = {},
	): LegacyConversionResult = LegacyProjectConverter.convertArchive(
		source = source,
		keepBackup = keepBackup,
		path = path,
		repository = repository,
		checkCancelled = checkCancelled,
		author = author,
		progress = progress,
	)

	/** True when an opened [document] lacks authoritative scene meshes or modifier foundation. */
	fun requiresDocumentSolidification(document: WorkspaceDocument): Boolean {
		if (document.scene.meshes.isNotEmpty()) return false
		if (document.atlas.mode == AtlasMode.EXTERNAL) return false
		if (!document.layout.generation.generated || document.source.layers.isEmpty()) return false
		return document.rigEdits.modifierStack == null
	}

	/** Dry-run impact summary for [ProjectMigrationPath.RECOMPUTE_MODERN] (Path B) prior to committing. */
	fun previewRecompute(
		document: WorkspaceDocument,
		model: RigPreviewModel,
		checkCancelled: () -> Unit = {},
	): ProjectMigrationRecomputePreview = LegacySolidifier.previewRecompute(document, model, checkCancelled)

	/** Applies the document-level transformation required by [path] onto an opened [WorkspaceDocument] + [RigPreviewModel]. */
	fun applyDocumentPath(
		document: WorkspaceDocument,
		model: RigPreviewModel,
		path: ProjectMigrationPath,
		checkCancelled: () -> Unit = {},
	): WorkspaceDocument = LegacySolidifier.applyDocumentPath(document, model, path, checkCancelled)

	/** Ensures `landmarks` and `modifierStack` are solidified on [document.rigEdits]. */
	fun solidifyBaseFoundation(document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument =
		LegacySolidifier.solidifyBaseFoundation(document, model)

	/** Convenience archive conversion entrypoint compatible with open-time migration flows. */
	suspend fun prepareArchive(
		source: Path,
		path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
		keepBackup: Boolean = true,
		progress: (Float) -> Unit = {},
		checkCancelled: () -> Unit = {},
	): ProjectMigrationArchiveResult {
		val result = convertLegacyArchive(
			source = source,
			keepBackup = keepBackup,
			path = path,
			checkCancelled = checkCancelled,
			progress = progress,
		)
		return ProjectMigrationArchiveResult(
			sourceFile = result.sourceFile,
			targetFile = result.targetFile,
			backupFile = result.backupFile,
			path = path,
			readOnly = path == ProjectMigrationPath.READ_ONLY_INSPECT,
			sourceContainerVersion = result.sourceContainerVersion,
			migratedRevisionCount = if (result.converted) 1 else 0,
		)
	}
}
