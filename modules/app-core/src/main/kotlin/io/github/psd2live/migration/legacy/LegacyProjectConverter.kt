/** Explicit one-shot converter for legacy v1/v2 and pre-refactor v3 archives into clean v3 documents. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.algorithms.motion.MotionData
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.GeneratedOverrides
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigStructureEdits
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.SkeletonBindingInput
import io.github.psd2live.core.SkeletonRig
import io.github.psd2live.core.applyKeyformCopy
import io.github.psd2live.core.applyKeyformDelete
import io.github.psd2live.core.applyKeyformSet
import io.github.psd2live.core.applyTo
import io.github.psd2live.core.finished
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.RigModifierRasterAssets
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.core.withDrawOrderOverrides
import io.github.psd2live.core.withSeeThrough
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerGroup
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.MeshUnits
import io.github.psd2live.document.MetaRigLandmarksJson
import io.github.psd2live.document.ModelSidecarSpecs
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.RigKeyformChannelsEdit
import io.github.psd2live.document.RigKeyformCopyEdit
import io.github.psd2live.document.RigKeyformDeleteEdit
import io.github.psd2live.document.RigKeyformGeometryEdit
import io.github.psd2live.document.RigKeyformSetEdit
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.document.RigTargetRef
import io.github.psd2live.document.RigWarpEdit
import io.github.psd2live.document.RuntimeExtensionSpecs
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.rig.edit.withParameterCreated
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.rig.edit.withParameterRange
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.interior.NativeInteriorEffect
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneStateCodec
import io.github.psd2live.project.ReferencePins
import io.github.psd2live.document.settings.MotionPresetSettings
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.RigIrObjects
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.project.AssetPoolCodec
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
import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
	private const val LEGACY_ATLAS_ARRANGEMENT_KEY = "atlasArrangement"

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
	): io.github.psd2live.migration.ProjectMigrationRecomputePreview? = runCatching {
		val normalized = archivePath.toAbsolutePath().normalize()
		if (!Files.isRegularFile(normalized)) return@runCatching null
		LegacyArchiveReader.open(normalized).use { reader ->
			checkCancelled()
			val doc = convertRawSnapshot(reader, ProjectMigrationPath.LOSSLESS_SOLIDIFY, checkCancelled) {}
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
				val clean = convertRawSnapshot(reader, path, checkCancelled, skippedEdits::add) { frac ->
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
		val cleanOverlay = cleanRigOverlay(document.rigEdits, activePhysics, document.config().meshOnly)
		return document.copy(
			source = finalSource,
			assets = poolWithModifiers,
			scene = sceneState,
			atlas = atlasState,
			rigEdits = cleanOverlay,
		)
	}

	private fun convertRawSnapshot(
		reader: LegacyArchiveReader,
		path: ProjectMigrationPath,
		checkCancelled: () -> Unit,
		skipped: (String) -> Unit = {},
		progress: (Float) -> Unit,
	): WorkspaceDocument {
		checkCancelled()
		val raw = LegacyAssetSnapshotConverter.upgradeSnapshot(reader.headSnapshot)
		val rawSettings = raw["settings"] as? JsonObject ?: JsonObject(emptyMap())
		val hadArrangement = LEGACY_ATLAS_ARRANGEMENT_KEY in rawSettings
		val cleanSettings = JsonObject(rawSettings.filterKeys { it != LEGACY_ATLAS_ARRANGEMENT_KEY })
		val rawRig = raw["rigEdits"] as? JsonObject ?: JsonObject(emptyMap())
		val rawJournal = (rawRig["authoringJournal"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		val rawCmo3 = rawRig["importedCmo3"]?.jsonPrimitive?.contentOrNull
		val deletedIds = (raw["deletedLayerIds"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
		val cleanRigBase = decodeCleanRigOverlay(rawRig)
		val journalGeneratorOverrides = rawJournal.filter {
			it["op"]?.jsonPrimitive?.contentOrNull == GeneratedOverrides.OP
		}
		val effectiveRigBase = if (journalGeneratorOverrides.isEmpty()) cleanRigBase
		else cleanRigBase.copy(generatorOverrides = (cleanRigBase.generatorOverrides + journalGeneratorOverrides).distinct())
		val rawLayoutObj = raw[WorkspaceLayoutCodec.LAYOUT] as? JsonObject
		val layout = WorkspaceLayoutCodec.decode(rawLayoutObj)
		val rawSceneDecodedRefs = (raw[SceneStateCodec.SCENE] as? JsonObject)?.let { sceneObj ->
			runCatching { SceneStateCodec.decode(sceneObj).references }.getOrDefault(emptyList())
		}.orEmpty()
		val legacyLayoutRefs = decodeLegacyLayoutReferences(rawLayoutObj)
		val mergedReferences = mergeReferenceNodes(rawSceneDecodedRefs, legacyLayoutRefs)
		val cpIdx = rawJournal.indexOfLast { it["op"]?.jsonPrimitive?.contentOrNull == "rig_checkpoint" }

		// CMO3 legacy archive conversion: ALWAYS preserve the CMO3 rig and lazy EncodedPngPixelData pages,
		// replaying checkpoints, legacy rigEdits, and post-checkpoint authoringJournal commands cleanly.
		if (rawCmo3 != null) {
			return convertLegacyCmo3Snapshot(
				raw = raw,
				rawRig = rawRig,
				rawJournal = rawJournal,
				rawCmo3 = rawCmo3,
				cpIdx = cpIdx,
				hadArrangement = hadArrangement,
				rawSettings = rawSettings,
				cleanSettings = cleanSettings,
				cleanRigBase = effectiveRigBase,
				layout = layout,
				preservedReferences = mergedReferences,
				path = path,
				reader = reader,
				checkCancelled = checkCancelled,
				progress = progress,
			)
		}

		// Decode assets & active source layers (purging soft-deleted ghosts).
		val rasterCache = HashMap<String, ByteArray>()
		val assets = AssetPoolCodec.decode(
			value = raw[AssetPoolCodec.ASSETS] as? JsonObject,
			rasterOf = { hash, w, h -> rasterCache.getOrPut(hash) { reader.loadRaster(hash, w, h) } },
			pngOf = { hash -> reader.loadPng(hash) },
			pngDecoder = { pngBytes ->
				val img = PngCodec.read(pngBytes)
				LayerRaster(img.width, img.height, img.rgba)
			},
		)
		val (rawSource, rawBindings) = decodeLegacySource(raw, deletedIds, assets, reader, rasterCache)
		val fallbackSourceObj = (raw["meshSource"] as? JsonObject) ?: (raw["generationSource"] as? JsonObject)
		val (effectiveSource, existingBindings) = if (rawSource.layers.isNotEmpty()) {
			rawSource to rawBindings
		} else if (fallbackSourceObj != null) {
			decodeLegacySource(fallbackSourceObj, deletedIds, assets, reader, rasterCache)
		} else {
			rawSource to rawBindings
		}
		val (reboundPool, backedSource) = AssetPoolBuilder.rebind(
			source = effectiveSource,
			pool = assets,
			layerAssetIds = existingBindings,
			origin = AssetOrigin.PSD_LAYER,
			referenceLayerIds = layout.referenceLayerIds - deletedIds,
		)
		val remainingIds = backedSource.records.mapTo(HashSet()) { it.id.raw }
		val layerVisibility = (raw["layerVisibility"] as? JsonObject).orEmpty()
			.mapNotNull { (k, v) -> if (k in remainingIds) v.jsonPrimitive.booleanOrNull?.let { k to it } else null }
			.toMap()
		val layerOverrides = decodeLayerOverrides(raw["layerOverrides"] as? JsonObject, remainingIds)
		val parentOverrides = (raw["parentOverrides"] as? JsonObject).orEmpty()
			.filterKeys { it in remainingIds }
			.mapValues { it.value.jsonPrimitive.contentOrNull }
		val meshOverrides = decodeMeshOverrides(raw["meshOverrides"] as? JsonObject, remainingIds)
		val packConfig = decodeLegacyPackConfig(rawSettings)
		val baseDoc = WorkspaceDocument(
			source = backedSource,
			layerVisibility = layerVisibility,
			layerOverrides = layerOverrides,
			parentOverrides = parentOverrides,
			rigEdits = effectiveRigBase,
			settings = cleanSettings,
			meshOverrides = meshOverrides,
			layout = layout.retaining(remainingIds),
			assets = reboundPool,
			atlas = AtlasState(mode = if (hadArrangement) AtlasMode.MANUAL else AtlasMode.AUTO, config = packConfig),
		)

		val modifierTileArt = LinkedHashMap<String, TileArt>()
		var finalPool = reboundPool
		var evaluatedRig: BuiltRig? = null
		var evaluatedAtlas: PackedAtlas? = null
		var evaluatedPhysics: List<RigPhysicsEdit> = effectiveRigBase.physicsEdits
		val upgradedModifierStack = upgradeBuiltinPluginReferences(effectiveRigBase.modifierStack)
		val hasActiveUpgradedModifiers = (upgradedModifierStack?.get("instances") as? JsonArray)?.isNotEmpty() == true
		val keepLiveModifierStack = path == ProjectMigrationPath.RECOMPUTE_MODERN && hasActiveUpgradedModifiers
		val hasLegacyGenerators = effectiveRigBase.swingEdits.isNotEmpty() ||
			effectiveRigBase.simEdits.isNotEmpty() ||
			effectiveRigBase.interiorEffects.isNotEmpty()
		val hasStandaloneSkeleton = effectiveRigBase.modifierStack == null && effectiveRigBase.skeleton?.enabled == true
		val hasStandaloneGeneratorOverrides = effectiveRigBase.modifierStack == null && effectiveRigBase.generatorOverrides.isNotEmpty()

		// Layers deleted beside recorded edits still shaped the rig those edits were made on.
		val deletedAfterEdits = if (rawJournal.any(LegacyJournalReplay::keepsDeletedLayers)) deletedIds else emptySet()
		val generationSource = if (path == ProjectMigrationPath.RECOMPUTE_MODERN) backedSource else LegacyArtwork.generationSource(
			today = if (deletedAfterEdits.isEmpty()) backedSource else decodeLegacySource(raw, emptySet(), finalPool, reader, rasterCache).first,
			frozen = (raw["generationSource"] as? JsonObject)
				?.let { decodeLegacySource(it, deletedIds - deletedAfterEdits, finalPool, reader, rasterCache).first },
			added = LegacyCreatedObjects.addedLayers(rawJournal),
		)
		val panel = LegacyPanelEdits(effectiveRigBase, rawRig, rawJournal)
		// Without a stack the document makes its copies over the bangs each time it opens.
		val preserveNullModifierStack = path == ProjectMigrationPath.IMPORT_PURE_IR ||
			(!keepLiveModifierStack && (hasLegacyGenerators || hasStandaloneSkeleton || hasStandaloneGeneratorOverrides))
		val evaluation = ProgressListener { _, frac ->
			checkCancelled()
			progress(frac.toFloat().coerceIn(0f, 1f) * 0.6f)
		}
		/** Takes what [finish] makes of [model], and closes the builds of both, also when [finish] fails. */
		fun useModel(model: RigPreviewModel, finish: (RigPreviewModel) -> RigPreviewModel = { it }) {
			try {
				val shown = finish(model)
				try {
					shown.rig.modifierRasterAssets.forEach { modifierTileArt.putIfAbsent(it.tile, it) }
					evaluatedRig = shown.rig
					evaluatedAtlas = shown.atlas
					evaluatedPhysics = PhysicsCatalog.active(shown)
				} finally {
					if (shown.modifierBuildOwner !== model.modifierBuildOwner) shown.modifierBuildOwner.closeQuietly()
				}
			} finally {
				model.modifierBuildOwner.closeQuietly()
			}
		}
		var cachedAnalysis: PipelineAnalysis? = null
		fun resolveAnalysis(cfg: PipelineConfig): PipelineAnalysis? {
			if (backedSource.layers.isEmpty()) return null
			return cachedAnalysis ?: PSD2LivePipeline().analyzeSource(backedSource, cfg).also { cachedAnalysis = it }
		}

		/** [authored] as the release that wrote it showed it: [overlay]'s generators first, then what goes over them. */
		fun finished(authored: AuthoredRig, overlay: RigEditOverlay, config: PipelineConfig): BuiltRig {
			val kept = finished(authored, overlay, panel, config, deletedIds)
			val copies = SeeThroughLayers.Settings.of(config)
			if (effectiveRigBase.modifierStack != null || preserveNullModifierStack || !copies.enabled) return kept
			val renamed = RigIdConversion.renames(rawJournal)
			val covered = kept.seeThrough?.map { candidate ->
				candidate.copy(original = renamed.current("mesh", candidate.original), bangs = candidate.bangs.map { renamed.current("mesh", it) })
			} ?: resolveAnalysis(config)?.let { analysis ->
				val heads = analysis.layers.filter { RigBuilder.inferredGroup(it, analysis.anchors) == LayerGroup.HEAD }.associateBy { it.source.id.raw }
				SeeThroughLayers.candidates(kept.puppet, config.alphaThreshold, analysis.source.groups) { heads[kept.layerIdByDrawableId[it.raw]] }
			}
			return kept.copy(seeThrough = covered).withSeeThrough(copies)
		}

		// For LOSSLESS_SOLIDIFY / IMPORT_PURE_IR / READ_ONLY_INSPECT:
		// 1. Honor the last RigCheckpoint in authoringJournal (replaying post-checkpoint edits).
		// 2. Otherwise honor the archive's stored MaterializedRig cache (`rig/revisions/<headRev>.json`)
		//    so even missing third-party or older builtin plugin versions solidify bit-identically.
		// Remember v4.1.4 stored pre-generator `AuthoredRig` in both checkpoints and `rig/revisions/<rev>.json`:
		// finish it with standalone skeleton + generators/overrides + visibility/drawOrder, and evaluate active physics.
		// For RECOMPUTE_MODERN, rebuild fresh from source using the modern pipeline & current builtin plugins.
		if (path != ProjectMigrationPath.RECOMPUTE_MODERN) {
			var decodedAuthored = if (cpIdx >= 0) {
				val cp = rawJournal[cpIdx]
				val authoredIdx = cp["authored"]?.jsonObject
					?: throw IllegalStateException("Legacy rig_checkpoint at journal #$cpIdx is missing 'authored' index")
				val decoded = decodeLegacyCheckpoint(authoredIdx, reader)
					?: throw IllegalStateException("Failed to decode legacy rig_checkpoint at journal #$cpIdx")
				decoded.authored.rig.modifierRasterAssets.forEach { modifierTileArt.putIfAbsent(it.tile, it) }
				LegacyJournalReplay.replay(decoded.authored, rawJournal, cpIdx + 1, panel, checkCancelled = checkCancelled)
			} else {
				reader.readHeadMaterializedRigIndex()?.let { matIndex ->
					decodeLegacyCheckpoint(matIndex, reader)?.let { decoded ->
						decoded.authored.rig.modifierRasterAssets.forEach { modifierTileArt.putIfAbsent(it.tile, it) }
						decoded.authored
					}
				}
			}
			if (decodedAuthored != null) {
				val baseCfg = baseDoc.config()
				val finishOverlay = effectiveRigBase.copy(
					modifierStack = if (hasLegacyGenerators) null else effectiveRigBase.modifierStack,
				)
				if (finishOverlay.modifierStack == null && finishOverlay.skeleton?.enabled == true) {
					val spec = finishOverlay.skeleton
					val bodyFrame = resolveAnalysis(baseCfg)?.anchors?.character
					if (bodyFrame != null) {
						val alreadyBaked = decodedAuthored.rig.puppet.deformers.any { it.id == SkeletonRig.torsoWarpId } ||
							SkeletonRig.limbBones(spec).any { b -> decodedAuthored.rig.puppet.deformers.any { it.id.raw == b.deformerId } }
						val nextRig = if (alreadyBaked) {
							decodedAuthored.rig.copy(skeletonInput = SkeletonBindingInput(spec, bodyFrame))
						} else {
							decodedAuthored.rig.copy(
								puppet = SkeletonRig.generate(decodedAuthored.rig.puppet, spec, bodyFrame),
								skeletonInput = SkeletonBindingInput(spec, bodyFrame),
							)
						}
						decodedAuthored = decodedAuthored.copy(rig = nextRig)
					}
				}
				val finishedRig = finished(decodedAuthored, if (finishOverlay.modifierStack == null) finishOverlay else RigEditOverlay.Empty, baseCfg)
				if (cpIdx >= 0 && finishOverlay.modifierStack != null && hasActiveUpgradedModifiers && path != ProjectMigrationPath.IMPORT_PURE_IR) {
					// The checkpoint is the rig as its author edited it, before the modifiers.
					val config = beforeEdits(baseCfg, rawJournal, cpIdx).copy(
						rigEdits = effectiveRigBase.copy(modifierStack = upgradedModifierStack),
						layerVisibility = layersShownWithMeshes(baseCfg.layerVisibility, finishedRig),
					)
					useModel(underModifiers(PSD2LivePipeline(), finishedRig, generationSource.without(deletedIds), config, evaluation))
				} else {
					evaluatedRig = finishedRig
					val availableParams = finishedRig.puppet.parameters.mapTo(linkedSetOf()) { it.id.raw }
					val physicsConfig = baseCfg.copy(rigEdits = finishOverlay)
					evaluatedPhysics = if (finishOverlay.modifierStack == null) {
						PhysicsCatalog.active(resolveAnalysis(physicsConfig), physicsConfig, availableParams, finishedRig.puppet)
					} else {
						PhysicsCatalog.ordered(finishOverlay.physicsEdits, finishOverlay.physicsOrder) { it.id }
							.filter { it.id !in finishOverlay.disabledPhysicsIds && PhysicsCatalog.issueOf(it, availableParams)?.blocking != true }
					}
				}
			}
		}

		if (evaluatedRig == null && layout.generation.generated && backedSource.layers.isNotEmpty()) {
			val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
			val recomputes = path == ProjectMigrationPath.RECOMPUTE_MODERN
			val plainStack = RigModifierStack().toJson()
			val evalRigEdits = when {
				path == ProjectMigrationPath.IMPORT_PURE_IR ->
					// Without any stack the generator would build deformers the project does not have.
					effectiveRigBase.copy(modifierStack = plainStack.takeUnless { effectiveRigBase.modifierStack == null || hasLegacyGenerators })
				hasLegacyGenerators && recomputes && upgradedModifierStack != null ->
					effectiveRigBase.copy(
						modifierStack = upgradedModifierStack,
						swingEdits = emptyList(),
						simEdits = emptyList(),
						interiorEffects = emptyList(),
					)
				hasLegacyGenerators -> effectiveRigBase.copy(modifierStack = null)
				else -> effectiveRigBase.copy(modifierStack = upgradedModifierStack)
			}
			val generatedIds = remainingIds + deletedAfterEdits
			val evalConfig = baseDoc.config().copy(
				rigEdits = evalRigEdits,
				layerOverrides = decodeLayerOverrides(raw["layerOverrides"] as? JsonObject, generatedIds),
				parentOverrides = (raw["parentOverrides"] as? JsonObject).orEmpty().filterKeys { it in generatedIds }.mapValues { it.value.jsonPrimitive.contentOrNull },
				meshOverrides = decodeMeshOverrides(raw["meshOverrides"] as? JsonObject, generatedIds),
			)
			val hasEdits = hasLegacyPuppetEdits(rawRig) || rawJournal.any(LegacyJournalReplay::changesRig)
			val generatedMeshes = LegacyGeneratedMeshes.of(rawRig, rawJournal)
			// Without stored meshes an edit may have been made on a mesh that the generator no longer makes.
			val drifted = LegacyDriftedEdits().takeIf { !generatedMeshes.keepsMeshes && cpIdx < 0 }
			fun edited(rig: BuiltRig): AuthoredRig {
				val listed = AuthoredRig(rig.copy(puppet = applyLegacyRigEdits(rig.puppet, rawRig, panel, drifted)))
				return LegacyJournalReplay.replay(listed, rawJournal, panel = panel, drifted = drifted, checkCancelled = checkCancelled)
					.also { drifted?.skipped?.forEach(skipped) }
			}
			val changed = hasEdits || !generatedMeshes.isEmpty || deletedAfterEdits.isNotEmpty()
			val earlier = if (recomputes) evalConfig else beforeEdits(evalConfig, rawJournal)
			when {
				recomputes || !changed -> useModel(pipeline.buildPreview(generationSource, earlier, evaluation))
				evalRigEdits.modifierStack == null -> useModel(pipeline.buildPreview(generationSource, earlier, evaluation)) { preview ->
					preview.copy(rig = finished(edited(preview.baseRig), evalRigEdits, evalConfig))
				}
				// The modifiers shape the rig its author edited, so the edits go first, onto the plain meshes.
				else -> useModel(pipeline.buildPreview(generationSource, earlier.copy(rigEdits = evalRigEdits.copy(modifierStack = plainStack)), evaluation)) { plain ->
					val authored = finished(edited(generatedMeshes.applyTo(plain.rig, plain.analysis)), RigEditOverlay.Empty, evalConfig)
					val instances = evalRigEdits.modifierStack["instances"] as? JsonArray
					if (instances.isNullOrEmpty()) plain.copy(rig = authored) else underModifiers(
						pipeline, authored, generationSource.without(deletedIds),
						earlier.copy(layerVisibility = layersShownWithMeshes(evalConfig.layerVisibility, authored)), evaluation,
					)
				}
			}
		}

		val tileNameById = evaluatedRig?.puppet?.atlas?.tiles?.associate { it.id.raw to it.name }.orEmpty()
		val (poolWithModifiers, tileToAssetId) = if (keepLiveModifierStack) {
			finalPool to emptyMap()
		} else {
			RigModifierRasterAssets.ingestIntoAssetPool(
				assets = finalPool,
				tileArt = modifierTileArt.values.toList(),
				nameByTileId = tileNameById,
			)
		}
		finalPool = poolWithModifiers
		var finalSource = backedSource.withAssets(finalPool)

		// On Path B (RECOMPUTE_MODERN) with an active modifier stack, keep SceneState.Empty (except preserved
		// reference overlays) so RigModifierPipeline builds cleanly from (AssetPool, source) + modifierStack
		// instead of feeding post-rigged deformers back into `rig.scaffold`.
		val finalScene = if (keepLiveModifierStack) {
			if (mergedReferences.isEmpty()) io.github.psd2live.document.scene.SceneState.Empty
			else io.github.psd2live.document.scene.SceneState(references = mergedReferences)
		} else if (evaluatedRig != null) {
			val scene = SceneStateMapper.fromRig(
				rig = evaluatedRig,
				source = finalSource,
				assets = finalPool,
				atlas = evaluatedAtlas ?: PackedAtlas(emptyList(), emptyMap()),
			)
			val artwork = LegacyArtwork.withRoom(
				LegacyArtwork.Artwork(finalPool, finalSource, LegacyArtwork.onPictures(scene, evaluatedRig, finalSource)),
				packConfig.safetyMarginPx,
			)
			finalPool = artwork.assets
			finalSource = artwork.source
			val baseScene = artwork.scene
			val tileIdByDrawable = evaluatedRig.puppet.drawables
				.mapNotNull { d -> d.atlasTileId?.raw?.let { tid -> d.id.raw to tid } }
				.toMap()
			val sourceLayerIds = finalSource.layers.mapTo(HashSet()) { it.id.raw }
			val remappedMeshes = baseScene.meshes.map { mesh ->
				val modAssetId = tileIdByDrawable[mesh.id]?.let(tileToAssetId::get)
				if (modAssetId != null && (finalPool.asset(mesh.assetId) == null ||
					finalPool.asset(modAssetId)?.origin == AssetOrigin.MODIFIER_DERIVED)) {
					val modAsset = finalPool.asset(modAssetId)
					val oldAsset = finalPool.asset(mesh.assetId)
					val remappedUvs = when {
						mesh.layerId !in sourceLayerIds && evaluatedAtlas == null -> projectPositionsToAssetBox(
							restPositions = mesh.restPositions,
							bounds = evaluatedRig.sourceBoundsByDrawableId[mesh.id],
							asset = modAsset,
						)
						oldAsset != null && modAsset != null &&
							(oldAsset.width != modAsset.width || oldAsset.height != modAsset.height) &&
							oldAsset.width > 0 && oldAsset.height > 0 -> {
							val sx = modAsset.width.toFloat() / oldAsset.width.toFloat()
							val sy = modAsset.height.toFloat() / oldAsset.height.toFloat()
							FloatArray(mesh.assetUvs.size) { idx ->
								if (idx % 2 == 0) mesh.assetUvs[idx] * sx else mesh.assetUvs[idx] * sy
							}
						}
						else -> mesh.assetUvs
					}
					mesh.copy(assetId = modAssetId, assetUvs = remappedUvs)
				} else mesh
			}
			baseScene.copy(
				meshes = remappedMeshes,
				references = mergedReferences,
				physics = evaluatedPhysics,
				motions = effectiveRigBase.motionClips,
				hitAreas = effectiveRigBase.hitAreas,
			)
		} else {
			val decoded = SceneStateCodec.decode(
				value = raw[SceneStateCodec.SCENE] as? JsonObject,
				decodeMotion = { MotionData.fromJson(it.jsonObject) },
				decodePhysics = { RigPhysicsEdit.fromJson(it.jsonObject) },
			)
			if (mergedReferences == decoded.references) decoded else decoded.copy(references = mergedReferences)
		}

		val overrides = convertLegacyOverrides(raw["textureOverrides"] as? JsonObject, finalScene)
		val targetMode = if (hadArrangement && path != ProjectMigrationPath.RECOMPUTE_MODERN) AtlasMode.MANUAL else AtlasMode.AUTO
		val (solvedPlan, _) = if (finalScene.meshes.isNotEmpty()) {
			AtlasEngine.solve(finalPool, finalScene.meshes, packConfig, AtlasMode.AUTO, overrides, checkCancelled = checkCancelled)
		} else AtlasLayoutPlan.Empty to emptyList()
		val finalAtlas = if (keepLiveModifierStack) {
			AtlasState(mode = AtlasMode.AUTO, config = packConfig)
		} else {
			AtlasState(
				mode = targetMode,
				config = packConfig,
				overrides = overrides,
				plan = solvedPlan.copy(mode = targetMode),
			)
		}
		val baseCleanOverlay = cleanRigOverlay(
			source = effectiveRigBase.copy(modifierStack = upgradedModifierStack),
			physics = evaluatedPhysics,
			meshOnly = baseDoc.config().meshOnly,
			stripModifierStack = preserveNullModifierStack,
			solidifyStackToEmpty = !keepLiveModifierStack && !preserveNullModifierStack,
			stripLegacyGenerators = hasLegacyGenerators && keepLiveModifierStack,
		)
		val shownLayers = evaluatedRig?.let { layersShownWithMeshes(layerVisibility, it) } ?: layerVisibility
		val preSolidified = baseDoc.copy(
			source = (layerVisibility.keys - shownLayers.keys).fold(finalSource) { source, layer -> source.updateRecord(layer) { it.copy(visible = true) } },
			layerVisibility = shownLayers,
			assets = finalPool,
			scene = finalScene,
			atlas = finalAtlas,
			rigEdits = baseCleanOverlay,
		)
		val finalDoc = if (baseCleanOverlay.landmarks == null && !keepLiveModifierStack && finalAtlas.mode != AtlasMode.EXTERNAL && evaluatedRig != null) {
			val tempPreview = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreviewFromScene(
				assets = finalPool,
				scene = finalScene,
				atlas = finalAtlas,
				rigEdits = baseCleanOverlay,
				config = preSolidified.config(),
				source = finalSource,
			).first
			val solidifiedLandmarks = runCatching {
				val compiledIr = io.github.psd2live.core.RigIrCompiler.compile(tempPreview, allowMissingPlugins = true)
				compiledIr.authoring.landmarks ?: io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.capture(
					analysis = tempPreview.analysis,
					config = preSolidified.config(),
					layersByMesh = tempPreview.rig.layerIdByDrawableId,
					rig = compiledIr,
				)
			}.getOrNull()
			if (solidifiedLandmarks != null) preSolidified.copy(rigEdits = baseCleanOverlay.copy(landmarks = solidifiedLandmarks))
			else preSolidified
		} else preSolidified
		progress(1f)
		return finalDoc
	}

	private fun convertLegacyCmo3Snapshot(
		raw: JsonObject,
		rawRig: JsonObject,
		rawJournal: List<JsonObject>,
		rawCmo3: String,
		cpIdx: Int,
		hadArrangement: Boolean,
		rawSettings: JsonObject,
		cleanSettings: JsonObject,
		cleanRigBase: RigEditOverlay,
		layout: io.github.psd2live.project.WorkspaceLayout,
		preservedReferences: List<SceneReferenceNode>,
		path: ProjectMigrationPath,
		reader: LegacyArchiveReader,
		checkCancelled: () -> Unit,
		progress: (Float) -> Unit,
	): WorkspaceDocument {
		val baseConfig = WorkspaceSettingsCodec.decode(cleanSettings, PipelineConfig())
		val lazyImport = Cmo3ModelImport.toLazyCmo3Scene(rawCmo3, config = baseConfig)
		val rasterCache = HashMap<String, ByteArray>()
		val extraAssets = AssetPoolCodec.decode(
			value = raw[AssetPoolCodec.ASSETS] as? JsonObject,
			rasterOf = { hash, w, h -> rasterCache.getOrPut(hash) { reader.loadRaster(hash, w, h) } },
			pngOf = { hash -> reader.loadPng(hash) },
			pngDecoder = { pngBytes ->
				val img = PngCodec.read(pngBytes)
				LayerRaster(img.width, img.height, img.rgba)
			},
		)
		var mergedPool = lazyImport.assets
		for (folder in extraAssets.folders) mergedPool = mergedPool.putFolder(folder)
		for (asset in extraAssets.assets) {
			if (mergedPool.asset(asset.id) == null) mergedPool = mergedPool.putAsset(asset)
		}

		var extPlan = requireNotNull(lazyImport.atlas.plan) { "Lazy CMO3 import missing external atlas plan" }
		var mergedPhysics = if (cleanRigBase.physicsEdits.isNotEmpty()) cleanRigBase.physicsEdits else lazyImport.physics
		val hasLegacyRigEdits = hasLegacyPuppetEdits(rawRig)
		val upgradedModifierStack = upgradeBuiltinPluginReferences(cleanRigBase.modifierStack)
		val hasActiveUpgradedModifiers = (upgradedModifierStack?.get("instances") as? JsonArray)?.isNotEmpty() == true

		val rawLayerVisibility = (raw["layerVisibility"] as? JsonObject).orEmpty()
			.mapNotNull { (k, v) -> v.jsonPrimitive.booleanOrNull?.let { k to it } }
			.toMap()
		val importedLayerIds = (rawRig["importedLayerIds"] as? JsonObject).orEmpty()
			.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }
			.toMap()
		val rawSourceVisible = (raw["layers"] as? JsonArray).orEmpty().mapNotNull { el ->
			val obj = el as? JsonObject ?: return@mapNotNull null
			val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
			obj["visible"]?.jsonPrimitive?.booleanOrNull?.let { id to it }
		}.toMap()

		fun layerVisible(layer: String): Boolean? = rawLayerVisibility[layer] ?: rawSourceVisible[layer]
		val deletedIds = (raw["deletedLayerIds"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
		// The project keeps the pictures of the import beside today's once one of them changed.
		fun pictures(source: JsonObject) = (source["layers"] as? JsonArray).orEmpty().map { it.jsonObject }.associate { layer ->
			layer.getValue("id").jsonPrimitive.content to
				listOf("left", "top", "width", "height", "rect", "rasterWidth", "rasterHeight", "rgbaBlob", "assetId").map(layer::get)
		}
		val changedPictures = (raw["generationSource"] as? JsonObject)?.let(::pictures)
			?.let { original -> pictures(raw).filter { (layer, picture) -> original[layer] != picture }.keys }.orEmpty()

		val decodedMaterializedRig = if (path != ProjectMigrationPath.RECOMPUTE_MODERN && cpIdx < 0) {
			reader.readHeadMaterializedRigIndex()?.let { matIndex -> decodeLegacyCheckpoint(matIndex, reader) }
		} else null
		val shouldEvaluateCmo3ModifierStack = path != ProjectMigrationPath.RECOMPUTE_MODERN &&
			path != ProjectMigrationPath.IMPORT_PURE_IR &&
			decodedMaterializedRig == null &&
			hasActiveUpgradedModifiers

		var cmo3LayerByMesh: Map<String, String> = importedLayerIds
		val finalScene = if (path != ProjectMigrationPath.RECOMPUTE_MODERN &&
			(cpIdx >= 0 || decodedMaterializedRig != null || shouldEvaluateCmo3ModifierStack || rawJournal.isNotEmpty() || hasLegacyRigEdits ||
				baseConfig.drawOrderOverrides.isNotEmpty() || deletedIds.isNotEmpty() || changedPictures.isNotEmpty() ||
				cleanRigBase.swingEdits.isNotEmpty() || cleanRigBase.simEdits.isNotEmpty())
		) {
			val modifierTileArt = LinkedHashMap<String, TileArt>()
			fun imported(): BuiltRig {
				val puppet = SceneStateMapper.toPuppetModel(lazyImport.scene, extPlan, baseConfig.runtimeTarget)
				// A mesh is its own layer unless the project says otherwise.
				val layers = puppet.drawables.associate { it.id.raw to (importedLayerIds[it.id.raw] ?: it.id.raw) }
				return BuiltRig(
					puppet = puppet.copy(drawables = puppet.drawables.map { it.copy(isVisible = layerVisible(layers.getValue(it.id.raw)) ?: it.isVisible) }),
					pageByDrawableId = puppet.drawables.associate { it.id.raw to (extPlan.placementForMesh(it.id.raw)?.page ?: 0) },
					sourceBoundsByDrawableId = emptyMap(),
					layerIdByDrawableId = layers,
					faceCenterX = 0f,
					faceCenterY = 0f,
					faceRadiusX = 0f,
					faceRadiusY = 0f,
					warnings = emptyList(),
				)
			}
			fun stored(decoded: MaterializedRigCodec.Decoded): AuthoredRig {
				decoded.authored.rig.modifierRasterAssets.forEach { modifierTileArt.putIfAbsent(it.tile, it) }
				val base = imported()
				val rig = decoded.authored.rig
				return decoded.authored.copy(rig = rig.copy(
					pageByDrawableId = rig.pageByDrawableId.ifEmpty { base.pageByDrawableId },
					layerIdByDrawableId = rig.layerIdByDrawableId.ifEmpty { base.layerIdByDrawableId }
						.mapValues { (mesh, layer) -> if (layer == mesh) importedLayerIds[mesh] ?: layer else layer },
				))
			}
			val panel = LegacyPanelEdits(cleanRigBase, rawRig, rawJournal)
			/** The model as its author edited it: from the last checkpoint, else from the import. */
			fun edited(): AuthoredRig {
				val start = if (cpIdx >= 0) {
					val authoredIdx = rawJournal[cpIdx]["authored"]?.jsonObject
						?: throw IllegalStateException("Legacy CMO3 rig_checkpoint at journal #$cpIdx is missing 'authored' index")
					stored(decodeLegacyCheckpoint(authoredIdx, reader)
						?: throw IllegalStateException("Failed to decode legacy CMO3 rig_checkpoint at journal #$cpIdx"))
				} else {
					val base = imported()
					AuthoredRig(base.copy(puppet = applyLegacyRigEdits(base.puppet, rawRig, panel)))
				}
				return LegacyJournalReplay.replay(start, rawJournal, cpIdx + 1, panel, checkCancelled = checkCancelled)
			}
			val finishedRig = finished(
				authored = decodedMaterializedRig?.let(::stored) ?: edited(),
				overlay = if (cleanRigBase.modifierStack == null) cleanRigBase else RigEditOverlay.Empty,
				panel = panel,
				config = baseConfig.copy(layerVisibility = rawLayerVisibility),
				deleted = deletedIds,
			)
			val onPages = LegacyArtwork.withChangedPictures(
				rig = finishedRig,
				imported = SceneStateMapper.toPuppetModel(lazyImport.scene, extPlan, baseConfig.runtimeTarget),
				pages = extPlan.pages.size,
				changed = changedPictures,
			) { wanted -> decodeLegacySource(raw, pictures(raw).keys - wanted, extraAssets, reader, rasterCache).first }
			for (picture in onPages.pictures) {
				val asset = ImageAsset(
					id = AssetId("cmo3_picture_${picture.layer.id.raw}"),
					name = picture.layer.name,
					folderId = lazyImport.assets.folders.firstOrNull()?.id,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.PAINTED,
					pixels = DirectRasterPixelData(picture.raster),
				)
				mergedPool = mergedPool.putAsset(asset)
				extPlan = withPage(extPlan, asset)
			}
			val pageAssetIds = extPlan.placements.values.sortedBy { it.page }.map { it.assetId }
			val pageDimensions = extPlan.pages.map { it.width to it.height }
			var pageIndexByDrawable = onPages.rig.pageByDrawableId
			val puppet: PuppetModel = when {
				shouldEvaluateCmo3ModifierStack -> {
					val rawBaseCmo3Scene = SceneStateMapper.fromExternalPuppet(
						puppet = onPages.rig.puppet,
						pageAssetIds = pageAssetIds,
						pageIndexByDrawableId = pageIndexByDrawable,
						pageDimensions = pageDimensions,
						physics = mergedPhysics,
						layers = lazyImport.source.records,
					)
					val cmo3PartIds = rawBaseCmo3Scene.parts.mapTo(HashSet()) { it.id }
					val baseCmo3Scene = rawBaseCmo3Scene.copy(
						rootPartId = rawBaseCmo3Scene.rootPartId?.takeIf { it in cmo3PartIds },
						deformers = rawBaseCmo3Scene.deformers.map { d ->
							when (d) {
								is io.github.psd2live.document.scene.WarpDeformerNode ->
									if (d.partId != null && d.partId !in cmo3PartIds) d.copy(partId = null) else d
								is io.github.psd2live.document.scene.RotationDeformerNode ->
									if (d.partId != null && d.partId !in cmo3PartIds) d.copy(partId = null) else d
							}
						},
					)
					val evalAtlas = lazyImport.atlas.copy(plan = placed(extPlan, rawBaseCmo3Scene))
					val evalConfig = baseConfig.copy(
						rigEdits = cleanRigBase.copy(
							modifierStack = upgradedModifierStack,
							swingEdits = emptyList(),
							simEdits = emptyList(),
							interiorEffects = emptyList(),
						),
						layerVisibility = emptyMap(),
						atlas = evalAtlas,
					)
					val evalPipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
					val evaluated = evalPipeline.buildPreview(
						source = lazyImport.source.withAssets(mergedPool),
						config = evalConfig,
						progress = ProgressListener { _, frac ->
							checkCancelled()
							progress(frac.toFloat().coerceIn(0f, 1f) * 0.6f)
						},
						scene = baseCmo3Scene,
						assets = mergedPool,
						atlasState = evalAtlas,
					)
					try {
						evaluated.rig.modifierRasterAssets.forEach { modifierTileArt.putIfAbsent(it.tile, it) }
						if (evaluated.rig.pageByDrawableId.isNotEmpty()) {
							pageIndexByDrawable = evaluated.rig.pageByDrawableId
						}
						val activePhysics = PhysicsCatalog.active(evaluated)
						if (activePhysics.isNotEmpty()) mergedPhysics = activePhysics
						evaluated.rig.puppet
					} finally {
						evaluated.modifierBuildOwner.closeQuietly()
					}
				}
				else -> onPages.rig.puppet
			}
			val tileNameById = puppet.atlas.tiles.associate { it.id.raw to it.name }
			val (poolWithModifiers, tileToAssetId) = RigModifierRasterAssets.ingestIntoAssetPool(
				assets = mergedPool,
				tileArt = modifierTileArt.values.toList(),
				nameByTileId = tileNameById,
			)
			mergedPool = poolWithModifiers
			val mapped = SceneStateMapper.fromExternalPuppet(
				puppet = puppet,
				pageAssetIds = pageAssetIds,
				pageIndexByDrawableId = pageIndexByDrawable,
				pageDimensions = pageDimensions,
				physics = mergedPhysics,
				layers = lazyImport.source.records,
			)
			val tileIdByDrawable = puppet.drawables
				.mapNotNull { d -> d.atlasTileId?.raw?.let { tid -> d.id.raw to tid } }
				.toMap()
			val remappedMeshes = mapped.meshes.map { mesh ->
				val modAssetId = tileIdByDrawable[mesh.id]?.let(tileToAssetId::get)
				if (modAssetId != null) mesh.copy(assetId = modAssetId) else mesh
			}
			cmo3LayerByMesh = onPages.rig.layerIdByDrawableId
			mapped.copy(
				// A stored rig shows its meshes whatever became of their layers since; the canvas did not show those that are off.
				meshes = remappedMeshes.map { mesh -> if (cmo3LayerByMesh[mesh.id]?.let(::layerVisible) == false) mesh.copy(visible = false) else mesh },
				references = preservedReferences,
				physics = mergedPhysics,
				motions = cleanRigBase.motionClips,
				hitAreas = cleanRigBase.hitAreas,
			)
		} else {
			lazyImport.scene.copy(
				meshes = lazyImport.scene.meshes.map { it.copy(visible = layerVisible(importedLayerIds[it.id] ?: it.id) ?: it.visible) },
				references = preservedReferences,
				physics = mergedPhysics,
				motions = cleanRigBase.motionClips,
				hitAreas = cleanRigBase.hitAreas,
			)
		}

		val overrides = convertLegacyOverrides(raw["textureOverrides"] as? JsonObject, finalScene)
		val finalAtlas = if (hadArrangement && path != ProjectMigrationPath.RECOMPUTE_MODERN) {
			val packConfig = decodeLegacyPackConfig(rawSettings)
			val (solvedPlan, _) = if (finalScene.meshes.isNotEmpty()) {
				AtlasEngine.solve(mergedPool, finalScene.meshes, packConfig, AtlasMode.AUTO, overrides, checkCancelled = checkCancelled)
			} else AtlasLayoutPlan.Empty to emptyList()
			AtlasState(AtlasMode.MANUAL, packConfig, overrides, solvedPlan.copy(mode = AtlasMode.MANUAL))
		} else {
			lazyImport.atlas.copy(
				overrides = overrides,
				plan = placed(extPlan, finalScene),
			)
		}
		val finalSource = lazyImport.source.withAssets(mergedPool)
		val validVisibilityIds = finalSource.records.mapTo(HashSet()) { it.id.raw } +
			finalScene.meshes.map { it.id } +
			finalScene.meshes.mapNotNull { it.layerId }
		// A document shows a mesh whose layer is on, so a layer that is on does not speak for a mesh hidden by itself.
		val hiddenMeshes = finalScene.meshes.filterNot { it.visible }.mapTo(HashSet()) { it.id }
		val preservedLayerVisibility = buildMap {
			for ((k, v) in rawLayerVisibility) {
				if (k in validVisibilityIds) put(k, v)
			}
			for (mesh in finalScene.meshes) {
				cmo3LayerByMesh[mesh.id]?.let(rawLayerVisibility::get)?.let { put(mesh.id, it) }
			}
		}.filterNot { (id, shown) -> shown && id in hiddenMeshes }
		val preserveNullCmo3Stack = path == ProjectMigrationPath.IMPORT_PURE_IR ||
			(path != ProjectMigrationPath.RECOMPUTE_MODERN && cleanRigBase.modifierStack == null)
		val cleanOverlay = cleanRigOverlay(
			source = cleanRigBase.copy(modifierStack = upgradedModifierStack),
			physics = mergedPhysics,
			meshOnly = baseConfig.meshOnly,
			stripModifierStack = preserveNullCmo3Stack,
			solidifyStackToEmpty = path != ProjectMigrationPath.RECOMPUTE_MODERN && !preserveNullCmo3Stack,
		)
		progress(1f)
		return WorkspaceDocument(
			source = finalSource,
			layerVisibility = preservedLayerVisibility,
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = cleanOverlay,
			settings = cleanSettings,
			meshOverrides = emptyMap(),
			layout = layout.retaining(finalSource.records.mapTo(HashSet()) { it.id.raw }),
			assets = mergedPool,
			scene = finalScene,
			atlas = finalAtlas,
		)
	}

	/**
	 * [config] with the settings the rig was generated with before [journal] changed its meshes. The records of the
	 * journal hold the changed meshes, and build on those the earlier settings make. Its [checkpoint] holds a whole rig,
	 * which the other generation settings before it no longer matter to.
	 */
	private fun beforeEdits(config: PipelineConfig, journal: List<JsonObject>, checkpoint: Int = -1): PipelineConfig {
		fun record(op: String, from: Int = 0) = journal.drop(from).firstOrNull { it["op"]?.jsonPrimitive?.contentOrNull == op }
		var earlier = config
		record("rig_generation_baseline", checkpoint + 1)?.let { rig ->
			earlier = WorkspaceSettingsCodec.decode(rig.getValue("settings").jsonObject, earlier).copy(
				layerOverrides = decodeLayerOverrides(rig["classifications"] as? JsonObject),
				parentOverrides = (rig["parents"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.contentOrNull },
			)
		}
		record("mesh_generation_baseline")?.getValue("settings")?.jsonObject?.let { mesh ->
			// Settings from before the choice of units are in pixels.
			val units = if ("meshUnits" in mesh) earlier else earlier.copy(meshUnits = MeshUnits.PIXELS)
			earlier = WorkspaceSettingsCodec.decode(mesh, units).copy(meshOverrides = decodeMeshOverrides(mesh["meshOverrides"] as? JsonObject))
		}
		return earlier
	}

	/**
	 * [visibility] without the layers that are on while a mesh of theirs was hidden by itself. A document shows all the
	 * meshes of a layer that is on, so such a layer leaves it to its meshes.
	 */
	private fun layersShownWithMeshes(visibility: Map<String, Boolean>, rig: BuiltRig): Map<String, Boolean> {
		val hidden = rig.puppet.drawables.filterNot { it.isVisible }.mapNotNullTo(HashSet()) { rig.layerIdByDrawableId[it.id.raw] }
		return visibility.filterNot { (layer, shown) -> shown && layer in hidden }
	}

	/**
	 * [authored] with what old releases put on top of its author's edits, in their order: what the generators of [overlay]
	 * make, the edits of that, the layers that are off or deleted, and the draw orders set on layers.
	 */
	private fun finished(authored: AuthoredRig, overlay: RigEditOverlay, panel: LegacyPanelEdits, config: PipelineConfig, deleted: Set<String>): BuiltRig {
		val generated = authored.finished(overlay, config.layerVisibility)
		return withoutLayers(generated.copy(puppet = panel.applyTo(generated.puppet)), deleted).withDrawOrderOverrides(config.drawOrderOverrides)
	}

	/** [plan] with a page after its others that [asset] fills. */
	private fun withPage(plan: AtlasLayoutPlan, asset: ImageAsset): AtlasLayoutPlan {
		val page = plan.pages.size
		val id = "cmo3_external_page_$page"
		return plan.copy(
			pages = plan.pages + AtlasPageSpec(page, asset.width, asset.height),
			placements = plan.placements + (id to AtlasIslandPlacement(
				islandId = id, assetId = asset.id, meshIds = emptyList(), page = page,
				x = 0, y = 0, width = asset.width, height = asset.height,
				sourceX = 0, sourceY = 0, sourceWidth = asset.width, sourceHeight = asset.height,
				scaleX = 1f, scaleY = 1f, safetyMarginPx = 0,
			)),
		)
	}

	/** [plan], whose every asset fills a page, with the meshes of [scene] on the pages of their assets. */
	private fun placed(plan: AtlasLayoutPlan, scene: io.github.psd2live.document.scene.SceneState): AtlasLayoutPlan {
		val meshes = scene.meshes.groupBy({ it.assetId }, { it.id })
		return plan.copy(placements = plan.placements.mapValues { (_, page) -> page.copy(meshIds = meshes[page.assetId].orEmpty()) })
	}

	/** [rig] without the meshes of [layers]. */
	private fun withoutLayers(rig: BuiltRig, layers: Set<String>): BuiltRig {
		val meshes = rig.layerIdByDrawableId.filterValues { it in layers }.keys
		if (meshes.isEmpty()) return rig
		return rig.copy(
			puppet = LegacyJournalReplay.deleteMeshes(rig.puppet, meshes.mapTo(HashSet(), ::DrawableId)),
			layerIdByDrawableId = rig.layerIdByDrawableId - meshes,
			pageByDrawableId = rig.pageByDrawableId - meshes,
			sourceBoundsByDrawableId = rig.sourceBoundsByDrawableId - meshes,
		)
	}

	private fun SourceArt.without(deleted: Set<String>): SourceArt = if (layers.none { it.id.raw in deleted }) this
	else WorkspaceSourceArt(widthPx, heightPx, layers.filterNot { it.id.raw in deleted }, groups)

	/** The preview of [authored], a rig without modifiers made from the artwork [source], with the modifier stack of [config] run over it. */
	private fun underModifiers(
		pipeline: PSD2LivePipeline,
		authored: BuiltRig,
		source: SourceArt,
		config: PipelineConfig,
		progress: ProgressListener,
	): RigPreviewModel {
		pipeline.deferRuntimeBundles = true
		val (assets, backed) = AssetPoolBuilder.ingest(source)
		val scene = SceneStateMapper.fromRig(authored, backed, assets, PackedAtlas(emptyList(), emptyMap()))
		return pipeline.buildPreview(
			source = backed,
			config = config,
			progress = progress,
			scene = LegacyArtwork.onPictures(scene, authored, backed),
			assets = assets,
			// A picture of one colour would be packed as a swatch, which forgets where on it each vertex is.
			atlasState = AtlasState(mode = AtlasMode.AUTO, config = config.atlas.config.copy(compressUniformRegions = false)),
		)
	}

	private fun hasLegacyPuppetEdits(rawRig: JsonObject): Boolean =
		listOf("parameters", "deletedParameterIds", "structure", "warps", "keyformSets", "keyformCopies", "keyformDeletes")
			.any { key -> (rawRig[key] as? JsonArray)?.isNotEmpty() == true }

	private fun applyLegacyRigEdits(
		initial: PuppetModel,
		rawRig: JsonObject,
		panel: LegacyPanelEdits? = null,
		drifted: LegacyDriftedEdits? = null,
	): PuppetModel {
		var puppet = initial
		val deletedParams = (rawRig["deletedParameterIds"] as? JsonArray).orEmpty()
			.mapNotNull { it.jsonPrimitive.contentOrNull }
			.toSet()
		for (id in deletedParams.sorted()) puppet = puppet.withParameterDeleted(ParameterId(id))
		for (pe in (rawRig["parameters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
			val id = ParameterId(pe["id"]?.jsonPrimitive?.contentOrNull ?: continue)
			val min = pe["min"]?.jsonPrimitive?.floatOrNull ?: -1f
			val max = pe["max"]?.jsonPrimitive?.floatOrNull ?: 1f
			val edited = Parameter(
				id = id,
				name = pe["name"]?.jsonPrimitive?.contentOrNull ?: id.raw,
				min = min,
				max = max,
				default = (pe["default"]?.jsonPrimitive?.floatOrNull ?: 0f).coerceIn(min, max),
				kind = pe["kind"]?.jsonPrimitive?.contentOrNull
					?.let { k -> ParameterKind.entries.firstOrNull { it.name.equals(k, ignoreCase = true) } }
					?: ParameterKind.NORMAL,
				repeat = pe["repeat"]?.jsonPrimitive?.booleanOrNull ?: false,
			)
			puppet = puppet.withParameterCreated(id, edited.name, edited.kind).withParameterRange(id, edited.min, edited.default, edited.max)
			puppet = puppet.copy(parameters = puppet.parameters.map { if (it.id == id) edited else it })
		}
		val structureEdits = (rawRig["structure"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		val createdWarps = structureEdits.filter { it["action"]?.jsonPrimitive?.contentOrNull == "create_warp" }
			.mapTo(HashSet()) { it["id"]?.jsonPrimitive?.contentOrNull }
		for (we in (rawRig["warps"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map(RigWarpEdit::fromJson)) {
			if (we.id !in createdWarps) puppet = we.applyTo(puppet)
		}
		puppet = RigStructureEdits.replay(puppet, structureEdits.filterNot { panel?.waits(it) == true })
		val kfSets = (rawRig["keyformSets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		for (obj in kfSets) {
			val target = decodeLegacyTargetRef(obj["target"] as? JsonObject ?: continue)
			val coord = (obj["coordinate"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.floatOrNull ?: 0f }
			val geoObj = obj["geometry"] as? JsonObject
			val chObj = obj["channels"] as? JsonObject
			val geo = geoObj?.takeIf { it.isNotEmpty() }?.let { g ->
				RigKeyformGeometryEdit(
					controlPoints = (g["controlPoints"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
					originX = g["originX"]?.jsonPrimitive?.floatOrNull,
					originY = g["originY"]?.jsonPrimitive?.floatOrNull,
					angle = g["angle"]?.jsonPrimitive?.floatOrNull,
					scale = g["scale"]?.jsonPrimitive?.floatOrNull,
					positionDeltas = (g["positionDeltas"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
				)
			}
			val ch = chObj?.takeIf { it.isNotEmpty() }?.let { c ->
				RigKeyformChannelsEdit(
					opacity = c["opacity"]?.jsonPrimitive?.floatOrNull,
					drawOrder = c["drawOrder"]?.jsonPrimitive?.floatOrNull,
					multiplyColor = (c["multiplyColor"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
					screenColor = (c["screenColor"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }?.takeIf { it.isNotEmpty() },
					glueIntensity = c["glueIntensity"]?.jsonPrimitive?.floatOrNull,
					flipX = c["flipX"]?.jsonPrimitive?.booleanOrNull,
					flipY = c["flipY"]?.jsonPrimitive?.booleanOrNull,
				)
			}
			if (coord.isNotEmpty() && (geo != null || ch != null)) {
				val edit = RigKeyformSetEdit(target, coord, geo, ch)
				puppet = drifted?.apply(puppet, edit) ?: applyKeyformSet(puppet, edit)
			}
		}
		val kfCopies = (rawRig["keyformCopies"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		for (obj in kfCopies) {
			val srcTarget = decodeLegacyTargetRef(obj["sourceTarget"] as? JsonObject ?: continue)
			val dstTarget = decodeLegacyTargetRef(obj["destinationTarget"] as? JsonObject ?: continue)
			val srcCoord = (obj["sourceCoordinate"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.floatOrNull ?: 0f }
			val dstCoord = (obj["destinationCoordinate"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.floatOrNull ?: 0f }
			val channels = (obj["channels"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.takeIf { it.isNotEmpty() }
			if (srcCoord.isNotEmpty() && dstCoord.isNotEmpty()) {
				val edit = RigKeyformCopyEdit(srcTarget, srcCoord, dstTarget, dstCoord, channels)
				puppet = drifted?.apply(puppet, edit) ?: applyKeyformCopy(puppet, edit)
			}
		}
		val kfDeletes = (rawRig["keyformDeletes"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		for (obj in kfDeletes) {
			val target = decodeLegacyTargetRef(obj["target"] as? JsonObject ?: continue)
			val paramId = obj["parameterId"]?.jsonPrimitive?.contentOrNull ?: continue
			val keyVal = obj["keyValue"]?.jsonPrimitive?.floatOrNull
			val channel = obj["channel"]?.jsonPrimitive?.contentOrNull
			puppet = applyKeyformDelete(puppet, RigKeyformDeleteEdit(target, paramId, keyVal, channel))
		}
		return puppet
	}

	private fun decodeLegacyTargetRef(obj: JsonObject): RigTargetRef = RigTargetRef(
		kind = RigTargetKind.fromString(obj.getValue("kind").jsonPrimitive.content),
		id = obj.getValue("id").jsonPrimitive.content,
		secondaryId = obj["secondaryId"]?.jsonPrimitive?.contentOrNull,
		glueId = obj["glueId"]?.jsonPrimitive?.contentOrNull,
	)

	private fun projectPositionsToAssetBox(
		restPositions: FloatArray,
		bounds: io.github.psd2live.document.Bounds?,
		asset: io.github.psd2live.document.asset.ImageAsset?,
	): FloatArray {
		if (asset == null || restPositions.size < 2) return restPositions.copyOf()
		var minX = bounds?.left ?: Float.POSITIVE_INFINITY
		var minY = bounds?.top ?: Float.POSITIVE_INFINITY
		var maxX = bounds?.right ?: Float.NEGATIVE_INFINITY
		var maxY = bounds?.bottom ?: Float.NEGATIVE_INFINITY
		if (!minX.isFinite() || !maxX.isFinite() || maxX <= minX || !minY.isFinite() || !maxY.isFinite() || maxY <= minY) {
			minX = Float.POSITIVE_INFINITY; minY = Float.POSITIVE_INFINITY
			maxX = Float.NEGATIVE_INFINITY; maxY = Float.NEGATIVE_INFINITY
			var i = 0
			while (i + 1 < restPositions.size) {
				if (restPositions[i] < minX) minX = restPositions[i]
				if (restPositions[i] > maxX) maxX = restPositions[i]
				if (restPositions[i + 1] < minY) minY = restPositions[i + 1]
				if (restPositions[i + 1] > maxY) maxY = restPositions[i + 1]
				i += 2
			}
		}
		val spanX = (maxX - minX).coerceAtLeast(1e-4f)
		val spanY = (maxY - minY).coerceAtLeast(1e-4f)
		val w = asset.pixels.width.toFloat()
		val h = asset.pixels.height.toFloat()
		val out = FloatArray(restPositions.size)
		var i = 0
		while (i + 1 < restPositions.size) {
			out[i] = ((restPositions[i] - minX) / spanX) * w
			out[i + 1] = ((restPositions[i + 1] - minY) / spanY) * h
			i += 2
		}
		return out
	}

	private fun decodeLegacyCheckpoint(index: JsonObject, reader: LegacyArchiveReader): MaterializedRigCodec.Decoded? {
		val header = index["header"] as? JsonObject ?: return null
		val frameHash = index["frame"]?.jsonPrimitive?.contentOrNull ?: return null
		val frame = reader.loadRigObject(frameHash) ?: return null
		val deformers = index["deformers"]?.jsonArray.orEmpty().map { h ->
			reader.loadRigObject(h.jsonPrimitive.content) ?: return null
		}
		val meshes = index["meshes"]?.jsonArray.orEmpty().map { h ->
			reader.loadRigObject(h.jsonPrimitive.content) ?: return null
		}
		return runCatching {
			MaterializedRigCodec.decode(header, RigIrObjects.Objects(frame, deformers, meshes))
		}.getOrNull()
	}

	private fun decodeLegacySource(
		raw: JsonObject,
		deletedIds: Set<String>,
		assets: AssetPool,
		reader: LegacyArchiveReader,
		rasterCache: MutableMap<String, ByteArray>,
	): Pair<WorkspaceSourceArt, Map<String, AssetId>> {
		val canvasW = raw["canvasWidth"]?.jsonPrimitive?.intOrNull ?: 1
		val canvasH = raw["canvasHeight"]?.jsonPrimitive?.intOrNull ?: 1
		val groups: List<SourceGroup> = (raw["groups"] as? JsonArray).orEmpty().map { el ->
			val g = el.jsonObject
			val pathVal = g["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
			val nameVal = g["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
			val visibleVal = g["visible"]?.jsonPrimitive?.booleanOrNull ?: true
			val opacityVal = g["opacity"]?.jsonPrimitive?.floatOrNull ?: 1f
			val clippedVal = g["clipped"]?.jsonPrimitive?.booleanOrNull ?: false
			val blendVal = g["blend"]?.jsonPrimitive?.contentOrNull?.let { runCatching { LayerBlend.valueOf(it) }.getOrNull() } ?: LayerBlend.Normal
			val passThroughVal = g["passThrough"]?.jsonPrimitive?.booleanOrNull ?: true
			object : SourceGroup {
				override val path: String = pathVal
				override val name: String = nameVal
				override val visible: Boolean = visibleVal
				override val opacity: Float = opacityVal
				override val clipped: Boolean = clippedVal
				override val blend: LayerBlend = blendVal
				override val passThrough: Boolean = passThroughVal
			}
		}
		val bindings = LinkedHashMap<String, AssetId>()
		val layers = (raw["layers"] as? JsonArray).orEmpty().mapNotNull { el ->
			val obj = el.jsonObject
			val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
			if (id in deletedIds) return@mapNotNull null
			val left = obj["left"]?.jsonPrimitive?.intOrNull ?: 0
			val top = obj["top"]?.jsonPrimitive?.intOrNull ?: 0
			val width = obj["width"]?.jsonPrimitive?.intOrNull ?: 0
			val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0
			val assetId = obj["assetId"]?.jsonPrimitive?.contentOrNull?.let(::AssetId)
			val linkedAsset = assetId?.let(assets::asset)
			if (linkedAsset != null) bindings[id] = linkedAsset.id
			val raster = if (linkedAsset != null) {
				linkedAsset.pixels.decodeRaster()
			} else {
				val rw = obj["rasterWidth"]?.jsonPrimitive?.intOrNull ?: width
				val rh = obj["rasterHeight"]?.jsonPrimitive?.intOrNull ?: height
				val blob = obj["rgbaBlob"]?.jsonPrimitive?.contentOrNull
				if (blob != null && rw > 0 && rh > 0) {
					LayerRaster(rw, rh, rasterCache.getOrPut(blob) { reader.loadRaster(blob, rw, rh) })
				} else {
					LayerRaster(maxOf(1, rw), maxOf(1, rh), ByteArray(maxOf(1, rw) * maxOf(1, rh) * 4))
				}
			}
			val rect = when (val rectElem = obj["rect"]) {
				is JsonArray -> rectElem.takeIf { it.size == 4 }?.let { a ->
					LayerCanvasRect(
						a[0].jsonPrimitive.floatOrNull ?: left.toFloat(),
						a[1].jsonPrimitive.floatOrNull ?: top.toFloat(),
						a[2].jsonPrimitive.floatOrNull ?: width.toFloat(),
						a[3].jsonPrimitive.floatOrNull ?: height.toFloat(),
					)
				}
				is JsonObject -> LayerCanvasRect(
					rectElem["left"]?.jsonPrimitive?.floatOrNull ?: left.toFloat(),
					rectElem["top"]?.jsonPrimitive?.floatOrNull ?: top.toFloat(),
					rectElem["width"]?.jsonPrimitive?.floatOrNull ?: width.toFloat(),
					rectElem["height"]?.jsonPrimitive?.floatOrNull ?: height.toFloat(),
				)
				else -> null
			}
			val tfArr = obj["transform"] as? JsonArray
			val transform = tfArr?.takeIf { it.size == 6 }?.let { a ->
				LayerTransform(
					a[0].jsonPrimitive.floatOrNull ?: 1f, a[1].jsonPrimitive.floatOrNull ?: 0f,
					a[2].jsonPrimitive.floatOrNull ?: 0f, a[3].jsonPrimitive.floatOrNull ?: 1f,
					a[4].jsonPrimitive.floatOrNull ?: 0f, a[5].jsonPrimitive.floatOrNull ?: 0f,
				).takeUnless { it.isIdentity }
			}
			val channelMask = ChannelMask(
				red = obj["channelRed"]?.jsonPrimitive?.booleanOrNull ?: true,
				green = obj["channelGreen"]?.jsonPrimitive?.booleanOrNull ?: true,
				blue = obj["channelBlue"]?.jsonPrimitive?.booleanOrNull ?: true,
				alpha = obj["channelAlpha"]?.jsonPrimitive?.booleanOrNull ?: true,
			)
			WorkspaceSourceLayer(
				id = LayerId(id),
				name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id,
				groupPath = obj["groupPath"]?.jsonPrimitive?.contentOrNull.orEmpty(),
				kind = obj["kind"]?.jsonPrimitive?.contentOrNull?.let { runCatching { SourceLayerKind.valueOf(it) }.getOrNull() } ?: SourceLayerKind.Raster,
				visible = obj["visible"]?.jsonPrimitive?.booleanOrNull ?: true,
				order = obj["order"]?.jsonPrimitive?.intOrNull ?: 0,
				bounds = LayerBounds(left, top, width, height),
				opacity = obj["opacity"]?.jsonPrimitive?.floatOrNull ?: 1f,
				clipped = obj["clipped"]?.jsonPrimitive?.booleanOrNull ?: false,
				blend = obj["blend"]?.jsonPrimitive?.contentOrNull?.let { runCatching { LayerBlend.valueOf(it) }.getOrNull() } ?: LayerBlend.Normal,
				channelMask = channelMask,
				raster = raster,
				sourceAssetId = obj["sourceAssetId"]?.jsonPrimitive?.contentOrNull,
				sourceSpatialReferenceId = obj["sourceSpatialReferenceId"]?.jsonPrimitive?.contentOrNull,
				derived = obj["derived"]?.jsonPrimitive?.booleanOrNull ?: false,
				rect = rect,
				layerTransform = transform,
				idIsStable = obj["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
			)
		}
		return WorkspaceSourceArt(canvasW, canvasH, layers, groups) to bindings
	}

	private fun decodeCleanRigOverlay(rig: JsonObject): RigEditOverlay = RigEditOverlay(
		skeleton = when (val sk = rig["skeleton"]) {
			null -> SkeletonSpec.Disabled
			JsonNull -> null
			else -> runCatching { SkeletonSpec.fromJson(sk.jsonObject) }.getOrNull()
		},
		physicsEdits = (rig["physics"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigPhysicsEdit.fromJson(it.jsonObject) }.getOrNull() },
		disabledPhysicsIds = (rig["physicsDisabled"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.toSet(),
		physicsOrder = (rig["physicsOrder"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
		physicsFps = rig["physicsFps"]?.jsonPrimitive?.intOrNull ?: RigEditOverlay.DEFAULT_PHYSICS_FPS,
		interiorEffects = (rig["interiorEffects"] as? JsonArray).orEmpty().mapNotNull { runCatching { NativeInteriorEffect.fromJson(it.jsonObject) }.getOrNull() },
		swingEdits = (rig["swings"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigSwingEdit.fromJson(it.jsonObject) }.getOrNull() },
		motionClips = (rig["motions"] as? JsonArray).orEmpty().mapNotNull { runCatching { MotionData.fromJson(it.jsonObject) }.getOrNull() },
		motionSources = (rig["motionSources"] as? JsonObject)?.mapValues { it.value.jsonObject }.orEmpty(),
		motionPresets = MotionPresetSettings.fromJson(rig["motionPresets"] as? JsonObject),
		expressions = (rig["expressions"] as? JsonArray)?.mapNotNull { runCatching { ModelSidecarSpecs.fromJson(it.jsonObject) }.getOrNull() },
		pose = (rig["pose"] as? JsonObject)?.let { runCatching { ModelSidecarSpecs.fromPoseJson(it) }.getOrNull() },
		modifierStack = rig["modifierStack"] as? JsonObject,
		simEdits = (rig["simulations"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigSimEdit.fromJson(it.jsonObject) }.getOrNull() },
		hitAreas = (rig["hitAreas"] as? JsonArray).orEmpty().mapNotNull { runCatching { RigHitAreaSpec.fromJson(it.jsonObject) }.getOrNull() },
		touchPolicies = (rig["touchPolicies"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 }.orEmpty(),
		meshColliders = (rig["meshColliders"] as? JsonArray).orEmpty().mapNotNull { runCatching { RuntimeExtensionSpecs.meshColliderFromJson(it.jsonObject) }.getOrNull() },
		colliders = (rig["colliders"] as? JsonArray).orEmpty().mapNotNull { runCatching { RuntimeExtensionSpecs.colliderFromJson(it.jsonObject) }.getOrNull() },
		dynamicSurfaces = (rig["dynamicSurfaces"] as? JsonArray).orEmpty().mapNotNull { runCatching { RuntimeExtensionSpecs.surfaceFromJson(it.jsonObject) }.getOrNull() },
		logicGraph = (rig["logicGraph"] as? JsonObject)?.let { runCatching { RuntimeExtensionSpecs.logicGraphFromJson(it) }.getOrNull() },
		landmarks = (rig["landmarks"] as? JsonObject)?.let { runCatching { MetaRigLandmarksJson.fromJson(it) }.getOrNull() },
		generatorOverrides = (rig["generatorOverrides"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject },
	)

	private fun decodeLayerOverrides(obj: JsonObject?, remaining: Set<String>? = null): Map<String, LayerClassificationOverride> =
		obj.orEmpty().mapNotNull { (k, el) ->
			if (remaining != null && k !in remaining) return@mapNotNull null
			val o = el.jsonObject
			val type = o["type"]?.jsonPrimitive?.contentOrNull?.let { runCatching { LayerType.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
			val tag = o["tag"]?.jsonPrimitive?.contentOrNull?.let { runCatching { SemanticTag.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
			val side = o["side"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Side.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
			k to LayerClassificationOverride(
				type = type,
				tag = tag,
				side = side,
				parameter = o["parameter"]?.jsonPrimitive?.contentOrNull.orEmpty(),
				switchId = (o["switchId"] ?: o["switch"])?.jsonPrimitive?.intOrNull ?: 0,
				role = o["part"]?.jsonPrimitive?.contentOrNull?.let { n -> PartRole.entries.firstOrNull { it.name == n } },
			)
		}.toMap()

	private fun decodeMeshOverrides(obj: JsonObject?, remaining: Set<String>? = null): Map<String, MeshSettings> =
		obj.orEmpty().mapNotNull { (k, el) ->
			if (remaining != null && k !in remaining) return@mapNotNull null
			val o = el.jsonObject
			k to MeshSettings(
				outerMargin = o["outerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f,
				edgeMode = o["edgeMode"]?.jsonPrimitive?.contentOrNull?.let { runCatching { MeshEdgeMode.valueOf(it) }.getOrNull() } ?: MeshEdgeMode.SINGLE,
				edgeWidth = o["edgeWidth"]?.jsonPrimitive?.floatOrNull ?: 10.0f,
				maxEdgeDistance = o["maxEdgeDistance"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
				interiorDensity = o["interiorDensity"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
				fillAlgorithm = o["fillAlgorithm"]?.jsonPrimitive?.contentOrNull?.let { runCatching { MeshFillAlgorithm.valueOf(it) }.getOrNull() } ?: MeshFillAlgorithm.GRADED_POISSON,
				suppressBoundaryDiagonals = o["suppressBoundaryDiagonals"]?.jsonPrimitive?.booleanOrNull ?: false,
				fillParameters = WorkspaceSettingsCodec.decodeFillParameters(o["fillParameters"]),
				wrap = WorkspaceSettingsCodec.decodeWrap(o["wrap"]),
				alphaCoverage = o["alphaCoverage"]?.jsonPrimitive?.booleanOrNull,
				alphaThreshold = o["alphaThreshold"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 255),
			)
		}.toMap()

	private fun decodeLegacyPackConfig(rawSettings: JsonObject): AtlasPackConfig {
		val nested = rawSettings["atlas"] as? JsonObject
		val rawPageSize = nested?.get("pageSize")?.jsonPrimitive?.intOrNull
			?: rawSettings["atlasSize"]?.jsonPrimitive?.intOrNull
			?: 4096
		val pageSize = generateSequence(AtlasPackConfig.MIN_PAGE_SIZE) { it * 2 }
			.firstOrNull { it >= rawPageSize || it >= AtlasPackConfig.MAX_PAGE_SIZE }
			?: AtlasPackConfig.MAX_PAGE_SIZE
		val maxPages = (nested?.get("maxPages")?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1, AtlasPackConfig.MAX_PAGES_LIMIT)
		val margin = (nested?.get("safetyMarginPx")?.jsonPrimitive?.intOrNull
			?: nested?.get("padding")?.jsonPrimitive?.intOrNull
			?: rawSettings["texturePadding"]?.jsonPrimitive?.intOrNull
			?: AtlasPackConfig.DEFAULT_SAFETY_MARGIN_PX).coerceIn(0, AtlasPackConfig.MAX_SAFETY_MARGIN_PX)
		val rot = nested?.get("rotationMode")?.jsonPrimitive?.contentOrNull?.let { raw ->
			AtlasRotationMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
		} ?: AtlasRotationMode.ORTHOGONAL_90
		return AtlasPackConfig(
			pageSize = pageSize.coerceIn(AtlasPackConfig.MIN_PAGE_SIZE, AtlasPackConfig.MAX_PAGE_SIZE),
			maxPages = maxPages,
			safetyMarginPx = margin,
			bleedEdgeColors = nested?.get("bleedEdgeColors")?.jsonPrimitive?.booleanOrNull ?: true,
			rotationMode = rot,
			compressUniformRegions = nested?.get("compressUniformRegions")?.jsonPrimitive?.booleanOrNull ?: true,
			allowHollowNesting = nested?.get("allowHollowNesting")?.jsonPrimitive?.booleanOrNull ?: true,
			shrinkTailPage = nested?.get("shrinkTailPage")?.jsonPrimitive?.booleanOrNull ?: false,
		)
	}

	private fun convertLegacyOverrides(
		rawOverrides: JsonObject?,
		scene: io.github.psd2live.document.scene.SceneState,
	): Map<String, AtlasIslandOverride> {
		if (rawOverrides == null || rawOverrides.isEmpty()) return emptyMap()
		val overrides = LinkedHashMap<String, AtlasIslandOverride>()
		for (mesh in scene.meshes) {
			val raw = (mesh.layerId?.let(rawOverrides::get) ?: rawOverrides[mesh.id]) as? JsonObject ?: continue
			val density = (raw["density"]?.jsonPrimitive?.floatOrNull ?: 1f).coerceIn(0.0625f, 16f)
			val locked = raw["lock"]?.jsonPrimitive?.booleanOrNull == true
			val ov = AtlasIslandOverride(density = density, locked = locked)
			if (!ov.isDefault) overrides[mesh.id] = ov
		}
		return overrides
	}

	/**
	 * Rebinds pinned historical builtin plugin references (e.g. `builtin.xxx@1.0.69` from an older app release)
	 * onto the current build's bundled [BuiltinModifierPlugins] references so Path A fallback evaluation and
	 * Path B modern recompute never fail with `Missing plugin: builtin.*@<oldVersion>`.
	 * Third-party / custom plugin references are preserved verbatim.
	 */
	private fun upgradeBuiltinPluginReferences(stackJson: JsonObject?): JsonObject? {
		if (stackJson == null) return null
		val stack = runCatching { RigModifierStack.fromJson(stackJson) }.getOrNull() ?: return stackJson
		var changed = false
		val upgradedInstances = stack.instances.map { instance ->
			val plugin = instance.plugin
			val isBuiltin = plugin == null || plugin.id == "builtin" || plugin.id.startsWith("builtin.")
			val currentRef = if (isBuiltin) BuiltinModifierPlugins.reference(instance.type, instance.version) else null
			if (currentRef != null && plugin != currentRef) {
				changed = true
				instance.copy(plugin = currentRef)
			} else instance
		}
		val upgradedApplied = stack.appliedCapabilities.map { cap ->
			val plugin = cap.plugin
			val isBuiltin = plugin != null && (plugin.id == "builtin" || plugin.id.startsWith("builtin."))
			val currentRef = if (isBuiltin) BuiltinModifierPlugins.reference(cap.type, cap.version) else null
			if (currentRef != null && plugin != currentRef) {
				changed = true
				cap.copy(plugin = currentRef)
			} else cap
		}
		return if (changed) {
			stack.copy(instances = upgradedInstances, appliedCapabilities = upgradedApplied).toJson()
		} else stackJson
	}

	private fun decodeLegacyLayoutReferences(rawLayout: JsonObject?): List<SceneReferenceNode> {
		if (rawLayout == null) return emptyList()
		val items = (rawLayout["references"] as? JsonArray)?.mapNotNull { it as? JsonObject }
			?: listOfNotNull(rawLayout["reference"] as? JsonObject)
		return items.mapNotNull { value ->
			val rectArr = (value["rect"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }
			if (rectArr == null || rectArr.size < 4) return@mapNotNull null
			val assetRaw = value["assetId"]?.jsonPrimitive?.contentOrNull
				?: value["materialId"]?.jsonPrimitive?.contentOrNull
				?: return@mapNotNull null
			SceneReferenceNode(
				id = value["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: SceneReferenceNode.FIRST_ID,
				assetId = AssetId(assetRaw),
				rect = LayerCanvasRect(rectArr[0], rectArr[1], rectArr[2], rectArr[3]),
				opacity = (value["opacity"]?.jsonPrimitive?.floatOrNull ?: 0.5f).coerceIn(0f, 1f),
				visible = value["visible"]?.jsonPrimitive?.booleanOrNull ?: true,
				rotation = value["rotation"]?.jsonPrimitive?.floatOrNull?.takeIf { it.isFinite() } ?: 0f,
				locked = value["locked"]?.jsonPrimitive?.booleanOrNull ?: false,
				under = value["under"]?.jsonPrimitive?.booleanOrNull ?: false,
				pins = value["pins"]?.let { runCatching { ReferencePins.decode(it) }.getOrNull() }.orEmpty(),
			)
		}
	}

	private fun mergeReferenceNodes(
		sceneRefs: List<SceneReferenceNode>,
		legacyRefs: List<SceneReferenceNode>,
	): List<SceneReferenceNode> {
		if (legacyRefs.isEmpty()) return sceneRefs
		if (sceneRefs.isEmpty()) return legacyRefs
		val seen = sceneRefs.mapTo(HashSet()) { it.id }
		return sceneRefs + legacyRefs.filter { it.id !in seen }
	}

	private fun cleanRigOverlay(
		source: RigEditOverlay,
		physics: List<RigPhysicsEdit>,
		meshOnly: Boolean,
		stripModifierStack: Boolean = false,
		solidifyStackToEmpty: Boolean = false,
		stripLegacyGenerators: Boolean = false,
	): RigEditOverlay = RigEditOverlay(
		skeleton = source.skeleton,
		physicsEdits = physics,
		disabledPhysicsIds = source.disabledPhysicsIds,
		physicsOrder = source.physicsOrder.ifEmpty { physics.map { it.id } },
		physicsFps = source.physicsFps,
		interiorEffects = if (stripLegacyGenerators) emptyList() else source.interiorEffects,
		swingEdits = if (stripLegacyGenerators) emptyList() else source.swingEdits,
		motionClips = source.motionClips,
		motionSources = source.motionSources,
		motionPresets = source.motionPresets,
		expressions = source.expressions,
		pose = source.pose,
		modifierStack = when {
			stripModifierStack -> null
			solidifyStackToEmpty -> RigModifierStack(meshOnlyExport = meshOnly).toJson()
			else -> source.modifierStack ?: RigModifierStack(meshOnlyExport = meshOnly).toJson()
		},
		simEdits = if (stripLegacyGenerators) emptyList() else source.simEdits,
		hitAreas = source.hitAreas,
		touchPolicies = source.touchPolicies,
		meshColliders = source.meshColliders,
		dynamicSurfaces = source.dynamicSurfaces,
		logicGraph = source.logicGraph,
		colliders = source.colliders,
		landmarks = source.landmarks,
		generatorOverrides = source.generatorOverrides,
	)
}
