/** Converter for legacy CMO3-backed project snapshots into clean single-source v3 documents. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.RigModifierRasterAssets
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.project.AssetPoolCodec
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.util.closeQuietly
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Converts legacy CMO3 archives while preserving lazy texture pages and replaying journal edits. */
internal object LegacyCmo3Converter {
	fun convertLegacyCmo3Snapshot(
		raw: JsonObject,
		rawRig: JsonObject,
		rawJournal: List<JsonObject>,
		rawCmo3: String,
		cpIdx: Int,
		hadArrangement: Boolean,
		rawSettings: JsonObject,
		cleanSettings: JsonObject,
		cleanRigBase: RigEditOverlay,
		layout: WorkspaceLayout,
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
		val hasLegacyRigEdits = LegacyRigOverlayReplay.hasLegacyPuppetEdits(rawRig)
		val upgradedModifierStack = LegacySnapshotDecoder.upgradeBuiltinPluginReferences(cleanRigBase.modifierStack)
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
			reader.readHeadMaterializedRigIndex()?.let { matIndex -> LegacySnapshotDecoder.decodeLegacyCheckpoint(matIndex, reader) }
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
					stored(LegacySnapshotDecoder.decodeLegacyCheckpoint(authoredIdx, reader)
						?: throw IllegalStateException("Failed to decode legacy CMO3 rig_checkpoint at journal #$cpIdx"))
				} else {
					val base = imported()
					AuthoredRig(base.copy(puppet = LegacyRigOverlayReplay.applyLegacyRigEdits(base.puppet, rawRig, panel)))
				}
				return LegacyJournalReplay.replay(start, rawJournal, cpIdx + 1, panel, checkCancelled = checkCancelled)
			}
			val finishedRig = LegacyRigOverlayReplay.finished(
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
			) { wanted -> LegacySnapshotDecoder.decodeLegacySource(raw, pictures(raw).keys - wanted, extraAssets, reader, rasterCache).first }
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
								is WarpDeformerNode ->
									if (d.partId != null && d.partId !in cmo3PartIds) d.copy(partId = null) else d
								is RotationDeformerNode ->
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

		val overrides = LegacySnapshotDecoder.convertLegacyOverrides(raw["textureOverrides"] as? JsonObject, finalScene)
		val finalAtlas = if (hadArrangement && path != ProjectMigrationPath.RECOMPUTE_MODERN) {
			val packConfig = LegacySnapshotDecoder.decodeLegacyPackConfig(rawSettings)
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
		val cleanOverlay = LegacySnapshotDecoder.cleanRigOverlay(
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
	private fun placed(plan: AtlasLayoutPlan, scene: SceneState): AtlasLayoutPlan {
		val meshes = scene.meshes.groupBy({ it.assetId }, { it.id })
		return plan.copy(placements = plan.placements.mapValues { (_, page) -> page.copy(meshIds = meshes[page.assetId].orEmpty()) })
	}
}
