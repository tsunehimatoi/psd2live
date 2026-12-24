package io.github.psd2live.migration

import io.github.psd2live.application.WorkspaceModifierConversion
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigMeshSeed
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.LegacyMigrationOptions
import io.github.psd2live.project.LegacyProjectMigrator
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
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
	;

	companion object {
		fun fromWire(raw: String?): ProjectMigrationPath =
			entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: LOSSLESS_SOLIDIFY
	}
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
	private const val BAK_EXT = ".bak.psd2live"

	/** Canonical `.bak.psd2live` sibling backup path for [file]. */
	fun backupPathFor(file: Path): Path {
		val normalized = file.toAbsolutePath().normalize()
		val name = normalized.fileName?.toString().orEmpty()
		val stem = if (name.endsWith(EXT, ignoreCase = true)) name.dropLast(EXT.length) else name
		val bakName = "$stem$BAK_EXT"
		return normalized.parent?.resolve(bakName) ?: Path.of(bakName)
	}

	/** Detects legacy v1/v2 container versions requiring open-time migration; returns null for v3+ or missing files. */
	fun detectLegacyContainerVersion(file: Path): Int? {
		val detected = ProjectFormatDetector.detect(file) ?: return null
		return detected.containerVersion.takeIf { detected.isLegacy && it in 1..2 }
	}

	/** True when an opened [document] still uses pre-solidification legacy bindings or lacks solidified mesh seeds. */
	fun requiresDocumentSolidification(document: WorkspaceDocument): Boolean {
		if (document.rigEdits.importedCmo3 != null) return false
		if (document.rigEdits.modifierStack == null) return true
		return document.layout.generation.generated &&
			document.source.layers.isNotEmpty() &&
			document.rigEdits.meshSeeds.isEmpty() &&
			document.rigEdits.checkpointIndex < 0
	}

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
		}

		var explicitBak: Path? = null
		if (keepBackup) {
			val bak = backupPathFor(normalized)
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
			return ProjectMigrationRecomputePreview(
				exactMatch = driftCount == 0,
				affectedLayerIds = affectedLayers,
				modifierCount = stack.instances.size,
				changedFields = emptyList(),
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
	 *   (`accept_differences = true`) and solidifies `meshSeeds`, `splitDrawableIds`, and `landmarks`.
	 * - [ProjectMigrationPath.IMPORT_PURE_IR] (Path C): Freezes evaluated rig directly into pure static Base IR with an
	 *   empty modifier stack (`allowMissingPlugins = true`) and solidifies `meshSeeds`, `splitDrawableIds`, and `landmarks`.
	 * - [ProjectMigrationPath.READ_ONLY_INSPECT] (Path D): Returns [document] unmodified.
	 */
	fun applyDocumentPath(
		document: WorkspaceDocument,
		model: RigPreviewModel,
		path: ProjectMigrationPath,
		work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
	): WorkspaceDocument {
		if (path == ProjectMigrationPath.READ_ONLY_INSPECT) return document
		val converted = when (path) {
			ProjectMigrationPath.IMPORT_PURE_IR -> {
				WorkspaceModifierConversion.freezeEvaluatedModel(document, model, work, allowMissingPlugins = true)
			}
			ProjectMigrationPath.RECOMPUTE_MODERN -> {
				if (document.rigEdits.modifierStack == null) {
					WorkspaceModifierConversion.convert(
						document = document,
						model = model,
						request = buildJsonObject {
							put("mode", "stack")
							put("accept_differences", true)
						},
						work = work,
					)
				} else document
			}
			ProjectMigrationPath.LOSSLESS_SOLIDIFY -> {
				if (document.rigEdits.modifierStack == null) {
					val stackPreview = runCatching {
						WorkspaceModifierConversion.preview(document, model, WorkspaceModifierConversion.Mode.STACK, work)
					}.getOrNull()
					if (stackPreview != null && stackPreview.exactMatch) {
						stackPreview.candidate
					} else {
						WorkspaceModifierConversion.freezeEvaluatedModel(document, model, work, allowMissingPlugins = true)
					}
				} else document
			}
			ProjectMigrationPath.READ_ONLY_INSPECT -> document
		}
		return solidifyBaseFoundation(converted, model)
	}

	/** Ensures `meshSeeds`, `splitDrawableIds`, and `landmarks` are solidified on [document.rigEdits]. */
	fun solidifyBaseFoundation(document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
		if (document.rigEdits.importedCmo3 != null) return document
		val overlay = document.rigEdits
		val stack = overlay.modifierStack?.let(RigModifierStack::fromJson)
		val config = document.config()
		val validLayers = document.source.layers.mapTo(HashSet()) { it.id.raw }
		val nextSeeds = if (overlay.meshSeeds.isNotEmpty() || document.source.layers.isEmpty()) {
			overlay.meshSeeds
		} else {
			val seedConfig = RigMeshSeed.seedRecipeConfig(config, stack)
			RigMeshSeed.captureNeutral(model, seedConfig)
		}
		val nextPins = RigMeshSeed.pinnedDrawableIds(
			model = model,
			existing = overlay.splitDrawableIds,
			seeds = nextSeeds,
			validLayerIds = validLayers,
		)
		val nextLandmarks = overlay.landmarks
			?: runCatching { RigIrCompiler.compile(model, allowMissingPlugins = true).authoring.landmarks }.getOrNull()
		if (nextSeeds == overlay.meshSeeds && nextPins == overlay.splitDrawableIds && nextLandmarks == overlay.landmarks) {
			return document
		}
		return document.copy(
			rigEdits = overlay.copy(
				meshSeeds = nextSeeds,
				splitDrawableIds = nextPins,
				landmarks = nextLandmarks,
			),
		)
	}
}
