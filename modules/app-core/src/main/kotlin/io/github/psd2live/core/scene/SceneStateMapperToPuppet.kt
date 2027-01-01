/** SceneState-to-PuppetModel/BuiltRig compilation with identity caching for SceneStateMapper. */
package io.github.psd2live.core.scene

import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.DeformerNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.format.model.ParameterRole
import io.github.psd2live.rig.model.AtlasTileId
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.DEFAULT_DRAW_ORDER
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.DeformPathPoint
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshMeshing
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterLink
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.util.IdentityWeakCache

private class CachedDrawable(
	val placement: AtlasIslandPlacement?,
	val pageWidth: Int,
	val pageHeight: Int,
	val assetWidth: Int,
	val assetHeight: Int,
	val keyforms: List<SceneKeyformEntry>,
	val atlasTileId: AtlasTileId?,
	val extDrawable: Drawable?,
	val drawable: Drawable,
)

private class CachedDeformer(
	val keyforms: List<SceneKeyformEntry>,
	val extDeformer: Deformer?,
	val deformer: Deformer,
)

private val drawableCache = IdentityWeakCache<ArtMeshNode, CachedDrawable>()
private val deformerCache = IdentityWeakCache<DeformerNode, CachedDeformer>()

internal fun toPuppetModelInternal(
	scene: SceneState,
	plan: AtlasLayoutPlan?,
	runtimeTarget: RuntimeTarget,
	assets: AssetPool?,
	tileIdByDrawableId: Map<String, AtlasTileId>,
): PuppetModel {
	val extPair = decodeRigExtensionsInternal(scene.authoredVirtualBones)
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
			defaultDrawOrder = (ep?.drawOrder ?: DEFAULT_DRAW_ORDER).toFloat(),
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
		val pageSpec = if (placement != null && plan != null) plan.pages.getOrNull(placement.page) else null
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
			projectAssetUvsToIsland(mesh.assetUvs, placement, pageW, pageH, assetW, assetH)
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

internal fun toBuiltRigInternal(
	scene: SceneState,
	plan: AtlasLayoutPlan?,
	runtimeTarget: RuntimeTarget,
	assets: AssetPool?,
	tileIdByDrawableId: Map<String, AtlasTileId>,
): BuiltRig {
	val puppet = toPuppetModelInternal(scene, plan, runtimeTarget, assets, tileIdByDrawableId)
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
		authoredVirtualBones = decodeRigExtensionsInternal(scene.authoredVirtualBones)?.second.orEmpty(),
		authoredParameterRoles = scene.authoredParameterRoles.map { ParameterRole(it.role, it.parameters) },
	)
}
