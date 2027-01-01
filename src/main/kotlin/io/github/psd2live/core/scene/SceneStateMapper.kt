package io.github.psd2live.core.scene

import io.github.psd2live.core.AtlasPlacement
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.DeformerNode
import io.github.psd2live.document.scene.PartNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneDeformPathNode
import io.github.psd2live.document.scene.SceneDeformPathPoint
import io.github.psd2live.document.scene.SceneGlueNode
import io.github.psd2live.document.scene.SceneGluePair
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterLink
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneParameterRole
import io.github.psd2live.document.scene.SceneParameterTreeNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneVertexGroupNode
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.document.transform
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.model.AdvancedIR
import io.github.psd2live.format.model.ParameterRole
import io.github.psd2live.rig.model.RigIrMapper
import java.util.Base64
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.DeformPathPoint
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.MeshMeshing
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterLabelColor
import io.github.psd2live.rig.model.ParameterLink
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.partByDrawable
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlin.math.abs

/**
 * Pure bidirectional projection between [BuiltRig] / [PuppetModel] + [AssetPool] + [PackedAtlas]/[AtlasLayoutPlan]
 * and the Immediate-Mode atlas-decoupled [SceneState].
 *
 * Guarantees that every [ArtMeshNode.assetUvs] lives strictly in asset pixel coordinates `[0..assetW, 0..assetH]`,
 * and provides pure read-only UV projection ([projectAssetUvsToAtlas]) and compilation ([toPuppetModel], [toBuiltRig])
 * so repacking, rotating, or resizing atlas pages NEVER mutates [SceneState].
 */
internal object SceneStateMapper {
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
		fun resolveAssetIdForLayer(lid: String): AssetId? =
			backed?.assetIdOf(lid)
				?: (layersById[lid] as? io.github.psd2live.document.asset.AssetBackedSourceLayer)?.assetId
				?: assets.asset(lid)?.id
		val partOwnerByDrawable = puppet.partByDrawable()
		val defaultByParamId = puppet.parameters.associate { it.id to it.default }
		val parentPartByPart = HashMap<String, String>()
		for (part in puppet.parts) {
			for (child in part.children) {
				if (child is OrgChild.Part) parentPartByPart[child.id.raw] = part.id.raw
			}
		}

		val keyforms = ArrayList<SceneKeyformEntry>()

		val parts = puppet.parts.map { part ->
			appendChannelKeyforms(keyforms, SceneKeyformTargetKind.PART, part.id.raw, part.channelGrids)
			PartNode(
				id = part.id.raw,
				name = part.name,
				parentPartId = parentPartByPart[part.id.raw],
				children = part.children.map { child ->
					when (child) {
						is OrgChild.Part -> SceneChildRef.PartRef(child.id.raw)
						is OrgChild.Drawable -> SceneChildRef.MeshRef(child.id.raw)
					}
				},
				visible = part.isVisible,
				locked = !part.isSelectable,
			)
		}

		val deformers: List<DeformerNode> = puppet.deformers.map { deformer ->
			when (deformer) {
				is Deformer.Warp -> {
					val restCell = deformer.geometryGrid?.let { restCellOf(it, defaultByParamId) }
					val rest = restCell?.form?.controlPoints
						?: FloatArray((deformer.rows + 1) * (deformer.columns + 1) * 2)
					deformer.geometryGrid?.let { grid ->
						for (cell in grid.cells) {
							val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
							keyforms += SceneKeyformEntry(
								targetKind = SceneKeyformTargetKind.WARP,
								targetId = deformer.id.raw,
								coordinate = coord,
								controlPoints = cell.form.controlPoints.copyOf(),
							)
						}
					}
					appendChannelKeyforms(keyforms, SceneKeyformTargetKind.WARP, deformer.id.raw, deformer.channelGrids)
					WarpDeformerNode(
						id = deformer.id.raw,
						name = deformer.name,
						parentDeformerId = deformer.parent?.raw,
						partId = deformer.partId?.raw,
						rows = deformer.rows,
						columns = deformer.columns,
						controlPoints = rest.copyOf(),
						opacity = deformer.opacity,
						visible = deformer.isVisible,
						locked = !deformer.isSelectable,
						isQuadTransform = deformer.isQuadTransform,
						bezierRows = deformer.bezierRows,
						bezierColumns = deformer.bezierColumns,
						bezierControlsByKey = deformer.bezierControlsByKey,
					)
				}

				is Deformer.Rotation -> {
					val rest = deformer.geometryGrid?.let { restCellOf(it, defaultByParamId) }?.form
					deformer.geometryGrid?.let { grid ->
						for (cell in grid.cells) {
							val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
							keyforms += SceneKeyformEntry(
								targetKind = SceneKeyformTargetKind.ROTATION,
								targetId = deformer.id.raw,
								coordinate = coord,
								originX = cell.form.originX,
								originY = cell.form.originY,
								angle = cell.form.angle,
								scale = cell.form.scale,
							)
						}
					}
					appendChannelKeyforms(keyforms, SceneKeyformTargetKind.ROTATION, deformer.id.raw, deformer.channelGrids)
					RotationDeformerNode(
						id = deformer.id.raw,
						name = deformer.name,
						parentDeformerId = deformer.parent?.raw,
						partId = deformer.partId?.raw,
						originX = rest?.originX ?: 0f,
						originY = rest?.originY ?: 0f,
						angle = rest?.angle ?: 0f,
						scale = rest?.scale ?: 1f,
						opacity = deformer.opacity,
						visible = deformer.isVisible,
						locked = !deformer.isSelectable,
						baseAngle = deformer.baseAngle,
						flipX = deformer.flipX,
						flipY = deformer.flipY,
					)
				}
			}
		}

		val meshes = puppet.drawables.mapNotNull { drawable ->
			val mesh = drawable.mesh ?: return@mapNotNull null
			val canvasMesh = canvasDrawableById[drawable.id]?.mesh ?: mesh
			val layerId = rig.layerIdByDrawableId[drawable.id.raw]
			val textureSourceLayerId = drawable.textureSourceId?.raw?.let { rig.layerIdByDrawableId[it] }
			val tileKey = drawable.atlasTileId?.raw
			val assetId = layerId?.let(::resolveAssetIdForLayer)
				?: textureSourceLayerId?.let(::resolveAssetIdForLayer)
				?: tileKey?.let(assetIdByTileId::get)
				?: layerId?.let(assetIdByTileId::get)
				?: tileKey?.let { tk -> assets.asset(tk)?.id }
				?: AssetId(layerId ?: tileKey ?: drawable.id.raw)
			val assetUvs = computeAssetUvs(
				drawable = drawable,
				canvasPositions = canvasMesh.positions,
				layerId = layerId ?: textureSourceLayerId,
				layersById = layersById,
				atlas = atlas,
				plan = plan,
				assetRaster = assets.asset(assetId)?.raster,
				puppetAtlas = puppet.atlas,
			)
			drawable.geometryGrid?.let { grid ->
				for (cell in grid.cells) {
					val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
					keyforms += SceneKeyformEntry(
						targetKind = SceneKeyformTargetKind.MESH,
						targetId = drawable.id.raw,
						coordinate = coord,
						vertexDeltas = cell.form.positionDeltas.copyOf(),
					)
				}
			}
			appendChannelKeyforms(keyforms, SceneKeyformTargetKind.MESH, drawable.id.raw, drawable.channelGrids)
			ArtMeshNode(
				id = drawable.id.raw,
				name = drawable.name,
				assetId = assetId,
				layerId = layerId,
				restPositions = mesh.positions.copyOf(),
				assetUvs = assetUvs,
				indices = mesh.indices.copyOf(),
				parentDeformerId = drawable.parentDeformerId?.raw,
				partId = partOwnerByDrawable[drawable.id]?.raw,
				drawOrder = drawable.drawOrder,
				opacity = drawable.opacity,
				maskedBy = drawable.maskedBy.map { it.raw },
				invertMask = drawable.invertMask,
				blendMode = drawable.blendMode.name,
				visible = drawable.isVisible,
				locked = !drawable.isSelectable,
				userData = drawable.userData,
				meshingExplicit = mesh.meshing != null,
				meshingUserEdges = mesh.meshing?.userEdges?.copyOf() ?: IntArray(0),
				meshingSupportEdges = mesh.meshing?.supportEdges?.copyOf() ?: IntArray(0),
			)
		}

		val rootChildren = puppet.rootChildren.map { child ->
			when (child) {
				is OrgChild.Part -> SceneChildRef.PartRef(child.id.raw)
				is OrgChild.Drawable -> SceneChildRef.MeshRef(child.id.raw)
			}
		}

		val parameters = puppet.parameters.map { p ->
			SceneParameterNode(
				id = p.id.raw,
				name = p.name,
				min = p.min,
				max = p.max,
				default = p.default,
				repeat = p.repeat,
				kind = p.kind.name,
			)
		}

		val glues = puppet.glues.mapIndexed { index, glue ->
			val glueId = glue.id ?: "glue_${index}_${glue.meshA.raw}_${glue.meshB.raw}"
			appendChannelKeyforms(keyforms, SceneKeyformTargetKind.GLUE, glueId, glue.channelGrids)
			SceneGlueNode(
				id = glueId,
				meshA = glue.meshA.raw,
				meshB = glue.meshB.raw,
				pairs = glue.pairs.map { SceneGluePair(it.indexA, it.indexB, it.weightA, it.weightB) },
				intensity = glue.intensity,
			)
		}

		val deformPaths = puppet.deformPaths.map { path ->
			SceneDeformPathNode(
				id = path.id,
				meshId = path.drawableId.raw,
				points = path.points.map { SceneDeformPathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
				width = path.width,
				hardness = path.hardness,
				closed = path.closed,
				editLevel = path.editLevel,
			)
		}

		val vertexGroups = puppet.vertexGroups.map { group ->
			SceneVertexGroupNode(
				name = group.name,
				meshId = group.drawableId.raw,
				kind = group.kind.jsonName,
				weights = group.weights.copyOf(),
			)
		}

		return SceneState(
			canvasWidth = source.widthPx,
			canvasHeight = source.heightPx,
			worldOriginX = puppet.worldOriginX,
			worldOriginY = puppet.worldOriginY,
			pixelsPerUnit = puppet.pixelsPerUnit,
			parts = parts,
			deformers = deformers,
			meshes = meshes,
			rootChildren = rootChildren,
			parameters = parameters,
			keyforms = keyforms,
			glues = glues,
			deformPaths = deformPaths,
			vertexGroups = vertexGroups,
			layers = backed?.records
				?: source.layers.mapNotNull { (it as? io.github.psd2live.document.asset.AssetBackedSourceLayer)?.record },
			parameterTree = puppet.parameterTree.map(::toSceneParamTreeNode),
			parameterLinks = puppet.parameterLinks.map { SceneParameterLink(it.horizontal.raw, it.vertical.raw) },
			rootPartId = puppet.rootPartId?.raw,
			authoredParameterRoles = rig.authoredParameterRoles.map { SceneParameterRole(it.role, it.parameters) },
			authoredRestPose = rig.authoredRestPose,
			authoredVirtualBones = encodeRigExtensions(puppet, rig.authoredVirtualBones),
		)
	}

	private const val RIG_EXT_PREFIX = "rigir_ext:"

	internal fun encodeRigExtensions(
		puppet: PuppetModel,
		virtualBones: List<io.github.psd2live.format.model.Deformer.Rotation>,
	): List<String> {
		val extParts = puppet.parts.mapNotNull { part ->
			val needsExt = part.blendShapes.isNotEmpty() || part.isSketch ||
				part.groupMode != io.github.psd2live.rig.model.PartGroupMode.PassThrough ||
				part.drawOrder != io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER ||
				part.composite != io.github.psd2live.rig.model.PartComposite()
			if (!needsExt) null else part.copy(
				children = emptyList(),
				channelGrids = ChannelGrids.Empty,
			)
		}
		val extDeformers = puppet.deformers.mapNotNull { def ->
			when (def) {
				is Deformer.Warp -> {
					val needsExt = def.blendShapes.isNotEmpty() ||
						def.multiplyColor != ColorRgb.MultiplyIdentity ||
						def.screenColor != ColorRgb.ScreenIdentity ||
						!def.isEnabled
					if (!needsExt) null else def.copy(
						geometryGrid = null,
						channelGrids = ChannelGrids.Empty,
						bezierControlsByKey = emptyMap(),
					)
				}
				is Deformer.Rotation -> {
					val needsExt = def.blendShapes.isNotEmpty() ||
						def.handleLength != null ||
						def.multiplyColor != ColorRgb.MultiplyIdentity ||
						def.screenColor != ColorRgb.ScreenIdentity ||
						!def.isEnabled
					if (!needsExt) null else def.copy(
						geometryGrid = null,
						channelGrids = ChannelGrids.Empty,
					)
				}
			}
		}
		val extDrawables = puppet.drawables.mapNotNull { drawable ->
			val needsExt = drawable.blendShapes.isNotEmpty() || drawable.influences.isNotEmpty() ||
				drawable.textureSourceId != null ||
				drawable.multiplyColor != ColorRgb.MultiplyIdentity ||
				drawable.screenColor != ColorRgb.ScreenIdentity ||
				drawable.alphaBlendMode != io.github.psd2live.rig.model.AlphaBlendMode.Over ||
				drawable.culling
			// Sparse influences do not tell the vertex count they were made for, so the rest positions go along with them.
			val restMesh = drawable.mesh?.takeIf { drawable.influences.any { it.vertexIndices.isNotEmpty() } }
			if (!needsExt) null else drawable.copy(
				mesh = restMesh?.let { DrawableMesh(it.positions, FloatArray(0), IntArray(0)) },
				geometryGrid = null,
				channelGrids = ChannelGrids.Empty,
				maskedBy = emptyList(),
				userData = "",
			)
		}
		val hasParamKeys = puppet.parameters.any { it.keys != null }
		if (virtualBones.isEmpty() && puppet.bones.isEmpty() && puppet.surfaceSlices.isEmpty() &&
			!hasParamKeys && puppet.landmarks == null && !puppet.rendersFromSourceLayers &&
			extParts.isEmpty() && extDeformers.isEmpty() && extDrawables.isEmpty()
		) return emptyList()
		val minimalPuppet = PuppetModel(
			parameters = puppet.parameters,
			parts = extParts,
			deformers = extDeformers,
			drawables = extDrawables,
			rootChildren = emptyList(),
			rootPartId = null,
			bones = puppet.bones,
			surfaceSlices = puppet.surfaceSlices,
			canvasWidth = puppet.canvasWidth,
			canvasHeight = puppet.canvasHeight,
			worldOriginX = puppet.worldOriginX,
			worldOriginY = puppet.worldOriginY,
			pixelsPerUnit = puppet.pixelsPerUnit,
			rendersFromSourceLayers = puppet.rendersFromSourceLayers,
			landmarks = puppet.landmarks,
		)
		val baseIr = RigIrMapper.toIr(minimalPuppet)
		val extIr = baseIr.copy(advanced = baseIr.advanced.copy(virtualBones = virtualBones))
		val encoded = Base64.getEncoder().encodeToString(RigIrBinary.encode(extIr))
		return listOf(RIG_EXT_PREFIX + encoded)
	}

	private class CachedDrawable(
		val placement: AtlasIslandPlacement?,
		val pageWidth: Int,
		val pageHeight: Int,
		val assetWidth: Int,
		val assetHeight: Int,
		val keyforms: List<SceneKeyformEntry>,
		val atlasTileId: io.github.psd2live.rig.model.AtlasTileId?,
		val extDrawable: Drawable?,
		val drawable: Drawable,
	)

	private class CachedDeformer(
		val keyforms: List<SceneKeyformEntry>,
		val extDeformer: Deformer?,
		val deformer: Deformer,
	)

	private class CachedExt(val value: Pair<PuppetModel, List<io.github.psd2live.format.model.Deformer.Rotation>>?)

	private val drawableCache = io.github.psd2live.util.IdentityWeakCache<ArtMeshNode, CachedDrawable>()
	private val deformerCache = io.github.psd2live.util.IdentityWeakCache<DeformerNode, CachedDeformer>()
	private val extCache = io.github.psd2live.util.IdentityWeakCache<List<String>, CachedExt>()

	internal fun decodeRigExtensions(entries: List<String>): Pair<PuppetModel, List<io.github.psd2live.format.model.Deformer.Rotation>>? =
		extCache.getOrPut(entries) {
			val raw = entries.firstOrNull { it.startsWith(RIG_EXT_PREFIX) }?.removePrefix(RIG_EXT_PREFIX)
			val decoded = if (raw == null) null else {
				val ir = RigIrBinary.decode(Base64.getDecoder().decode(raw))
				RigIrMapper.fromIr(ir) to ir.advanced.virtualBones
			}
			CachedExt(decoded)
		}.value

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
		physics: List<io.github.psd2live.algorithms.physics.RigPhysicsEdit> = emptyList(),
		layers: List<io.github.psd2live.document.asset.SceneLayerRecord> = emptyList(),
	): SceneState {
		val partOwnerByDrawable = puppet.partByDrawable()
		val defaultByParamId = puppet.parameters.associate { it.id to it.default }
		val parentPartByPart = HashMap<String, String>()
		for (part in puppet.parts) {
			for (child in part.children) {
				if (child is OrgChild.Part) parentPartByPart[child.id.raw] = part.id.raw
			}
		}

		val keyforms = ArrayList<SceneKeyformEntry>()
		val parts = puppet.parts.map { part ->
			appendChannelKeyforms(keyforms, SceneKeyformTargetKind.PART, part.id.raw, part.channelGrids)
			PartNode(
				id = part.id.raw,
				name = part.name,
				parentPartId = parentPartByPart[part.id.raw],
				children = part.children.map { child ->
					when (child) {
						is OrgChild.Part -> SceneChildRef.PartRef(child.id.raw)
						is OrgChild.Drawable -> SceneChildRef.MeshRef(child.id.raw)
					}
				},
				visible = part.isVisible,
				locked = !part.isSelectable,
			)
		}

		val deformers: List<DeformerNode> = puppet.deformers.map { deformer ->
			when (deformer) {
				is Deformer.Warp -> {
					val restCell = deformer.geometryGrid?.let { restCellOf(it, defaultByParamId) }
					val rest = restCell?.form?.controlPoints
						?: FloatArray((deformer.rows + 1) * (deformer.columns + 1) * 2)
					deformer.geometryGrid?.let { grid ->
						for (cell in grid.cells) {
							val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
							keyforms += SceneKeyformEntry(
								targetKind = SceneKeyformTargetKind.WARP,
								targetId = deformer.id.raw,
								coordinate = coord,
								controlPoints = cell.form.controlPoints.copyOf(),
							)
						}
					}
					appendChannelKeyforms(keyforms, SceneKeyformTargetKind.WARP, deformer.id.raw, deformer.channelGrids)
					WarpDeformerNode(
						id = deformer.id.raw,
						name = deformer.name,
						parentDeformerId = deformer.parent?.raw,
						partId = deformer.partId?.raw,
						rows = deformer.rows,
						columns = deformer.columns,
						controlPoints = rest.copyOf(),
						opacity = deformer.opacity,
						visible = deformer.isVisible,
						locked = !deformer.isSelectable,
						isQuadTransform = deformer.isQuadTransform,
						bezierRows = deformer.bezierRows,
						bezierColumns = deformer.bezierColumns,
						bezierControlsByKey = deformer.bezierControlsByKey,
					)
				}

				is Deformer.Rotation -> {
					val rest = deformer.geometryGrid?.let { restCellOf(it, defaultByParamId) }?.form
					deformer.geometryGrid?.let { grid ->
						for (cell in grid.cells) {
							val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
							keyforms += SceneKeyformEntry(
								targetKind = SceneKeyformTargetKind.ROTATION,
								targetId = deformer.id.raw,
								coordinate = coord,
								originX = cell.form.originX,
								originY = cell.form.originY,
								angle = cell.form.angle,
								scale = cell.form.scale,
							)
						}
					}
					appendChannelKeyforms(keyforms, SceneKeyformTargetKind.ROTATION, deformer.id.raw, deformer.channelGrids)
					RotationDeformerNode(
						id = deformer.id.raw,
						name = deformer.name,
						parentDeformerId = deformer.parent?.raw,
						partId = deformer.partId?.raw,
						originX = rest?.originX ?: 0f,
						originY = rest?.originY ?: 0f,
						angle = rest?.angle ?: 0f,
						scale = rest?.scale ?: 1f,
						opacity = deformer.opacity,
						visible = deformer.isVisible,
						locked = !deformer.isSelectable,
						baseAngle = deformer.baseAngle,
						flipX = deformer.flipX,
						flipY = deformer.flipY,
					)
				}
			}
		}

		val meshes = puppet.drawables.mapNotNull { drawable ->
			val mesh = drawable.mesh ?: return@mapNotNull null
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
			drawable.geometryGrid?.let { grid ->
				for (cell in grid.cells) {
					val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
					keyforms += SceneKeyformEntry(
						targetKind = SceneKeyformTargetKind.MESH,
						targetId = drawable.id.raw,
						coordinate = coord,
						vertexDeltas = cell.form.positionDeltas.copyOf(),
					)
				}
			}
			appendChannelKeyforms(keyforms, SceneKeyformTargetKind.MESH, drawable.id.raw, drawable.channelGrids)
			ArtMeshNode(
				id = drawable.id.raw,
				name = drawable.name,
				assetId = assetId,
				layerId = drawable.id.raw,
				restPositions = mesh.positions.copyOf(),
				assetUvs = assetUvs,
				indices = mesh.indices.copyOf(),
				parentDeformerId = drawable.parentDeformerId?.raw,
				partId = partOwnerByDrawable[drawable.id]?.raw,
				drawOrder = drawable.drawOrder,
				opacity = drawable.opacity,
				maskedBy = drawable.maskedBy.map { it.raw },
				invertMask = drawable.invertMask,
				blendMode = drawable.blendMode.name,
				visible = drawable.isVisible,
				locked = !drawable.isSelectable,
				userData = drawable.userData,
				meshingExplicit = mesh.meshing != null,
				meshingUserEdges = mesh.meshing?.userEdges?.copyOf() ?: IntArray(0),
				meshingSupportEdges = mesh.meshing?.supportEdges?.copyOf() ?: IntArray(0),
			)
		}

		val rootChildren = puppet.rootChildren.map { child ->
			when (child) {
				is OrgChild.Part -> SceneChildRef.PartRef(child.id.raw)
				is OrgChild.Drawable -> SceneChildRef.MeshRef(child.id.raw)
			}
		}
		val parameters = puppet.parameters.map { p ->
			SceneParameterNode(
				id = p.id.raw,
				name = p.name,
				min = p.min,
				max = p.max,
				default = p.default,
				repeat = p.repeat,
				kind = p.kind.name,
			)
		}
		val glues = puppet.glues.mapIndexed { index, glue ->
			val glueId = glue.id ?: "glue_${index}_${glue.meshA.raw}_${glue.meshB.raw}"
			appendChannelKeyforms(keyforms, SceneKeyformTargetKind.GLUE, glueId, glue.channelGrids)
			SceneGlueNode(
				id = glueId,
				meshA = glue.meshA.raw,
				meshB = glue.meshB.raw,
				pairs = glue.pairs.map { SceneGluePair(it.indexA, it.indexB, it.weightA, it.weightB) },
				intensity = glue.intensity,
			)
		}
		val deformPaths = puppet.deformPaths.map { path ->
			SceneDeformPathNode(
				id = path.id,
				meshId = path.drawableId.raw,
				points = path.points.map { SceneDeformPathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
				width = path.width,
				hardness = path.hardness,
				closed = path.closed,
				editLevel = path.editLevel,
			)
		}
		val vertexGroups = puppet.vertexGroups.map { group ->
			SceneVertexGroupNode(
				name = group.name,
				meshId = group.drawableId.raw,
				kind = group.kind.jsonName,
				weights = group.weights.copyOf(),
			)
		}
		return SceneState(
			canvasWidth = puppet.canvasWidth.toInt().coerceAtLeast(1),
			canvasHeight = puppet.canvasHeight.toInt().coerceAtLeast(1),
			worldOriginX = puppet.worldOriginX,
			worldOriginY = puppet.worldOriginY,
			pixelsPerUnit = puppet.pixelsPerUnit,
			parts = parts,
			deformers = deformers,
			meshes = meshes,
			rootChildren = rootChildren,
			parameters = parameters,
			keyforms = keyforms,
			glues = glues,
			deformPaths = deformPaths,
			vertexGroups = vertexGroups,
			layers = layers,
			physics = physics,
			parameterTree = puppet.parameterTree.map(::toSceneParamTreeNode),
			parameterLinks = puppet.parameterLinks.map { SceneParameterLink(it.horizontal.raw, it.vertical.raw) },
			rootPartId = puppet.rootPartId?.raw,
			authoredVirtualBones = encodeRigExtensions(puppet, emptyList()),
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
		tileIdByDrawableId: Map<String, io.github.psd2live.rig.model.AtlasTileId> = emptyMap(),
	): PuppetModel {
		val extPair = decodeRigExtensions(scene.authoredVirtualBones)
		val extPuppet = extPair?.first
		val extParams = extPuppet?.parameters?.associateBy { it.id }.orEmpty()
		val extDrawables = extPuppet?.drawables?.associateBy { it.id }.orEmpty()
		val extDeformers = extPuppet?.deformers?.associateBy { it.id }.orEmpty()
		val extParts = extPuppet?.parts?.associateBy { it.id }.orEmpty()

		val parameters = scene.parameters.map { p ->
			val kind = ParameterKind.entries.firstOrNull { it.name.equals(p.kind, ignoreCase = true) }
				?: ParameterKind.NORMAL
			val id = ParameterId(p.id)
			val ep = extParams[id]
			Parameter(
				id = id,
				name = p.name,
				min = p.min,
				max = p.max,
				default = p.default,
				kind = kind,
				repeat = p.repeat,
				keys = ep?.keys,
			)
		}
		val keyformsByTarget = scene.keyforms.groupBy { it.targetKind to it.targetId }
		val parts = scene.parts.map { part ->
			val partEntries = keyformsByTarget[SceneKeyformTargetKind.PART to part.id].orEmpty()
			val id = PartId(part.id)
			val ep = extParts[id]
			val partChannels = buildChannelGrids(
				partEntries,
				defaultOpacity = ep?.composite?.opacity ?: 1f,
				defaultDrawOrder = (ep?.drawOrder ?: io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER).toFloat(),
			)
			val base = Part(
				id = id,
				name = part.name,
				children = part.children.map { child ->
					when (child) {
						is SceneChildRef.PartRef -> OrgChild.Part(PartId(child.id))
						is SceneChildRef.MeshRef -> OrgChild.Drawable(DrawableId(child.id))
					}
				},
				isVisible = part.visible,
				isSelectable = !part.locked,
				channelGrids = partChannels,
			)
			if (ep != null) base.copy(
				blendShapes = ep.blendShapes.ifEmpty { base.blendShapes },
				isSketch = ep.isSketch,
				groupMode = ep.groupMode,
				drawOrder = ep.drawOrder,
				composite = ep.composite,
			) else base
		}

		val deformers: List<Deformer> = scene.deformers.map { node ->
			val kind = if (node is WarpDeformerNode) SceneKeyformTargetKind.WARP else SceneKeyformTargetKind.ROTATION
			val allEntries = keyformsByTarget[kind to node.id].orEmpty()
			val ed = extDeformers[DeformerId(node.id)]
			val cached = deformerCache.get(node)
			if (cached != null && cached.extDeformer === ed && cached.keyforms == allEntries) return@map cached.deformer
			val built = when (node) {
				is WarpDeformerNode -> {
					val entries = allEntries.filter { it.controlPoints != null }
					val grid = buildKeyformGrid(
						entries = entries,
						fallback = WarpLatticeForm(node.controlPoints.copyOf()),
						extract = { WarpLatticeForm(requireNotNull(it.controlPoints).copyOf()) },
					)
					val channelGrids = buildChannelGrids(allEntries, node.opacity, null)
					val w = Deformer.Warp(
						id = DeformerId(node.id),
						name = node.name,
						parent = node.parentDeformerId?.let(::DeformerId),
						partId = node.partId?.let(::PartId),
						rows = node.rows,
						columns = node.columns,
						isQuadTransform = node.isQuadTransform,
						geometryGrid = grid,
						channelGrids = channelGrids,
						opacity = node.opacity,
						isSelectable = !node.locked,
						isVisible = node.visible,
						bezierRows = node.bezierRows,
						bezierColumns = node.bezierColumns,
						bezierControlsByKey = node.bezierControlsByKey,
					)
					val ew = ed as? Deformer.Warp
					if (ew != null) w.copy(
						blendShapes = ew.blendShapes.ifEmpty { w.blendShapes },
						multiplyColor = ew.multiplyColor,
						screenColor = ew.screenColor,
						isEnabled = ew.isEnabled,
					) else w
				}

				is RotationDeformerNode -> {
					val entries = allEntries.filter {
						it.originX != null || it.originY != null || it.angle != null || it.scale != null
					}
					val restForm = RotationPivotForm(node.originX, node.originY, node.angle, node.scale)
					val grid = buildKeyformGrid(
						entries = entries,
						fallback = restForm,
						extract = {
							RotationPivotForm(
								originX = it.originX ?: node.originX,
								originY = it.originY ?: node.originY,
								angle = it.angle ?: node.angle,
								scale = it.scale ?: node.scale,
							)
						},
					)
					val channelGrids = buildChannelGrids(allEntries, node.opacity, null)
					val r = Deformer.Rotation(
						id = DeformerId(node.id),
						name = node.name,
						parent = node.parentDeformerId?.let(::DeformerId),
						partId = node.partId?.let(::PartId),
						baseAngle = node.baseAngle,
						geometryGrid = grid,
						channelGrids = channelGrids,
						opacity = node.opacity,
						flipX = node.flipX,
						flipY = node.flipY,
						isSelectable = !node.locked,
						isVisible = node.visible,
					)
					val er = ed as? Deformer.Rotation
					if (er != null) r.copy(
						blendShapes = er.blendShapes.ifEmpty { r.blendShapes },
						handleLength = er.handleLength,
						multiplyColor = er.multiplyColor,
						screenColor = er.screenColor,
						isEnabled = er.isEnabled,
					) else r
				}
			}
			deformerCache.put(node, CachedDeformer(allEntries, ed, built))
			built
		}

		val drawables = scene.meshes.map { mesh ->
			val placement = plan?.placementForMesh(mesh.id)
				?: plan?.placements?.values?.firstOrNull { it.assetId == mesh.assetId && it.sourceX == 0 && it.sourceY == 0 }
			val pageSpec = placement?.let { plan?.pages?.getOrNull(it.page) }
			val pageW = pageSpec?.width ?: 0
			val pageH = pageSpec?.height ?: 0
			val assetMeta = assets?.asset(mesh.assetId)
			val assetW = assetMeta?.width ?: placement?.sourceWidth ?: 0
			val assetH = assetMeta?.height ?: placement?.sourceHeight ?: 0
			val allEntries = keyformsByTarget[SceneKeyformTargetKind.MESH to mesh.id].orEmpty()
			val tileId = tileIdByDrawableId[mesh.id]
			val ed = extDrawables[DrawableId(mesh.id)]
			val cached = drawableCache.get(mesh)
			if (cached != null &&
				cached.placement == placement &&
				cached.pageWidth == pageW &&
				cached.pageHeight == pageH &&
				cached.assetWidth == assetW &&
				cached.assetHeight == assetH &&
				cached.atlasTileId == tileId &&
				cached.extDrawable === ed &&
				cached.keyforms == allEntries
			) {
				return@map cached.drawable
			}
			val pageUvs = if (placement != null && pageW > 0 && pageH > 0) {
				projectAssetUvsToAtlas(mesh.assetUvs, placement, pageW, pageH, assetW, assetH)
			} else {
				mesh.assetUvs.copyOf()
			}
			val entries = allEntries.filter { it.vertexDeltas != null }
			val grid = if (entries.isEmpty()) null else buildKeyformGrid(
				entries = entries,
				fallback = MeshDeltaForm(FloatArray(mesh.restPositions.size)),
				extract = { MeshDeltaForm(requireNotNull(it.vertexDeltas).copyOf()) },
			)
			val channelGrids = buildChannelGrids(allEntries, mesh.opacity, mesh.drawOrder)
			val blend = BlendMode.entries.firstOrNull { it.name.equals(mesh.blendMode, ignoreCase = true) }
				?: BlendMode.Normal
			val baseBuilt = Drawable(
				id = DrawableId(mesh.id),
				name = mesh.name,
				parentDeformerId = mesh.parentDeformerId?.let(::DeformerId),
				blendMode = blend,
				maskedBy = mesh.maskedBy.map(::DrawableId),
				mesh = DrawableMesh(
					mesh.restPositions.copyOf(),
					pageUvs,
					mesh.indices.copyOf(),
					meshing = if (mesh.meshingExplicit) MeshMeshing(mesh.meshingUserEdges.copyOf(), mesh.meshingSupportEdges.copyOf()) else null,
				),
				geometryGrid = grid,
				channelGrids = channelGrids,
				drawOrder = mesh.drawOrder,
				opacity = mesh.opacity,
				invertMask = mesh.invertMask,
				isVisible = mesh.visible,
				isSelectable = !mesh.locked,
				texturePage = placement?.page ?: -1,
				atlasTileId = tileId,
				userData = mesh.userData,
			)
			val built = if (ed != null) {
				val vertCount = baseBuilt.mesh?.vertexCount
				val expectedVerts = ed.mesh?.vertexCount
					?: ed.blendShapes.firstNotNullOfOrNull { b ->
						b.forms.firstNotNullOfOrNull { f -> f?.positionDeltas?.size?.div(2) }
					}
					// A sparse influence only counts the vertices it lists.
					?: ed.influences.filter { it.vertexIndices.isEmpty() }.firstNotNullOfOrNull { inf ->
						inf.sourceRestPositions?.size?.div(2)
							?: inf.localOffsets?.cells?.firstOrNull()?.form?.positionDeltas?.size?.div(2)
							?: inf.localShapes.firstNotNullOfOrNull { b ->
								b.forms.firstNotNullOfOrNull { f -> f?.positionDeltas?.size?.div(2) }
							}
							?: inf.weights.size.takeIf { it > 0 }
					}
				val sameVerts = expectedVerts == null || vertCount == expectedVerts
				val validInfluences = if (!sameVerts || ed.influences.isEmpty() || vertCount == null) {
					emptyList()
				} else {
					ed.influences.filter { inf ->
						val denseOk = inf.vertexIndices.isNotEmpty() || inf.weights.isEmpty() || inf.weights.size == vertCount
						val sparseOk = inf.vertexIndices.isEmpty() ||
							(inf.weights.size == inf.vertexIndices.size && inf.vertexIndices.all { it in 0 until vertCount })
						val coordinates = 2 * if (inf.vertexIndices.isEmpty()) vertCount else inf.vertexIndices.size
						val restOk = inf.sourceRestPositions == null || inf.sourceRestPositions.size == coordinates
						val offsetsOk = inf.localOffsets == null || inf.localOffsets.cells.all { it.form.positionDeltas.size == coordinates }
						val shapesOk = inf.localShapes.all { b -> b.forms.all { f -> f == null || f.positionDeltas.size == coordinates } }
						denseOk && sparseOk && restOk && offsetsOk && shapesOk
					}
				}
				baseBuilt.copy(
					blendShapes = if (sameVerts && ed.blendShapes.isNotEmpty()) ed.blendShapes else baseBuilt.blendShapes,
					influences = validInfluences.ifEmpty { baseBuilt.influences },
					textureSourceId = ed.textureSourceId ?: baseBuilt.textureSourceId,
					multiplyColor = ed.multiplyColor,
					screenColor = ed.screenColor,
					alphaBlendMode = ed.alphaBlendMode,
					culling = ed.culling,
				)
			} else baseBuilt
			drawableCache.put(mesh, CachedDrawable(placement, pageW, pageH, assetW, assetH, allEntries, tileId, ed, built))
			built
		}

		val rootChildren = if (scene.rootChildren.isNotEmpty()) {
			scene.rootChildren.map { child ->
				when (child) {
					is SceneChildRef.PartRef -> OrgChild.Part(PartId(child.id))
					is SceneChildRef.MeshRef -> OrgChild.Drawable(DrawableId(child.id))
				}
			}
		} else {
			val ownedParts = scene.parts.flatMapTo(HashSet()) { p ->
				p.children.filterIsInstance<SceneChildRef.PartRef>().map { it.id }
			}
			val ownedMeshes = scene.parts.flatMapTo(HashSet()) { p ->
				p.children.filterIsInstance<SceneChildRef.MeshRef>().map { it.id }
			}
			scene.parts.filter { it.id !in ownedParts }.map { OrgChild.Part(PartId(it.id)) } +
				scene.meshes.filter { it.id !in ownedMeshes }.map { OrgChild.Drawable(DrawableId(it.id)) }
		}

		val glues = scene.glues.map { g ->
			val glueEntries = keyformsByTarget[SceneKeyformTargetKind.GLUE to g.id].orEmpty()
			val glueChannels = buildChannelGrids(glueEntries, defaultOpacity = 1f, defaultDrawOrder = null, defaultGlueIntensity = g.intensity)
			Glue(
				meshA = DrawableId(g.meshA),
				meshB = DrawableId(g.meshB),
				pairs = g.pairs.map { GluePair(it.indexA, it.indexB, it.weightA, it.weightB) },
				channelGrids = glueChannels,
				intensity = g.intensity,
				id = g.id,
			)
		}
		val deformPaths = scene.deformPaths.mapNotNull { path ->
			if (path.points.size < 2 || (path.closed && path.points.size < 3)) return@mapNotNull null
			DeformPath(
				id = path.id,
				drawableId = DrawableId(path.meshId),
				points = path.points.map { DeformPathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
				width = path.width,
				hardness = path.hardness,
				closed = path.closed,
				editLevel = path.editLevel,
			)
		}
		val vertexGroups = scene.vertexGroups.map { vg ->
			val kind = runCatching { VertexGroupKind.parse(vg.kind) }.getOrDefault(VertexGroupKind.PIN)
			VertexGroup(vg.name, DrawableId(vg.meshId), kind, vg.weights.copyOf())
		}

		val survivingMeshIds = scene.meshes.mapTo(HashSet()) { it.id }
		val rawSlices = extPuppet?.surfaceSlices.orEmpty().filter { it.meshId.raw in survivingMeshIds }
		val validSliceAndMeshIds = survivingMeshIds + rawSlices.map { it.id.raw }
		val validSlices = rawSlices.map { slice ->
			val cleanedMasks = slice.maskedBy.filter { it.raw in validSliceAndMeshIds }
			val cleanedTex = slice.textureSourceId?.takeIf { it.raw in validSliceAndMeshIds }
			if (cleanedMasks.size == slice.maskedBy.size && cleanedTex == slice.textureSourceId) slice
			else slice.copy(maskedBy = cleanedMasks, textureSourceId = cleanedTex)
		}

		return PuppetModel(
			parameters = parameters,
			parts = parts,
			deformers = deformers,
			drawables = drawables,
			rootChildren = rootChildren,
			rootPartId = scene.rootPartId?.let(::PartId),
			glues = glues,
			parameterLinks = scene.parameterLinks.map { ParameterLink(ParameterId(it.horizontal), ParameterId(it.vertical)) },
			parameterTree = scene.parameterTree.map(::fromSceneParamTreeNode),
			canvasWidth = scene.canvasWidth.toFloat(),
			canvasHeight = scene.canvasHeight.toFloat(),
			worldOriginX = scene.worldOriginX ?: (scene.canvasWidth * 0.5f),
			worldOriginY = scene.worldOriginY ?: (-scene.canvasHeight * 0.5f),
			pixelsPerUnit = scene.pixelsPerUnit ?: extPuppet?.pixelsPerUnit,
			runtimeTarget = runtimeTarget,
			rendersFromSourceLayers = extPuppet?.rendersFromSourceLayers ?: false,
			deformPaths = deformPaths,
			vertexGroups = vertexGroups,
			bones = extPuppet?.bones.orEmpty(),
			surfaceSlices = validSlices,
			landmarks = extPuppet?.landmarks,
		).withDerivedRenderRoot()
	}

	/**
	 * Where the art of the meshes of [puppet] belongs on the canvas, by mesh id: where they lie at rest, or where they are
	 * at the default pose if that is within, as a closed mouth is. Worked out on the first read, since every edit builds
	 * a rig and only exports and modifiers read this.
	 */
	private class CanvasBounds(private val puppet: PuppetModel) : AbstractMap<String, Bounds>() {
		private val bounds by lazy {
			val atDefault = RigCanvasSupport.boundsByDrawable(RigDeformationEvaluator().evaluate(puppet, emptyMap()))
			meshesAtRestOnCanvasRig(puppet).filterValues { it.isNotEmpty() }.mapValues { (id, points) ->
				val (xs, ys) = points.indices.partition { it % 2 == 0 }.toList().map { axis -> axis.map(points::get) }
				val rest = Bounds(xs.min(), ys.min(), xs.max(), ys.max())
				atDefault[id]?.takeIf { it.left >= rest.left && it.top >= rest.top && it.right <= rest.right && it.bottom <= rest.bottom } ?: rest
			}
		}
		override val entries get() = bounds.entries
		override fun get(key: String) = bounds[key]
		override fun containsKey(key: String) = key in bounds
	}

	/**
	 * Builds a [BuiltRig] directly from [SceneState] + [AtlasLayoutPlan] ready for Stage B pipeline and
	 * `RigIrCompiler` cutover without touching any legacy journal or checkpoint replay.
	 */
	fun toBuiltRig(
		scene: SceneState,
		plan: AtlasLayoutPlan? = null,
		runtimeTarget: RuntimeTarget = RuntimeTarget.Cubism50,
		assets: AssetPool? = null,
		tileIdByDrawableId: Map<String, io.github.psd2live.rig.model.AtlasTileId> = emptyMap(),
	): BuiltRig {
		val puppet = toPuppetModel(scene, plan, runtimeTarget, assets, tileIdByDrawableId)
		val pageByDrawable = LinkedHashMap<String, Int>(scene.meshes.size)
		val layerByDrawable = LinkedHashMap<String, String>(scene.meshes.size)
		for (mesh in scene.meshes) {
			val page = plan?.placementForMesh(mesh.id)?.page ?: 0
			pageByDrawable[mesh.id] = page
			mesh.layerId?.let { layerByDrawable[mesh.id] = it }
		}
		for (slice in puppet.surfaceSlices) {
			pageByDrawable[slice.id.raw] = slice.texturePage.takeIf { it >= 0 }
				?: pageByDrawable[slice.meshId.raw]
				?: 0
		}
		val cw = scene.canvasWidth.coerceAtLeast(1).toFloat()
		val ch = scene.canvasHeight.coerceAtLeast(1).toFloat()
		return BuiltRig(
			puppet = puppet,
			pageByDrawableId = pageByDrawable,
			sourceBoundsByDrawableId = CanvasBounds(puppet),
			layerIdByDrawableId = layerByDrawable,
			faceCenterX = cw * 0.5f,
			faceCenterY = ch * 0.5f,
			faceRadiusX = cw * 0.25f,
			faceRadiusY = ch * 0.25f,
			warnings = emptyList(),
			authoredRestPose = scene.authoredRestPose,
			authoredVirtualBones = decodeRigExtensions(scene.authoredVirtualBones)?.second.orEmpty(),
			authoredParameterRoles = scene.authoredParameterRoles.map { ParameterRole(it.role, it.parameters) },
		)
	}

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
		fun resolveAssetIdForLayer(lid: String): AssetId? =
			backed?.assetIdOf(lid)
				?: (layersById[lid] as? io.github.psd2live.document.asset.AssetBackedSourceLayer)?.assetId
				?: assets.asset(lid)?.id
		val layerId = rig.layerIdByDrawableId[drawable.id.raw]
		val textureSourceLayerId = drawable.textureSourceId?.raw?.let { rig.layerIdByDrawableId[it] }
		val tileKey = drawable.atlasTileId?.raw
		val planAssetId = (
			plan?.placementForMesh(drawable.id.raw)
				?: drawable.textureSourceId?.raw?.let { plan?.placementForMesh(it) }
			)?.takeIf { it.kind == io.github.psd2live.document.atlas.AtlasIslandKind.NORMAL }
			?.assetId
			?.takeIf { assets.asset(it) != null }
		val assetId = layerId?.let(::resolveAssetIdForLayer)
			?: textureSourceLayerId?.let(::resolveAssetIdForLayer)
			?: tileKey?.let(assetIdByTileId::get)
			?: layerId?.let(assetIdByTileId::get)
			?: tileKey?.let { tk -> assets.asset(tk)?.id }
			?: planAssetId
			?: assets.asset(drawable.id.raw)?.id
			?: AssetId(layerId ?: tileKey ?: drawable.id.raw)
		val canvasPositions = resolveCanvasPositions(drawable, mesh.positions, rig.puppet)
		val assetUvs = computeAssetUvs(
			drawable = drawable,
			canvasPositions = canvasPositions,
			layerId = layerId ?: textureSourceLayerId,
			layersById = layersById,
			atlas = atlas,
			plan = plan,
			assetRaster = assets.asset(assetId)?.raster,
			puppetAtlas = rig.puppet.atlas,
		)
		return ArtMeshNode(
			id = drawable.id.raw,
			name = drawable.name,
			assetId = assetId,
			layerId = layerId,
			restPositions = mesh.positions.copyOf(),
			assetUvs = assetUvs,
			indices = mesh.indices.copyOf(),
			parentDeformerId = drawable.parentDeformerId?.raw,
			partId = null,
			drawOrder = drawable.drawOrder,
			opacity = drawable.opacity,
			maskedBy = drawable.maskedBy.map { it.raw },
			invertMask = drawable.invertMask,
			blendMode = drawable.blendMode.name,
			visible = drawable.isVisible,
			locked = !drawable.isSelectable,
			userData = drawable.userData,
			meshingExplicit = mesh.meshing != null,
			meshingUserEdges = mesh.meshing?.userEdges?.copyOf() ?: IntArray(0),
			meshingSupportEdges = mesh.meshing?.supportEdges?.copyOf() ?: IntArray(0),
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
			val parentWorld = io.github.psd2live.rig.model.buildRigDeformerWorlds(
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
	): FloatArray {
		require(pageWidth > 0 && pageHeight > 0) { "Atlas page dimensions must be positive" }
		val pw = pageWidth.toFloat()
		val ph = pageHeight.toFloat()
		val out = FloatArray(assetUvs.size)
		var i = 0
		while (i + 1 < assetUvs.size) {
			val pagePt = placement.toPage(assetUvs[i], assetUvs[i + 1])
			out[i] = pagePt[0] / pw
			out[i + 1] = pagePt[1] / ph
			i += 2
		}
		return out
	}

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
	): FloatArray {
		require(pageWidth > 0 && pageHeight > 0) { "Atlas page dimensions must be positive" }
		if (placement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED) {
			val rw = assetWidth.coerceAtLeast(1).toFloat()
			val rh = assetHeight.coerceAtLeast(1).toFloat()
			val insetX = minOf(1f, placement.width * 0.25f)
			val insetY = minOf(1f, placement.height * 0.25f)
			val innerW = (placement.width - 2f * insetX).coerceAtLeast(0.5f)
			val innerH = (placement.height - 2f * insetY).coerceAtLeast(0.5f)
			val posX = placement.x + (placement.width - innerW) * 0.5f
			val posY = placement.y + (placement.height - innerH) * 0.5f
			val sx = innerW / rw
			val sy = innerH / rh
			val out = FloatArray(assetUvs.size)
			var i = 0
			while (i + 1 < assetUvs.size) {
				out[i] = ((posX.toDouble() + assetUvs[i].toDouble() * sx.toDouble()) / pageWidth.toDouble()).toFloat()
				out[i + 1] = ((posY.toDouble() + assetUvs[i + 1].toDouble() * sy.toDouble()) / pageHeight.toDouble()).toFloat()
				i += 2
			}
			return out
		}
		val pw = pageWidth.toFloat()
		val ph = pageHeight.toFloat()
		val out = FloatArray(assetUvs.size)
		val scratch = FloatArray(2)
		var i = 0
		while (i + 1 < assetUvs.size) {
			placement.assetPixelToPagePixel(assetUvs[i], assetUvs[i + 1], scratch)
			out[i] = scratch[0] / pw
			out[i + 1] = scratch[1] / ph
			i += 2
		}
		return out
	}

	private fun toSceneParamTreeNode(node: ParameterNode): SceneParameterTreeNode = when (node) {
		is ParameterNode.Param -> SceneParameterTreeNode.ParamRef(node.id.raw)
		is ParameterNode.Group -> {
			val (colorKind, colorArgb) = when (val c = node.labelColor) {
				ParameterLabelColor.None -> null to null
				is ParameterLabelColor.Preset -> c.kind.name to null
				is ParameterLabelColor.Custom -> null to c.argb
			}
			SceneParameterTreeNode.GroupNode(
				id = node.id.raw,
				name = node.name,
				initiallyOpen = node.initiallyOpen,
				children = node.children.map(::toSceneParamTreeNode),
				labelColorKind = colorKind,
				labelColorArgb = colorArgb,
			)
		}
	}

	private fun fromSceneParamTreeNode(node: SceneParameterTreeNode): ParameterNode = when (node) {
		is SceneParameterTreeNode.ParamRef -> ParameterNode.Param(ParameterId(node.id))
		is SceneParameterTreeNode.GroupNode -> {
			val color = when {
				node.labelColorKind != null -> ParameterLabelColor.Preset.Kind.entries
					.firstOrNull { it.name.equals(node.labelColorKind, ignoreCase = true) }
					?.let { ParameterLabelColor.Preset(it) }
					?: ParameterLabelColor.None
				node.labelColorArgb != null -> ParameterLabelColor.Custom(node.labelColorArgb)
				else -> ParameterLabelColor.None
			}
			ParameterNode.Group(
				id = ParameterGroupId(node.id),
				name = node.name,
				initiallyOpen = node.initiallyOpen,
				children = node.children.map(::fromSceneParamTreeNode),
				labelColor = color,
			)
		}
	}

	internal fun appendChannelKeyforms(
		out: MutableList<SceneKeyformEntry>,
		kind: SceneKeyformTargetKind,
		targetId: String,
		channelGrids: ChannelGrids,
	) {
		if (channelGrids.isEmpty) return
		fun coordOf(grid: KeyformGrid<ChannelValue>, cell: KeyformCell<ChannelValue>): Map<String, Float> =
			grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()

		channelGrids[FormChannel.OPACITY]?.let { grid ->
			for (cell in grid.cells) {
				val value = (cell.form as? ChannelValue.Scalar)?.value ?: continue
				out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), opacity = value)
			}
		}
		channelGrids[FormChannel.DRAW_ORDER]?.let { grid ->
			for (cell in grid.cells) {
				val value = (cell.form as? ChannelValue.Scalar)?.value ?: continue
				out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), drawOrder = value)
			}
		}
		channelGrids[FormChannel.MULTIPLY_COLOR]?.let { grid ->
			for (cell in grid.cells) {
				val color = (cell.form as? ChannelValue.Color)?.color ?: continue
				out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), multiplyColor = floatArrayOf(color.red, color.green, color.blue))
			}
		}
		channelGrids[FormChannel.SCREEN_COLOR]?.let { grid ->
			for (cell in grid.cells) {
				val color = (cell.form as? ChannelValue.Color)?.color ?: continue
				out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), screenColor = floatArrayOf(color.red, color.green, color.blue))
			}
		}
		channelGrids[FormChannel.GLUE_INTENSITY]?.let { grid ->
			for (cell in grid.cells) {
				val value = (cell.form as? ChannelValue.Scalar)?.value ?: continue
				out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), glueIntensity = value)
			}
		}
		channelGrids[FormChannel.FLIP_X]?.let { grid ->
			for (cell in grid.cells) {
				val flag = (cell.form as? ChannelValue.Flag)?.flag ?: continue
				out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), flipX = flag)
			}
		}
		channelGrids[FormChannel.FLIP_Y]?.let { grid ->
			for (cell in grid.cells) {
				val flag = (cell.form as? ChannelValue.Flag)?.flag ?: continue
				out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), flipY = flag)
			}
		}
	}

	private fun buildChannelGrids(
		entries: List<SceneKeyformEntry>,
		defaultOpacity: Float,
		defaultDrawOrder: Float?,
		defaultGlueIntensity: Float = 1f,
	): ChannelGrids {
		if (entries.isEmpty()) return ChannelGrids.Empty
		val map = LinkedHashMap<FormChannel, KeyformGrid<ChannelValue>>()
		val opacityEntries = entries.filter { it.opacity != null }
		if (opacityEntries.isNotEmpty()) {
			map[FormChannel.OPACITY] = buildKeyformGrid(
				entries = opacityEntries,
				fallback = ChannelValue.Scalar(defaultOpacity),
				extract = { ChannelValue.Scalar(requireNotNull(it.opacity)) },
			)
		}
		val drawOrderEntries = entries.filter { it.drawOrder != null }
		if (drawOrderEntries.isNotEmpty() && defaultDrawOrder != null) {
			map[FormChannel.DRAW_ORDER] = buildKeyformGrid(
				entries = drawOrderEntries,
				fallback = ChannelValue.Scalar(defaultDrawOrder),
				extract = { ChannelValue.Scalar(requireNotNull(it.drawOrder)) },
			)
		}
		val multiplyEntries = entries.filter { it.multiplyColor != null && it.multiplyColor.size >= 3 }
		if (multiplyEntries.isNotEmpty()) {
			map[FormChannel.MULTIPLY_COLOR] = buildKeyformGrid(
				entries = multiplyEntries,
				fallback = ChannelValue.Color(ColorRgb.MultiplyIdentity),
				extract = {
					val c = requireNotNull(it.multiplyColor)
					ChannelValue.Color(ColorRgb(c[0], c[1], c[2]))
				},
			)
		}
		val screenEntries = entries.filter { it.screenColor != null && it.screenColor.size >= 3 }
		if (screenEntries.isNotEmpty()) {
			map[FormChannel.SCREEN_COLOR] = buildKeyformGrid(
				entries = screenEntries,
				fallback = ChannelValue.Color(ColorRgb.ScreenIdentity),
				extract = {
					val c = requireNotNull(it.screenColor)
					ChannelValue.Color(ColorRgb(c[0], c[1], c[2]))
				},
			)
		}
		val glueEntries = entries.filter { it.glueIntensity != null }
		if (glueEntries.isNotEmpty()) {
			map[FormChannel.GLUE_INTENSITY] = buildKeyformGrid(
				entries = glueEntries,
				fallback = ChannelValue.Scalar(defaultGlueIntensity),
				extract = { ChannelValue.Scalar(requireNotNull(it.glueIntensity)) },
			)
		}
		val flipXEntries = entries.filter { it.flipX != null }
		if (flipXEntries.isNotEmpty()) {
			map[FormChannel.FLIP_X] = buildKeyformGrid(
				entries = flipXEntries,
				fallback = ChannelValue.Flag(false),
				extract = { ChannelValue.Flag(requireNotNull(it.flipX)) },
			)
		}
		val flipYEntries = entries.filter { it.flipY != null }
		if (flipYEntries.isNotEmpty()) {
			map[FormChannel.FLIP_Y] = buildKeyformGrid(
				entries = flipYEntries,
				fallback = ChannelValue.Flag(false),
				extract = { ChannelValue.Flag(requireNotNull(it.flipY)) },
			)
		}
		return if (map.isEmpty()) ChannelGrids.Empty else ChannelGrids(map)
	}

	internal fun <TForm> restCellOf(
		grid: KeyformGrid<TForm>,
		defaultByParamId: Map<ParameterId, Float>,
	): KeyformCell<TForm>? {
		if (grid.cells.isEmpty()) return null
		if (grid.axes.isEmpty()) return grid.cells.first()
		val targetCoord = IntArray(grid.axes.size) { axisIdx ->
			val axis = grid.axes[axisIdx]
			val def = defaultByParamId[axis.parameterId] ?: 0f
			var bestIdx = 0
			var bestDist = Float.POSITIVE_INFINITY
			for (k in axis.keys.indices) {
				val d = abs(axis.keys[k] - def)
				if (d < bestDist) {
					bestDist = d
					bestIdx = k
				}
			}
			bestIdx
		}
		return grid.cellsByLinearIndex[grid.linearIndexOf(targetCoord)] ?: grid.cells.first()
	}

	private fun <TForm> buildKeyformGrid(
		entries: List<SceneKeyformEntry>,
		fallback: TForm,
		extract: (SceneKeyformEntry) -> TForm,
	): KeyformGrid<TForm> {
		if (entries.isEmpty()) {
			return KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), fallback)))
		}
		val axisOrder = LinkedHashSet<String>()
		for (e in entries) axisOrder += e.coordinate.keys
		val axisIds = axisOrder.toList()
		if (axisIds.isEmpty()) {
			return KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), extract(entries.first()))))
		}
		val keysByAxis = axisIds.map { pid ->
			entries.mapNotNull { it.coordinate[pid]?.let { v -> if (v == 0f) 0f else v } }.distinct().sorted().toFloatArray()
		}
		val axes = axisIds.mapIndexed { idx, pid -> KeyformAxis(ParameterId(pid), keysByAxis[idx]) }
		val cellsByIndex = LinkedHashMap<Int, KeyformCell<TForm>>()
		val gridStub = KeyformGrid<TForm>(axes, emptyList())
		for (entry in entries) {
			val coord = IntArray(axes.size) { aIdx ->
				val pid = axisIds[aIdx]
				val value = entry.coordinate[pid]
				if (value == null) 0 else keysByAxis[aIdx].indexOfFirst { it == value }.coerceAtLeast(0)
			}
			val lin = gridStub.linearIndexOf(coord)
			cellsByIndex[lin] = KeyformCell(coord, extract(entry))
		}
		return KeyformGrid(axes, cellsByIndex.values.toList())
	}

	internal fun computeAssetUvs(
		drawable: Drawable,
		canvasPositions: FloatArray,
		layerId: String?,
		layersById: Map<String, SourceLayer>,
		atlas: PackedAtlas,
		plan: AtlasLayoutPlan? = null,
		assetRaster: io.github.psd2live.document.art.LayerRaster? = null,
		puppetAtlas: io.github.psd2live.rig.model.PuppetAtlas? = null,
	): FloatArray {
		val mesh = requireNotNull(drawable.mesh)
		val islandPlacement = plan?.placementForMesh(drawable.id.raw)
			?: drawable.textureSourceId?.raw?.let { plan?.placementForMesh(it) }
		val islandPage = islandPlacement?.let { plan?.pages?.getOrNull(it.page) }
		if (islandPlacement != null &&
			islandPage != null &&
			islandPage.width > 0 &&
			islandPage.height > 0 &&
			islandPlacement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.NORMAL &&
			mesh.uvs.size == canvasPositions.size
		) {
			val pw = islandPage.width.toFloat()
			val ph = islandPage.height.toFloat()
			val out = FloatArray(mesh.uvs.size)
			val pt = FloatArray(2)
			val check = FloatArray(2)
			val invScale = 1f / maxOf(kotlin.math.abs(islandPlacement.scaleX), kotlin.math.abs(islandPlacement.scaleY), 1e-4f)
			var i = 0
			while (i + 1 < mesh.uvs.size) {
				val targetU = mesh.uvs[i]
				val targetV = mesh.uvs[i + 1]
				val px = targetU * pw
				val py = targetV * ph
				islandPlacement.pagePixelToAssetPixel(px, py, pt)
				var ax = pt[0]
				var ay = pt[1]
				islandPlacement.assetPixelToPagePixel(ax, ay, check)
				if (check[0] / pw != targetU || check[1] / ph != targetV) {
					val stepX = maxOf(Math.ulp(ax), Math.ulp(px) * invScale * 0.5f)
					val stepY = maxOf(Math.ulp(ay), Math.ulp(py) * invScale * 0.5f)
					val candsX = floatArrayOf(ax, Math.nextUp(ax), Math.nextDown(ax), ax + stepX, ax - stepX, ax + 2f * stepX, ax - 2f * stepX)
					val candsY = floatArrayOf(ay, Math.nextUp(ay), Math.nextDown(ay), ay + stepY, ay - stepY, ay + 2f * stepY, ay - 2f * stepY)
					outer@ for (cx in candsX) {
						for (cy in candsY) {
							islandPlacement.assetPixelToPagePixel(cx, cy, check)
							if (check[0] / pw == targetU && check[1] / ph == targetV) {
								ax = cx; ay = cy; break@outer
							}
						}
					}
				}
				out[i] = ax
				out[i + 1] = ay
				i += 2
			}
			return out
		}
		if (islandPlacement != null &&
			islandPage != null &&
			islandPage.width > 0 &&
			islandPage.height > 0 &&
			islandPlacement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED &&
			mesh.uvs.size == canvasPositions.size
		) {
			val layer = layerId?.let(layersById::get)
			val rw = (assetRaster?.width ?: layer?.raster?.width ?: islandPlacement.sourceWidth).coerceAtLeast(1).toFloat()
			val rh = (assetRaster?.height ?: layer?.raster?.height ?: islandPlacement.sourceHeight).coerceAtLeast(1).toFloat()
			val insetX = minOf(1f, islandPlacement.width * 0.25f)
			val insetY = minOf(1f, islandPlacement.height * 0.25f)
			val innerW = (islandPlacement.width - 2f * insetX).coerceAtLeast(0.5f)
			val innerH = (islandPlacement.height - 2f * insetY).coerceAtLeast(0.5f)
			val posX = islandPlacement.x + (islandPlacement.width - innerW) * 0.5f
			val posY = islandPlacement.y + (islandPlacement.height - innerH) * 0.5f
			val sx = innerW / rw
			val sy = innerH / rh
			val hasSpread = mesh.uvs.size >= 4 && (2 until mesh.uvs.size step 2).any {
				mesh.uvs[it] != mesh.uvs[0] || mesh.uvs[it + 1] != mesh.uvs[1]
			}
			if (hasSpread && sx > 0f && sy > 0f) {
				fun invertExact(targetUv: Float, pos: Float, scale: Float, pageSize: Int): Float {
					fun fwd(c: Float): Float = ((pos.toDouble() + c.toDouble() * scale.toDouble()) / pageSize.toDouble()).toFloat()
					val approx = ((targetUv.toDouble() * pageSize - pos.toDouble()) / scale.toDouble()).toFloat()
					if (fwd(approx) == targetUv) return approx
					val halfStep = (Math.ulp(pos + approx * scale) / scale) * 0.5f
					for (k in intArrayOf(1, -1, 2, -2, 3, -3, 4, -4)) {
						val cand = approx + k * halfStep
						if (fwd(cand) == targetUv) return cand
					}
					for (cand in floatArrayOf(Math.nextUp(approx), Math.nextDown(approx))) {
						if (fwd(cand) == targetUv) return cand
					}
					return approx
				}
				val out = FloatArray(mesh.uvs.size)
				var i = 0
				while (i + 1 < mesh.uvs.size) {
					out[i] = invertExact(mesh.uvs[i], posX, sx, islandPage.width)
					out[i + 1] = invertExact(mesh.uvs[i + 1], posY, sy, islandPage.height)
					i += 2
				}
				return out
			}
		}
		val placement = layerId?.let(atlas.placementByLayerId::get)
		val page = placement?.let { atlas.pages.getOrNull(it.page) }
		if (placement != null && page != null && page.width > 0 && page.height > 0 && mesh.uvs.size == canvasPositions.size) {
			if (!placement.collapsed) {
				val invW = 1f / page.width.toFloat()
				val invH = 1f / page.height.toFloat()
				val layer = layerId.let(layersById::get)
				val space = layer?.let(LayerSpace::of)
				val invTransform = layer?.transform?.takeUnless { it.isIdentity }?.inverse()
				val out = FloatArray(mesh.uvs.size)
				var i = 0
				while (i + 1 < mesh.uvs.size) {
					val targetU = mesh.uvs[i]
					val targetV = mesh.uvs[i + 1]
					if (space != null) {
						val cx = canvasPositions[i]
						val cy = canvasPositions[i + 1]
						val fx = invTransform?.x(cx, cy) ?: cx
						val fy = invTransform?.y(cx, cy) ?: cy
						val exactAx = space.canvasToRasterX(fx)
						val exactAy = space.canvasToRasterY(fy)
						val exactPt = placement.toPage(exactAx, exactAy)
						if (exactPt[0] * invW == targetU && exactPt[1] * invH == targetV) {
							out[i] = exactAx
							out[i + 1] = exactAy
							i += 2
							continue
						}
					}
					val px = targetU * page.width
					val py = targetV * page.height
					val local = placement.toRaster(px, py)
					var ax = local[0]
					var ay = local[1]
					val check = placement.toPage(ax, ay)
					if (check[0] * invW != targetU || check[1] * invH != targetV) {
						val axUp = Math.nextUp(ax); val axDn = Math.nextDown(ax)
						val ayUp = Math.nextUp(ay); val ayDn = Math.nextDown(ay)
						outer@ for (cx in floatArrayOf(ax, axUp, axDn)) {
							for (cy in floatArrayOf(ay, ayUp, ayDn)) {
								val pt = placement.toPage(cx, cy)
								if (pt[0] * invW == targetU && pt[1] * invH == targetV) {
									ax = cx; ay = cy; break@outer
								}
							}
						}
					}
					out[i] = ax
					out[i + 1] = ay
					i += 2
				}
				return out
			} else {
				val layer = layerId.let(layersById::get)
				val rw = (assetRaster?.width ?: layer?.raster?.width ?: placement.sourceWidth).coerceAtLeast(1).toFloat()
				val rh = (assetRaster?.height ?: layer?.raster?.height ?: placement.sourceHeight).coerceAtLeast(1).toFloat()
				val insetX = minOf(1f, placement.width * 0.25f)
				val insetY = minOf(1f, placement.height * 0.25f)
				val innerW = (placement.width - 2f * insetX).coerceAtLeast(0.5f)
				val innerH = (placement.height - 2f * insetY).coerceAtLeast(0.5f)
				val posX = placement.x + (placement.width - innerW) * 0.5f
				val posY = placement.y + (placement.height - innerH) * 0.5f
				val sx = innerW / rw
				val sy = innerH / rh
				val hasSpread = mesh.uvs.size >= 4 && (2 until mesh.uvs.size step 2).any {
					mesh.uvs[it] != mesh.uvs[0] || mesh.uvs[it + 1] != mesh.uvs[1]
				}
				if (hasSpread && sx > 0f && sy > 0f) {
					fun invertExact(targetUv: Float, pos: Float, scale: Float, pageSize: Int): Float {
						fun fwd(c: Float): Float = ((pos.toDouble() + c.toDouble() * scale.toDouble()) / pageSize.toDouble()).toFloat()
						val approx = ((targetUv.toDouble() * pageSize - pos.toDouble()) / scale.toDouble()).toFloat()
						if (fwd(approx) == targetUv) return approx
						val halfStep = (Math.ulp(pos + approx * scale) / scale) * 0.5f
						for (k in intArrayOf(1, -1, 2, -2, 3, -3, 4, -4)) {
							val cand = approx + k * halfStep
							if (fwd(cand) == targetUv) return cand
						}
						for (cand in floatArrayOf(Math.nextUp(approx), Math.nextDown(approx))) {
							if (fwd(cand) == targetUv) return cand
						}
						return approx
					}
					val out = FloatArray(mesh.uvs.size)
					var i = 0
					while (i + 1 < mesh.uvs.size) {
						out[i] = invertExact(mesh.uvs[i], posX, sx, page.width)
						out[i + 1] = invertExact(mesh.uvs[i + 1], posY, sy, page.height)
						i += 2
					}
					return out
				}
			}
		}
		// Fallback for modifier-derived tiles (e.g. MouthLipLayer) whose UVs live in puppet.atlas pages
		// rather than the pre-modifier author atlas.
		val tilePlacement = drawable.atlasTileId?.let { puppetAtlas?.tileById?.get(it) }?.placement
		val tilePage = tilePlacement?.let { puppetAtlas?.pages?.getOrNull(it.pageIndex) }
		if (tilePlacement != null && tilePage != null && tilePage.width > 0 && tilePage.height > 0 &&
			mesh.uvs.size == canvasPositions.size && tilePlacement.scaleX != 0f && tilePlacement.scaleY != 0f
		) {
			return io.github.psd2live.core.modifier.RigModifierRasterAssets.unprojectTilePlacementUvs(
				uvs = mesh.uvs,
				tp = tilePlacement,
				pageW = tilePage.width,
				pageH = tilePage.height,
				assetW = assetRaster?.width ?: tilePage.width,
				assetH = assetRaster?.height ?: tilePage.height,
			)
		}
		val layer = layerId?.let(layersById::get)
		if (layer != null) {
			val space = LayerSpace.of(layer)
			val invTransform = layer.transform.takeUnless { it.isIdentity }?.inverse()
			val out = FloatArray(canvasPositions.size)
			var i = 0
			while (i + 1 < canvasPositions.size) {
				val cx = canvasPositions[i]
				val cy = canvasPositions[i + 1]
				val fx = invTransform?.x(cx, cy) ?: cx
				val fy = invTransform?.y(cx, cy) ?: cy
				out[i] = space.canvasToRasterX(fx)
				out[i + 1] = space.canvasToRasterY(fy)
				i += 2
			}
			return out
		}
		return canvasPositions.copyOf()
	}
}
