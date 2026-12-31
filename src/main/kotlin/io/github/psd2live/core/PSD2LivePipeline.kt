package io.github.psd2live.core

import io.github.psd2live.AppVersion
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.core.atlas.AtlasBuildOutput
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.atlas.BakedAtlasPage
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportReport
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.moc3.Moc3Sidecars
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

class PSD2LivePipeline {
	internal var deferRuntimeBundles = false
	internal var rawSourceRotations = false
	internal var atlasBuildCache = io.github.psd2live.core.atlas.AtlasBuildCache()
		private set
	internal fun shareAtlasCacheWith(other: PSD2LivePipeline) {
		atlasBuildCache = other.atlasBuildCache
	}
	internal val modifierCache = io.github.psd2live.core.modifier.RigModifierEvaluationCache()
	internal var modifierBase: io.github.psd2live.core.modifier.ModifierBaseSnapshot? = null
	private var modifierBuildOwnerBorrowed = false
	internal var modifierBuildOwner = ModifierBuildCacheOwner()
		set(value) {
			field = value
			modifierBuildOwnerBorrowed = false
			value.attach(this)
		}

	init {
		modifierBuildOwner.attach(this)
	}

	internal val meshCache: PreviewMeshCache get() = modifierBuildOwner.meshCache()

	internal fun releaseModifierInputs(owner: ModifierBuildCacheOwner) {
		if (modifierBuildOwner !== owner) return
		modifierCache.snapshot = null
		modifierBase = null
	}

	/** Carry content-keyed intermediates between isolated candidates, never a mutable document or worker. */
	internal fun reuseModifierInputs(current: RigPreviewModel?, shareOwner: Boolean = true) {
		if (modifierBuildOwner.isClosed) modifierBuildOwner = ModifierBuildCacheOwner()
		val shared = if (shareOwner) current?.modifierBuildOwner?.takeUnless { it.isClosed } else null
		if (shared != null) {
			modifierBuildOwner = shared
			modifierBuildOwnerBorrowed = true
		} else if (modifierBuildOwnerBorrowed && !modifierBuildOwner.published) {
			modifierBuildOwner = ModifierBuildCacheOwner()
		}
		current ?: return
		if (modifierBuildOwner.isClosed) modifierBuildOwner = ModifierBuildCacheOwner()
		current.modifierEvaluation?.let { modifierCache.snapshot = it }
		current.modifierBaseSnapshot?.let { modifierBase = it }
	}

	internal fun analyzeSource(source: SourceArt, config: PipelineConfig): PipelineAnalysis =
		MouthLipLayers.prepare(CharacterAnalyzer.analyze(source, config), config)

	fun inspect(psd: Path, config: PipelineConfig = PipelineConfig()): PipelineAnalysis =
		analyzeSource(readPsd(psd), config)

	internal fun readPsd(psd: Path): SourceArt {
		require(Files.isRegularFile(psd)) { tr("error.psdMissing", psd) }
		val bytes = Files.readAllBytes(psd)
		require(PsdReader.matches(bytes)) { tr("error.invalidPsd", psd) }
		return PsdReader.read(bytes)
	}

	fun buildPreview(
		psd: Path,
		config: PipelineConfig = PipelineConfig(),
		progress: ProgressListener = ProgressListener { _, _ -> },
	): RigPreviewModel = buildPreview(readPsd(psd), config, progress)

	fun buildPreview(
		source: SourceArt,
		config: PipelineConfig = PipelineConfig(),
		progress: ProgressListener = ProgressListener { _, _ -> },
		previousAtlas: PackedAtlas? = null,
		scene: SceneState? = null,
		assets: AssetPool? = null,
		atlasState: AtlasState? = null,
	): RigPreviewModel {
		if (modifierBuildOwner.isClosed) modifierBuildOwner = ModifierBuildCacheOwner()
		if (config.rigEdits.modifierStack != null) {
			return try {
				io.github.psd2live.core.modifier.RigModifierPipeline.build(
					pipeline = this,
					artwork = source,
					config = config,
					progress = progress,
					previousAtlas = previousAtlas,
					scene = scene,
					assets = assets,
					atlasState = atlasState,
				).also {
					if (modifierBuildOwner.isClosed) {
						releaseModifierInputs(modifierBuildOwner)
						throw java.util.concurrent.CancellationException("Workspace build owner was closed")
					}
				}
			} catch (failure: Throwable) {
				if (!modifierBuildOwner.published && !modifierBuildOwnerBorrowed) {
					runCatching { modifierBuildOwner.close() }.exceptionOrNull()?.let(failure::addSuppressed)
				}
				throw failure
			}
		}
		val hasSceneContent = scene != null && (scene.meshes.isNotEmpty() || scene.deformers.isNotEmpty() ||
			scene.parameters.isNotEmpty() || scene.parts.isNotEmpty() || scene.parameterTree.isNotEmpty())
		if (scene != null && hasSceneContent && assets != null) {
			return buildPreviewFromScene(
				assets = assets,
				scene = scene,
				atlas = atlasState ?: config.atlas,
				rigEdits = config.rigEdits,
				config = config,
				progress = progress,
				source = source,
			).first
		}
		val analysis = RigBuildProfile.stage("pipeline: analyze") { analyzeSource(source, config) }
		return buildPreviewInputs(analysis, config, progress, ordinaryMaterials = false)
	}

	/**
	 * Reconciles an [AtlasMode.EXTERNAL] plan against [scene] so newly pasted or added ArtMeshes
	 * referencing either an existing external page asset or a brand-new asset always receive a valid
	 * page placement (never `texturePage = -1` or raw pixel UVs) with zero eager PNG decode.
	 */
	internal fun reconcileExternalPlan(
		plan: io.github.psd2live.document.atlas.AtlasLayoutPlan,
		scene: SceneState,
		assets: AssetPool,
	): io.github.psd2live.document.atlas.AtlasLayoutPlan {
		val unplaced = scene.meshes.filter { plan.placementForMesh(it.id) == null }
		if (unplaced.isEmpty()) return plan
		val nextPages = plan.pages.toMutableList()
		val nextPlacements = LinkedHashMap(plan.placements)
		val placementKeyByAsset = LinkedHashMap<io.github.psd2live.document.asset.AssetId, String>()
		for ((key, p) in nextPlacements) {
			if (p.sourceX == 0 && p.sourceY == 0) {
				placementKeyByAsset.putIfAbsent(p.assetId, key)
			}
		}
		val groupedNewByAsset = LinkedHashMap<io.github.psd2live.document.asset.AssetId, ArrayList<String>>()
		for (mesh in unplaced) {
			val existingKey = placementKeyByAsset[mesh.assetId]
			if (existingKey != null) {
				val existing = nextPlacements.getValue(existingKey)
				nextPlacements[existingKey] = existing.copy(meshIds = existing.meshIds + mesh.id)
			} else {
				groupedNewByAsset.getOrPut(mesh.assetId) { ArrayList() }.add(mesh.id)
			}
		}
		for ((assetId, meshIds) in groupedNewByAsset) {
			val asset = assets.asset(assetId)
			val w = (asset?.pixels?.width ?: 1).coerceAtLeast(1)
			val h = (asset?.pixels?.height ?: 1).coerceAtLeast(1)
			val pageIdx = nextPages.size
			nextPages += io.github.psd2live.document.atlas.AtlasPageSpec(pageIdx, w, h)
			val islandId = "external_asset_${assetId.raw}"
			nextPlacements[islandId] = io.github.psd2live.document.atlas.AtlasIslandPlacement(
				islandId = islandId,
				assetId = assetId,
				meshIds = meshIds,
				page = pageIdx,
				x = 0,
				y = 0,
				width = w,
				height = h,
				sourceX = 0,
				sourceY = 0,
				sourceWidth = w,
				sourceHeight = h,
				scaleX = 1f,
				scaleY = 1f,
				rotationDeg = 0f,
				kind = io.github.psd2live.document.atlas.AtlasIslandKind.NORMAL,
				safetyMarginPx = 0,
			)
		}
		return plan.copy(pages = nextPages, placements = nextPlacements)
	}

	/**
	 * Reuses already-baked pages from [preview] whenever [atlas]'s plan matches [preview.atlas.pages],
	 * avoiding redundant atlas solving and pixel baking during export.
	 */
	internal fun atlasOutputFromPreview(
		preview: RigPreviewModel,
		assets: AssetPool,
		scene: SceneState,
		atlas: AtlasState,
	): AtlasBuildOutput {
		val rawPlan = atlas.plan
		if (rawPlan != null) {
			val reconciledPlan = if (atlas.mode == AtlasMode.EXTERNAL) reconcileExternalPlan(rawPlan, scene, assets) else rawPlan
			val pagesMatch = preview.atlas.pages.size == reconciledPlan.pages.size &&
				reconciledPlan.pages.indices.all { i ->
					preview.atlas.pages[i].width == reconciledPlan.pages[i].width &&
						preview.atlas.pages[i].height == reconciledPlan.pages[i].height
				}
			val allMeshesPlaced = scene.meshes.all { m ->
				reconciledPlan.placementForMesh(m.id) != null ||
					(atlas.mode == AtlasMode.EXTERNAL && reconciledPlan.placements.values.any { it.assetId == m.assetId && it.sourceX == 0 && it.sourceY == 0 })
			}
			if (pagesMatch && allMeshesPlaced) {
				val reusedPages = preview.atlas.pages.mapIndexed { idx, page ->
					BakedAtlasPage.fromExternalPng(
						index = idx,
						width = page.width,
						height = page.height,
						pngBytes = page.png,
						recipe = "preview-reused:$idx:${page.width}x${page.height}",
					) { io.github.psd2live.codec.image.PngCodec.read(page.png).rgba }
				}
				return AtlasBuildOutput(reconciledPlan, emptyList(), reusedPages)
			}
		}
		return buildPreviewFromScene(
			assets = assets,
			scene = scene,
			atlas = atlas,
			rigEdits = preview.config.rigEdits,
			config = preview.config,
			source = preview.analysis.source,
		).second
	}

	/**
	 * Direct Immediate-Mode SSOT preview build from `(AssetPool, SceneState, AtlasState)`.
	 *
	 * NEVER re-runs `RigBuilder`:
	 * - When `atlas.mode == AtlasMode.EXTERNAL` with an existing plan (e.g. lazy CMO3 import), uses the
	 *   external PNG pages directly with **0 eager PNG page decodes**.
	 * - Otherwise runs `AtlasEngine.solveAndBake(...)` and projects `ArtMeshNode.assetUvs` onto the solved
	 *   atlas without mutating [scene].
	 */
	internal fun buildPreviewFromScene(
		assets: AssetPool,
		scene: SceneState,
		atlas: AtlasState = AtlasState(),
		rigEdits: RigEditOverlay = RigEditOverlay.Empty,
		config: PipelineConfig = PipelineConfig(),
		progress: ProgressListener = ProgressListener { _, _ -> },
		previousPages: List<BakedAtlasPage>? = null,
		source: SourceArt? = null,
	): Pair<RigPreviewModel, AtlasBuildOutput> {
		if (modifierBuildOwner.isClosed) modifierBuildOwner = ModifierBuildCacheOwner()
		val effectiveConfig = config.copy(rigEdits = rigEdits, atlas = atlas)
		val effectiveScene = applySceneLayerVisibility(scene, effectiveConfig.layerVisibility)
		val atlasSignature = io.github.psd2live.core.atlas.AtlasInputSignature.of(
			assets = assets,
			meshes = effectiveScene.meshes,
			mode = atlas.mode,
			config = atlas.config,
			overrides = atlas.overrides,
			plan = atlas.plan,
		)
		val cachedAtlasBuild = if (previousPages == null || previousPages === atlasBuildCache.previousBakedPages()) {
			atlasBuildCache.lookupBuild(atlasSignature)
		} else null
		val atlasOutput: AtlasBuildOutput
		val packedAtlas: PackedAtlas
		if (cachedAtlasBuild != null) {
			progress.update("Reusing resident atlas pages", 0.4)
			atlasOutput = cachedAtlasBuild.output
			packedAtlas = cachedAtlasBuild.packedAtlas
		} else {
			atlasOutput = if (atlas.mode == AtlasMode.EXTERNAL && atlas.plan != null) {
				progress.update("Using external atlas pages", 0.5)
				val plan = reconcileExternalPlan(atlas.plan, effectiveScene, assets)
				val placementByPage = plan.placements.values.groupBy { it.page }
				val bakedPages = plan.pages.map { spec ->
					val placement = placementByPage[spec.index]?.firstOrNull()
					val asset = placement?.let { assets.asset(it.assetId) }
					val encodedPng = asset?.pixels?.encodedPngOrNull()
					if (encodedPng != null) {
						val pngHash = (asset.pixels as? io.github.psd2live.document.asset.EncodedPngPixelData)?.pngSha256
							?: io.github.psd2live.document.asset.AssetPixelDigests.sha256EncodedPng(encodedPng)
						BakedAtlasPage.fromExternalPng(
							index = spec.index,
							width = spec.width,
							height = spec.height,
							pngBytes = encodedPng,
							recipe = "external:${asset.id.raw}:$pngHash:${spec.width}x${spec.height}",
						) { asset.pixels.decodeRaster().rgba }
					} else if (asset != null) {
						val raster = asset.pixels.decodeRaster()
						val pixelHash = asset.pixels.sha256
						BakedAtlasPage(
							index = spec.index,
							width = raster.width,
							height = raster.height,
							rgba = raster.rgba,
							recipe = "external:${asset.id.raw}:$pixelHash:${raster.width}x${raster.height}",
						)
					} else {
						BakedAtlasPage(
							index = spec.index,
							width = spec.width,
							height = spec.height,
							rgba = ByteArray(spec.width * spec.height * 4),
							recipe = "external:empty:${spec.index}:${spec.width}x${spec.height}",
						)
					}
				}
				AtlasBuildOutput(plan, emptyList(), bakedPages)
			} else {
				progress.update("Solving and baking atlas", 0.3)
				val prevBaked = previousPages ?: atlasBuildCache.previousBakedPages()
				AtlasEngine.solveAndBake(
					assets = assets,
					scene = effectiveScene,
					config = atlas.config,
					mode = atlas.mode,
					overrides = atlas.overrides,
					existingPlan = atlas.plan,
					previousPages = prevBaked,
					cache = atlasBuildCache,
				)
			}
			val atlasPages = atlasOutput.pages.map { page ->
				if (atlas.mode == AtlasMode.EXTERNAL && page.hasEncodedPng) {
					val placement = atlasOutput.plan.placements.values.firstOrNull { it.page == page.index }
					val aid = placement?.assetId ?: io.github.psd2live.document.asset.AssetId("external:${page.index}")
					atlasBuildCache.getOrCreateExternalPage(aid, page.pngBytes, page.recipe)
				} else {
					atlasBuildCache.getOrCreateBakedPage(page)
				}
			}
			val placementByLayer = LinkedHashMap<String, AtlasPlacement>()
			val collapsedLayers = LinkedHashSet<String>()
			val planOrder = if (atlas.mode == AtlasMode.MANUAL) {
				atlas.plan?.placements?.keys?.withIndex()?.associate { it.value to it.index }.orEmpty()
			} else emptyMap()
			val orderedPlacements = if (planOrder.isEmpty()) atlasOutput.plan.placements.values
				else atlasOutput.plan.placements.values.sortedBy { planOrder[it.islandId] ?: Int.MAX_VALUE }
			for (p in orderedPlacements) {
				val isCollapsed = p.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED ||
					p.kind == io.github.psd2live.document.atlas.AtlasIslandKind.EMPTY_COLLAPSED
				val placement = AtlasPlacement(
					page = p.page,
					x = p.x,
					y = p.y,
					width = p.width,
					height = p.height,
					scaleX = p.scaleX,
					scaleY = p.scaleY,
					rotation = p.rotationDeg,
					sourceX = p.sourceX,
					sourceY = p.sourceY,
					sourceWidth = p.sourceWidth,
					sourceHeight = p.sourceHeight,
					rotatedOffsetX = p.rotatedOffsetX,
					rotatedOffsetY = p.rotatedOffsetY,
					collapsed = isCollapsed,
				)
				val orderedMeshIds = if (isCollapsed) p.meshIds.sortedBy { effectiveScene.mesh(it)?.layerId ?: it } else p.meshIds
				for (mid in orderedMeshIds) {
					val layerKey = effectiveScene.mesh(mid)?.layerId
					if (layerKey != null) {
						placementByLayer.putIfAbsent(layerKey, placement)
						if (isCollapsed) collapsedLayers += layerKey
					}
					placementByLayer.putIfAbsent(mid, placement)
					if (isCollapsed) collapsedLayers += mid
				}
			}
			packedAtlas = PackedAtlas(
				pages = atlasPages,
				placementByLayerId = placementByLayer,
				fit = atlasOutput.plan.fit,
				notices = atlasOutput.plan.notices,
				arranged = atlas.mode != AtlasMode.AUTO,
				collapsedLayerIds = collapsedLayers,
				plan = atlasOutput.plan,
			)
			atlasBuildCache.recordBuild(atlasSignature, atlasOutput, packedAtlas)
		}
		val effectiveSource = source ?: AssetBackedSourceArt(
			widthPx = effectiveScene.canvasWidth.coerceAtLeast(1),
			heightPx = effectiveScene.canvasHeight.coerceAtLeast(1),
			assets = assets,
			records = effectiveScene.layers,
			groups = emptyList(),
		)
		val classifiedLayers = if (atlas.mode == AtlasMode.EXTERNAL) {
			emptyList()
		} else {
			val classified = effectiveSource.layers.map { layer ->
				val backed = layer as? io.github.psd2live.document.asset.AssetBackedSourceLayer
				val token = if (backed != null) io.github.psd2live.core.atlas.AtlasInputSignature.pixelToken(backed.pixels)
					else layer.raster.rgba
				val key = io.github.psd2live.core.atlas.AtlasBuildCache.ClassifiedLayerKey(
					layerId = layer.id.raw,
					pixelToken = token,
					width = if (backed != null) backed.pixels.width else layer.rasterWidth,
					height = if (backed != null) backed.pixels.height else layer.rasterHeight,
					left = layer.bounds.left,
					top = layer.bounds.top,
					opacityBits = layer.opacity.toRawBits(),
					blend = layer.blend,
					visible = layer.visible,
					name = layer.name,
					groupPath = layer.groupPath,
					override = effectiveConfig.layerOverrides[layer.id.raw],
					alphaThreshold = effectiveConfig.alphaThresholdFor(layer.id.raw),
					alphaCoverage = effectiveConfig.alphaCoverageFor(layer.id.raw),
					rect = (layer as? io.github.psd2live.document.WorkspaceSourceMetadata)?.rect,
					transform = (layer as? io.github.psd2live.document.WorkspaceSourceMetadata)?.layerTransform,
					record = backed?.record,
				)
				atlasBuildCache.getOrClassify(key) { CharacterAnalyzer.classify(layer, effectiveConfig) }
			}
			// Roles and inferred sides depend on the other layers too, so a layer's own cache entry cannot hold them.
			val artKey = listOf(classified, effectiveSource.widthPx, effectiveSource.groups, effectiveConfig.layerOverrides)
			atlasBuildCache.getOrInferSemantics(artKey) {
				CharacterAnalyzer.inferSemantics(classified, effectiveSource, effectiveConfig)
			}
		}
		val box = Bounds(0f, 0f, effectiveSource.widthPx.toFloat(), effectiveSource.heightPx.toFloat())
		val anchors = if (classifiedLayers.any { it.opaquePixels > 0 }) {
			CharacterAnalyzer.anchorsFor(classifiedLayers)
		} else {
			RigAnchors(box, box, box, box.centerX, box.centerY, box.centerX, box.bottom, box.centerY, box.bottom)
		}
		val baseAnalysis = PipelineAnalysis.lazyPreview(effectiveSource, classifiedLayers, anchors, effectiveSource.warnings) {
			PreviewRenderer.composite(effectiveSource)
		}
		val analysis = if (effectiveConfig.mouthOutlineEnabled && atlas.mode != AtlasMode.EXTERNAL && classifiedLayers.isNotEmpty()) {
			MouthLipLayers.prepare(baseAnalysis, effectiveConfig, meshCache)
		} else baseAnalysis
		val useClassifiedAtlas = atlas.mode != AtlasMode.EXTERNAL && classifiedLayers.any { it.source.id.raw in packedAtlas.placementByLayerId }
		val prebuiltSourceAtlas = if (useClassifiedAtlas) PuppetSourceAtlas.build(analysis, packedAtlas) else null
		val tileIdByDrawableId: Map<String, io.github.psd2live.rig.model.AtlasTileId> = when {
			prebuiltSourceAtlas != null -> {
				val tileIds = prebuiltSourceAtlas.first.tileById.keys
				buildMap(effectiveScene.meshes.size) {
					for (m in effectiveScene.meshes) {
						val lid = m.layerId ?: continue
						val tid = PuppetSourceAtlas.tileIdFor(lid)
						if (tid in tileIds) put(m.id, tid)
					}
				}
			}
			atlas.mode != AtlasMode.EXTERNAL && effectiveScene.meshes.isNotEmpty() -> buildMap(effectiveScene.meshes.size) {
				for (placement in atlasOutput.plan.placements.values) {
					if (assets.asset(placement.assetId) == null) continue
					val tid = PuppetSourceAtlas.tileIdFor(placement.islandId)
					for (mid in placement.meshIds) put(mid, tid)
				}
			}
			else -> emptyMap()
		}
		val rawBuiltRig = SceneStateMapper.toBuiltRig(
			scene = effectiveScene,
			plan = atlasOutput.plan,
			runtimeTarget = effectiveConfig.runtimeTarget,
			assets = assets,
			tileIdByDrawableId = tileIdByDrawableId,
		)
		val enrichedRig = if (prebuiltSourceAtlas != null) {
			val (sourceAtlas, sourceFile) = prebuiltSourceAtlas
			val enrichedPuppet = rawBuiltRig.puppet.copy(
				atlas = if (rawBuiltRig.puppet.atlas.tiles.isEmpty()) sourceAtlas else rawBuiltRig.puppet.atlas,
				sources = rawBuiltRig.puppet.sources.ifEmpty { sourceFile },
			)
			rawBuiltRig.copy(puppet = enrichedPuppet)
		} else if (atlas.mode != AtlasMode.EXTERNAL && effectiveScene.meshes.isNotEmpty()) {
			val buildModifierTileArt = rigEdits.modifierStack != null
			val sourceId = io.github.psd2live.rig.model.ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW)
			val tiles = ArrayList<io.github.psd2live.rig.model.AtlasTile>()
			val sourceLayers = ArrayList<io.github.psd2live.rig.model.ArtSourceLayer>()
			val tileArtList = ArrayList<io.github.psd2live.format.model.TileArt>()
			val tileByMesh = HashMap<String, io.github.psd2live.rig.model.AtlasTileId>()
			for (placement in atlasOutput.plan.placements.values) {
				val asset = assets.asset(placement.assetId) ?: continue
				val tileId = PuppetSourceAtlas.tileIdFor(placement.islandId)
				val isCollapsed = placement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED ||
					placement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.EMPTY_COLLAPSED
				val tileW: Int
				val tileH: Int
				val tileRgba: ByteArray
				val tilePlacement: io.github.psd2live.rig.model.AtlasPlacement
				if (isCollapsed) {
					tileW = placement.width.coerceAtLeast(1)
					tileH = placement.height.coerceAtLeast(1)
					tileRgba = if (!buildModifierTileArt) ByteArray(0) else ByteArray(tileW * tileH * 4).also { buf ->
						if (placement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED) {
							val r = ((placement.collapsedRgba ushr 24) and 0xFF).toByte()
							val g = ((placement.collapsedRgba ushr 16) and 0xFF).toByte()
							val b = ((placement.collapsedRgba ushr 8) and 0xFF).toByte()
							val a = (placement.collapsedRgba and 0xFF).toByte()
							var p = 0
							while (p < buf.size) {
								buf[p] = r; buf[p + 1] = g; buf[p + 2] = b; buf[p + 3] = a
								p += 4
							}
						}
					}
					tilePlacement = io.github.psd2live.rig.model.AtlasPlacement(
						pageIndex = placement.page,
						positionX = placement.x.toFloat(),
						positionY = placement.y.toFloat(),
						scaleX = 1f,
						scaleY = 1f,
						rotationDegrees = 0f,
					)
				} else {
					val sx = placement.sourceX.coerceIn(0, (asset.width - 1).coerceAtLeast(0))
					val sy = placement.sourceY.coerceIn(0, (asset.height - 1).coerceAtLeast(0))
					val sw = placement.sourceWidth.coerceIn(1, (asset.width - sx).coerceAtLeast(1))
					val sh = placement.sourceHeight.coerceIn(1, (asset.height - sy).coerceAtLeast(1))
					val isFull = sx == 0 && sy == 0 && sw == asset.width && sh == asset.height
					tileW = if (isFull) asset.width else sw
					tileH = if (isFull) asset.height else sh
					tileRgba = if (!buildModifierTileArt) ByteArray(0) else {
						val raster = asset.pixels.decodeRaster()
						if (isFull) raster.rgba else {
							val cropped = ByteArray(sw * sh * 4)
							for (row in 0 until sh) {
								System.arraycopy(raster.rgba, (sy + row) * raster.width * 4 + sx * 4, cropped, row * sw * 4, sw * 4)
							}
							cropped
						}
					}
					val origin = placement.assetPixelToPagePixel(
						if (isFull) 0f else sx.toFloat(),
						if (isFull) 0f else sy.toFloat(),
					)
					tilePlacement = io.github.psd2live.rig.model.AtlasPlacement(
						pageIndex = placement.page,
						positionX = origin[0],
						positionY = origin[1],
						scaleX = placement.scaleX,
						scaleY = placement.scaleY,
						rotationDegrees = placement.rotationDeg,
					)
				}
				tiles += io.github.psd2live.rig.model.AtlasTile(
					id = tileId,
					name = asset.name,
					width = tileW,
					height = tileH,
					placement = tilePlacement,
					source = io.github.psd2live.rig.model.SourceLayerRef(sourceId, placement.islandId, true),
				)
				sourceLayers += io.github.psd2live.rig.model.ArtSourceLayer(
					key = placement.islandId,
					name = asset.name,
					groupPath = "",
					left = 0,
					top = 0,
					width = tileW,
					height = tileH,
					visible = true,
				)
				if (buildModifierTileArt) {
					tileArtList += io.github.psd2live.format.model.TileArt(
						tileId.raw,
						tileW,
						tileH,
						io.github.psd2live.format.model.Bytes.wrap(tileRgba),
					)
				}
				for (mid in placement.meshIds) tileByMesh[mid] = tileId
			}
			val puppetAtlas = io.github.psd2live.rig.model.PuppetAtlas(
				pages = atlasOutput.pages.map { io.github.psd2live.rig.model.AtlasPage(it.width, it.height) },
				tiles = tiles,
				storedUvsAddressPages = true,
			)
			val artSource = io.github.psd2live.rig.model.ArtSource(sourceId, "artwork.psd", null, "psd", sourceLayers)
			val enrichedPuppet = rawBuiltRig.puppet.copy(
				drawables = rawBuiltRig.puppet.drawables.map { d ->
					d.atlasTileId?.let { d } ?: tileByMesh[d.id.raw]?.let { tid -> d.copy(atlasTileId = tid) } ?: d
				},
				atlas = if (rawBuiltRig.puppet.atlas.tiles.isEmpty()) puppetAtlas else rawBuiltRig.puppet.atlas,
				sources = rawBuiltRig.puppet.sources.ifEmpty { listOf(artSource) },
			)
			rawBuiltRig.copy(
				puppet = enrichedPuppet,
				modifierRasterAssets = rawBuiltRig.modifierRasterAssets.ifEmpty { tileArtList },
			)
		} else rawBuiltRig
		val alignedRig = if (enrichedRig.puppet.glues.any { it.id?.startsWith(DepthSplit.WELD_PREFIX) == true }) {
			enrichedRig.copy(puppet = DepthSplit.alignFrontParents(enrichedRig.puppet, rigEdits))
		} else enrichedRig
		val authoredRig = if (rigEdits.modifierStack == null && effectiveConfig.drawOrderOverrides.isNotEmpty()) {
			alignedRig.withDrawOrderOverrides(effectiveConfig.drawOrderOverrides)
		} else alignedRig
		val skeletalRig = if (rigEdits.modifierStack == null && atlas.mode != AtlasMode.EXTERNAL && rigEdits.skeleton?.enabled == true) {
			val spec = rigEdits.skeleton
			val bodyFrame = analysis.anchors.character
			val alreadyBaked = authoredRig.puppet.deformers.any { it.id == SkeletonRig.torsoWarpId } ||
				SkeletonRig.limbBones(spec).any { b -> authoredRig.puppet.deformers.any { it.id.raw == b.deformerId } }
			if (alreadyBaked) {
				authoredRig.copy(skeletonInput = SkeletonBindingInput(spec, bodyFrame))
			} else {
				val skinnedPuppet = SkeletonRig.generate(authoredRig.puppet, spec, bodyFrame)
				authoredRig.copy(puppet = skinnedPuppet, skeletonInput = SkeletonBindingInput(spec, bodyFrame))
			}
		} else authoredRig
		val seeThroughSettings = SeeThroughLayers.Settings.of(effectiveConfig)
		val rigWithSeeThroughCandidates = if (rigEdits.modifierStack == null && atlas.mode != AtlasMode.EXTERNAL &&
			classifiedLayers.isNotEmpty()
		) {
			val layersById = classifiedLayers.associateBy { it.source.id.raw }
			val ownLayers = skeletalRig.ownLayerIdByDrawableId
			val headDrawables = skeletalRig.puppet.drawables.filter { d ->
				val l = layersById[ownLayers[d.id.raw]] ?: return@filter false
				RigBuilder.inferredGroup(l, analysis.anchors) == io.github.psd2live.document.LayerGroup.HEAD
			}
			val stKey = listOf(
				effectiveConfig.alphaThreshold,
				analysis.source.groups,
				analysis.anchors,
				headDrawables.map { d -> System.identityHashCode(d) to layersById[ownLayers[d.id.raw]] },
			)
			val candidates = atlasBuildCache.getOrComputeSeeThrough(stKey) {
				val canvasByDrawable by lazy(LazyThreadSafetyMode.NONE) {
					restMeshesToCanvasSpaceRig(skeletalRig.puppet).drawables.associateBy { it.id }
				}
				SeeThroughLayers.candidates(
					skeletalRig.puppet,
					effectiveConfig.alphaThreshold,
					analysis.source.groups,
				) { id ->
					layersById[ownLayers[id.raw]]?.takeIf { layer ->
						RigBuilder.inferredGroup(layer, analysis.anchors) == io.github.psd2live.document.LayerGroup.HEAD
					}?.let { layer ->
						val pts = canvasByDrawable[id]?.mesh?.positions
						if (pts != null && pts.size >= 2) {
							var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
							var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
							var i = 0
							while (i + 1 < pts.size) {
								val x = pts[i]; val y = pts[i + 1]
								if (x < minX) minX = x; if (x > maxX) maxX = x
								if (y < minY) minY = y; if (y > maxY) maxY = y
								i += 2
							}
							layer.copy(bounds = Bounds(minX, minY, maxX, maxY))
						} else layer
					}
				}
			}
			skeletalRig.copy(seeThrough = candidates)
		} else skeletalRig
		val pendingLegacyOverlay = if (rigEdits.modifierStack == null && atlas.mode != AtlasMode.EXTERNAL) {
			pendingLegacyGeneratorsOverlay(rigWithSeeThroughCandidates.puppet, rigEdits)
		} else null
		val builtRig = when {
			pendingLegacyOverlay != null -> rigWithSeeThroughCandidates.withRigEdits(
				pendingLegacyOverlay,
				effectiveConfig.layerVisibility,
				effectiveConfig.drawOrderOverrides,
				seeThroughSettings,
			)
			rigWithSeeThroughCandidates.seeThrough != null -> rigWithSeeThroughCandidates.withSeeThrough(seeThroughSettings)
			else -> skeletalRig
		}
		val buildBundle = {
			val compiled = if (builtRig !== authoredRig || builtRig.puppet.surfaceSlices.isNotEmpty()) {
				val dummyBundle = CubismRuntimeBundle.deferred { error("unused") }
				RigIrCompiler.compile(RigPreviewModel(analysis, packedAtlas, builtRig, effectiveConfig, dummyBundle, PreviewRigSources.of(authoredRig)))
			} else {
				RigIrCompiler.compileScene(assets, effectiveScene, atlasOutput, rigEdits, effectiveConfig)
			}
			val ir = compiled.copy(advanced = compiled.advanced.copy(pose = null))
			val bundle = io.github.psd2live.targets.cubism.Moc3Target.bundle(ir, moc3ExportOptions("psd2live-preview", effectiveConfig))
			if (validatesPreviewBundles()) validateBundle(bundle)
			val manifest = bundle.files.single { it.name.endsWith(".model3.json") }.name
			CubismRuntimeBundle(manifest, bundle.files.map { CubismRuntimeAsset(it.name, it.bytes) })
		}
		val runtimeBundle = if (deferRuntimeBundles) CubismRuntimeBundle.deferred(buildBundle) else buildBundle()
		progress.update("Scene preview ready", 1.0)
		val preview = RigPreviewModel(analysis, packedAtlas, builtRig, effectiveConfig, runtimeBundle, PreviewRigSources.of(rigWithSeeThroughCandidates))
		return preview to atlasOutput
	}

	/**
	 * Filters [rigEdits] to only those legacy generators whose outputs are not already baked into [puppet],
	 * preventing Path A solidified scenes from double-applying non-idempotent generators (such as
	 * `NativeInteriorEffect` blendShapes or normal-mode / static `SimGenerator` deltas) on reopen.
	 * Returns null when nothing needs to be re-applied.
	 */
	private fun pendingLegacyGeneratorsOverlay(puppet: PuppetModel, rigEdits: RigEditOverlay): RigEditOverlay? {
		if (rigEdits.swingEdits.isEmpty() && rigEdits.simEdits.isEmpty() &&
			rigEdits.interiorEffects.isEmpty() && rigEdits.generatorOverrides.isEmpty()
		) return null
		val pendingSwings = rigEdits.swingEdits.filterNot { isSwingEditAlreadyBaked(puppet, it) }
		val pendingSims = rigEdits.simEdits.filterNot { isSimEditAlreadyBaked(puppet, it) }
		val pendingInteriors = rigEdits.interiorEffects.filterNot { isInteriorEffectAlreadyBaked(puppet, it) }
		val pendingGeneratorIds = buildSet {
			pendingSwings.forEach { add(DocumentGenerators.swingId(it)) }
			pendingSims.forEach { add(DocumentGenerators.simulationId(it)) }
			pendingInteriors.forEach { add("interiorEffect:${it.id}") }
		}
		val hasPendingGenerators = pendingGeneratorIds.isNotEmpty()
		val pendingOverrides = rigEdits.generatorOverrides.filter { cmd ->
			val mode = (cmd["merge_mode"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "absolute"
			if (mode == "delta") {
				val gen = (cmd["generator"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
				gen in pendingGeneratorIds
			} else {
				hasPendingGenerators || !isAbsoluteOverrideAlreadySatisfied(puppet, cmd)
			}
		}
		if (!hasPendingGenerators && pendingOverrides.isEmpty()) return null
		return rigEdits.copy(
			swingEdits = pendingSwings,
			simEdits = pendingSims,
			interiorEffects = pendingInteriors,
			generatorOverrides = pendingOverrides,
		)
	}

	private fun isSwingEditAlreadyBaked(
		puppet: PuppetModel,
		swing: io.github.psd2live.algorithms.swing.RigSwingEdit,
	): Boolean {
		if (swing.baked) return true
		if (swing.targets.isEmpty() || swing.parameterIds.isEmpty()) return false
		var checkedAny = false
		for (targetId in swing.targets) {
			val warp = puppet.deformers.firstOrNull { it.id.raw == targetId } as? io.github.psd2live.rig.model.Deformer.Warp
				?: continue
			val axes = warp.geometryGrid?.axes ?: return false
			checkedAny = true
			if (swing.parameterIds.any { pid -> axes.none { it.parameterId.raw == pid } }) return false
		}
		return checkedAny
	}

	private fun isSimEditAlreadyBaked(
		puppet: PuppetModel,
		sim: io.github.psd2live.algorithms.simulation.RigSimEdit,
	): Boolean {
		val bake = sim.bake?.takeIf { sim.enabled } ?: return true
		if (bake.modes.isEmpty() && bake.statics.isEmpty()) return true
		var checkedAny = false
		if (bake.modes.isNotEmpty()) {
			for (mode in bake.modes) {
				val paramId = sim.outputId(mode.axis.parameter)
				for ((meshId, expectedCount) in bake.vertexCounts) {
					if (meshId !in mode.axis.offsets) continue
					val drawable = puppet.drawables.firstOrNull { it.id.raw == meshId } ?: continue
					if (drawable.mesh?.vertexCount != expectedCount) continue
					checkedAny = true
					val hasAxis = drawable.geometryGrid?.axes?.any { it.parameterId.raw == paramId } == true
					val hasBlend = drawable.blendShapes.any { it.parameterId.raw == paramId }
					if (!hasAxis && !hasBlend) return false
				}
			}
			return checkedAny
		}
		for (axis in bake.statics) {
			for ((meshId, expectedCount) in bake.vertexCounts) {
				if (meshId !in axis.offsets) continue
				val drawable = puppet.drawables.firstOrNull { it.id.raw == meshId } ?: continue
				if (drawable.mesh?.vertexCount != expectedCount) continue
				checkedAny = true
				val gridAxis = drawable.geometryGrid?.axes?.firstOrNull { it.parameterId.raw == axis.parameter }
					?: return false
				if (axis.keys.any { wanted -> gridAxis.keys.none { kotlin.math.abs(it - wanted) <= io.github.psd2live.rig.model.EPS_KEY } }) {
					return false
				}
			}
		}
		return checkedAny
	}

	private fun isInteriorEffectAlreadyBaked(
		puppet: PuppetModel,
		effect: io.github.psd2live.document.interior.NativeInteriorEffect,
	): Boolean {
		if (!effect.enabled) {
			return effect.definitions.all { def -> puppet.parameters.any { it.id.raw == def.id } }
		}
		if (effect.bindings.isEmpty()) return true
		val drawable = puppet.drawables.singleOrNull { it.id.raw == effect.target } ?: return false
		if (drawable.blendShapes.isEmpty()) return false
		return effect.bindings.all { expected ->
			val expectedKeys = expected.keys.shared()
			drawable.blendShapes.any { actual ->
				actual.parameterId.raw == expected.parameter &&
					actual.keys.size == expectedKeys.size &&
					actual.keys.indices.all { i -> kotlin.math.abs(actual.keys[i] - expectedKeys[i]) <= io.github.psd2live.rig.model.EPS_KEY }
			}
		}
	}

	private fun isAbsoluteOverrideAlreadySatisfied(
		puppet: PuppetModel,
		command: kotlinx.serialization.json.JsonObject,
	): Boolean {
		if (command["channel"] != null || command["blend_parameter"] != null) return false
		val target = (command["target"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return false
		val kind = target.substringBefore(':', "")
		val id = target.substringAfter(':', "")
		val keyObj = command["key"] as? kotlinx.serialization.json.JsonObject ?: return false
		val pointsArr = command["points"] as? kotlinx.serialization.json.JsonArray ?: return false
		val key = keyObj.mapValues { (it.value as? kotlinx.serialization.json.JsonPrimitive)?.content?.toFloatOrNull() ?: return false }
		val points = FloatArray(pointsArr.size) { i ->
			(pointsArr[i] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toFloatOrNull() ?: return false
		}
		val grid = when (kind) {
			"warp" -> (puppet.deformers.firstOrNull { it.id.raw == id } as? io.github.psd2live.rig.model.Deformer.Warp)?.geometryGrid
			"mesh" -> puppet.drawables.firstOrNull { it.id.raw == id }?.geometryGrid
			else -> return false
		} ?: return false
		val defaults = puppet.parameters.associate { it.id.raw to it.default }
		val coord = IntArray(grid.axes.size) { axisIdx ->
			val axis = grid.axes[axisIdx]
			val wanted = key[axis.parameterId.raw] ?: defaults[axis.parameterId.raw] ?: 0f
			axis.keys.indexOfFirst { kotlin.math.abs(it - wanted) <= io.github.psd2live.rig.model.EPS_KEY }
				.takeIf { it >= 0 } ?: return false
		}
		val cell = grid.cells.firstOrNull { it.coordinate.contentEquals(coord) } ?: return false
		val current = when (val form = cell.form) {
			is io.github.psd2live.rig.model.WarpLatticeForm -> form.controlPoints
			is io.github.psd2live.rig.model.MeshDeltaForm -> form.positionDeltas
			else -> return false
		}
		if (current.size != points.size) return false
		return current.indices.all { i -> kotlin.math.abs(current[i] - points[i]) <= 1e-4f }
	}

	private fun applySceneLayerVisibility(scene: SceneState, layerVisibility: Map<String, Boolean>): SceneState {
		if (layerVisibility.isEmpty() || scene.meshes.isEmpty()) return scene
		fun resolveVisibility(lid: String?): Boolean? {
			if (lid == null) return null
			layerVisibility[lid]?.let { return it }
			val base = lid.substringBefore('#', "")
			return if (base.isNotEmpty() && base != lid) layerVisibility[base] else null
		}
		val partById = scene.parts.associateBy { it.id }
		val parentPartOf = HashMap<String, String?>()
		for (part in scene.parts) {
			for (child in part.children) {
				if (child is io.github.psd2live.document.scene.SceneChildRef.PartRef) {
					parentPartOf[child.id] = part.id
				}
			}
		}
		fun hoistedPartFor(startPartId: String?): String? {
			var target = startPartId
			var current = startPartId
			while (current != null) {
				val part = partById[current] ?: break
				if (!part.visible && part.id.startsWith("source-group:")) {
					target = parentPartOf[current]
				}
				current = parentPartOf[current]
			}
			return target
		}

		var changed = false
		val hoistedMoves = ArrayList<Triple<String, String?, String?>>() // (meshId, oldPartId, newPartId)
		val nextMeshes = scene.meshes.map { mesh ->
			val vis = resolveVisibility(mesh.layerId) ?: return@map mesh
			val nextPartId = if (vis) hoistedPartFor(mesh.partId) else mesh.partId
			if (vis == mesh.visible && nextPartId == mesh.partId) {
				mesh
			} else {
				changed = true
				if (nextPartId != mesh.partId) {
					hoistedMoves += Triple(mesh.id, mesh.partId, nextPartId)
				}
				mesh.copy(visible = vis, partId = nextPartId)
			}
		}
		if (!changed) return scene
		if (hoistedMoves.isEmpty()) return scene.copy(meshes = nextMeshes)

		val removedFromPart = HashMap<String, HashSet<String>>()
		val addedToPart = HashMap<String, MutableList<io.github.psd2live.document.scene.SceneChildRef>>()
		val addedToRoot = ArrayList<io.github.psd2live.document.scene.SceneChildRef>()
		for ((meshId, oldPartId, newPartId) in hoistedMoves) {
			if (oldPartId != null) {
				removedFromPart.getOrPut(oldPartId) { HashSet() } += meshId
			}
			val ref = io.github.psd2live.document.scene.SceneChildRef.MeshRef(meshId)
			if (newPartId != null) {
				addedToPart.getOrPut(newPartId) { ArrayList() } += ref
			} else {
				addedToRoot += ref
			}
		}
		val nextParts = scene.parts.map { part ->
			val removeIds = removedFromPart[part.id]
			val addRefs = addedToPart[part.id]
			if (removeIds == null && addRefs == null) return@map part
			val filtered = if (removeIds == null) part.children else part.children.filterNot {
				it is io.github.psd2live.document.scene.SceneChildRef.MeshRef && it.id in removeIds
			}
			part.copy(children = if (addRefs == null) filtered else filtered + addRefs)
		}
		val nextRootChildren = if (addedToRoot.isEmpty()) scene.rootChildren else scene.rootChildren + addedToRoot
		return scene.copy(meshes = nextMeshes, parts = nextParts, rootChildren = nextRootChildren)
	}

	fun buildPreview(
		analysis: PipelineAnalysis,
		config: PipelineConfig = PipelineConfig(),
		progress: ProgressListener = ProgressListener { _, _ -> },
		previousAtlas: PackedAtlas? = null,
	): RigPreviewModel = buildPreviewInputs(analysis, config, progress, ordinaryMaterials = false)

	internal fun buildOrdinaryPreview(
		source: SourceArt,
		config: PipelineConfig,
		progress: ProgressListener,
		previousAtlas: PackedAtlas? = null,
	): RigPreviewModel {
		val analysis = analyzeSource(source, config)
		return buildPreviewInputs(analysis, config, progress, ordinaryMaterials = true)
	}

	/** The standalone mesh export has static metadata and an empty modifier stack. */
	internal fun buildRawMeshExport(
		source: SourceArt,
		config: PipelineConfig,
		progress: ProgressListener = ProgressListener { _, _ -> },
	): RigPreviewModel {
		require(config.meshOnly && config.rigEdits == RigEditOverlay.Empty)
		val material = buildOrdinaryPreview(source, config.copy(generateDeformers = false), progress, previousAtlas = null)
		val rig = RigBuilder.meshExportLayout(material.rig, material.analysis, config, meshCache)
		val overlay = config.rigEdits.copy(modifierStack = io.github.psd2live.core.modifier.RigModifierStack().toJson())
		val explicit = config.copy(rigEdits = overlay)
		val built = rig.copy(modifierOutput = RigIrCompiler.compileAuthored(material.analysis, material.atlas, rig, explicit))
		return material.copy(rig = built, config = explicit, runtimeBundle = previewBundle(material.analysis, material.atlas, built, explicit))
	}

	/** Assemble standalone mesh motion directly from source when no structural deformers are requested. */
	internal fun buildRawWithoutDeformers(
		source: SourceArt,
		config: PipelineConfig,
		progress: ProgressListener,
	): RigPreviewModel {
		val analysis = analyzeSource(source, config)
		val atlas = packAnalysisAtlas(analysis, config)
		val base = RigBuilder.buildSourceWithoutDeformers(analysis, atlas, config, meshCache)
		val finished = base.withDrawOrderOverrides(config.drawOrderOverrides).withSeeThrough(SeeThroughLayers.Settings.of(config))
		return RigPreviewModel(
			analysis, atlas, finished, config,
			previewBundle(analysis, atlas, finished, config),
			PreviewRigSources.of(base, atlasBindingKey(analysis, atlas)),
		)
	}

	internal fun packAnalysisAtlas(analysis: PipelineAnalysis, config: PipelineConfig): PackedAtlas =
		RigBuildProfile.stage("pipeline: atlas layout") {
			AtlasEngine.packClassifiedLayers(
				layers = analysis.layers,
				config = config.atlas.config,
				mode = if (config.atlas.mode == AtlasMode.EXTERNAL) AtlasMode.AUTO else config.atlas.mode,
				overrides = config.atlas.overrides,
				existingPlan = config.atlas.plan,
			)
		}

	private fun buildPreviewInputs(
		analysis: PipelineAnalysis,
		config: PipelineConfig,
		progress: ProgressListener,
		ordinaryMaterials: Boolean,
	): RigPreviewModel {
		if (config.rigEdits.modifierStack != null) {
			return io.github.psd2live.core.modifier.RigModifierPipeline.build(this, analysis.source, config, progress, null)
		}
		val atlas = packAnalysisAtlas(analysis, config)
		val generated = if (ordinaryMaterials) {
			val pages = atlas.pages.filterNot { it.hasCanonicalPng }.distinct()
			if (pages.isNotEmpty()) {
				val encoding = FutureTask {
					RigBuildProfile.stage("modifier author: encode atlas pages") {
						pages.parallelStream().forEach { it.png }
					}
				}
				Thread.ofVirtual().name("psd2live-author-atlas").start(encoding)
				try {
					val base = if (RigBuilder.canBuildMaterials(config))
						RigBuilder.buildMaterials(analysis, atlas, config, meshCache)
					else RigBuilder.build(analysis, atlas, config, meshCache)
					try { encoding.get() } catch (f: ExecutionException) { throw f.cause ?: f }
					base
				} finally {
					encoding.cancel(true)
				}
			} else if (RigBuilder.canBuildMaterials(config)) {
				RigBuilder.buildMaterials(analysis, atlas, config, meshCache)
			} else {
				RigBuilder.build(analysis, atlas, config, meshCache)
			}
		} else {
			RigBuilder.build(analysis, atlas, config, meshCache)
		}
		val baseRig = if (ordinaryMaterials)
			io.github.psd2live.core.modifier.RigOrdinaryMaterials.of(generated, analysis, config.layerVisibility)
		else generated
		val rig = baseRig.withRigEdits(
			config.rigEdits,
			config.layerVisibility,
			config.drawOrderOverrides,
			SeeThroughLayers.Settings.of(config),
		)
		val runtimeBundle = previewBundle(analysis, atlas, rig, config, ordinaryMaterials || deferRuntimeBundles)
		return RigPreviewModel(
			analysis, atlas, rig, config, runtimeBundle,
			PreviewRigSources.of(baseRig, atlasBindingKey(analysis, atlas)),
		)
	}

	internal fun atlasBindingKey(analysis: PipelineAnalysis, atlas: PackedAtlas): String {
		val text = buildString {
			atlas.placementByLayerId.toSortedMap().forEach { (layer, placement) -> append("|p:").append(layer).append('=').append(placement) }
			atlas.pages.forEach { append("|page:").append(it.width).append('x').append(it.height) }
			analysis.layers.forEach { layer ->
				val s = layer.source
				append("|l:").append(s.id.raw).append(':').append(s.bounds).append(':').append(s.raster.width).append('x').append(s.raster.height)
			}
		}
		return java.security.MessageDigest.getInstance("SHA-256")
			.digest(text.encodeToByteArray())
			.joinToString("") { "%02x".format(it) }
	}

	internal fun bindingKey(source: SourceArt, config: PipelineConfig): String {
		val analysis = analyzeSource(source, config)
		val atlas = packAnalysisAtlas(analysis, config)
		return atlasBindingKey(analysis, atlas)
	}

	fun rebuildPreview(
		current: RigPreviewModel,
		config: PipelineConfig,
		progress: ProgressListener = ProgressListener { _, _ -> },
	): RigPreviewModel = buildPreview(current.analysis.source, config, progress, current.atlas)

	internal fun globalMeshControlsChanged(before: PipelineConfig, config: PipelineConfig) =
		before.meshSpacing != config.meshSpacing || before.meshOuterMargin != config.meshOuterMargin ||
			before.meshEdgeMode != config.meshEdgeMode || before.meshEdgeWidth != config.meshEdgeWidth ||
			before.meshMaxEdgeDistance != config.meshMaxEdgeDistance || before.meshInteriorDensity != config.meshInteriorDensity ||
			before.meshFillAlgorithm != config.meshFillAlgorithm || before.meshSuppressBoundaryDiagonals != config.meshSuppressBoundaryDiagonals ||
			before.meshFillParameters != config.meshFillParameters || before.meshUnits != config.meshUnits ||
			before.meshTrace != config.meshTrace || before.meshWrap != config.meshWrap ||
			before.meshAlphaCoverage != config.meshAlphaCoverage || before.alphaThreshold != config.alphaThreshold

	internal fun meshSettingsChangedDrawableIds(current: RigPreviewModel, config: PipelineConfig): Set<String> {
		val globalSettingsChanged = globalMeshControlsChanged(current.config, config) ||
			current.config.meshOnly != config.meshOnly ||
			current.config.mouthOutlineEnabled != config.mouthOutlineEnabled ||
			current.config.layerOverrides != config.layerOverrides
		val layersByMesh = current.rig.puppet.drawables.filter { it.mesh != null }.associate {
			it.id.raw to (current.rig.layerIdByDrawableId[it.id.raw] ?: it.id.raw)
		}
		return layersByMesh.filterValues { layerId ->
			globalSettingsChanged || current.config.meshOverrides[layerId] != config.meshOverrides[layerId]
		}.keys
	}

	/** Fast incremental update for physics, motions and sidecars without re-analyzing or re-packing. */
	fun updateRuntimeBundle(
		current: RigPreviewModel,
		config: PipelineConfig,
		baseName: String = "psd2live-preview",
		progress: ProgressListener = ProgressListener { _, _ -> },
	): RigPreviewModel {
		val (runtimeBundle, _) = buildRuntimeBundle(baseName, current.analysis, current.atlas, current.rig, config)
		return current.copy(config = config, runtimeBundle = runtimeBundle)
	}

	/** Incremental update for rig overlay changes on the cached base rig. */
	internal fun updateRigEdits(
		current: RigPreviewModel,
		config: PipelineConfig,
		baseName: String = "psd2live-preview",
		stored: AuthoredRig? = null,
	): RigPreviewModel {
		if (config.rigEdits.modifierStack != null || current.config.rigEdits.modifierStack != null)
			return buildPreview(current.analysis.source, config, previousAtlas = current.atlas)
		val rig = stored?.finished(config.rigEdits, config.layerVisibility, config.drawOrderOverrides, SeeThroughLayers.Settings.of(config))
			?: current.baseRig.withRigEdits(config.rigEdits, config.layerVisibility, config.drawOrderOverrides, SeeThroughLayers.Settings.of(config))
		val (runtimeBundle, _) = buildRuntimeBundle(baseName, current.analysis, current.atlas, rig, config)
		return current.copy(rig = rig, config = config, runtimeBundle = runtimeBundle)
	}

	fun sameArt(a: SourceArt, b: SourceArt, ignoredOpacity: Set<String> = emptySet()): Boolean {
		if (a === b || a == b) return true
		if (a.widthPx != b.widthPx || a.heightPx != b.heightPx || a.groups != b.groups || a.layers.size != b.layers.size) return false
		return a.layers.indices.all { i ->
			val x = a.layers[i]; val y = b.layers[i]
			x === y || x == y || (x is io.github.psd2live.document.WorkspaceSourceLayer && y is io.github.psd2live.document.WorkspaceSourceLayer &&
				(x.copy(layerTransform = null) == y.copy(layerTransform = null) ||
					(x.id.raw in ignoredOpacity && x.copy(layerTransform = null, opacity = y.opacity) == y.copy(layerTransform = null))))
		}
	}

	fun canFastUpdateRig(
		current: RigPreviewModel?,
		source: SourceArt,
		config: PipelineConfig,
		ignoredOpacity: Set<String> = emptySet(),
	): Boolean {
		if (current == null) return false
		if (config.rigEdits.modifierStack != null || current.config.rigEdits.modifierStack != null) return false
		if (!sameArt(current.analysis.source, source, ignoredOpacity)) return false
		if (current.config.rigEdits.skeleton != config.rigEdits.skeleton) return false
		return current.config.copy(rigEdits = config.rigEdits) == config
	}

	fun export(
		model: RigPreviewModel,
		sourceName: String,
		outputDirectory: Path,
		progress: ProgressListener = ProgressListener { _, _ -> },
		allowMissingPlugins: Boolean = false,
		sceneAssets: AssetPool? = null,
		sceneState: SceneState? = null,
		atlasState: AtlasState? = null,
	): PipelineResult {
		if (!allowMissingPlugins) {
			model.config.rigEdits.modifierStack?.let {
				io.github.psd2live.core.modifier.ModifierPluginCatalog.requireAvailable(
					io.github.psd2live.core.modifier.RigModifierStack.fromJson(it),
				)
			}
		}
		val (analysis, atlas, rig, config) = model
		val baseName = safeBaseName(sourceName.substringBeforeLast('.'))
		val generatedLabel = tr("validation.generated")
		val neutralRig = RigIntegrityValidator.validateNeutralPose(generatedLabel, rig.puppet, rig.sourceBoundsByDrawableId)
		val generatedAngleWarnings = RigIntegrityValidator.validateHeadAnglePoses(generatedLabel, rig.puppet, neutralRig.boundsByDrawableId)
		val generatedWarpWarnings = RigIntegrityValidator.validateDirectionalWarpDimensions(generatedLabel, rig.puppet)
		progress.update(tr("progress.keyforms"), 0.58)
		val physics = PhysicsCatalog.active(model)
		val cleaned = io.github.psd2live.core.interior.InteriorLifecycle.exportModel(rig.puppet, config.rigEdits, physics)
		val idWarnings = RigIdCheck.checked(generatedLabel, cleaned)
		val restPose = RigIrCompiler.restPoseOf(rig, config).mapKeys { ParameterId(it.key) }
		val exportPuppet = restMeshesToCanvasSpaceRig(cleaned, restPose)
		val outputRoot = outputDirectory.toAbsolutePath().normalize()
		Files.createDirectories(outputRoot)
		val files = mutableListOf<ExportedFile>()
		val warnings = (analysis.warnings + rig.warnings + idWarnings + neutralRig.warnings + generatedAngleWarnings + generatedWarpWarnings +
			io.github.psd2live.core.interior.InteriorLifecycle.warnings(rig.puppet, config.rigEdits)).toMutableList()
		val hasGeneratedOverlays = rig.seeThroughCopies.isNotEmpty() ||
			rig.seeThroughWindows.isNotEmpty() ||
			rig.puppet.surfaceSlices.isNotEmpty() ||
			(config.rigEdits.modifierStack == null && (
				config.rigEdits.swingEdits.isNotEmpty() ||
					config.rigEdits.simEdits.isNotEmpty() ||
					config.rigEdits.interiorEffects.isNotEmpty() ||
					config.rigEdits.skeleton?.enabled == true
				))
		val directSceneExport = sceneAssets != null && sceneState != null && sceneState.meshes.isNotEmpty() &&
			rig.modifierOutput == null && !hasGeneratedOverlays
		val directAtlasOutput = if (directSceneExport && (config.exportMoc3 || config.exportCmo3)) {
			atlasOutputFromPreview(model, requireNotNull(sceneAssets), requireNotNull(sceneState), atlasState ?: config.atlas)
		} else null
		if (config.exportMoc3) {
			val (runtimeBundle, runtimeReport) = if (directAtlasOutput != null) {
				val compiled = RigIrCompiler.compileScene(
					assets = requireNotNull(sceneAssets),
					scene = requireNotNull(sceneState),
					atlasOutput = directAtlasOutput,
					rigEdits = config.rigEdits,
					config = config,
					tileArt = false,
				)
				val bundle = io.github.psd2live.targets.cubism.Moc3Target.bundle(compiled, moc3ExportOptions(baseName, config))
				validateBundle(bundle)
				val manifest = bundle.files.single { it.name.endsWith(".model3.json") }.name
				CubismRuntimeBundle(manifest, bundle.files.map { CubismRuntimeAsset(it.name, it.bytes) }) to bundle.report
			} else {
				buildRuntimeBundle(baseName, analysis, atlas, rig, config, validate = true, preview = false)
			}
			for (file in runtimeBundle.assets) files += writeContained(outputRoot, file.path, file.bytes)
			warnings += runtimeReport.notices.map { noticeText("MOC3", it) }
			val mocBytes = runtimeBundle.assets.first { it.path.endsWith(".moc3") }.bytes
			val reimported = RigIrMapper.fromIr(Moc3Import.fromMocDocument(Moc3.read(mocBytes), null))
			warnings += validateRigShape("MOC3", exportPuppet, reimported)
			val moc3Label = tr("validation.moc3Readback")
			val mocNeutral = RigIntegrityValidator.validateNeutralPose(moc3Label, reimported, rig.sourceBoundsByDrawableId)
			warnings += mocNeutral.warnings
			warnings += RigIntegrityValidator.validateHeadAnglePoses(moc3Label, reimported, mocNeutral.boundsByDrawableId)
			warnings += RigIntegrityValidator.validateDirectionalWarpDimensions(moc3Label, reimported)
		}
		progress.update(tr("progress.exportMoc3"), 0.77)

		if (config.exportCmo3) {
			val ir = if (directAtlasOutput != null) {
				RigIrCompiler.compileScene(
					assets = requireNotNull(sceneAssets),
					scene = requireNotNull(sceneState),
					atlasOutput = directAtlasOutput,
					rigEdits = config.rigEdits,
					config = config,
					tileArt = true,
				)
			} else {
				RigIrCompiler.compile(analysis, atlas, rig, config, tileArt = true)
			}
			val divisions = io.github.psd2live.core.scene.SceneBezierEdits.divisionsMap(rig.puppet)
			val cmo3 = io.github.psd2live.targets.cubism.Cmo3Target { BezierWarp.configureEditor(it, config.rigEdits, divisions) }
			val cmo3Options = io.github.psd2live.format.compile.ExportOptions(baseName, settings = mapOf("clips" to config.exportCan3.toString()))
			val converted = cmo3.convert(ir, cmo3Options)
			val bytes = Cmo3.write(converted.model)
			files += writeContained(outputRoot, "$baseName.cmo3", bytes)
			warnings += converted.report.notices.map { noticeText("CMO3", it) }
			cmo3.textureLossSummary(ir, cmo3Options)?.let { warnings += "CMO3: $it" }
			cmo3.can3(ir, cmo3Options, converted)?.let { files += writeContained(outputRoot, "$baseName.can3", it) }
			warnings += cmo3.can3Losses(ir, cmo3Options).map { "CAN3: ${it.objectId}: ${it.note}" }
			val source = Cmo3.read(bytes).root as? CModelSource ?: error(tr("error.cmo3Root"))
			val reimported = RigIrMapper.fromIr(Cmo3Import.fromModelSource(source))
			warnings += validateRigShape("CMO3", RigIrMapper.fromIr(converted.ir), reimported)
			val cmo3Label = tr("validation.cmo3Readback")
			val cmoNeutral = RigIntegrityValidator.validateNeutralPose(cmo3Label, reimported, rig.sourceBoundsByDrawableId)
			warnings += cmoNeutral.warnings
			warnings += RigIntegrityValidator.validateHeadAnglePoses(cmo3Label, reimported, cmoNeutral.boundsByDrawableId)
			warnings += RigIntegrityValidator.validateDirectionalWarpDimensions(cmo3Label, reimported)
		}
		progress.update(tr("progress.exportCmo3"), 0.91)

		if (config.exportJson) {
			val report = projectReport(baseName, analysis, rig.copy(puppet = cleaned), atlas, config, physics.map { it.id }, warnings)
			Json.parseToJsonElement(report)
			files += writeContained(outputRoot, "$baseName.psd2live.json", report.encodeToByteArray())
		}
		progress.update(tr("progress.validated"), 1.0)
		return PipelineResult(analysis, files, warnings, model)
	}

	internal fun previewBundle(
		analysis: PipelineAnalysis,
		atlas: PackedAtlas,
		rig: BuiltRig,
		config: PipelineConfig,
		defer: Boolean = deferRuntimeBundles,
	): CubismRuntimeBundle {
		val build = { RigBuildProfile.stage("pipeline: runtime bundle") { buildRuntimeBundle("psd2live-preview", analysis, atlas, rig, config).first } }
		return if (defer) CubismRuntimeBundle.deferred(build) else build()
	}

	internal fun buildRuntimeBundle(
		baseName: String,
		analysis: PipelineAnalysis,
		atlas: PackedAtlas,
		rig: BuiltRig,
		config: PipelineConfig,
		validate: Boolean = validatesPreviewBundles(),
		preview: Boolean = true,
	): Pair<CubismRuntimeBundle, ExportReport> {
		val textures = if (preview && (rig.modifierOutput == null || !atlas.pages.all { it.hasCanonicalPng })) atlas.forPreview() else atlas
		val compiled = RigIrCompiler.compile(analysis, textures, rig, config)
		val ir = if (preview) compiled.copy(advanced = compiled.advanced.copy(pose = null)) else compiled
		val bundle = io.github.psd2live.targets.cubism.Moc3Target.bundle(ir, moc3ExportOptions(baseName, config))
		if (validate) validateBundle(bundle)
		val manifest = bundle.files.single { it.name.endsWith(".model3.json") }.name
		return CubismRuntimeBundle(manifest, bundle.files.map { CubismRuntimeAsset(it.name, it.bytes) }) to bundle.report
	}

	internal fun moc3ExportOptions(baseName: String, config: PipelineConfig): io.github.psd2live.format.compile.ExportOptions {
		val pixelsPerUnit = config.exportPixelsPerUnit?.takeIf { it > 0f }
		return io.github.psd2live.format.compile.ExportOptions(baseName, settings = buildMap {
			put("hidden_parts", config.exportHiddenParts.toString()); put("hidden_meshes", config.exportHiddenDrawables.toString())
			put("guide_parts", config.exportGuideImageParts.toString()); put("physics", config.exportIncludePhysics.toString())
			put("user_data", config.exportIncludeUserData.toString()); put("display_info", config.exportIncludeDisplayInfo.toString())
			pixelsPerUnit?.let { put("pixels_per_unit", it.toString()) }
		})
	}

	internal fun validatesPreviewBundles(): Boolean =
		System.getProperty("psd2live.validatePreviewBundles")?.toBooleanStrictOrNull() ?: PSD2LivePipeline::class.java.desiredAssertionStatus()

	private fun validateBundle(bundle: Moc3Sidecars.Bundle) {
		val byName = bundle.files.associateBy { it.name }
		require(byName.size == bundle.files.size) { tr("error.bundleDuplicate") }
		val manifestFile = bundle.files.single { it.name.endsWith(".model3.json") }
		val manifest = Moc3.readModel3(manifestFile.bytes.decodeToString())
		val references = buildList {
			add(manifest.fileReferences.moc)
			addAll(manifest.fileReferences.textures)
			manifest.fileReferences.physics?.let(::add)
			manifest.fileReferences.pose?.let(::add)
			manifest.fileReferences.userData?.let(::add)
			manifest.fileReferences.displayInfo?.let(::add)
			manifest.fileReferences.expressions.orEmpty().forEach { add(it.file) }
			manifest.fileReferences.motions.orEmpty().values.flatten().forEach { add(it.file) }
		}
		val missing = references.filterNot(byName::containsKey)
		require(missing.isEmpty()) { tr("error.bundleMissing", missing.joinToString()) }
		manifest.fileReferences.displayInfo?.let { Moc3.readCdi3(byName.getValue(it).bytes.decodeToString()) }
		manifest.fileReferences.physics?.let { Moc3.readPhysics3(byName.getValue(it).bytes.decodeToString()) }
		(manifest.fileReferences.motions.orEmpty().values.flatten().map { it.file } + manifest.fileReferences.expressions.orEmpty().map { it.file } +
			listOfNotNull(manifest.fileReferences.pose)).forEach { Json.parseToJsonElement(byName.getValue(it).bytes.decodeToString()) }
	}

	private fun validateRigShape(label: String, expected: PuppetModel, actual: PuppetModel): List<String> {
		val warnings = mutableListOf<String>()
		fun <T> checkSame(kind: String, left: Set<T>, right: Set<T>) {
			if (left != right) warnings += tr("error.rigShape", label, kind, left - right, right - left)
		}
		checkSame(tr("validation.parameter"), expected.parameters.map { it.id.raw }.toSet(), actual.parameters.map { it.id.raw }.toSet())
		checkSame(tr("validation.deformer"), expected.deformers.map { it.id.raw }.toSet(), actual.deformers.map { it.id.raw }.toSet())
		checkSame(tr("validation.drawable"), expected.drawables.map { it.id.raw }.toSet(), actual.drawables.map { it.id.raw }.toSet())
		return warnings
	}

	private fun writeContained(root: Path, relativeName: String, bytes: ByteArray): ExportedFile {
		val target = root.resolve(relativeName.replace('/', java.io.File.separatorChar)).normalize()
		require(target.startsWith(root)) { tr("error.outputEscapesRoot", relativeName) }
		Files.createDirectories(target.parent)
		Files.write(target, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
		return ExportedFile(target, bytes.size.toLong())
	}

	private fun safeBaseName(raw: String): String = raw
		.replace(Regex("[^A-Za-z0-9._-]+"), "_")
		.trim('_', '.')
		.ifEmpty { "model" }

	private fun noticeText(format: String, notice: ExportNotice): String =
		when (notice) {
			is ExportNotice.MissingSourceArt -> tr("warning.sourceArtRebuilt", format, notice.pageCount)
			else -> tr("warning.exportNotice", format, notice)
		}

	private fun projectReport(
		baseName: String,
		analysis: PipelineAnalysis,
		rig: BuiltRig,
		atlas: PackedAtlas,
		config: PipelineConfig,
		physicsIds: List<String>,
		warnings: List<String>,
	): String {
		fun quote(value: String): String = buildString {
			append('"')
			for (character in value) when (character) {
				'"' -> append("\\\"")
				'\\' -> append("\\\\")
				'\n' -> append("\\n")
				'\r' -> append("\\r")
				'\t' -> append("\\t")
				else -> append(character)
			}
			append('"')
		}
		val layerEntries = if (analysis.layers.isNotEmpty()) {
			analysis.layers.map { layer ->
				"    {\"source\":${quote(layer.source.name)},\"type\":${quote(layer.semantic.type.name.lowercase())},\"tag\":${quote(layer.semantic.tag.canonicalName)},\"side\":${quote(layer.semantic.side.name)},\"parameter\":${quote(layer.semantic.parameter)},\"switchId\":${layer.semantic.switchId},\"drawable\":${quote(rig.puppet.drawables.firstOrNull { it.name == layer.source.name }?.id?.raw ?: "")}}"
			}
		} else {
			rig.puppet.drawables.map { drawable ->
				"    {\"source\":${quote(drawable.name)},\"type\":\"art\",\"tag\":\"unknown\",\"side\":\"CENTER\",\"parameter\":\"\",\"switchId\":0,\"drawable\":${quote(drawable.id.raw)}}"
			}
		}
		val layers = layerEntries.joinToString(",\n")
		val physicsEnabled = if (config.rigEdits.modifierStack == null) config.generatePhysics && !config.meshOnly else physicsIds.isNotEmpty()
		val useFrontHair = PhysicsGenerator.FRONT_HAIR_ID in physicsIds
		val useBackHair = PhysicsGenerator.BACK_HAIR_ID in physicsIds
		val useEyeJelly = PhysicsGenerator.EYE_JELLY_ID in physicsIds
		return """
		{
		  "version": 1,
		  "model": ${quote(baseName)},
		  "generator": "PSD2Live ${AppVersion.value}",
		  "runtimeTarget": ${quote(rig.puppet.runtimeTarget.name)},
		  "mocVersion": ${rig.puppet.runtimeTarget.mocVersionRig().byteValue},
		  "cmo3TargetVersionNo": ${rig.puppet.runtimeTarget.cmo3TargetVersionNoRig()},
		  "cmo3FileFormatVersion": ${quote(rig.puppet.runtimeTarget.cmo3FileFormatVersionRig())},
		  "canvas": {"width":${analysis.source.widthPx},"height":${analysis.source.heightPx}},
		  "config": {"atlasSize":${config.atlasSize},"meshSpacing":${config.meshSpacing},"headTurnStrength":${config.headTurnStrength},"bodyStrength":${config.bodyStrength},"meshOnly":${config.meshOnly},"generateDeformers":${config.generateDeformers},"exportMotions":${config.exportMotions}},
		  "faceRig": {"algorithm":"perspective-parallelogram-nine-pose-v2","angleX":[-45,0,45],"angleY":[-30,0,30],"initialAngleZ":${rig.initialHeadAngleZ},"centerX":${rig.faceCenterX},"centerY":${rig.faceCenterY},"radiusX":${rig.faceRadiusX},"radiusY":${rig.faceRadiusY}},
		  "deformerHierarchy": {"head":"DeformHeadContainer","face":"DeformFaceNinePose","frontHair":["DeformHairFrontFollow","DeformHairFrontPhysics"],"backHair":["DeformHairBackFollow","DeformHairBackPhysics"]},
		  "physics": {"enabled":$physicsEnabled,"frontHair":$useFrontHair,"backHair":$useBackHair,"eyeJelly":$useEyeJelly,"groups":[${physicsIds.joinToString(",") { quote(it) }}]},
		  "summary": {"layers":${layerEntries.size},"drawables":${rig.puppet.drawables.size},"deformers":${rig.puppet.deformers.size},"parameters":${rig.puppet.parameters.size},"atlasPages":${atlas.pages.size}},
		  "layers": [
		$layers
		  ],
		  "warnings": [${warnings.joinToString(",") { quote(it) }}]
		}
		""".trimIndent()
	}
}
