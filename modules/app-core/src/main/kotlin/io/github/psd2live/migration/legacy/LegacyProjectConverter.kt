/** Explicit one-shot converter for legacy v1/v2 and pre-refactor v3 archives into clean v3 documents. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.modifier.RigModifierRasterAssets
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.SceneStateCodec
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.migration.ProjectMigrationRecomputePreview
import io.github.psd2live.project.AtlasStateCodec
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.OwnedProjectSource
import io.github.psd2live.project.PluginPackageResolver
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectEmbeddedPlugins
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectPluginEmbedPolicy
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.ProjectSchemaRegistry
import io.github.psd2live.project.ResolvedPluginPackage
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayoutCodec
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Base64

/** Diagnostic report explaining whether an archive requires explicit one-shot legacy conversion. */
data class LegacyConversionReport(
	val needsConversion: Boolean,
	val containerVersion: Int,
	val reasons: List<String>,
)

/** Outcome of explicit one-shot legacy project conversion into the single-source v3 architecture. */
data class LegacyConversionResult(
	val converted: Boolean,
	val sourceFile: Path,
	val targetFile: Path,
	val backupFile: Path?,
	val sourceContainerVersion: Int,
	val reasons: List<String>,
	/** The edits that could not be kept: their mesh has other vertices now. */
	val skippedEdits: List<String> = emptyList(),
)

/**
 * Single explicit one-shot legacy project conversion boundary (`io.github.psd2live.migration.legacy`).
 *
 * Strictly isolated from active product packages, with ZERO `application/` imports.
 * Converts v1, v2, and pre-refactor v3 archives (containing `authoringJournal`, `RigCheckpoint`,
 * `generationSource`, `meshSource`, `deletedLayerIds`, `importedCmo3`, `materials`/`layerMaterials`,
 * `atlasArrangement`, `TexturePin`, `modifier_rasters`) into clean `(AssetPool, SceneState, AtlasState)` v3.
 */
object LegacyProjectConverter {
	private val logger = System.getLogger("io.github.psd2live.migration.legacy.LegacyProjectConverter")
	internal const val LEGACY_ATLAS_ARRANGEMENT_KEY = "atlasArrangement"

	/** Inspects [archivePath] read-only to decide whether explicit one-shot conversion is required. */
	suspend fun inspect(
		archivePath: Path,
		repository: ProjectRepository = ProjectRepository(),
	): LegacyConversionReport {
		val normalized = archivePath.toAbsolutePath().normalize()
		require(Files.isRegularFile(normalized)) { "Project archive does not exist: $normalized" }
		val detected = ProjectFormatDetector.detect(normalized)
			?: throw IllegalArgumentException("Not a readable PSD2Live project archive: $normalized")
		val reasons = LinkedHashSet<String>()
		if (detected.containerVersion < ProjectFormatV3.VERSION) {
			reasons += "container_v${detected.containerVersion}"
		}
		val retiredSchemas = ProjectSchemaRegistry.retiredLegacySchemasIn(detected.schemaRegistry)
		if (retiredSchemas.isNotEmpty()) {
			reasons += "legacy_v3_schemas:${retiredSchemas.keys.sorted().joinToString(",")}"
		}
		LegacyArchiveReader.open(normalized).use { reader ->
			if (reader.legacySubtreeNames.isNotEmpty()) {
				reasons += "legacy_merkle_subtree:${reader.legacySubtreeNames.sorted().joinToString(",")}"
			}
			reasons += inspectRawSnapshot(reader.headSnapshot)
		}
		return LegacyConversionReport(
			needsConversion = reasons.isNotEmpty(),
			containerVersion = detected.containerVersion,
			reasons = reasons.toList(),
		)
	}

	private fun inspectRawSnapshot(raw: JsonObject): List<String> {
		val reasons = LinkedHashSet<String>()
		if ("materials" in raw) reasons += "legacy_materials"
		val rawLayout = raw[WorkspaceLayoutCodec.LAYOUT] as? JsonObject
		if (rawLayout != null && LegacyAssetSnapshotConverter.LEGACY_LAYER_MATERIALS in rawLayout) {
			reasons += "legacy_layer_materials"
		}
		if ("generationSource" in raw) reasons += "legacy_generation_source"
		if ("meshSource" in raw) reasons += "legacy_mesh_source"
		if ("deletedLayerIds" in raw) reasons += "soft_deleted_layer_ghosts"
		if ("textureOverrides" in raw) reasons += "legacy_texture_overrides"
		val unknownRoot = raw.keys - WorkspaceStore.CLEAN_SNAPSHOT_KEYS - setOf(
			"materials", "generationSource", "meshSource", "deletedLayerIds", "textureOverrides",
		)
		if (unknownRoot.isNotEmpty()) {
			reasons += "legacy_root_keys:${unknownRoot.sorted().joinToString(",")}"
		}
		if (rawLayout != null) {
			if ("reference" in rawLayout || "references" in rawLayout) {
				reasons += "legacy_layout_references"
			}
			val unknownLayout = rawLayout.keys - WorkspaceStore.CLEAN_LAYOUT_KEYS -
				LegacyAssetSnapshotConverter.LEGACY_LAYER_MATERIALS - setOf("reference", "references")
			if (unknownLayout.isNotEmpty()) {
				reasons += "legacy_layout_keys:${unknownLayout.sorted().joinToString(",")}"
			}
		}
		val rawSettings = raw["settings"] as? JsonObject
		if (rawSettings != null && LEGACY_ATLAS_ARRANGEMENT_KEY in rawSettings) reasons += "legacy_atlas_arrangement"
		val rawRig = raw["rigEdits"] as? JsonObject
		if (rawRig != null) {
			if ("importedCmo3" in rawRig) reasons += "legacy_imported_cmo3"
			if ("authoringJournal" in rawRig) reasons += "legacy_authoring_journal"
			if ("meshSeeds" in rawRig) reasons += "legacy_mesh_seeds"
			val extraRig = rawRig.keys - WorkspaceStore.CLEAN_RIG_KEYS - setOf(
				"importedCmo3", "authoringJournal", "meshSeeds",
			)
			if (extraRig.isNotEmpty()) reasons += "legacy_rig_edits"
		}
		val layers = (raw["layers"] as? JsonArray).orEmpty()
		if (layers.isNotEmpty()) {
			val anyUnbacked = layers.any { elem -> (elem as? JsonObject)?.get("assetId")?.jsonPrimitive?.contentOrNull == null }
			if (anyUnbacked) reasons += "unbacked_source_layers"
			val generated = (rawLayout?.get("generation") as? JsonObject)?.get("generated")?.jsonPrimitive?.booleanOrNull ?: true
			val sceneMeshes = ((raw[SceneStateCodec.SCENE] as? JsonObject)?.get("meshes") as? JsonArray).orEmpty()
			val atlasMode = (raw[AtlasStateCodec.ATLAS] as? JsonObject)?.get("mode")?.jsonPrimitive?.contentOrNull
			val hasModifierStack = rawRig?.get("modifierStack") is JsonObject
			if (generated && sceneMeshes.isEmpty() && !hasModifierStack && !AtlasMode.EXTERNAL.name.equals(atlasMode, ignoreCase = true)) {
				reasons += "missing_authoritative_scene"
			}
		}
		return reasons.toList()
	}

	/** Offline dry-run Path B recompute preview reading strictly via [LegacyArchiveReader] (zero `COMPATIBILITY_ONLY`). */
	suspend fun previewRecomputeArchive(
		archivePath: Path,
		checkCancelled: () -> Unit = {},
	): ProjectMigrationRecomputePreview? = runCatching {
		val normalized = archivePath.toAbsolutePath().normalize()
		if (!Files.isRegularFile(normalized)) return@runCatching null
		LegacyArchiveReader.open(normalized).use { reader ->
			checkCancelled()
			val doc = LegacySnapshotConverter.convertRawSnapshot(reader, ProjectMigrationPath.LOSSLESS_SOLIDIFY, checkCancelled) {}
			val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
			val model = if (doc.scene.meshes.isNotEmpty() || doc.atlas.mode == AtlasMode.EXTERNAL) {
				pipeline.buildPreviewFromScene(
					assets = doc.assets,
					scene = doc.scene,
					atlas = doc.atlas,
					rigEdits = doc.rigEdits,
					config = doc.config(),
					source = doc.source,
				).first
			} else {
				pipeline.buildPreview(doc.source, doc.config())
			}
			LegacySolidifier.previewRecompute(doc, model, checkCancelled)
		}
	}.getOrNull()

	/**
	 * Performs explicit one-shot conversion of [source] into a clean single-source v3 archive.
	 * Preserves an untouched `.bak.psd2live` backup when [keepBackup] is true.
	 */
	suspend fun convertArchive(
		source: Path,
		keepBackup: Boolean = true,
		path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
		repository: ProjectRepository = ProjectRepository(),
		checkCancelled: () -> Unit = {},
		author: MutationAuthor = MutationAuthor.USER,
		progress: (Float) -> Unit = {},
	): LegacyConversionResult {
		val normalized = source.toAbsolutePath().normalize()
		val report = inspect(normalized, repository)
		if (!report.needsConversion) {
			progress(1f)
			return LegacyConversionResult(
				converted = false,
				sourceFile = normalized,
				targetFile = normalized,
				backupFile = null,
				sourceContainerVersion = report.containerVersion,
				reasons = emptyList(),
			)
		}

		checkCancelled()
		var backupFile: Path? = null
		var readOnlyTempDir: Path? = null
		val target: Path
		if (path == ProjectMigrationPath.READ_ONLY_INSPECT) {
			val tempDir = Files.createTempDirectory("psd2live-readonly-").also { readOnlyTempDir = it }
			target = tempDir.resolve(normalized.fileName.toString())
			try {
				ProjectArchive.copyKeepingTime(normalized, target, StandardCopyOption.REPLACE_EXISTING)
			} catch (t: Throwable) {
				runQuietly { ProjectArchive.deleteTemporaryDirectory(tempDir) }
				throw t
			}
		} else {
			if (keepBackup) {
				val bak = ProjectMigrationGateway.resolveBackupPath(normalized)
				if (!Files.exists(bak)) {
					ProjectArchive.copyKeepingTime(normalized, bak)
				}
				backupFile = bak
			}
			target = normalized
		}
		progress(0.2f)

		val skippedEdits = ArrayList<String>()
		val tempWorkspace = Files.createTempDirectory("psd2live-legacy-conv-")
		try {
			val store = WorkspaceStore(tempWorkspace.resolve("store"))
			val extracted = LegacyArchiveReader.open(normalized).use { reader ->
				checkCancelled()
				val clean = LegacySnapshotConverter.convertRawSnapshot(reader, path, checkCancelled, skippedEdits::add) { frac ->
					progress(0.2f + frac * 0.6f)
				}
				val origPath = reader.readOriginalSource()?.let { (entryName, bytes) ->
					val name = entryName.substringAfterLast('/')
					val dst = tempWorkspace.resolve(name)
					Files.write(dst, bytes)
					dst
				}
				val hydratedPresentation = hydratePresentationForSave(
					presentation = reader.presentation,
					reader = reader,
					keepOwnedOriginalDescriptor = origPath != null,
				)
				val thumbnailBytes = reader.readThumbnail()
				val projectDir = store.projectRoot(reader.projectId)
				copyAuxiliaryEntries(reader, projectDir)
				val pluginResolver = stageEmbeddedPlugins(reader, tempWorkspace.resolve("embedded-plugins"))
				ExtractedArchiveState(
					projectId = reader.projectId,
					presentation = hydratedPresentation,
					document = clean,
					originalSource = origPath,
					thumbnail = thumbnailBytes,
					pluginResolver = pluginResolver,
				)
			}

			checkCancelled()
			val revision = WorkspaceRevisions.of(extracted.document)
			val history = WorkspaceHistoryTree(extracted.document, revision, revision)
			val tasks = runCatching { store.loadTasks(extracted.projectId) }.getOrDefault(emptyList())
			progress(0.85f)
			repository.save(
				capture = ProjectSaveCapture(
					projectId = extracted.projectId,
					history = history.state(),
					presentation = extracted.presentation,
					originalSource = extracted.originalSource,
					store = store,
					tasks = tasks,
					thumbnail = extracted.thumbnail,
					persistFullHistory = true,
				),
				path = target,
				pluginPackageResolverOverride = extracted.pluginResolver,
			)
		} catch (t: Throwable) {
			readOnlyTempDir?.let { runQuietly { ProjectArchive.deleteTemporaryDirectory(it) } }
			throw t
		} finally {
			runQuietly { ProjectArchive.deleteTemporaryDirectory(tempWorkspace) }
		}

		skippedEdits.forEach { logger.log(System.Logger.Level.WARNING, "Left out of the converted project: $it") }
		progress(1f)
		return LegacyConversionResult(
			converted = true,
			sourceFile = normalized,
			targetFile = target,
			backupFile = backupFile,
			sourceContainerVersion = report.containerVersion,
			reasons = report.reasons,
			skippedEdits = skippedEdits,
		)
	}

	private data class ExtractedArchiveState(
		val projectId: String,
		val presentation: JsonObject,
		val document: WorkspaceDocument,
		val originalSource: Path?,
		val thumbnail: ByteArray?,
		val pluginResolver: PluginPackageResolver?,
	)

	/**
	 * Restores any `logEntries[].imagePath` entries into inline Base64 `"image"` payloads so
	 * [ProjectRepository.save] re-writes `images/<hash>.png` into the converted archive (preventing
	 * `Missing log image` errors on reopen), and strips stale [OwnedProjectSource.KEY] when no
	 * original source binary was present in the legacy archive.
	 */
	private fun hydratePresentationForSave(
		presentation: JsonObject,
		reader: LegacyArchiveReader,
		keepOwnedOriginalDescriptor: Boolean,
	): JsonObject {
		val updated = presentation.toMutableMap()
		if (!keepOwnedOriginalDescriptor) {
			updated.remove(OwnedProjectSource.KEY)
		}
		val rawLogs = updated["logEntries"] as? JsonArray
		if (rawLogs != null) {
			updated["logEntries"] = JsonArray(rawLogs.map { elem ->
				val obj = elem as? JsonObject ?: return@map elem
				val imagePath = obj["imagePath"]?.jsonPrimitive?.contentOrNull
				if (imagePath == null || "image" in obj) return@map obj
				val safePath = runCatching { !Path.of(imagePath).isAbsolute }.getOrDefault(false) && !imagePath.contains("..")
				val bytes = if (safePath) reader.readEntryBytes(imagePath) else null
				val next = obj.toMutableMap()
				next.remove("imagePath")
				if (bytes != null) {
					next["image"] = JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
				}
				JsonObject(next)
			})
		}
		return JsonObject(updated)
	}

	private fun copyAuxiliaryEntries(reader: LegacyArchiveReader, projectDir: Path) {
		val normalizedRoot = projectDir.toAbsolutePath().normalize()
		for (auxEntry in reader.listEntriesWithPrefix("auxiliary/")) {
			val rel = auxEntry.removePrefix("auxiliary/")
			if (rel.isBlank() || rel.contains('\\') || rel.startsWith('/')) continue
			val dst = normalizedRoot.resolve(rel).normalize()
			if (!dst.startsWith(normalizedRoot)) continue
			val bytes = reader.readEntryBytes(auxEntry) ?: continue
			Files.createDirectories(dst.parent)
			Files.write(dst, bytes)
		}
	}

	private fun stageEmbeddedPlugins(reader: LegacyArchiveReader, stagingDir: Path): PluginPackageResolver? {
		val descriptors = reader.listEmbeddedPlugins()
		if (descriptors.isEmpty()) return null
		val stagedBySha = HashMap<String, Path>()
		for (desc in descriptors) {
			val sha = desc.sha256.lowercase()
			if (!desc.isEmbedded || !ProjectEmbeddedPlugins.isValidSha256(sha)) continue
			val bytes = reader.openEmbeddedPluginBytes(sha) ?: continue
			Files.createDirectories(stagingDir)
			val dst = stagingDir.resolve("$sha${ProjectEmbeddedPlugins.PLUGIN_BLOB_EXTENSION}")
			Files.write(dst, bytes)
			stagedBySha[sha] = dst
		}
		return PluginPackageResolver { ref ->
			val refSha = ProjectEmbeddedPlugins.extractReferenceSha256(ref)
			val refId = ProjectEmbeddedPlugins.extractReferenceId(ref)
			val refVersion = ProjectEmbeddedPlugins.extractReferenceVersion(ref)
			val matched = descriptors.firstOrNull { refSha != null && it.sha256.lowercase() == refSha }
				?: descriptors.firstOrNull { refId != null && refVersion != null && it.pluginId == refId && it.version == refVersion }
				?: return@PluginPackageResolver null
			val sha = matched.sha256.lowercase()
			ResolvedPluginPackage(
				pluginId = matched.pluginId,
				version = matched.version,
				sha256 = sha,
				sizeBytes = matched.sizeBytes,
				embedPolicy = ProjectPluginEmbedPolicy.fromWireValue(matched.embedPolicy),
				externalArtifacts = matched.externalArtifacts,
				packagePath = stagedBySha[sha],
			)
		}
	}

	/**
	 * Normalizes a live [WorkspaceDocument] (and optional evaluated [evaluatedModel]) into a clean
	 * `(AssetPool, SceneState, AtlasState)` v3 document.
	 */
	fun normalizeToSingleSourceDocument(
		document: WorkspaceDocument,
		evaluatedModel: RigPreviewModel? = null,
		checkCancelled: () -> Unit = {},
	): WorkspaceDocument {
		val (reboundPool, backed) = AssetPoolBuilder.rebind(
			source = document.source,
			pool = document.assets,
			layerAssetIds = document.layerAssetIds(),
			origin = AssetOrigin.PSD_LAYER,
			referenceLayerIds = document.layout.referenceLayerIds,
		)
		val modifierTileArt = evaluatedModel?.rig?.modifierRasterAssets.orEmpty()
		val tileNameById = evaluatedModel?.rig?.puppet?.atlas?.tiles?.associate { it.id.raw to it.name }.orEmpty()
		val (poolWithModifiers, tileToAssetId) = RigModifierRasterAssets.ingestIntoAssetPool(
			assets = reboundPool,
			tileArt = modifierTileArt,
			nameByTileId = tileNameById,
		)
		val finalSource = backed.withAssets(poolWithModifiers)
		val (sceneState, atlasState, activePhysics) = if (evaluatedModel != null) {
			val baseScene = SceneStateMapper.fromRig(evaluatedModel.rig, finalSource, poolWithModifiers, evaluatedModel.atlas)
			val tileIdByDrawable = evaluatedModel.rig.puppet.drawables
				.mapNotNull { d -> d.atlasTileId?.raw?.let { tid -> d.id.raw to tid } }
				.toMap()
			val remappedMeshes = baseScene.meshes.map { mesh ->
				val modAssetId = tileIdByDrawable[mesh.id]?.let(tileToAssetId::get)
				if (modAssetId != null && (poolWithModifiers.asset(mesh.assetId) == null ||
					poolWithModifiers.asset(modAssetId)?.origin == AssetOrigin.MODIFIER_DERIVED)) {
					mesh.copy(assetId = modAssetId)
				} else mesh
			}
			val physics = PhysicsCatalog.active(evaluatedModel)
			val builtScene = baseScene.copy(
				meshes = remappedMeshes,
				references = document.scene.references,
				physics = physics,
				motions = document.rigEdits.motionClips,
				hitAreas = document.rigEdits.hitAreas,
			)
			val packConfig = document.atlas.config
			val (solvedPlan, _) = if (builtScene.meshes.isNotEmpty()) {
				AtlasEngine.solve(poolWithModifiers, builtScene.meshes, packConfig, AtlasMode.AUTO, document.atlas.overrides, checkCancelled = checkCancelled)
			} else AtlasLayoutPlan.Empty to emptyList()
			val mode = document.atlas.mode.takeUnless { it == AtlasMode.EXTERNAL } ?: AtlasMode.AUTO
			Triple(builtScene, AtlasState(mode, packConfig, document.atlas.overrides, solvedPlan.copy(mode = mode)), physics)
		} else {
			Triple(document.scene, document.atlas, document.rigEdits.physicsEdits)
		}
		val cleanOverlay = LegacySnapshotDecoder.cleanRigOverlay(document.rigEdits, activePhysics, document.config().meshOnly)
		return document.copy(
			source = finalSource,
			assets = poolWithModifiers,
			scene = sceneState,
			atlas = atlasState,
			rigEdits = cleanOverlay,
		)
	}
}
