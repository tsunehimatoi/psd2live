package io.github.psd2live.migration

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceModifierConversion
import io.github.psd2live.application.WorkspaceModifierEdits
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.LegacyMigrationOptions
import io.github.psd2live.project.LegacyProjectMigrator
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Explicit open-time migration path chosen by the user when opening a legacy or unsolidified `.psd2live` archive.
 */
enum class ProjectMigrationPath(val wire: String) {
	/** Path A (Recommended): Losslessly solidify current visual state into Editable Base IR and upgrade to v3. */
	LOSSLESS_SOLIDIFY("lossless_solidify"),

	/** Path B: Upgrade onto modern RigModifierStack & current mesher with spatial weight/keyform resampling. */
	RECOMPUTE_MODERN("recompute_modern"),

	/** Path C: Discard legacy stack/plugins and import pure static RigIR (meshes, hierarchy, params, keyforms, physics, motions). */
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
 * Independent open-time migration gateway (`io.github.psd2live.migration`) isolating legacy format and
 * pre-solidification rig upgrades out of the core evaluation engine (ADR Pillar 4 & Red Line 5).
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
	 * to [source]; otherwise picks a fresh `.bak2.psd2live`, `.bak3.psd2live`, ... so stale backups are never
	 * silently misrepresented as backing up the current file.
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

	/** True when an opened [document] still uses pre-solidification legacy bindings or lacks solidified mesh seeds. */
	fun requiresDocumentSolidification(document: WorkspaceDocument): Boolean {
		if (document.rigEdits.importedCmo3 != null) return false
		if (!document.layout.generation.generated || document.source.layers.isEmpty()) return false
		if (document.rigEdits.modifierStack == null) return true
		return document.rigEdits.meshSeeds.isEmpty() && document.rigEdits.checkpointIndex < 0
	}

	/** Builds the clean application document operation that routes [path] through [applyDocumentPath]. */
	fun documentOperationFor(path: ProjectMigrationPath): WorkspaceDocumentOperation? =
		if (path == ProjectMigrationPath.READ_ONLY_INSPECT) null
		else WorkspaceDocumentOperation(
			operation = "modifier_convert",
			request = buildJsonObject {
				put(WorkspaceModifierEdits.MIGRATION_PATH_KEY, path.wire)
			},
		)

	/**
	 * Upgrades or stages the `.psd2live` container archive on disk according to [path] and [keepBackup]:
	 * - For [ProjectMigrationPath.READ_ONLY_INSPECT]: copies [source] into an isolated temp directory and upgrades
	 *   only the temporary copy so [source] on disk is 100% untouched (`readOnly = true`).
	 * - For Paths A / B / C: when [keepBackup] is true, writes `<stem>.bak.psd2live` first (if not already present),
	 *   then upgrades the container to Project Format v3 atomically via [LegacyProjectMigrator].
	 */
	fun prepareArchive(
		source: Path,
		path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
		keepBackup: Boolean = true,
		progress: (Float) -> Unit = {},
		checkCancelled: () -> Unit = {},
	): ProjectMigrationArchiveResult {
		val normalized = source.toAbsolutePath().normalize()
		require(Files.isRegularFile(normalized)) { "Project file does not exist: $normalized" }
		val detected = ProjectFormatDetector.detect(normalized)
			?: throw IllegalArgumentException("Not a readable PSD2Live project archive: $normalized")

		if (path == ProjectMigrationPath.READ_ONLY_INSPECT) {
			checkCancelled()
			val tempDir = Files.createTempDirectory("psd2live-readonly-")
			try {
				val stagedFile = tempDir.resolve(normalized.fileName.toString())
				ProjectArchive.copyKeepingTime(normalized, stagedFile, StandardCopyOption.REPLACE_EXISTING)
				val migrated = if (detected.containerVersion < ProjectFormatV3.VERSION) {
					LegacyProjectMigrator.migrate(
						source = stagedFile,
						options = LegacyMigrationOptions(keepBackup = false),
						progress = { progress(it.toFloat().coerceIn(0f, 1f)) },
						checkCancelled = checkCancelled,
					)
				} else null
				progress(1f)
				return ProjectMigrationArchiveResult(
					sourceFile = normalized,
					targetFile = migrated?.targetFile ?: stagedFile,
					backupFile = null,
					path = path,
					readOnly = true,
					sourceContainerVersion = detected.containerVersion,
					migratedRevisionCount = migrated?.migratedRevisionCount ?: 0,
				)
			} catch (failure: Throwable) {
				runCatching { ProjectArchive.deleteTemporaryDirectory(tempDir) }
				throw failure
			}
		}

		var explicitBak: Path? = null
		if (keepBackup) {
			val bak = resolveBackupPath(normalized)
			if (!Files.exists(bak)) {
				ProjectArchive.copyKeepingTime(normalized, bak)
			}
			explicitBak = bak
		}

		if (detected.containerVersion >= ProjectFormatV3.VERSION) {
			progress(1f)
			return ProjectMigrationArchiveResult(
				sourceFile = normalized,
				targetFile = normalized,
				backupFile = explicitBak,
				path = path,
				readOnly = false,
				sourceContainerVersion = detected.containerVersion,
				migratedRevisionCount = 0,
			)
		}

		// LegacyProjectMigrator writes its own `.v1.psd2live`/`.v2.psd2live` backup if keepBackup=true; since we
		// already created the canonical `.bak.psd2live` backup above, pass keepBackup=false to avoid duplicate backups.
		val migrated = LegacyProjectMigrator.migrate(
			source = normalized,
			options = LegacyMigrationOptions(keepBackup = false),
			progress = { progress(it.toFloat().coerceIn(0f, 1f)) },
			checkCancelled = checkCancelled,
		)
		return ProjectMigrationArchiveResult(
			sourceFile = normalized,
			targetFile = migrated.targetFile,
			backupFile = explicitBak ?: migrated.backupFile,
			path = path,
			readOnly = false,
			sourceContainerVersion = detected.containerVersion,
			migratedRevisionCount = migrated.migratedRevisionCount,
		)
	}

	/** Dry-run impact summary for [ProjectMigrationPath.RECOMPUTE_MODERN] (Path B) prior to committing. */
	fun previewRecompute(
		document: WorkspaceDocument,
		model: RigPreviewModel,
		work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
	): ProjectMigrationRecomputePreview {
		val driftCount = model.rig.supersededEntryNotes.count { it.dataLost }
		val affectedLayers = document.source.layers.filter { it.visible }.map { it.id.raw }
		if (document.rigEdits.modifierStack != null) {
			val stack = RigModifierStack.fromJson(document.rigEdits.modifierStack)
			val changedFields = ArrayList<String>()
			if (document.rigEdits.importedCmo3 == null && document.source.layers.isNotEmpty()) {
				val recomputed = WorkspaceModifierEdits.recomputeModernFoundation(document, model, work)
				val existingSolidified = WorkspaceModifierEdits.solidifyBaseFoundation(document, model)
				if (recomputed.rigEdits.meshSeeds != existingSolidified.rigEdits.meshSeeds) {
					changedFields += "meshes"
				}
				if (recomputed.rigEdits.landmarks != existingSolidified.rigEdits.landmarks) {
					changedFields += "landmarks"
				}
			}
			return ProjectMigrationRecomputePreview(
				exactMatch = driftCount == 0 && changedFields.isEmpty(),
				affectedLayerIds = affectedLayers,
				modifierCount = stack.instances.size,
				changedFields = changedFields,
				droppedDriftCount = driftCount,
			)
		}
		val preview = WorkspaceModifierConversion.preview(
			document = document,
			model = model,
			mode = WorkspaceModifierConversion.Mode.STACK,
			work = work,
		)
		return ProjectMigrationRecomputePreview(
			exactMatch = preview.exactMatch && driftCount == 0,
			affectedLayerIds = affectedLayers,
			modifierCount = preview.modifierCount,
			changedFields = preview.fields,
			droppedDriftCount = driftCount,
		)
	}

	/**
	 * Applies the document-level transformation required by [path] onto an opened [WorkspaceDocument] + [RigPreviewModel]:
	 * - [ProjectMigrationPath.LOSSLESS_SOLIDIFY] (Path A): Losslessly preserves exact visual appearance (keeps modern stack
	 *   when `exactMatch == true`, otherwise freezes evaluated rig into Base IR) and solidifies `meshSeeds`,
	 *   `splitDrawableIds`, and `landmarks`.
	 * - [ProjectMigrationPath.RECOMPUTE_MODERN] (Path B): Converts legacy presets onto modern `RigModifierStack`
	 *   (`accept_differences = true`) when needed, recomputes fresh neutral `meshSeeds` under current modern mesh
	 *   generation settings, resamples weights/bindings via `MeshSpatialResampler`, and refreshes `landmarks`.
	 * - [ProjectMigrationPath.IMPORT_PURE_IR] (Path C): Freezes evaluated rig directly into pure static Base IR with an
	 *   empty modifier stack (`allowMissingPlugins = true`) and solidifies `meshSeeds`, `splitDrawableIds`, and `landmarks`.
	 * - [ProjectMigrationPath.READ_ONLY_INSPECT] (Path D): Returns [document] unmodified.
	 */
	fun applyDocumentPath(
		document: WorkspaceDocument,
		model: RigPreviewModel,
		path: ProjectMigrationPath,
		work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
	): WorkspaceDocument = WorkspaceModifierEdits.applyMigrationPath(document, model, path.wire, work)

	/** Ensures `meshSeeds`, `splitDrawableIds`, and `landmarks` are solidified on [document.rigEdits]. */
	fun solidifyBaseFoundation(document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument =
		WorkspaceModifierEdits.solidifyBaseFoundation(document, model)

	/**
	 * Applies [applyDocumentPath] directly to the HEAD snapshot of an upgraded v3 archive on disk, committing the
	 * resulting document as [MutationAuthor.USER] and saving atomically back to [archivePath].
	 * Returns `true` when the document changed and was saved, `false` when already satisfied or [path] is read-only.
	 */
	suspend fun applyArchiveDocumentPath(
		archivePath: Path,
		path: ProjectMigrationPath,
		repository: ProjectRepository = ProjectRepository(),
		work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
		author: MutationAuthor = MutationAuthor.USER,
	): Boolean {
		if (path == ProjectMigrationPath.READ_ONLY_INSPECT) return false
		val normalized = archivePath.toAbsolutePath().normalize()
		if (!Files.isRegularFile(normalized)) return false
		repository.open(normalized).use { opened ->
			val head = opened.history.head()
			val headDoc = head.snapshot
			val model = WorkspacePreviewBuilder().build(headDoc)
			val transformed = applyDocumentPath(headDoc, model, path, work)
			if (transformed == headDoc) return false
			val revision = WorkspaceRevisions.of(transformed)
			if (revision == head.node.revisionId) return false
			val committed = opened.history.commit(
				expectedHeadNodeId = head.node.id,
				snapshot = transformed,
				revisionId = revision,
				snapshotHash = revision,
				summary = "Migrate legacy project (${path.wire})",
				actor = author.historyActor,
			)
			val updatedBranches = opened.refs.currentBranch?.let { branch ->
				opened.refs.branches + (branch to committed.node.id)
			} ?: opened.refs.branches
			val updatedRefs = opened.refs.copy(
				headNodeId = committed.node.id,
				branches = updatedBranches,
			)
			repository.save(
				capture = ProjectSaveCapture(
					projectId = opened.projectId,
					history = opened.history.state(),
					presentation = opened.presentation,
					originalSource = opened.source,
					store = opened.store,
				),
				path = normalized,
				refs = updatedRefs,
			)
			return true
		}
	}
}
