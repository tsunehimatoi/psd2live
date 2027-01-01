/** Converter for non-CMO3 legacy project snapshots into clean single-source v3 documents. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.algorithms.motion.MotionData
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.GeneratedOverrides
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.SkeletonBindingInput
import io.github.psd2live.core.SkeletonRig
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.modifier.RigModifierRasterAssets
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.core.withSeeThrough
import io.github.psd2live.document.LayerGroup
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneStateCodec
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.migration.legacy.LegacyRigOverlayReplay.without
import io.github.psd2live.project.AssetPoolCodec
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayoutCodec
import io.github.psd2live.project.config
import io.github.psd2live.util.closeQuietly
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Converts decoded legacy snapshot JSON into clean `(AssetPool, SceneState, AtlasState)` v3 documents. */
internal object LegacySnapshotConverter {
	fun convertRawSnapshot(
		reader: LegacyArchiveReader,
		path: ProjectMigrationPath,
		checkCancelled: () -> Unit,
		skipped: (String) -> Unit = {},
		progress: (Float) -> Unit,
	): WorkspaceDocument {
		checkCancelled()
		val raw = LegacyAssetSnapshotConverter.upgradeSnapshot(reader.headSnapshot)
		val rawSettings = raw["settings"] as? JsonObject ?: JsonObject(emptyMap())
		val hadArrangement = LegacyProjectConverter.LEGACY_ATLAS_ARRANGEMENT_KEY in rawSettings
		val cleanSettings = JsonObject(rawSettings.filterKeys { it != LegacyProjectConverter.LEGACY_ATLAS_ARRANGEMENT_KEY })
		val rawRig = raw["rigEdits"] as? JsonObject ?: JsonObject(emptyMap())
		val rawJournal = (rawRig["authoringJournal"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
		val rawCmo3 = rawRig["importedCmo3"]?.jsonPrimitive?.contentOrNull
		val deletedIds = (raw["deletedLayerIds"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
		val cleanRigBase = LegacySnapshotDecoder.decodeCleanRigOverlay(rawRig)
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
		val legacyLayoutRefs = LegacySnapshotDecoder.decodeLegacyLayoutReferences(rawLayoutObj)
		val mergedReferences = LegacySnapshotDecoder.mergeReferenceNodes(rawSceneDecodedRefs, legacyLayoutRefs)
		val cpIdx = rawJournal.indexOfLast { it["op"]?.jsonPrimitive?.contentOrNull == "rig_checkpoint" }

		// CMO3 legacy archive conversion: ALWAYS preserve the CMO3 rig and lazy EncodedPngPixelData pages,
		// replaying checkpoints, legacy rigEdits, and post-checkpoint authoringJournal commands cleanly.
		if (rawCmo3 != null) {
			return LegacyCmo3Converter.convertLegacyCmo3Snapshot(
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
		val (rawSource, rawBindings) = LegacySnapshotDecoder.decodeLegacySource(raw, deletedIds, assets, reader, rasterCache)
		val fallbackSourceObj = (raw["meshSource"] as? JsonObject) ?: (raw["generationSource"] as? JsonObject)
		val (effectiveSource, existingBindings) = if (rawSource.layers.isNotEmpty()) {
			rawSource to rawBindings
		} else if (fallbackSourceObj != null) {
			LegacySnapshotDecoder.decodeLegacySource(fallbackSourceObj, deletedIds, assets, reader, rasterCache)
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
		val layerOverrides = LegacySnapshotDecoder.decodeLayerOverrides(raw["layerOverrides"] as? JsonObject, remainingIds)
		val parentOverrides = (raw["parentOverrides"] as? JsonObject).orEmpty()
			.filterKeys { it in remainingIds }
			.mapValues { it.value.jsonPrimitive.contentOrNull }
		val meshOverrides = LegacySnapshotDecoder.decodeMeshOverrides(raw["meshOverrides"] as? JsonObject, remainingIds)
		val packConfig = LegacySnapshotDecoder.decodeLegacyPackConfig(rawSettings)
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
		val upgradedModifierStack = LegacySnapshotDecoder.upgradeBuiltinPluginReferences(effectiveRigBase.modifierStack)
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
			today = if (deletedAfterEdits.isEmpty()) backedSource else LegacySnapshotDecoder.decodeLegacySource(raw, emptySet(), finalPool, reader, rasterCache).first,
			frozen = (raw["generationSource"] as? JsonObject)
				?.let { LegacySnapshotDecoder.decodeLegacySource(it, deletedIds - deletedAfterEdits, finalPool, reader, rasterCache).first },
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
			val kept = LegacyRigOverlayReplay.finished(authored, overlay, panel, config, deletedIds)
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
				val decoded = LegacySnapshotDecoder.decodeLegacyCheckpoint(authoredIdx, reader)
					?: throw IllegalStateException("Failed to decode legacy rig_checkpoint at journal #$cpIdx")
				decoded.authored.rig.modifierRasterAssets.forEach { modifierTileArt.putIfAbsent(it.tile, it) }
				LegacyJournalReplay.replay(decoded.authored, rawJournal, cpIdx + 1, panel, checkCancelled = checkCancelled)
			} else {
				reader.readHeadMaterializedRigIndex()?.let { matIndex ->
					LegacySnapshotDecoder.decodeLegacyCheckpoint(matIndex, reader)?.let { decoded ->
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
					val config = LegacyRigOverlayReplay.beforeEdits(baseCfg, rawJournal, cpIdx).copy(
						rigEdits = effectiveRigBase.copy(modifierStack = upgradedModifierStack),
						layerVisibility = LegacyRigOverlayReplay.layersShownWithMeshes(baseCfg.layerVisibility, finishedRig),
					)
					useModel(LegacyRigOverlayReplay.underModifiers(PSD2LivePipeline(), finishedRig, generationSource.without(deletedIds), config, evaluation))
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
				layerOverrides = LegacySnapshotDecoder.decodeLayerOverrides(raw["layerOverrides"] as? JsonObject, generatedIds),
				parentOverrides = (raw["parentOverrides"] as? JsonObject).orEmpty().filterKeys { it in generatedIds }.mapValues { it.value.jsonPrimitive.contentOrNull },
				meshOverrides = LegacySnapshotDecoder.decodeMeshOverrides(raw["meshOverrides"] as? JsonObject, generatedIds),
			)
			val hasEdits = LegacyRigOverlayReplay.hasLegacyPuppetEdits(rawRig) || rawJournal.any(LegacyJournalReplay::changesRig)
			val generatedMeshes = LegacyGeneratedMeshes.of(rawRig, rawJournal)
			// Without stored meshes an edit may have been made on a mesh that the generator no longer makes.
			val drifted = LegacyDriftedEdits().takeIf { !generatedMeshes.keepsMeshes && cpIdx < 0 }
			fun edited(rig: BuiltRig): AuthoredRig {
				val listed = AuthoredRig(rig.copy(puppet = LegacyRigOverlayReplay.applyLegacyRigEdits(rig.puppet, rawRig, panel, drifted)))
				return LegacyJournalReplay.replay(listed, rawJournal, panel = panel, drifted = drifted, checkCancelled = checkCancelled)
					.also { drifted?.skipped?.forEach(skipped) }
			}
			val changed = hasEdits || !generatedMeshes.isEmpty || deletedAfterEdits.isNotEmpty()
			val earlier = if (recomputes) evalConfig else LegacyRigOverlayReplay.beforeEdits(evalConfig, rawJournal)
			when {
				recomputes || !changed -> useModel(pipeline.buildPreview(generationSource, earlier, evaluation))
				evalRigEdits.modifierStack == null -> useModel(pipeline.buildPreview(generationSource, earlier, evaluation)) { preview ->
					preview.copy(rig = finished(edited(preview.baseRig), evalRigEdits, evalConfig))
				}
				// The modifiers shape the rig its author edited, so the edits go first, onto the plain meshes.
				else -> useModel(pipeline.buildPreview(generationSource, earlier.copy(rigEdits = evalRigEdits.copy(modifierStack = plainStack)), evaluation)) { plain ->
					val authored = finished(edited(generatedMeshes.applyTo(plain.rig, plain.analysis)), RigEditOverlay.Empty, evalConfig)
					val instances = evalRigEdits.modifierStack["instances"] as? JsonArray
					if (instances.isNullOrEmpty()) plain.copy(rig = authored) else LegacyRigOverlayReplay.underModifiers(
						pipeline, authored, generationSource.without(deletedIds),
						earlier.copy(layerVisibility = LegacyRigOverlayReplay.layersShownWithMeshes(evalConfig.layerVisibility, authored)), evaluation,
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
			if (mergedReferences.isEmpty()) SceneState.Empty
			else SceneState(references = mergedReferences)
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
						mesh.layerId !in sourceLayerIds && evaluatedAtlas == null -> LegacyRigOverlayReplay.projectPositionsToAssetBox(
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

		val overrides = LegacySnapshotDecoder.convertLegacyOverrides(raw["textureOverrides"] as? JsonObject, finalScene)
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
		val baseCleanOverlay = LegacySnapshotDecoder.cleanRigOverlay(
			source = effectiveRigBase.copy(modifierStack = upgradedModifierStack),
			physics = evaluatedPhysics,
			meshOnly = baseDoc.config().meshOnly,
			stripModifierStack = preserveNullModifierStack,
			solidifyStackToEmpty = !keepLiveModifierStack && !preserveNullModifierStack,
			stripLegacyGenerators = hasLegacyGenerators && keepLiveModifierStack,
		)
		val shownLayers = evaluatedRig?.let { LegacyRigOverlayReplay.layersShownWithMeshes(layerVisibility, it) } ?: layerVisibility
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
				val compiledIr = RigIrCompiler.compile(tempPreview, allowMissingPlugins = true)
				compiledIr.authoring.landmarks ?: MetaRigLandmarksExtractor.capture(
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
}
