/** Reconciles recomposed atlas pages and tile placements back into a CMO3 graph. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TilePlacement
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3GraphEditor
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Model
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDrawableSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureAtlas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInputExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_ModelImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_TextureAtlasRegion
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTransform2
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ModelImageEntry
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.internal.composeAffine
import io.github.psd2live.targets.cubism.internal.inversePlacementAffine
import io.github.psd2live.targets.cubism.internal.placementAffine
import io.github.psd2live.targets.cubism.internal.tileLineageRoot
import java.util.IdentityHashMap

internal class Cmo3AtlasWebLowering(
	private val target: Cmo3Model,
	private val modelSource: CModelSource,
	private val baseline: RigIR,
	private val edited: RigIR,
	private val editor: Cmo3GraphEditor,
	private val tileRasters: (String) -> RasterImage? = { null },
	private val nowMillis: Long = 0L,
) {
	class Result(
		val pagesRecomposed: Boolean,
		val pruneNeeded: Boolean,
		val mintedBindings: Map<String, Cmo3DrawableTextureBinding> = emptyMap(),
		val reconciledTileIds: Set<String> = emptySet(),
	) {
		companion object {
			val Declined: Result = Result(pagesRecomposed = false, pruneNeeded = false)
		}
	}

	private class RetargetCandidate(
		val source: CArtMeshSource,
		val region: CTextureInput_TextureAtlasRegion,
		val input: CAffine,
		val tileId: String,
	)

	private class PackInCandidate(
		val source: CArtMeshSource,
		val extension: CTextureInputExtension,
		val tileId: String,
	)

	fun reconcile(recomposedPages: List<Cmo3Conversion.AtlasPage>): Result {
		if (recomposedPages.isEmpty()) {
			return Result.Declined
		}
		val textureManager = modelSource.textureManager as? CTextureManager ?: return Result.Declined
		val atlasList = mutableGraphListOf(textureManager._textureAtlases) ?: return Result.Declined
		if (atlasList.any { member -> member !is CTextureAtlas }) {
			return Result.Declined
		}
		val newPageCount = edited.textures.pages.size
		if (recomposedPages.size != newPageCount) {
			return Result.Declined
		}

		val web = indexAtlasWeb(textureManager)
		val siteByTileId = web.siteByTileId
		val strayEntryAtlasIndices = web.strayEntryAtlasIndices
		val canvasAffineByTileId = HashMap(web.canvasAffineByTileId)
		val modelImageByTileId = HashMap<String, CModelImage>(web.modelImageByTileId)
		val retainedWeb = Cmo3RetainedLayerWeb(target, textureManager, editor, edited, tileRasters, nowMillis)

		val baselinePlacementByTileId = baseline.textures.tiles.associateBy({ tile -> tile.id.tileLineageRoot() }, { tile -> tile.placement })
		val editedTileIds = HashSet<String>()
		val changedPlacementByTileId = HashMap<String, Pair<TilePlacement?, TilePlacement>>()
		val boundTileIds = edited.meshes.mapNotNullTo(HashSet()) { mesh -> mesh.tile?.tileLineageRoot() }
		val moves = ArrayList<Pair<AtlasEntrySite, TilePlacement>>()
		val packOuts = ArrayList<AtlasEntrySite>()
		val packInPlacementByTileId = LinkedHashMap<String, TilePlacement>()
		val rewriteJobs = ArrayList<Cmo3RetainedLayerWeb.RewriteJob>()
		val mintJobs = ArrayList<Cmo3RetainedLayerWeb.MintJob>()
		for (tile in edited.textures.tiles) {
			val tileId = tile.id.tileLineageRoot()
			editedTileIds.add(tileId)
			val newPlacement = tile.placement
			val site = siteByTileId[tileId]
			val modelImage = modelImageByTileId[tileId]
			if (modelImage == null) {
				val job = retainedWeb.mintJobFor(tile)
				if (job != null) {
					mintJobs.add(job)
					canvasAffineByTileId[tileId] = job.canvasAffine
				} else if (newPlacement != null) {
					return Result.Declined
				}
			} else if (tile.replaces != null) {
				val job = retainedWeb.rewriteJobFor(tile, modelImage) ?: return Result.Declined
				rewriteJobs.add(job)
				canvasAffineByTileId[tileId] = job.canvasAffine
			}
			if (newPlacement == null) {
				if (site != null) {
					if (tileId in boundTileIds) {
						return Result.Declined
					}
					packOuts.add(site)
				}
				continue
			}
			if (site == null) {
				if (canvasAffineByTileId[tileId] == null) {
					return Result.Declined
				}
				if (newPlacement.page !in 0 until newPageCount || inversePlacementAffine(newPlacement) == null) {
					return Result.Declined
				}
				packInPlacementByTileId[tileId] = newPlacement
				continue
			}
			if (newPlacement.page !in 0 until newPageCount) {
				return Result.Declined
			}
			if (canvasAffineByTileId[tileId] == null || inversePlacementAffine(newPlacement) == null) {
				return Result.Declined
			}
			val oldPlacement = baselinePlacementByTileId[tileId]
			if (oldPlacement != newPlacement) {
				changedPlacementByTileId[tileId] = oldPlacement to newPlacement
			}
			if (newPlacement.page != site.atlasIndex) {
				moves.add(site to newPlacement)
			}
		}
		for (atlasIndex in strayEntryAtlasIndices) {
			if (atlasIndex >= newPageCount) {
				return Result.Declined
			}
		}
		for ((tileId, site) in siteByTileId) {
			if (tileId !in editedTileIds && site.atlasIndex >= newPageCount) {
				return Result.Declined
			}
		}

		val artMeshes =
			Cmo3Import.elementsOf((modelSource.drawableSourceSet as? CDrawableSourceSet)?._sources)
				.filterIsInstance<CArtMeshSource>()
		val editedDrawableIds = edited.meshes.mapTo(HashSet()) { mesh -> mesh.id }
		val fileDrawableIds = HashSet<String>()
		val meshByDrawableId = HashMap<String, CArtMeshSource>()
		val candidates = ArrayList<RetargetCandidate>()
		val packInCandidates = ArrayList<PackInCandidate>()
		val existingTextureByAtlasIndex = HashMap<Int, GTexture2D>()
		for (mesh in artMeshes) {
			val drawableId = Cmo3Import.idStrOf(mesh.id) ?: continue
			fileDrawableIds.add(drawableId)
			val texture = mesh.texture as? GTexture2D
			if (texture != null) {
				val sampled = texture.srcImageResource
				for ((atlasIndex, member) in atlasList.withIndex()) {
					if ((member as CTextureAtlas).cachedAtlasImage === sampled) {
						existingTextureByAtlasIndex.putIfAbsent(atlasIndex, texture)
					}
				}
			}
			if (drawableId !in editedDrawableIds) {
				continue
			}
			meshByDrawableId[drawableId] = mesh
			val extension =
				Cmo3Import.elementsOf(mesh._extensions).filterIsInstance<CTextureInputExtension>().firstOrNull() ?: continue
			val tileId =
				Cmo3Import.uuidOf(
					Cmo3Import.elementsOf(extension._textureInputs)
						.filterIsInstance<CTextureInput_ModelImage>()
						.firstOrNull()
						?._modelImageGuid,
				) ?: continue
			val region =
				Cmo3Import.elementsOf(extension._textureInputs)
					.filterIsInstance<CTextureInput_TextureAtlasRegion>()
					.firstOrNull()
			if (tileId in packInPlacementByTileId) {
				if (region != null) {
					return Result.Declined
				}
				packInCandidates.add(PackInCandidate(mesh, extension, tileId))
				continue
			}
			if (tileId !in changedPlacementByTileId) {
				continue
			}
			if (region == null) {
				return Result.Declined
			}
			val input = region.inputImageLocalToCanvasTransform as? CAffine ?: return Result.Declined
			candidates.add(RetargetCandidate(mesh, region, input, tileId))
		}
		for (tileId in packInPlacementByTileId.keys) {
			val editedBound = edited.meshes.count { mesh -> mesh.tile?.tileLineageRoot() == tileId && mesh.id in fileDrawableIds }
			val found = packInCandidates.count { candidate -> candidate.tileId == tileId }
			if (editedBound != found) {
				return Result.Declined
			}
		}

		val reconciledTileIds = HashSet<String>()
		rewriteJobs.mapTo(reconciledTileIds) { job -> job.tileId }
		mintJobs.mapTo(reconciledTileIds) { job -> job.tileId }

		val applied = retainedWeb.apply(rewriteJobs, mintJobs)
		modelImageByTileId.putAll(applied.modelImageByTileId)
		for (drawable in edited.meshes) {
			val mesh = meshByDrawableId[drawable.id] ?: continue
			val editedTileId = drawable.tile ?: continue
			if (editedTileId.tileLineageRoot() !in reconciledTileIds) {
				continue
			}
			val raster = tileRasters(editedTileId) ?: continue
			retainedWeb.replaceDrawableIcons(mesh, raster, Cmo3Icons.artUvsOf(edited, drawable))
		}

		val oldEntryHalfByTileId = HashMap<String, FloatArray>()
		for (tileId in changedPlacementByTileId.keys) {
			val entryHalf = siteByTileId.getValue(tileId).entry.atlasLocalToCanvasTransform as? CAffine ?: continue
			oldEntryHalfByTileId[tileId] = entryHalf.toAffineArray()
		}
		val oldInputByRegion = IdentityHashMap<CTextureInput_TextureAtlasRegion, FloatArray>()
		for (candidate in candidates) {
			if (candidate.region !in oldInputByRegion) {
				oldInputByRegion[candidate.region] = candidate.input.toAffineArray()
			}
		}

		val retainedCount = minOf(atlasList.size, newPageCount)
		for (pageIndex in 0 until retainedCount) {
			val atlas = atlasList[pageIndex] as CTextureAtlas
			val page = recomposedPages[pageIndex]
			val resource = atlas.cachedAtlasImage as? CImageResource ?: return Result.Declined
			if (resource.imageFileBuf == null) {
				return Result.Declined
			}
			target.replaceLayerPng(resource, page.pngBytes)
			if (resource.width != page.width || resource.height != page.height) {
				resource.width = page.width
				resource.height = page.height
				atlas.width = page.width
				atlas.height = page.height
				atlas.cachedImageManager = Cmo3ImageChainBuilder.paddedCacheManager(resource, page.width, page.height)
			}
		}

		val mintedTextureByAtlasIndex = HashMap<Int, GTexture2D>()
		for (pageIndex in atlasList.size until newPageCount) {
			val page = recomposedPages[pageIndex]
			val path = target.nextImageFileBufPath()
			val resource = Cmo3ImageChainBuilder.pageImageResource(path, page.width, page.height, page.pngBytes.size)
			target.addLayerPng(resource, page.pngBytes)
			val atlas = Cmo3ImageChainBuilder.pageAtlas(pageIndex, page.width, page.height, resource)
			atlasList.add(atlas)
			mintedTextureByAtlasIndex[pageIndex] = Cmo3ImageChainBuilder.pageTexture(atlas.name, resource)
		}

		for ((site, newPlacement) in moves) {
			val destination = atlasList[newPlacement.page] as CTextureAtlas
			mutableGraphListOf(site.atlas.modelImages)?.remove(site.entry)
			mutableGraphListOf(destination.modelImages)?.add(site.entry)
			site.entry.atlas = destination
		}

		for (site in packOuts) {
			mutableGraphListOf(site.atlas.modelImages)?.remove(site.entry)
		}

		fun pageTextureFor(pageIndex: Int): GTexture2D {
			mintedTextureByAtlasIndex[pageIndex]?.let { minted -> return minted }
			return existingTextureByAtlasIndex.getOrPut(pageIndex) {
				val atlas = atlasList[pageIndex] as CTextureAtlas
				Cmo3ImageChainBuilder.pageTexture(atlas.name, atlas.cachedAtlasImage as CImageResource)
			}
		}

		for ((tileId, newPlacement) in packInPlacementByTileId) {
			val destination = atlasList[newPlacement.page] as CTextureAtlas
			val modelImage = modelImageByTileId.getValue(tileId)
			val canvasAffine = canvasAffineByTileId.getValue(tileId)
			val entryHalf =
				checkNotNull(atlasLocalToCanvasFor(canvasAffine, newPlacement)) {
					"pack-in tile '$tileId' lost its composition after validation"
				}
			val entry =
				Cmo3ImageChainBuilder.packedEntry(
					atlas = destination,
					modelImageGuid = modelImage.guid,
					atlasLocalToCanvas = affineOf(entryHalf),
					packing = Cmo3ImageChainBuilder.writePacking(GTransform2(), newPlacement),
				)
			mutableGraphListOf(destination.modelImages)?.add(entry)
		}

		var deletedAny = false
		for (pageIndex in atlasList.size - 1 downTo newPageCount) {
			val atlas = atlasList[pageIndex] as CTextureAtlas
			check(Cmo3Import.elementsOf(atlas.modelImages).filterIsInstance<ModelImageEntry>().isEmpty()) {
				"atlas $pageIndex still holds entries after the membership reconcile"
			}
			(atlas.cachedAtlasImage as? CImageResource)?.let { resource -> target.removeLayerPng(resource) }
			atlasList.removeAt(pageIndex)
			deletedAny = true
		}

		for (candidate in candidates) {
			val (oldPlacement, newPlacement) = changedPlacementByTileId.getValue(candidate.tileId)
			val site = siteByTileId.getValue(candidate.tileId)
			if (newPlacement.page != site.atlasIndex) {
				val destination = atlasList[newPlacement.page] as CTextureAtlas
				candidate.source.texture = pageTextureFor(newPlacement.page)
				candidate.region.textureAtlasGuid = destination.guid
			}
			val canvasAffine = canvasAffineByTileId.getValue(candidate.tileId)
			val snapshotInput = oldInputByRegion.getValue(candidate.region)
			val entryOldHalf = oldEntryHalfByTileId[candidate.tileId]
			val newInput =
				if (entryOldHalf != null && snapshotInput.contentEquals(entryOldHalf)) {
					atlasLocalToCanvasFor(canvasAffine, newPlacement)
				} else if (oldPlacement != null) {
					inversePlacementAffine(newPlacement)?.let { inverseNew ->
						composeAffine(composeAffine(snapshotInput, placementAffine(oldPlacement)), inverseNew)
					}
				} else {
					atlasLocalToCanvasFor(canvasAffine, newPlacement)
				}
			checkNotNull(newInput) { "tile '${candidate.tileId}' lost its input re-fit after validation" }
			candidate.input.setFromAffineArray(newInput)
		}

		for (candidate in packInCandidates) {
			val newPlacement = packInPlacementByTileId.getValue(candidate.tileId)
			val destination = atlasList[newPlacement.page] as CTextureAtlas
			val inputAffine =
				checkNotNull(atlasLocalToCanvasFor(canvasAffineByTileId.getValue(candidate.tileId), newPlacement)) {
					"pack-in tile '${candidate.tileId}' lost its input re-fit after validation"
				}
			candidate.source.texture = pageTextureFor(newPlacement.page)
			val region =
				CTextureInput_TextureAtlasRegion().apply {
					optionalTransformOnCanvas = CAffine()
					_owner = candidate.extension
					textureAtlasGuid = destination.guid
					inputImageLocalToCanvasTransform = affineOf(inputAffine)
				}
			mutableGraphListOf(candidate.extension._textureInputs)?.add(region)
			if (!edited.authoring.rendersFromSourceLayers) {
				candidate.extension.currentTextureInputData = region
			}
		}

		val editedPlacementByTileId = edited.textures.tiles.associateBy({ tile -> tile.id.tileLineageRoot() }, { tile -> tile.placement })
		val mintedBindings = HashMap<String, Cmo3DrawableTextureBinding>()
		for (drawable in edited.meshes) {
			if (drawable.id in fileDrawableIds) {
				continue
			}
			val editedTileId = drawable.tile ?: continue
			val tileId = editedTileId.tileLineageRoot()
			val placement = editedPlacementByTileId[tileId] ?: continue
			val modelImage = modelImageByTileId[tileId] ?: continue
			val canvasAffine = canvasAffineByTileId[tileId] ?: continue
			val entryHalf = atlasLocalToCanvasFor(canvasAffine, placement) ?: continue
			val destination = atlasList.getOrNull(placement.page) as? CTextureAtlas ?: continue
			val icons = tileRasters(editedTileId)?.let { raster -> retainedWeb.drawableIcons(raster, Cmo3Icons.artUvsOf(edited, drawable)) }
			mintedBindings[drawable.id] =
				Cmo3DrawableTextureBinding(
					pageTextureFor(placement.page),
					destination.guid as Guid,
					modelImage.guid as Guid,
					affineOf(entryHalf),
					icon32 = icons?.first,
					icon16 = icons?.second,
				)
		}

		return Result(pagesRecomposed = true, pruneNeeded = deletedAny || packOuts.isNotEmpty(), mintedBindings = mintedBindings, reconciledTileIds = reconciledTileIds)
	}
}
