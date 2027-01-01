/** Bidirectional projection between BuiltRig/PuppetModel and atlas-decoupled SceneState. */
package io.github.psd2live.core.scene

import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.AtlasPlacement
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetBackedSourceLayer
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterLink
import io.github.psd2live.document.scene.SceneParameterRole
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.format.model.Deformer as IrDeformer
import io.github.psd2live.rig.model.AtlasTileId
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetAtlas
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.buildRigDeformerWorlds
import io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig

/**
 * Pure bidirectional projection between [BuiltRig] / [PuppetModel] + [AssetPool] + [PackedAtlas]/[AtlasLayoutPlan]
 * and the Immediate-Mode atlas-decoupled [SceneState].
 *
 * Guarantees that every [ArtMeshNode.assetUvs] lives strictly in asset pixel coordinates `[0..assetW, 0..assetH]`,
 * and provides pure read-only UV projection ([projectAssetUvsToAtlas]) and compilation ([toPuppetModel], [toBuiltRig])
 * so repacking, rotating, or resizing atlas pages NEVER mutates [SceneState].
 */
object SceneStateMapper {
	/**
	 * Extracts an atlas-decoupled [SceneState] from [rig], [source], [assets], and [atlas].
	 */
	fun fromRig(
		rig: BuiltRig,
		source: SourceArt,
		assets: AssetPool,
		atlas: PackedAtlas,
		plan: AtlasLayoutPlan? = null,
		assetIdByTileId: Map<String, AssetId> = emptyMap(),
	): SceneState {
		val puppet = rig.puppet
		val canvasPuppet = restMeshesToCanvasSpaceRig(puppet)
		val canvasDrawableById = canvasPuppet.drawables.associateBy { it.id }
		val backed = source as? AssetBackedSourceArt
		val layersById = source.layers.associateBy { it.id.raw }
		val mapped = mapPuppetNodes(puppet) { drawable, mesh ->
			val canvasMesh = canvasDrawableById[drawable.id]?.mesh ?: mesh
			val layerId = rig.layerIdByDrawableId[drawable.id.raw]
			val textureSourceLayerId = drawable.textureSourceId?.raw?.let { rig.layerIdByDrawableId[it] }
			val tileKey = drawable.atlasTileId?.raw
			val assetId = layerId?.let { resolveAssetIdForLayer(it, backed, layersById, assets) }
				?: textureSourceLayerId?.let { resolveAssetIdForLayer(it, backed, layersById, assets) }
				?: tileKey?.let(assetIdByTileId::get)
				?: layerId?.let(assetIdByTileId::get)
				?: tileKey?.let { tk -> assets.asset(tk)?.id }
				?: AssetId(layerId ?: tileKey ?: drawable.id.raw)
			val assetUvs = computeAssetUvsInternal(
				drawable = drawable,
				canvasPositions = canvasMesh.positions,
				layerId = layerId ?: textureSourceLayerId,
				layersById = layersById,
				atlas = atlas,
				plan = plan,
				assetRaster = assets.asset(assetId)?.raster,
				puppetAtlas = puppet.atlas,
			)
			MappedMeshInput(assetId = assetId, layerId = layerId, assetUvs = assetUvs)
		}
		return SceneState(
			canvasWidth = source.widthPx,
			canvasHeight = source.heightPx,
			worldOriginX = puppet.worldOriginX,
			worldOriginY = puppet.worldOriginY,
			pixelsPerUnit = puppet.pixelsPerUnit,
			parts = mapped.parts,
			deformers = mapped.deformers,
			meshes = mapped.meshes,
			rootChildren = mapped.rootChildren,
			parameters = mapped.parameters,
			keyforms = mapped.keyforms,
			glues = mapped.glues,
			deformPaths = mapped.deformPaths,
			vertexGroups = mapped.vertexGroups,
			layers = backed?.records
				?: source.layers.mapNotNull { (it as? AssetBackedSourceLayer)?.record },
			parameterTree = puppet.parameterTree.map(::toSceneParamTreeNode),
			parameterLinks = puppet.parameterLinks.map { SceneParameterLink(it.horizontal.raw, it.vertical.raw) },
			rootPartId = puppet.rootPartId?.raw,
			authoredParameterRoles = rig.authoredParameterRoles.map { SceneParameterRole(it.role, it.parameters) },
			authoredRestPose = rig.authoredRestPose,
			authoredVirtualBones = encodeRigExtensionsInternal(puppet, rig.authoredVirtualBones),
		)
	}

	fun encodeRigExtensions(
		puppet: PuppetModel,
		virtualBones: List<IrDeformer.Rotation>,
	): List<String> = encodeRigExtensionsInternal(puppet, virtualBones)

	fun decodeRigExtensions(entries: List<String>): Pair<PuppetModel, List<IrDeformer.Rotation>>? =
		decodeRigExtensionsInternal(entries)

	/**
	 * Extracts an atlas-decoupled [SceneState] directly from an imported external [PuppetModel] (e.g. CMO3)
	 * without decoding any atlas page pixels. Each [ArtMeshNode] points directly at its page's [AssetId] with
	 * `assetUvs = [u * pageWidth, v * pageHeight]`.
	 */
	fun fromExternalPuppet(
		puppet: PuppetModel,
		pageAssetIds: List<AssetId>,
		pageIndexByDrawableId: Map<String, Int>,
		pageDimensions: List<Pair<Int, Int>>,
		physics: List<RigPhysicsEdit> = emptyList(),
		layers: List<SceneLayerRecord> = emptyList(),
	): SceneState {
		val mapped = mapPuppetNodes(puppet) { drawable, mesh ->
			val pageIdx = pageIndexByDrawableId[drawable.id.raw]?.takeIf { it in pageAssetIds.indices }
				?: drawable.texturePage.takeIf { it in pageAssetIds.indices }
				?: 0
			val assetId = pageAssetIds.getOrNull(pageIdx) ?: AssetId(drawable.id.raw)
			val (pageW, pageH) = pageDimensions.getOrNull(pageIdx) ?: (1 to 1)
			val assetUvs = FloatArray(mesh.uvs.size)
			var i = 0
			while (i + 1 < mesh.uvs.size) {
				assetUvs[i] = mesh.uvs[i] * pageW.toFloat()
				assetUvs[i + 1] = mesh.uvs[i + 1] * pageH.toFloat()
				i += 2
			}
			MappedMeshInput(assetId = assetId, layerId = drawable.id.raw, assetUvs = assetUvs)
		}
		return SceneState(
			canvasWidth = puppet.canvasWidth.toInt().coerceAtLeast(1),
			canvasHeight = puppet.canvasHeight.toInt().coerceAtLeast(1),
			worldOriginX = puppet.worldOriginX,
			worldOriginY = puppet.worldOriginY,
			pixelsPerUnit = puppet.pixelsPerUnit,
			parts = mapped.parts,
			deformers = mapped.deformers,
			meshes = mapped.meshes,
			rootChildren = mapped.rootChildren,
			parameters = mapped.parameters,
			keyforms = mapped.keyforms,
			glues = mapped.glues,
			deformPaths = mapped.deformPaths,
			vertexGroups = mapped.vertexGroups,
			layers = layers,
			physics = physics,
			parameterTree = puppet.parameterTree.map(::toSceneParamTreeNode),
			parameterLinks = puppet.parameterLinks.map { SceneParameterLink(it.horizontal.raw, it.vertical.raw) },
			rootPartId = puppet.rootPartId?.raw,
			authoredVirtualBones = encodeRigExtensionsInternal(puppet, emptyList()),
		)
	}

	/**
	 * Compiles an authoritative [SceneState] + optional [AtlasLayoutPlan] into a [PuppetModel] ready for
	 * `RigIrCompiler`, preview evaluation, and all export targets without mutating [scene].
	 */
	fun toPuppetModel(
		scene: SceneState,
		plan: AtlasLayoutPlan? = null,
		runtimeTarget: RuntimeTarget = RuntimeTarget.Cubism50,
		assets: AssetPool? = null,
		tileIdByDrawableId: Map<String, AtlasTileId> = emptyMap(),
	): PuppetModel = toPuppetModelInternal(scene, plan, runtimeTarget, assets, tileIdByDrawableId)

	/**
	 * Builds a [BuiltRig] directly from [SceneState] + [AtlasLayoutPlan] ready for Stage B pipeline and
	 * `RigIrCompiler` cutover without touching any legacy journal or checkpoint replay.
	 */
	fun toBuiltRig(
		scene: SceneState,
		plan: AtlasLayoutPlan? = null,
		runtimeTarget: RuntimeTarget = RuntimeTarget.Cubism50,
		assets: AssetPool? = null,
		tileIdByDrawableId: Map<String, AtlasTileId> = emptyMap(),
	): BuiltRig = toBuiltRigInternal(scene, plan, runtimeTarget, assets, tileIdByDrawableId)

	/**
	 * Projects a single live [drawable] into an atlas-decoupled [ArtMeshNode] in O(V) without converting
	 * the entire rig. Used by live paint-overflow inspection and mesh diagnostics.
	 */
	fun meshNodeOf(
		drawable: Drawable,
		rig: BuiltRig,
		source: SourceArt,
		assets: AssetPool,
		atlas: PackedAtlas,
		plan: AtlasLayoutPlan? = atlas.plan,
		assetIdByTileId: Map<String, AssetId> = emptyMap(),
	): ArtMeshNode? {
		val mesh = drawable.mesh ?: return null
		val backed = source as? AssetBackedSourceArt
		val layersById = source.layers.associateBy { it.id.raw }
		val layerId = rig.layerIdByDrawableId[drawable.id.raw]
		val textureSourceLayerId = drawable.textureSourceId?.raw?.let { rig.layerIdByDrawableId[it] }
		val tileKey = drawable.atlasTileId?.raw
		val planAssetId = (
			plan?.placementForMesh(drawable.id.raw)
				?: drawable.textureSourceId?.raw?.let { plan?.placementForMesh(it) }
			)?.takeIf { it.kind == AtlasIslandKind.NORMAL }
			?.assetId
			?.takeIf { assets.asset(it) != null }
		val assetId = layerId?.let { resolveAssetIdForLayer(it, backed, layersById, assets) }
			?: textureSourceLayerId?.let { resolveAssetIdForLayer(it, backed, layersById, assets) }
			?: tileKey?.let(assetIdByTileId::get)
			?: layerId?.let(assetIdByTileId::get)
			?: tileKey?.let { tk -> assets.asset(tk)?.id }
			?: planAssetId
			?: assets.asset(drawable.id.raw)?.id
			?: AssetId(layerId ?: tileKey ?: drawable.id.raw)
		val canvasPositions = resolveCanvasPositions(drawable, mesh.positions, rig.puppet)
		val assetUvs = computeAssetUvsInternal(
			drawable = drawable,
			canvasPositions = canvasPositions,
			layerId = layerId ?: textureSourceLayerId,
			layersById = layersById,
			atlas = atlas,
			plan = plan,
			assetRaster = assets.asset(assetId)?.raster,
			puppetAtlas = rig.puppet.atlas,
		)
		return buildArtMeshNode(
			drawable = drawable,
			mesh = mesh,
			assetId = assetId,
			layerId = layerId,
			assetUvs = assetUvs,
			partId = null,
		)
	}

	private fun resolveCanvasPositions(
		drawable: Drawable,
		localPositions: FloatArray,
		puppet: PuppetModel,
	): FloatArray {
		val parentId = drawable.parentDeformerId ?: return localPositions
		if (puppet.bones.isEmpty()) {
			val defaults = puppet.parameters.associate { it.id to it.default }
			val defaultValue: (ParameterId) -> Float = { defaults[it] ?: 0f }
			val parentWorld = buildRigDeformerWorlds(
				deformers = puppet.deformers,
				paramValue = defaultValue,
				defaultValue = defaultValue,
			)[parentId]
			if (parentWorld != null) {
				val out = FloatArray(localPositions.size)
				var i = 0
				while (i + 1 < localPositions.size) {
					parentWorld.apply(localPositions[i], localPositions[i + 1], out, i)
					i += 2
				}
				return out
			}
		}
		return restMeshesToCanvasSpaceRig(puppet).drawables
			.firstOrNull { it.id == drawable.id }
			?.mesh
			?.positions
			?: localPositions
	}

	/**
	 * Projects invariant asset-pixel-space [assetUvs] onto normalized `[0..1]` atlas page UVs using [placement].
	 * Pure read-only projection: never mutates [ArtMeshNode].
	 */
	fun projectAssetUvsToAtlas(
		assetUvs: FloatArray,
		placement: AtlasPlacement,
		pageWidth: Int,
		pageHeight: Int,
	): FloatArray = projectAssetUvsToPlacement(assetUvs, placement, pageWidth, pageHeight)

	/**
	 * Projects invariant asset-pixel-space [assetUvs] onto normalized `[0..1]` atlas page UVs using an
	 * [AtlasIslandPlacement] from [AtlasLayoutPlan]. Uses an allocation-free scratch pair and unifies
	 * `SOLID_COLLAPSED` UV projection across Cubism preview and `moc3` export.
	 */
	fun projectAssetUvsToAtlas(
		assetUvs: FloatArray,
		placement: AtlasIslandPlacement,
		pageWidth: Int,
		pageHeight: Int,
		assetWidth: Int = placement.sourceWidth,
		assetHeight: Int = placement.sourceHeight,
	): FloatArray = projectAssetUvsToIsland(assetUvs, placement, pageWidth, pageHeight, assetWidth, assetHeight)

	fun appendChannelKeyforms(
		out: MutableList<SceneKeyformEntry>,
		kind: SceneKeyformTargetKind,
		targetId: String,
		channelGrids: ChannelGrids,
	) = appendChannelKeyformsInternal(out, kind, targetId, channelGrids)

	fun <TForm> restCellOf(
		grid: KeyformGrid<TForm>,
		defaultByParamId: Map<ParameterId, Float>,
	): KeyformCell<TForm>? = restCellOfInternal(grid, defaultByParamId)

	fun computeAssetUvs(
		drawable: Drawable,
		canvasPositions: FloatArray,
		layerId: String?,
		layersById: Map<String, SourceLayer>,
		atlas: PackedAtlas,
		plan: AtlasLayoutPlan? = null,
		assetRaster: LayerRaster? = null,
		puppetAtlas: PuppetAtlas? = null,
	): FloatArray = computeAssetUvsInternal(
		drawable = drawable,
		canvasPositions = canvasPositions,
		layerId = layerId,
		layersById = layersById,
		atlas = atlas,
		plan = plan,
		assetRaster = assetRaster,
		puppetAtlas = puppetAtlas,
	)
}
