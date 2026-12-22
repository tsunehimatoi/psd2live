package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportReport
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3Model
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CImageResource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureAtlas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3FileFormatVersion
import io.github.psd2live.targets.cubism.cmo3TargetVersionNo
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.internal.restMeshesToCanvasSpace
import io.github.psd2live.targets.cubism.lowering.CubismLateLowering
import io.github.psd2live.targets.cubism.moc3.export.Moc3VersionDowngrade
import kotlin.math.roundToInt

/** Converts a rig with NO retained CMO3 graph into a fresh [Cmo3Model]. */
public object Cmo3Conversion {
	/** One atlas page: the original PNG bytes (model3 texture order) plus its pixel dimensions. */
	public class AtlasPage(
		public val pngBytes: ByteArray,
		public val width: Int,
		public val height: Int,
	)

	/** The conversion outcome: the fresh model, the reconcile's advisory report, and the IR actually encoded. */
	public class Result(
		public val model: Cmo3Model,
		public val report: ExportReport,
		public val ir: RigIR,
	)

	public fun freshCmo3(
		ir: RigIR,
		pages: List<AtlasPage>,
		pageIndexByDrawableId: Map<String, Int>,
		modelName: String,
		nowMillis: Long,
		obfuscateKey: Int,
		tileRasters: (String) -> RasterImage? = { null },
		modelThumbnail: RasterImage? = null,
		enableInfluenceCompat: Boolean = true,
	): Result = freshCmo3Internal(
		ir, pages, pageIndexByDrawableId, modelName, nowMillis, obfuscateKey,
		tileRasters, modelThumbnail, enableInfluenceCompat, preLoweredSeams = null,
	)

	internal fun freshCmo3Internal(
		ir: RigIR,
		pages: List<AtlasPage>,
		pageIndexByDrawableId: Map<String, Int>,
		modelName: String,
		nowMillis: Long,
		obfuscateKey: Int,
		tileRasters: (String) -> RasterImage?,
		modelThumbnail: RasterImage?,
		enableInfluenceCompat: Boolean,
		preLoweredSeams: List<io.github.psd2live.targets.cubism.lowering.CubismSeamRecord>?,
	): Result {
		val target = RuntimeTarget.parseOrDefault(ir.authoring.runtime)
		val loweredForCmo3: RigIR
		val effectiveSeams: List<io.github.psd2live.targets.cubism.lowering.CubismSeamRecord>
		val lateNotices: List<ExportNotice>
		if (preLoweredSeams != null) {
			loweredForCmo3 = ir
			effectiveSeams = preLoweredSeams
			lateNotices = emptyList()
		} else {
			val hadNativeWork = ir.bones.isNotEmpty() || ir.surfaceSlices.isNotEmpty() || ir.meshes.any { it.influences.isNotEmpty() }
			val lateLowered = CubismLateLowering.lower(ir, target, enableInfluenceCompat)
			loweredForCmo3 = if (hadNativeWork) restMeshesToCanvasSpace(lateLowered.ir, lateLowered.ir.restPose) else lateLowered.ir
			effectiveSeams = lateLowered.seams
			lateNotices = lateLowered.notices
		}
		val downgrade = Moc3VersionDowngrade.stripForCmo3(loweredForCmo3, target)
		val orders = Cmo3DrawOrders.integral(downgrade.ir)
		val compatibleIr = Cmo3MeshSanitizer.sanitize(orders.ir)
		val sourceImages = Cmo3SourceLayerWeb.inputsOf(compatibleIr, tileRasters)
		val realDrawableIds = sourceImages.flatMapTo(HashSet()) { image -> image.layers.flatMap { layer -> layer.drawableIds } }
		val cropPageIndexByDrawableId = pageIndexByDrawableId.filterKeys { drawableId -> drawableId !in realDrawableIds }
		val undedup = Cmo3AtlasUndedup.undeduplicate(compatibleIr, pages, cropPageIndexByDrawableId)
		val effectiveIr = undedup.ir
		val effectivePages = undedup.pages
		val effectivePageIndexByDrawableId = undedup.pageIndexByDrawableId
		val effectiveTarget = RuntimeTarget.parseOrDefault(effectiveIr.authoring.runtime)
		val skeleton =
			Cmo3SkeletonBuilder.buildBlank(
				modelName = modelName,
				canvasWidth = effectiveIr.canvas.width.roundToInt(),
				canvasHeight = effectiveIr.canvas.height.roundToInt(),
				targetVersionNo = effectiveTarget.cmo3TargetVersionNo(),
				modelThumbnail = modelThumbnail,
			)
		val regionsByPage = List(effectivePages.size) { ArrayList<Cmo3ImageChainBuilder.DrawableRegion>() }
		for (mesh in effectiveIr.meshes) {
			val pageIndex = effectivePageIndexByDrawableId[mesh.id] ?: continue
			val geometry = mesh.geometry ?: continue
			regionsByPage.getOrNull(pageIndex)?.add(
				Cmo3ImageChainBuilder.DrawableRegion(
					mesh.id,
					geometry.uvs.shared(),
					geometry.positions.shared(),
					geometry.indices.shared(),
				),
			)
		}
		val chain =
			Cmo3ImageChainBuilder.populate(
				skeleton.root,
				effectivePages,
				regionsByPage,
				nowMillis,
				fromSourceLayers = effectiveIr.authoring.rendersFromSourceLayers,
				sourceImages = sourceImages,
			)
		val model =
			Cmo3.read(
				Cmo3FreshFile.assemble(
					skeleton.root,
					skeleton.iconEntries.map { icon ->
						Cmo3FreshFile.PngEntry(
							icon.path,
							icon.pngBytes,
						)
					} + chain.pngEntries,
					obfuscateKey,
					fileFormatVersion = effectiveTarget.cmo3FileFormatVersion(),
				),
			)
		rebindPageResources(chain, model)
		val bindings = HashMap<String, Cmo3DrawableTextureBinding>()
		for (mesh in effectiveIr.meshes) {
			val binding =
				chain.bindingByDrawableId[mesh.id]
					?: effectivePageIndexByDrawableId[mesh.id]?.let { pageIndex -> chain.pageFallbackBindings.getOrNull(pageIndex) }
			binding?.let { resolved -> bindings[mesh.id] = resolved }
		}
		val report = Cmo3Export.apply(effectiveIr, model, bindings, enableInfluenceCompat = enableInfluenceCompat, preLoweredSeams = effectiveSeams)
		val everyDrawableIsReal = sourceImages.isNotEmpty() && effectiveIr.meshes.all { mesh -> mesh.id in realDrawableIds }
		val leading = ArrayList<ExportNotice>()
		if (!everyDrawableIsReal) {
			leading.add(ExportNotice.MissingSourceArt(effectivePages.size))
		}
		if (orders.renumbered.isNotEmpty()) {
			leading.add(ExportNotice.DrawOrdersRenumbered(orders.renumbered))
		}
		if (undedup.sharedDrawableIds.isNotEmpty()) {
			val nameById = effectiveIr.meshes.associate { mesh -> mesh.id to mesh.name }
			leading.add(ExportNotice.SharedAtlasSlotKept(undedup.sharedDrawableIds.map { drawableId -> nameById[drawableId] ?: drawableId }))
		}
		return Result(model, report.copy(notices = lateNotices + downgrade.notices + leading + report.notices), effectiveIr)
	}

	private fun rebindPageResources(chain: Cmo3ImageChainBuilder.BuiltImageChain, model: Cmo3Model) {
		val textureManager = (model.root as? CModelSource)?.textureManager as? CTextureManager ?: return
		val pageResourceByPath = HashMap<String, CImageResource>()
		for (atlas in Cmo3Import.elementsOf(textureManager._textureAtlases).filterIsInstance<CTextureAtlas>()) {
			val pageResource = atlas.cachedAtlasImage as? CImageResource ?: continue
			pageResource.imageFileBuf?.archivePath?.let { path -> pageResourceByPath[path] = pageResource }
		}
		for (binding in chain.pageFallbackBindings) {
			val path = (binding.texture.srcImageResource as? CImageResource)?.imageFileBuf?.archivePath ?: continue
			pageResourceByPath[path]?.let { pageResource -> binding.texture.srcImageResource = pageResource }
		}
	}
}
