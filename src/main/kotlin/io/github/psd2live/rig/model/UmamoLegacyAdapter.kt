package io.github.psd2live.rig.model

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RuntimeFeature
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.format.eval.canvasToParentSpaceFor as irCanvasToParentSpaceFor
import io.github.psd2live.format.eval.restMeshesToCanvasSpace as irRestMeshesToCanvasSpace
import io.github.psd2live.targets.cubism.ExportNotice as CubismExportNotice
import io.github.psd2live.targets.cubism.RuntimeTarget as CubismRuntimeTarget
import io.github.psd2live.targets.cubism.cmo3FileFormatVersion
import io.github.psd2live.targets.cubism.cmo3TargetVersionNo
import io.github.psd2live.targets.cubism.moc3.export.Moc3VersionDowngrade
import io.github.psd2live.targets.cubism.mocVersion
import org.umamo.render.eval.CpuDeformationEvaluator
import org.umamo.render.eval.DeformPathMetrics
import org.umamo.render.eval.DeformedGeometry as UmamoDeformedGeometry
import org.umamo.render.eval.DeformerWorld
import org.umamo.render.eval.DrawableSpaceMapping
import org.umamo.render.eval.PartRenderState as UmamoPartRenderState
import org.umamo.render.eval.RotationBlendDeltas
import org.umamo.render.eval.buildDeformerWorlds
import org.umamo.render.eval.drawableSpaceMapping
import org.umamo.render.eval.meshBlendState
import org.umamo.render.eval.rotationBlendDeltas
import org.umamo.render.eval.warpBlendDeltas
import org.umamo.render.puppet.compositeReference
import org.umamo.render.puppet.packedAlphaModeOf
import org.umamo.render.puppet.packedColorModeOf
import org.umamo.runtime.model.AlphaBlendMode as UmamoAlphaBlendMode
import org.umamo.runtime.model.ArtSource as UmamoArtSource
import org.umamo.runtime.model.ArtSourceId as UmamoArtSourceId
import org.umamo.runtime.model.ArtSourceLayer as UmamoArtSourceLayer
import org.umamo.runtime.model.AtlasComposition as UmamoAtlasComposition
import org.umamo.runtime.model.AtlasPage as UmamoAtlasPage
import org.umamo.runtime.model.AtlasPlacement as UmamoAtlasPlacement
import org.umamo.runtime.model.AtlasTile as UmamoAtlasTile
import org.umamo.runtime.model.AtlasTileId as UmamoAtlasTileId
import org.umamo.runtime.model.BlendMode as UmamoBlendMode
import org.umamo.runtime.model.BlendShapeBinding as UmamoBlendShapeBinding
import org.umamo.runtime.model.BlendWeightLimit as UmamoBlendWeightLimit
import org.umamo.runtime.model.BlendWeightLimitPoint as UmamoBlendWeightLimitPoint
import org.umamo.runtime.model.ChannelGrids as UmamoChannelGrids
import org.umamo.runtime.model.ChannelValue as UmamoChannelValue
import org.umamo.runtime.model.ColorRgb as UmamoColorRgb
import org.umamo.runtime.model.DeformPath as UmamoDeformPath
import org.umamo.runtime.model.DeformPathPoint as UmamoDeformPathPoint
import org.umamo.runtime.model.Deformer as UmamoDeformer
import org.umamo.runtime.model.DeformerId as UmamoDeformerId
import org.umamo.runtime.model.Drawable as UmamoDrawable
import org.umamo.runtime.model.DrawableId as UmamoDrawableId
import org.umamo.runtime.model.DrawableMesh as UmamoDrawableMesh
import org.umamo.runtime.model.FormChannel as UmamoFormChannel
import org.umamo.runtime.model.Glue as UmamoGlue
import org.umamo.runtime.model.GluePair as UmamoGluePair
import org.umamo.runtime.model.KeyableTarget as UmamoKeyableTarget
import org.umamo.runtime.model.KeyformAxis as UmamoKeyformAxis
import org.umamo.runtime.model.KeyformCell as UmamoKeyformCell
import org.umamo.runtime.model.KeyformGrid as UmamoKeyformGrid
import org.umamo.runtime.model.KeyformOwner as UmamoKeyformOwner
import org.umamo.runtime.model.MeshDeltaForm as UmamoMeshDeltaForm
import org.umamo.runtime.model.MeshForm as UmamoMeshForm
import org.umamo.runtime.model.OrgChild as UmamoOrgChild
import org.umamo.runtime.model.Parameter as UmamoParameter
import org.umamo.runtime.model.ParameterGroupId as UmamoParameterGroupId
import org.umamo.runtime.model.ParameterId as UmamoParameterId
import org.umamo.runtime.model.ParameterKind as UmamoParameterKind
import org.umamo.runtime.model.ParameterLabelColor as UmamoParameterLabelColor
import org.umamo.runtime.model.ParameterLink as UmamoParameterLink
import org.umamo.runtime.model.ParameterNode as UmamoParameterNode
import org.umamo.runtime.model.Part as UmamoPart
import org.umamo.runtime.model.PartComposite as UmamoPartComposite
import org.umamo.runtime.model.PartForm as UmamoPartForm
import org.umamo.runtime.model.PartGroupMode as UmamoPartGroupMode
import org.umamo.runtime.model.PartId as UmamoPartId
import org.umamo.runtime.model.PuppetAtlas as UmamoPuppetAtlas
import org.umamo.runtime.model.PuppetModel as UmamoPuppetModel
import org.umamo.runtime.model.RenderDrawable as UmamoRenderDrawable
import org.umamo.runtime.model.RenderGroup as UmamoRenderGroup
import org.umamo.runtime.model.RenderNode as UmamoRenderNode
import org.umamo.runtime.model.RotationForm as UmamoRotationForm
import org.umamo.runtime.model.RotationPivotForm as UmamoRotationPivotForm
import org.umamo.runtime.model.RuntimeFeature as UmamoRuntimeFeature
import org.umamo.runtime.model.RuntimeTarget as UmamoRuntimeTarget
import org.umamo.runtime.model.SourceLayerRef as UmamoSourceLayerRef
import org.umamo.runtime.model.VertexGroup as UmamoVertexGroup
import org.umamo.runtime.model.VertexGroupKind as UmamoVertexGroupKind
import org.umamo.runtime.model.WarpForm as UmamoWarpForm
import org.umamo.runtime.model.WarpLatticeForm as UmamoWarpLatticeForm

/**
 * Temporary Phase 2B adapter between `io.github.psd2live.rig.model` and `org.umamo.runtime.model`
 * for callers that still invoke `org.umamo.render.*` or `org.umamo.interop.*` before Phase 2C/2D merge.
 */
/** Weak identity cache so round-trips (`rig -> umamo -> rig` and `model.toUmamo()` calls) preserve untouched object identity. */
private class IdentityWeakCache<K : Any, V : Any>(private val strongValues: Boolean) {
	private class WeakKey<T : Any>(value: T, queue: java.lang.ref.ReferenceQueue<T>?) :
		java.lang.ref.WeakReference<T>(value, queue) {
		val hash: Int = System.identityHashCode(value)
		override fun hashCode(): Int = hash
		override fun equals(other: Any?): Boolean {
			if (this === other) return true
			if (other !is WeakKey<*>) return false
			val a = get() ?: return false
			val b = other.get() ?: return false
			return a === b
		}
	}

	private val queue = java.lang.ref.ReferenceQueue<K>()
	private val map = HashMap<WeakKey<K>, Any>()

	private fun drain() {
		while (true) {
			@Suppress("UNCHECKED_CAST")
			val ref = queue.poll() as WeakKey<K>? ?: break
			map.remove(ref)
		}
	}

	@Suppress("UNCHECKED_CAST")
	@Synchronized
	fun get(key: K): V? {
		drain()
		val entry = map[WeakKey(key, null)] ?: return null
		return if (strongValues) entry as V else (entry as java.lang.ref.WeakReference<V>).get()
	}

	@Synchronized
	fun put(key: K, value: V) {
		drain()
		map[WeakKey(key, queue)] = if (strongValues) value else java.lang.ref.WeakReference(value)
	}
}

private val rigToUmamoCache = IdentityWeakCache<Any, Any>(strongValues = false)
private val umamoToRigCache = IdentityWeakCache<Any, Any>(strongValues = true)

@Suppress("UNCHECKED_CAST")
private inline fun <R : Any, U : Any> cachedToUmamo(rig: R, build: (R) -> U): U {
	(rigToUmamoCache.get(rig) as U?)?.let { return it }
	val created = build(rig)
	rigToUmamoCache.put(rig, created)
	umamoToRigCache.put(created, rig)
	return created
}

@Suppress("UNCHECKED_CAST")
private inline fun <U : Any, R : Any> cachedToRig(umamo: U, build: (U) -> R): R {
	(umamoToRigCache.get(umamo) as R?)?.let { return it }
	return build(umamo)
}

fun RuntimeTarget.toUmamo(): UmamoRuntimeTarget = UmamoRuntimeTarget.valueOf(name)
fun UmamoRuntimeTarget.toRig(): RuntimeTarget = RuntimeTarget.valueOf(name)
fun UmamoRuntimeFeature.toRig(): RuntimeFeature = RuntimeFeature.valueOf(name)

fun DrawableId.toUmamo(): UmamoDrawableId = UmamoDrawableId(raw)
fun PartId.toUmamo(): UmamoPartId = UmamoPartId(raw)
fun DeformerId.toUmamo(): UmamoDeformerId = UmamoDeformerId(raw)
fun ParameterId.toUmamo(): UmamoParameterId = UmamoParameterId(raw)
fun ParameterGroupId.toUmamo(): UmamoParameterGroupId = UmamoParameterGroupId(raw)
fun AtlasTileId.toUmamo(): UmamoAtlasTileId = UmamoAtlasTileId(raw)

fun ChannelGrids.toUmamo(): UmamoChannelGrids = channelGridsToUmamo(this)
fun UmamoChannelGrids.toRig(): ChannelGrids = channelGridsToRig(this)
fun Part.toUmamo(): UmamoPart = cachedToUmamo(this) {
	UmamoPart(
		it.id.toUmamo(), it.name, it.children.map(::orgChildToUmamo), it.isVisible, it.isSketch,
		it.isSelectable, partGroupModeToUmamo(it.groupMode), it.drawOrder,
		channelGridsToUmamo(it.channelGrids), partCompositeToUmamo(it.composite),
		it.blendShapes.map {
			bindingToUmamo(it) { f -> UmamoPartForm(f.drawOrder, f.opacity, f.multiplyColor.toUmamo(), f.screenColor.toUmamo()) }
		},
	)
}
fun UmamoPart.toRig(): Part = cachedToRig(this) {
	Part(
		PartId(it.id.raw), it.name, it.children.map(::orgChildToRig), it.isVisible, it.isSketch,
		it.isSelectable, partGroupModeToRig(it.groupMode), it.drawOrder,
		channelGridsToRig(it.channelGrids), partCompositeToRig(it.composite),
		it.blendShapes.map {
			bindingToRig(it) { f -> PartForm(f.drawOrder, f.opacity, f.multiplyColor.toRig(), f.screenColor.toRig()) }
		},
	)
}
fun UmamoBlendShapeBinding<UmamoWarpForm>.toRigWarpBinding(): BlendShapeBinding<WarpForm> =
	bindingToRig(this) { f -> WarpForm(f.controlPoints, f.opacity, f.multiplyColor.toRig(), f.screenColor.toRig()) }
fun UmamoBlendShapeBinding<UmamoMeshForm>.toRigMeshBinding(): BlendShapeBinding<MeshForm> =
	bindingToRig(this) { f -> MeshForm(f.positionDeltas, f.drawOrder, f.opacity, f.multiplyColor.toRig(), f.screenColor.toRig()) }
fun UmamoDeformPath.toRig(): DeformPath = DeformPath(
	id, DrawableId(drawableId.raw),
	points.map { DeformPathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
	width, hardness, closed, editLevel,
)
fun UmamoKeyformGrid<UmamoMeshDeltaForm>.toRigMeshGrid(): KeyformGrid<MeshDeltaForm> =
	gridToRig(this) { f -> MeshDeltaForm(f.positionDeltas) }
fun UmamoKeyformGrid<UmamoWarpLatticeForm>.toRigWarpGrid(): KeyformGrid<WarpLatticeForm> =
	gridToRig(this) { f -> WarpLatticeForm(f.controlPoints) }
fun UmamoKeyformGrid<UmamoRotationPivotForm>.toRigRotationGrid(): KeyformGrid<RotationPivotForm> =
	gridToRig(this) { f -> RotationPivotForm(f.originX, f.originY, f.angle, f.scale) }
fun UmamoKeyformGrid<UmamoChannelValue>.toRigChannelGrid(): KeyformGrid<ChannelValue> =
	gridToRig(this) { v ->
		when (v) {
			is UmamoChannelValue.Scalar -> ChannelValue.Scalar(v.value)
			is UmamoChannelValue.Color -> ChannelValue.Color(v.color.toRig())
			is UmamoChannelValue.Flag -> ChannelValue.Flag(v.flag)
		}
	}

fun UmamoDrawableId.toRig(): DrawableId = DrawableId(raw)
fun UmamoPartId.toRig(): PartId = PartId(raw)
fun UmamoDeformerId.toRig(): DeformerId = DeformerId(raw)
fun UmamoParameterId.toRig(): ParameterId = ParameterId(raw)
fun VertexGroupKind.toUmamo(): UmamoVertexGroupKind = UmamoVertexGroupKind.valueOf(name)
fun UmamoVertexGroupKind.toRig(): VertexGroupKind = VertexGroupKind.valueOf(name)
fun DeformPathPoint.toUmamo(): UmamoDeformPathPoint = UmamoDeformPathPoint(a, b, c, wa, wb, wc, corner)
fun UmamoDeformPathPoint.toRig(): DeformPathPoint = DeformPathPoint(a, b, c, wa, wb, wc, corner)
fun KeyformAxis.toUmamo(): UmamoKeyformAxis = UmamoKeyformAxis(parameterId.toUmamo(), keys)
fun UmamoKeyformAxis.toRig(): KeyformAxis = KeyformAxis(ParameterId(parameterId.raw), keys)
fun DrawableMesh.toUmamo(): UmamoDrawableMesh = cachedToUmamo(this) { UmamoDrawableMesh(it.positions, it.uvs, it.indices) }
fun UmamoDrawableMesh.toRig(): DrawableMesh = cachedToRig(this) { DrawableMesh(it.positions, it.uvs, it.indices) }
fun Glue.toUmamo(): UmamoGlue = cachedToUmamo(this) {
	UmamoGlue(
		it.meshA.toUmamo(), it.meshB.toUmamo(),
		it.pairs.map { p -> UmamoGluePair(p.indexA, p.indexB, p.weightA, p.weightB) },
		channelGridsToUmamo(it.channelGrids), it.intensity, it.id,
	)
}
fun UmamoGlue.toRig(): Glue = cachedToRig(this) {
	Glue(
		DrawableId(it.meshA.raw), DrawableId(it.meshB.raw),
		it.pairs.map { p -> GluePair(p.indexA, p.indexB, p.weightA, p.weightB) },
		channelGridsToRig(it.channelGrids), it.intensity, it.id,
	)
}
fun OrgChild.toUmamo(): UmamoOrgChild = orgChildToUmamo(this)
fun UmamoOrgChild.toRig(): OrgChild = orgChildToRig(this)
fun UmamoParameter.toRig(): Parameter = Parameter(
	ParameterId(id.raw), name, min, max, default,
	if (kind == UmamoParameterKind.BLEND_SHAPE) ParameterKind.BLEND_SHAPE else ParameterKind.NORMAL,
	repeat, keys,
)
fun UmamoDeformer.toRig(): Deformer = deformerToRig(this)
fun UmamoDrawable.toRig(): Drawable = cachedToRig(this) {
	Drawable(
		DrawableId(it.id.raw), it.name, it.parentDeformerId?.let { d -> DeformerId(d.raw) },
		BlendMode.valueOf(it.blendMode.name), it.maskedBy.map { m -> DrawableId(m.raw) },
		it.mesh?.toRig(),
		it.geometryGrid?.let { g -> gridToRig(g) { f -> MeshDeltaForm(f.positionDeltas) } },
		channelGridsToRig(it.channelGrids), it.drawOrder, it.opacity,
		it.multiplyColor.toRig(), it.screenColor.toRig(), it.invertMask,
		AlphaBlendMode.valueOf(it.alphaBlendMode.name), it.culling, it.isVisible, it.isSelectable,
		it.textureSourceId?.let { s -> DrawableId(s.raw) }, it.texturePage, it.atlasTileId?.let { t -> AtlasTileId(t.raw) },
		it.blendShapes.map {
			b -> bindingToRig(b) { f ->
				MeshForm(f.positionDeltas, f.drawOrder, f.opacity, f.multiplyColor.toRig(), f.screenColor.toRig())
			}
		},
		it.userData,
	)
}

fun BlendMode.toUmamo(): UmamoBlendMode = UmamoBlendMode.valueOf(name)
fun AlphaBlendMode.toUmamo(): UmamoAlphaBlendMode = UmamoAlphaBlendMode.valueOf(name)
fun ColorRgb.toUmamo(): UmamoColorRgb = UmamoColorRgb(red, green, blue)
fun UmamoColorRgb.toRig(): ColorRgb = ColorRgb(red, green, blue)

fun Map<ParameterId, Float>.toUmamoPose(): Map<UmamoParameterId, Float> =
	entries.associate { (k, v) -> k.toUmamo() to v }

fun PuppetAtlas.toUmamo(): UmamoPuppetAtlas = UmamoPuppetAtlas(
	pages = pages.map { UmamoAtlasPage(it.width, it.height) },
	tiles = tiles.map {
		UmamoAtlasTile(
			UmamoAtlasTileId(it.id.raw), it.name, it.width, it.height,
			it.placement?.let { p -> UmamoAtlasPlacement(p.pageIndex, p.positionX, p.positionY, p.scaleX, p.scaleY, p.rotationDegrees) },
			it.source?.let { s -> UmamoSourceLayerRef(UmamoArtSourceId(s.sourceId.raw), s.layerKey, s.stableKey) },
			it.pinned, it.replaces?.let { r -> UmamoAtlasTileId(r.raw) },
		)
	},
	storedUvsAddressPages = storedUvsAddressPages,
	composition = UmamoAtlasComposition(composition.alphaThreshold, composition.extrude),
)

fun UmamoPuppetAtlas.toRig(): PuppetAtlas = PuppetAtlas(
	pages = pages.map { AtlasPage(it.width, it.height) },
	tiles = tiles.map {
		AtlasTile(
			AtlasTileId(it.id.raw), it.name, it.width, it.height,
			it.placement?.let { p -> AtlasPlacement(p.pageIndex, p.positionX, p.positionY, p.scaleX, p.scaleY, p.rotationDegrees) },
			it.source?.let { s -> SourceLayerRef(ArtSourceId(s.sourceId.raw), s.layerKey, s.stableKey) },
			it.pinned, it.replaces?.let { r -> AtlasTileId(r.raw) },
		)
	},
	storedUvsAddressPages = storedUvsAddressPages,
	composition = AtlasComposition(composition.alphaThreshold, composition.extrude),
)

fun Drawable.toUmamo(): UmamoDrawable = cachedToUmamo(this) {
	UmamoDrawable(
		id = it.id.toUmamo(), name = it.name, parentDeformerId = it.parentDeformerId?.toUmamo(),
		blendMode = it.blendMode.toUmamo(), maskedBy = it.maskedBy.map { m -> m.toUmamo() },
		mesh = it.mesh?.toUmamo(),
		geometryGrid = it.geometryGrid?.let { g -> gridToUmamo(g) { f -> UmamoMeshDeltaForm(f.positionDeltas) } },
		channelGrids = channelGridsToUmamo(it.channelGrids), drawOrder = it.drawOrder, opacity = it.opacity,
		multiplyColor = it.multiplyColor.toUmamo(), screenColor = it.screenColor.toUmamo(),
		invertMask = it.invertMask, alphaBlendMode = it.alphaBlendMode.toUmamo(), culling = it.culling,
		isVisible = it.isVisible, isSelectable = it.isSelectable,
		textureSourceId = it.textureSourceId?.toUmamo(), texturePage = it.texturePage,
		atlasTileId = it.atlasTileId?.toUmamo(),
		blendShapes = it.blendShapes.map { b ->
			bindingToUmamo(b) { f ->
				UmamoMeshForm(f.positionDeltas, f.drawOrder, f.opacity, f.multiplyColor.toUmamo(), f.screenColor.toUmamo())
			}
		},
		userData = it.userData,
	)
}

fun PuppetModel.toUmamo(): UmamoPuppetModel = UmamoPuppetModel(
	parameters = parameters.map {
		UmamoParameter(
			it.id.toUmamo(), it.name, it.min, it.max, it.default,
			if (it.kind == ParameterKind.BLEND_SHAPE) UmamoParameterKind.BLEND_SHAPE else UmamoParameterKind.NORMAL,
			it.repeat, it.keys,
		)
	},
	parts = parts.map { it.toUmamo() },
	deformers = deformers.map(::deformerToUmamo),
	drawables = drawables.map { it.toUmamo() },
	rootChildren = rootChildren.map(::orgChildToUmamo),
	rootPartId = rootPartId?.toUmamo(),
	glues = glues.map { it.toUmamo() },
	renderRoot = renderGroupToUmamo(renderRoot),
	parameterLinks = parameterLinks.map { UmamoParameterLink(it.horizontal.toUmamo(), it.vertical.toUmamo()) },
	parameterTree = parameterTree.map(::paramNodeToUmamo),
	canvasWidth = canvasWidth, canvasHeight = canvasHeight,
	worldOriginX = worldOriginX, worldOriginY = worldOriginY,
	pixelsPerUnit = pixelsPerUnit,
	runtimeTarget = runtimeTarget.toUmamo(),
	rendersFromSourceLayers = rendersFromSourceLayers,
	atlas = atlas.toUmamo(),
	sources = sources.map { s ->
		UmamoArtSource(
			UmamoArtSourceId(s.id.raw), s.name, s.path, s.format,
			s.layers.map {
				UmamoArtSourceLayer(
					it.key, it.name, it.groupPath, it.left, it.top, it.width, it.height, it.visible,
					it.present, it.contentHash, it.empty, it.replaced, it.ignored,
				)
			},
			s.contentHash, s.lastModified,
		)
	},
	deformPaths = deformPaths.map { p ->
		UmamoDeformPath(
			p.id, p.drawableId.toUmamo(),
			p.points.map { UmamoDeformPathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
			p.width, p.hardness, p.closed, p.editLevel,
		)
	},
	vertexGroups = vertexGroups.map {
		UmamoVertexGroup(it.name, it.drawableId.toUmamo(), UmamoVertexGroupKind.valueOf(it.kind.name), it.weights)
	},
)

fun UmamoPuppetModel.toRig(): PuppetModel = PuppetModel(
	parameters = parameters.map {
		Parameter(
			ParameterId(it.id.raw), it.name, it.min, it.max, it.default,
			if (it.kind == UmamoParameterKind.BLEND_SHAPE) ParameterKind.BLEND_SHAPE else ParameterKind.NORMAL,
			it.repeat, it.keys,
		)
	},
	parts = parts.map { it.toRig() },
	deformers = deformers.map(::deformerToRig),
	drawables = drawables.map { it.toRig() },
	rootChildren = rootChildren.map(::orgChildToRig),
	rootPartId = rootPartId?.let { PartId(it.raw) },
	glues = glues.map { it.toRig() },
	renderRoot = renderGroupToRig(renderRoot),
	parameterLinks = parameterLinks.map { ParameterLink(ParameterId(it.horizontal.raw), ParameterId(it.vertical.raw)) },
	parameterTree = parameterTree.map(::paramNodeToRig),
	canvasWidth = canvasWidth, canvasHeight = canvasHeight,
	worldOriginX = worldOriginX, worldOriginY = worldOriginY,
	pixelsPerUnit = pixelsPerUnit,
	runtimeTarget = runtimeTarget.toRig(),
	rendersFromSourceLayers = rendersFromSourceLayers,
	atlas = atlas.toRig(),
	sources = sources.map { s ->
		ArtSource(
			ArtSourceId(s.id.raw), s.name, s.path, s.format,
			s.layers.map {
				ArtSourceLayer(
					it.key, it.name, it.groupPath, it.left, it.top, it.width, it.height, it.visible,
					it.present, it.contentHash, it.empty, it.replaced, it.ignored,
				)
			},
			s.contentHash, s.lastModified,
		)
	},
	deformPaths = deformPaths.map { p ->
		DeformPath(
			p.id, DrawableId(p.drawableId.raw),
			p.points.map { DeformPathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
			p.width, p.hardness, p.closed, p.editLevel,
		)
	},
	vertexGroups = vertexGroups.map {
		VertexGroup(it.name, DrawableId(it.drawableId.raw), VertexGroupKind.valueOf(it.kind.name), it.weights)
	},
)

private fun <F, G> gridToUmamo(grid: KeyformGrid<F>, form: (F) -> G): UmamoKeyformGrid<G> = cachedToUmamo(grid) {
	UmamoKeyformGrid(
		it.axes.map { a -> UmamoKeyformAxis(a.parameterId.toUmamo(), a.keys) },
		it.cells.map { c -> UmamoKeyformCell(c.coordinate, form(c.form)) },
	)
}

private fun <F, G> gridToRig(grid: UmamoKeyformGrid<F>, form: (F) -> G): KeyformGrid<G> = cachedToRig(grid) {
	KeyformGrid(
		it.axes.map { a -> KeyformAxis(ParameterId(a.parameterId.raw), a.keys) },
		it.cells.map { c -> KeyformCell(c.coordinate, form(c.form)) },
	)
}

private fun channelGridsToUmamo(grids: ChannelGrids): UmamoChannelGrids =
	if (grids.isEmpty) UmamoChannelGrids.Empty
	else cachedToUmamo(grids) {
		UmamoChannelGrids(it.gridsByChannel.entries.associate { (ch, g) ->
			UmamoFormChannel.valueOf(ch.name) to gridToUmamo(g) { v ->
				when (v) {
					is ChannelValue.Scalar -> UmamoChannelValue.Scalar(v.value)
					is ChannelValue.Color -> UmamoChannelValue.Color(v.color.toUmamo())
					is ChannelValue.Flag -> UmamoChannelValue.Flag(v.flag)
				}
			}
		})
	}

private fun channelGridsToRig(grids: UmamoChannelGrids): ChannelGrids =
	if (grids.isEmpty) ChannelGrids.Empty
	else cachedToRig(grids) {
		ChannelGrids(it.gridsByChannel.entries.associate { (ch, g) ->
			FormChannel.valueOf(ch.name) to gridToRig(g) { v ->
				when (v) {
					is UmamoChannelValue.Scalar -> ChannelValue.Scalar(v.value)
					is UmamoChannelValue.Color -> ChannelValue.Color(v.color.toRig())
					is UmamoChannelValue.Flag -> ChannelValue.Flag(v.flag)
				}
			}
		})
	}

private fun <F : Any, S : Any> bindingToUmamo(b: BlendShapeBinding<F>, form: (F) -> S): UmamoBlendShapeBinding<S> =
	UmamoBlendShapeBinding(
		b.parameterId.toUmamo(), b.keys, b.neutralIndex, b.forms.map { it?.let(form) },
		b.limits.map { l -> UmamoBlendWeightLimit(l.parameterId.toUmamo(), l.points.map { UmamoBlendWeightLimitPoint(it.value, it.weight) }) },
	)

private fun <F : Any, S : Any> bindingToRig(b: UmamoBlendShapeBinding<F>, form: (F) -> S): BlendShapeBinding<S> =
	BlendShapeBinding(
		ParameterId(b.parameterId.raw), b.keys, b.neutralIndex, b.forms.map { it?.let(form) },
		b.limits.map { l -> BlendWeightLimit(ParameterId(l.parameterId.raw), l.points.map { BlendWeightLimitPoint(it.value, it.weight) }) },
	)

private fun orgChildToUmamo(c: OrgChild): UmamoOrgChild = when (c) {
	is OrgChild.Part -> UmamoOrgChild.Part(c.id.toUmamo())
	is OrgChild.Drawable -> UmamoOrgChild.Drawable(c.id.toUmamo())
}

private fun orgChildToRig(c: UmamoOrgChild): OrgChild = when (c) {
	is UmamoOrgChild.Part -> OrgChild.Part(PartId(c.id.raw))
	is UmamoOrgChild.Drawable -> OrgChild.Drawable(DrawableId(c.id.raw))
}

private fun partGroupModeToUmamo(m: PartGroupMode): UmamoPartGroupMode = when (m) {
	PartGroupMode.PassThrough -> UmamoPartGroupMode.PassThrough
	PartGroupMode.Grouped -> UmamoPartGroupMode.Grouped
	PartGroupMode.Isolated -> UmamoPartGroupMode.Isolated
}

private fun partGroupModeToRig(m: UmamoPartGroupMode): PartGroupMode = when (m) {
	UmamoPartGroupMode.PassThrough -> PartGroupMode.PassThrough
	UmamoPartGroupMode.Grouped -> PartGroupMode.Grouped
	UmamoPartGroupMode.Isolated -> PartGroupMode.Isolated
}

private fun partCompositeToUmamo(c: PartComposite) = UmamoPartComposite(
	c.blendMode.toUmamo(), c.alphaBlendMode.toUmamo(), c.maskedBy.map { it.toUmamo() },
	c.maskedByParts.map { it.toUmamo() }, c.invertMask, c.opacity, c.multiplyColor.toUmamo(), c.screenColor.toUmamo(),
)

private fun partCompositeToRig(c: UmamoPartComposite) = PartComposite(
	BlendMode.valueOf(c.blendMode.name), AlphaBlendMode.valueOf(c.alphaBlendMode.name),
	c.maskedBy.map { DrawableId(it.raw) }, c.maskedByParts.map { PartId(it.raw) },
	c.invertMask, c.opacity, c.multiplyColor.toRig(), c.screenColor.toRig(),
)

private fun deformerToUmamo(d: Deformer): UmamoDeformer = cachedToUmamo(d) { d -> when (d) {
	is Deformer.Warp -> UmamoDeformer.Warp(
		d.id.toUmamo(), d.name, d.parent?.toUmamo(), d.partId?.toUmamo(), d.rows, d.columns, d.isQuadTransform,
		d.geometryGrid?.let { gridToUmamo(it) { f -> UmamoWarpLatticeForm(f.controlPoints) } },
		channelGridsToUmamo(d.channelGrids), d.opacity, d.multiplyColor.toUmamo(), d.screenColor.toUmamo(),
		d.isSelectable, d.isVisible, d.isEnabled,
		d.blendShapes.map { bindingToUmamo(it) { f -> UmamoWarpForm(f.controlPoints, f.opacity, f.multiplyColor.toUmamo(), f.screenColor.toUmamo()) } },
	)
	is Deformer.Rotation -> UmamoDeformer.Rotation(
		d.id.toUmamo(), d.name, d.parent?.toUmamo(), d.partId?.toUmamo(), d.baseAngle,
		d.geometryGrid?.let { gridToUmamo(it) { f -> UmamoRotationPivotForm(f.originX, f.originY, f.angle, f.scale) } },
		channelGridsToUmamo(d.channelGrids), d.opacity, d.multiplyColor.toUmamo(), d.screenColor.toUmamo(),
		d.flipX, d.flipY, d.isSelectable, d.isVisible, d.isEnabled,
		d.blendShapes.map {
			bindingToUmamo(it) { f ->
				UmamoRotationForm(
					f.originX, f.originY, f.angle, f.scale, f.flipX, f.flipY,
					f.opacity, f.multiplyColor.toUmamo(), f.screenColor.toUmamo(),
				)
			}
		},
		d.handleLength,
	)
} }

private fun deformerToRig(d: UmamoDeformer): Deformer = cachedToRig(d) { d -> when (d) {
	is UmamoDeformer.Warp -> Deformer.Warp(
		DeformerId(d.id.raw), d.name, d.parent?.let { DeformerId(it.raw) }, d.partId?.let { PartId(it.raw) },
		d.rows, d.columns, d.isQuadTransform,
		d.geometryGrid?.let { gridToRig(it) { f -> WarpLatticeForm(f.controlPoints) } },
		channelGridsToRig(d.channelGrids), d.opacity, d.multiplyColor.toRig(), d.screenColor.toRig(),
		d.isSelectable, d.isVisible, d.isEnabled,
		d.blendShapes.map { bindingToRig(it) { f -> WarpForm(f.controlPoints, f.opacity, f.multiplyColor.toRig(), f.screenColor.toRig()) } },
	)
	is UmamoDeformer.Rotation -> Deformer.Rotation(
		DeformerId(d.id.raw), d.name, d.parent?.let { DeformerId(it.raw) }, d.partId?.let { PartId(it.raw) },
		d.baseAngle,
		d.geometryGrid?.let { gridToRig(it) { f -> RotationPivotForm(f.originX, f.originY, f.angle, f.scale) } },
		channelGridsToRig(d.channelGrids), d.opacity, d.multiplyColor.toRig(), d.screenColor.toRig(),
		d.flipX, d.flipY, d.isSelectable, d.isVisible, d.isEnabled,
		d.blendShapes.map {
			bindingToRig(it) { f ->
				RotationForm(
					f.originX, f.originY, f.angle, f.scale, f.flipX, f.flipY,
					f.opacity, f.multiplyColor.toRig(), f.screenColor.toRig(),
				)
			}
		},
		d.handleLength,
	)
} }

private fun renderGroupToUmamo(g: RenderGroup): UmamoRenderGroup = UmamoRenderGroup(
	g.partId?.toUmamo(), g.drawOrder,
	g.children.map { child ->
		when (child) {
			is RenderDrawable -> UmamoRenderDrawable(child.id.toUmamo())
			is RenderGroup -> renderGroupToUmamo(child)
		}
	},
	channelGridsToUmamo(g.channelGrids), g.composite?.let(::partCompositeToUmamo),
)

private fun renderGroupToRig(g: UmamoRenderGroup): RenderGroup = RenderGroup(
	g.partId?.let { PartId(it.raw) }, g.drawOrder,
	g.children.map { child ->
		when (child) {
			is UmamoRenderDrawable -> RenderDrawable(DrawableId(child.id.raw))
			is UmamoRenderGroup -> renderGroupToRig(child)
		}
	},
	channelGridsToRig(g.channelsOrEmpty()), g.composite?.let(::partCompositeToRig),
)

private fun UmamoRenderGroup.channelsOrEmpty(): UmamoChannelGrids = channelGrids

private fun paramNodeToUmamo(n: ParameterNode): UmamoParameterNode = when (n) {
	is ParameterNode.Param -> UmamoParameterNode.Param(n.id.toUmamo())
	is ParameterNode.Group -> UmamoParameterNode.Group(
		UmamoParameterGroupId(n.id.raw), n.name, n.initiallyOpen, n.children.map(::paramNodeToUmamo),
		when (val c = n.labelColor) {
			ParameterLabelColor.None -> UmamoParameterLabelColor.None
			is ParameterLabelColor.Preset -> UmamoParameterLabelColor.Preset(UmamoParameterLabelColor.Preset.Kind.valueOf(c.kind.name))
			is ParameterLabelColor.Custom -> UmamoParameterLabelColor.Custom(c.argb)
		},
	)
}

private fun paramNodeToRig(n: UmamoParameterNode): ParameterNode = when (n) {
	is UmamoParameterNode.Param -> ParameterNode.Param(ParameterId(n.id.raw))
	is UmamoParameterNode.Group -> ParameterNode.Group(
		ParameterGroupId(n.id.raw), n.name, n.initiallyOpen, n.children.map(::paramNodeToRig),
		when (val c = n.labelColor) {
			UmamoParameterLabelColor.None -> ParameterLabelColor.None
			is UmamoParameterLabelColor.Preset -> ParameterLabelColor.Preset(ParameterLabelColor.Preset.Kind.valueOf(c.kind.name))
			is UmamoParameterLabelColor.Custom -> ParameterLabelColor.Custom(c.argb)
		},
	)
}

fun Parameter.toUmamo(): UmamoParameter = UmamoParameter(
	id.toUmamo(), name, min, max, default,
	if (kind == ParameterKind.BLEND_SHAPE) UmamoParameterKind.BLEND_SHAPE else UmamoParameterKind.NORMAL,
	repeat, keys,
)

fun Deformer.toUmamo(): UmamoDeformer = deformerToUmamo(this)
fun Deformer.Warp.toUmamo(): UmamoDeformer.Warp = deformerToUmamo(this) as UmamoDeformer.Warp
fun Deformer.Rotation.toUmamo(): UmamoDeformer.Rotation = deformerToUmamo(this) as UmamoDeformer.Rotation

fun ChannelValue.toUmamo(): UmamoChannelValue = when (this) {
	is ChannelValue.Scalar -> UmamoChannelValue.Scalar(value)
	is ChannelValue.Color -> UmamoChannelValue.Color(color.toUmamo())
	is ChannelValue.Flag -> UmamoChannelValue.Flag(flag)
}

fun KeyformOwner.toUmamo(): UmamoKeyformOwner = when (this) {
	is KeyformOwner.Drawable -> UmamoKeyformOwner.Drawable(id.toUmamo())
	is KeyformOwner.Part -> UmamoKeyformOwner.Part(id.toUmamo())
	is KeyformOwner.Deformer -> UmamoKeyformOwner.Deformer(id.toUmamo())
	is KeyformOwner.Glue -> UmamoKeyformOwner.Glue(meshA.toUmamo(), meshB.toUmamo(), authoredId)
}

fun KeyableTarget.toUmamo(): UmamoKeyableTarget =
	UmamoKeyableTarget(owner.toUmamo(), UmamoFormChannel.valueOf(channel.name))

class RigPartRenderState(
	val opacity: Float,
	val multiplyColor: ColorRgb,
	val screenColor: ColorRgb,
)

class RigDeformedGeometry(
	val worldPositions: Map<DrawableId, FloatArray>,
	val drawOrder: Map<DrawableId, Float>,
	val opacity: Map<DrawableId, Float>,
	val multiplyColor: Map<DrawableId, ColorRgb> = emptyMap(),
	val screenColor: Map<DrawableId, ColorRgb> = emptyMap(),
	val partDrawOrders: Map<PartId, Float> = emptyMap(),
	val partCompositeStates: Map<PartId, RigPartRenderState> = emptyMap(),
) {
	fun withWorldPositions(positions: Map<DrawableId, FloatArray>): RigDeformedGeometry =
		RigDeformedGeometry(positions, drawOrder, opacity, multiplyColor, screenColor, partDrawOrders, partCompositeStates)
}

fun UmamoDeformedGeometry.toRig(): RigDeformedGeometry = RigDeformedGeometry(
	worldPositions = worldPositions.mapKeys { DrawableId(it.key.raw) },
	drawOrder = drawOrder.mapKeys { DrawableId(it.key.raw) },
	opacity = opacity.mapKeys { DrawableId(it.key.raw) },
	multiplyColor = multiplyColor.entries.associate { DrawableId(it.key.raw) to it.value.toRig() },
	screenColor = screenColor.entries.associate { DrawableId(it.key.raw) to it.value.toRig() },
	partDrawOrders = partDrawOrders.mapKeys { PartId(it.key.raw) },
	partCompositeStates = partCompositeStates.entries.associate { (k, v) ->
		PartId(k.raw) to RigPartRenderState(v.opacity, v.multiplyColor.toRig(), v.screenColor.toRig())
	},
)

fun RigDeformedGeometry.toUmamo(): UmamoDeformedGeometry = UmamoDeformedGeometry(
	worldPositions = worldPositions.mapKeys { it.key.toUmamo() },
	drawOrder = drawOrder.mapKeys { it.key.toUmamo() },
	opacity = opacity.mapKeys { it.key.toUmamo() },
	multiplyColor = multiplyColor.entries.associate { it.key.toUmamo() to it.value.toUmamo() },
	screenColor = screenColor.entries.associate { it.key.toUmamo() to it.value.toUmamo() },
	partDrawOrders = partDrawOrders.mapKeys { it.key.toUmamo() },
	partCompositeStates = partCompositeStates.entries.associate { (k, v) ->
		k.toUmamo() to UmamoPartRenderState(v.opacity, v.multiplyColor.toUmamo(), v.screenColor.toUmamo())
	},
)

class RigDeformationEvaluator {
	private val umamo = CpuDeformationEvaluator()
	fun evaluate(model: PuppetModel, parameters: Map<ParameterId, Float>): RigDeformedGeometry =
		umamo.evaluate(model.toUmamo(), parameters.toUmamoPose()).toRig()
}

sealed interface RigRenderPlanNode
class RigRenderPlanDrawable(val id: DrawableId) : RigRenderPlanNode
class RigRenderPlanComposite(
	val partId: PartId,
	val composite: PartComposite,
	val children: List<RigRenderPlanNode>,
) : RigRenderPlanNode

fun renderPlanRig(
	root: RenderGroup,
	drawOrder: Map<DrawableId, Float>,
	partDrawOrders: Map<PartId, Float> = emptyMap(),
): List<RigRenderPlanNode> {
	fun sortKey(node: RenderNode): Int = when (node) {
		is RenderDrawable -> ((drawOrder[node.id] ?: DEFAULT_DRAW_ORDER.toFloat()) + 0.001f).toInt()
		is RenderGroup -> node.partId?.let { partDrawOrders[it] }?.let { (it + 0.001f).toInt() } ?: node.drawOrder
	}

	fun emit(group: RenderGroup, into: ArrayList<RigRenderPlanNode>) {
		for (child in group.children.sortedBy(::sortKey)) {
			when (child) {
				is RenderDrawable -> into.add(RigRenderPlanDrawable(child.id))
				is RenderGroup -> {
					val composite = child.composite
					val partId = child.partId
					if (composite != null && partId != null) {
						val subtree = ArrayList<RigRenderPlanNode>()
						emit(child, subtree)
						into.add(RigRenderPlanComposite(partId, composite, subtree))
					} else {
						emit(child, into)
					}
				}
			}
		}
	}

	val nodes = ArrayList<RigRenderPlanNode>()
	emit(root, nodes)
	return nodes
}

fun buildRigDeformerWorlds(
	deformers: List<Deformer>,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
	channelOverrides: Map<KeyableTarget, ChannelValue> = emptyMap(),
): Map<DeformerId, DeformerWorld> = buildDeformerWorlds(
	deformers.map(::deformerToUmamo),
	{ paramValue(ParameterId(it.raw)) },
	{ defaultValue(ParameterId(it.raw)) },
	channelOverrides.entries.associate { (k, v) -> k.toUmamo() to v.toUmamo() },
).mapKeys { DeformerId(it.key.raw) }

fun drawableSpaceMappingRig(
	model: PuppetModel,
	parameters: Map<ParameterId, Float>,
	drawableId: DrawableId,
): DrawableSpaceMapping? = drawableSpaceMapping(model.toUmamo(), parameters.toUmamoPose(), drawableId.toUmamo())

fun deformPathCanvasScaleRig(model: PuppetModel, drawable: Drawable): Float =
	DeformPathMetrics.canvasScale(model.toUmamo(), drawable.toUmamo())

fun restMeshesToCanvasSpaceRig(
	model: PuppetModel,
	initialPoseOverrides: Map<ParameterId, Float> = emptyMap(),
): PuppetModel = RigIrMapper.fromIr(
	irRestMeshesToCanvasSpace(RigIrMapper.toIr(model), RigIrMapper.poseToIr(initialPoseOverrides)),
)

fun canvasToParentSpaceForRig(
	puppet: PuppetModel,
	initialPoseOverrides: Map<ParameterId, Float> = emptyMap(),
): (DrawableId, FloatArray) -> FloatArray? {
	val delegate = irCanvasToParentSpaceFor(RigIrMapper.toIr(puppet), RigIrMapper.poseToIr(initialPoseOverrides))
	return { id, points -> delegate(id.raw, points) }
}

class RigMeshBlendContribution(
	val bindingIndex: Int,
	val keyIndex: Int,
	val form: MeshForm,
	val weight: Float,
)

class RigMeshBlendState(
	val contributions: List<RigMeshBlendContribution>,
	val referenceDeltas: FloatArray?,
	val referenceDrawOrder: Float,
	val referenceOpacity: Float,
	val referenceMultiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val referenceScreenColor: ColorRgb = ColorRgb.ScreenIdentity,
)

fun meshBlendStateRig(
	drawable: Drawable,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
): RigMeshBlendState? {
	val umamo = meshBlendState(
		drawable.toUmamo(),
		{ paramValue(ParameterId(it.raw)) },
		{ defaultValue(ParameterId(it.raw)) },
	) ?: return null
	return RigMeshBlendState(
		contributions = umamo.contributions.map { c ->
			RigMeshBlendContribution(
				c.bindingIndex,
				c.keyIndex,
				MeshForm(c.form.positionDeltas, c.form.drawOrder, c.form.opacity, c.form.multiplyColor.toRig(), c.form.screenColor.toRig()),
				c.weight,
			)
		},
		referenceDeltas = umamo.referenceDeltas,
		referenceDrawOrder = umamo.referenceDrawOrder,
		referenceOpacity = umamo.referenceOpacity,
		referenceMultiplyColor = umamo.referenceMultiplyColor.toRig(),
		referenceScreenColor = umamo.referenceScreenColor.toRig(),
	)
}

fun warpBlendDeltasRig(
	warp: Deformer.Warp,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
): FloatArray? = warpBlendDeltas(
	deformerToUmamo(warp) as UmamoDeformer.Warp,
	{ paramValue(ParameterId(it.raw)) },
	{ defaultValue(ParameterId(it.raw)) },
)

fun rotationBlendDeltasRig(
	rotation: Deformer.Rotation,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
): RotationBlendDeltas? = rotationBlendDeltas(
	deformerToUmamo(rotation) as UmamoDeformer.Rotation,
	{ paramValue(ParameterId(it.raw)) },
	{ defaultValue(ParameterId(it.raw)) },
)

fun packedColorModeRig(mode: BlendMode): Int = packedColorModeOf(mode.toUmamo())
fun packedAlphaModeRig(mode: AlphaBlendMode): Int = packedAlphaModeOf(mode.toUmamo())
fun compositeReferenceRig(src: FloatArray, dst: FloatArray, blend: BlendMode, alphaBlend: AlphaBlendMode): FloatArray =
	compositeReference(src, dst, blend.toUmamo(), alphaBlend.toUmamo())

private fun RuntimeTarget.toCubismTarget(): CubismRuntimeTarget = CubismRuntimeTarget.valueOf(name)

fun RuntimeTarget.mocVersionRig() = toCubismTarget().mocVersion()
fun RuntimeTarget.cmo3TargetVersionNoRig(): Int = toCubismTarget().cmo3TargetVersionNo()
fun RuntimeTarget.cmo3FileFormatVersionRig(): String = toCubismTarget().cmo3FileFormatVersion()

class RigFeatureNotice(val feature: RuntimeFeature, val subjects: List<String>)

fun stripForMoc3NoticesRig(puppet: PuppetModel, target: RuntimeTarget): List<RigFeatureNotice> =
	Moc3VersionDowngrade.strip(RigIrMapper.toIr(puppet), target.mocVersionRig()).notices
		.filterIsInstance<CubismExportNotice.FeatureStripped>()
		.map { RigFeatureNotice(RuntimeFeature.valueOf(it.feature.name), it.subjects) }

fun stripForCmo3NoticesRig(puppet: PuppetModel, target: RuntimeTarget): List<RigFeatureNotice> =
	Moc3VersionDowngrade.stripForCmo3(RigIrMapper.toIr(puppet), target.toCubismTarget()).notices
		.filterIsInstance<CubismExportNotice.FeatureStripped>()
		.map { RigFeatureNotice(RuntimeFeature.valueOf(it.feature.name), it.subjects) }

fun BlendWeightLimit.toUmamo(): UmamoBlendWeightLimit =
	UmamoBlendWeightLimit(parameterId.toUmamo(), points.map { UmamoBlendWeightLimitPoint(it.value, it.weight) })
