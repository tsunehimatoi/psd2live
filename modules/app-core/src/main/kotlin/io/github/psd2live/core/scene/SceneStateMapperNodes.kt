/** Shared PuppetModel-to-SceneState node mapping helpers for SceneStateMapper. */
package io.github.psd2live.core.scene

import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetBackedSourceLayer
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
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
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneVertexGroupNode
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.partByDrawable

internal data class MappedMeshInput(
	val assetId: AssetId,
	val layerId: String?,
	val assetUvs: FloatArray,
)

internal class MappedRigNodes(
	val parts: List<PartNode>,
	val deformers: List<DeformerNode>,
	val meshes: List<ArtMeshNode>,
	val rootChildren: List<SceneChildRef>,
	val parameters: List<SceneParameterNode>,
	val keyforms: List<SceneKeyformEntry>,
	val glues: List<SceneGlueNode>,
	val deformPaths: List<SceneDeformPathNode>,
	val vertexGroups: List<SceneVertexGroupNode>,
)

internal fun resolveAssetIdForLayer(
	layerId: String,
	backed: AssetBackedSourceArt?,
	layersById: Map<String, SourceLayer>,
	assets: AssetPool,
): AssetId? =
	backed?.assetIdOf(layerId)
		?: (layersById[layerId] as? AssetBackedSourceLayer)?.assetId
		?: assets.asset(layerId)?.id

internal fun buildArtMeshNode(
	drawable: Drawable,
	mesh: DrawableMesh,
	assetId: AssetId,
	layerId: String?,
	assetUvs: FloatArray,
	partId: String?,
): ArtMeshNode = ArtMeshNode(
	id = drawable.id.raw,
	name = drawable.name,
	assetId = assetId,
	layerId = layerId,
	restPositions = mesh.positions.copyOf(),
	assetUvs = assetUvs,
	indices = mesh.indices.copyOf(),
	parentDeformerId = drawable.parentDeformerId?.raw,
	partId = partId,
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

internal fun mapPuppetNodes(
	puppet: PuppetModel,
	resolveMeshInput: (Drawable, DrawableMesh) -> MappedMeshInput,
): MappedRigNodes {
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
		appendChannelKeyformsInternal(keyforms, SceneKeyformTargetKind.PART, part.id.raw, part.channelGrids)
		PartNode(
			id = part.id.raw,
			name = part.name,
			parentPartId = parentPartByPart[part.id.raw],
			children = part.children.map(::toSceneChildRef),
			visible = part.isVisible,
			locked = !part.isSelectable,
		)
	}

	val deformers: List<DeformerNode> = puppet.deformers.map { deformer ->
		when (deformer) {
			is Deformer.Warp -> {
				val restCell = deformer.geometryGrid?.let { restCellOfInternal(it, defaultByParamId) }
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
				appendChannelKeyformsInternal(keyforms, SceneKeyformTargetKind.WARP, deformer.id.raw, deformer.channelGrids)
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
				val rest = deformer.geometryGrid?.let { restCellOfInternal(it, defaultByParamId) }?.form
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
				appendChannelKeyformsInternal(keyforms, SceneKeyformTargetKind.ROTATION, deformer.id.raw, deformer.channelGrids)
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
		val input = resolveMeshInput(drawable, mesh)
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
		appendChannelKeyformsInternal(keyforms, SceneKeyformTargetKind.MESH, drawable.id.raw, drawable.channelGrids)
		buildArtMeshNode(
			drawable = drawable,
			mesh = mesh,
			assetId = input.assetId,
			layerId = input.layerId,
			assetUvs = input.assetUvs,
			partId = partOwnerByDrawable[drawable.id]?.raw,
		)
	}

	val rootChildren = puppet.rootChildren.map(::toSceneChildRef)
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
		appendChannelKeyformsInternal(keyforms, SceneKeyformTargetKind.GLUE, glueId, glue.channelGrids)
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

	return MappedRigNodes(
		parts = parts,
		deformers = deformers,
		meshes = meshes,
		rootChildren = rootChildren,
		parameters = parameters,
		keyforms = keyforms,
		glues = glues,
		deformPaths = deformPaths,
		vertexGroups = vertexGroups,
	)
}

private fun toSceneChildRef(child: OrgChild): SceneChildRef = when (child) {
	is OrgChild.Part -> SceneChildRef.PartRef(child.id.raw)
	is OrgChild.Drawable -> SceneChildRef.MeshRef(child.id.raw)
}
