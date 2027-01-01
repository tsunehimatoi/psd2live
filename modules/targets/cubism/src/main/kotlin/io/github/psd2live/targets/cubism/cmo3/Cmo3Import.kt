/** Imports a parsed CMO3 CModelSource graph into RigIR and atlas ingest metadata. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.Authoring
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterLink
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.RuntimeFeature
import io.github.psd2live.targets.cubism.alphaBlendOfToken
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3TargetVersion
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CFloatColor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CLabelColor
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CRotationDeformerForm
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.GEditableMesh2
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ACForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.AlphaComposition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CAffecterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CArtMeshSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDeformerSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CDrawableSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CEditableMeshExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGlueForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CGlueSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CImageCanvas
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CModelInfo
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroup
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterGroupSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CParameterSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPartSourceSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CPoint
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CRotationDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInputExtension
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureInput_TextureAtlasRegion
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CTextureManager
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerForm
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CWarpDeformerSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.ColorComposition
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.GTexture2D
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyFormMorphTarget
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyFormMorphTargetSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyOnParameter
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformBindingSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridAccessKey
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformGridSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.KeyformOnGrid
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MorphTargetBlendWeightConstraint
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.MorphTargetBlendWeightConstraintSet
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.Type
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Guid
import io.github.psd2live.targets.cubism.cmo3.format.model.identity.Id
import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine
import io.github.psd2live.targets.cubism.colorBlendOfToken
import io.github.psd2live.targets.cubism.internal.BundledMeshForm
import io.github.psd2live.targets.cubism.internal.BundledPartForm
import io.github.psd2live.targets.cubism.internal.BundledRotationForm
import io.github.psd2live.targets.cubism.internal.BundledWarpForm
import io.github.psd2live.targets.cubism.internal.asChannelTrack
import io.github.psd2live.targets.cubism.internal.channelsOf
import io.github.psd2live.targets.cubism.internal.fanOutMesh
import io.github.psd2live.targets.cubism.internal.fanOutRotation
import io.github.psd2live.targets.cubism.internal.fanOutWarp
import io.github.psd2live.format.eval.meshesOnCanvas
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.targets.cubism.internal.withChannelsCompacted
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.lowering.CubismSeamLifter
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.runtimeTargetOfCmo3Target
import kotlin.math.abs

/** Maps a parsed CMO3 model graph into [RigIR]. */
public object Cmo3Import {
	public fun toIr(root: CModelSource, compactChannels: Boolean = true): RigIR =
		importModelSource(root, compactChannels).ir

	public fun fromModelSource(modelSource: CModelSource, compactChannels: Boolean = true): RigIR =
		importModelSource(modelSource, compactChannels).ir

	/**
	 * [fromModelSource] with every mesh resting where the file keeps its base: on the canvas in pixels, whatever its
	 * parent. Journals of old projects hold offsets from there, so only their conversion may ask for it. Under a warp
	 * each key then loses the digits that the pixels take.
	 */
	public fun fromModelSourceRestingOnCanvas(modelSource: CModelSource): RigIR =
		importModelSource(modelSource, compactChannels = true, restOnCanvas = true).ir

	public fun importModelSource(modelSource: CModelSource, compactChannels: Boolean = true): Cmo3ImportedDocument =
		importModelSource(modelSource, compactChannels, restOnCanvas = false)

	private fun importModelSource(modelSource: CModelSource, compactChannels: Boolean, restOnCanvas: Boolean): Cmo3ImportedDocument {
		val parameterSources =
			elementsOf((modelSource.parameterSourceSet as? CParameterSourceSet)?._sources)
				.filterIsInstance<CParameterSource>()
		val partSources =
			elementsOf((modelSource.partSourceSet as? CPartSourceSet)?._sources)
				.filterIsInstance<CPartSource>()
		val deformerSources =
			elementsOf((modelSource.deformerSourceSet as? CDeformerSourceSet)?._sources)
				.filterIsInstance<ACDeformerSource>()
		val drawableSources =
			elementsOf((modelSource.drawableSourceSet as? CDrawableSourceSet)?._sources)
				.filterIsInstance<CArtMeshSource>()

		val rootPart = modelSource.rootPart
		val rootPartUuid =
			when (rootPart) {
				is CPartSource -> uuidOf(rootPart.guid)
				else -> uuidOf(rootPart)
			}
		val userPartSources = partSources.filter { uuidOf(it.guid) != rootPartUuid }

		val partIdByUuid =
			buildMap {
				for (part in userPartSources) {
					val uuid = uuidOf(part.guid) ?: continue
					val id = idStrOf(part.id) ?: continue
					put(uuid, id)
				}
			}
		val deformerIdByUuid =
			buildMap {
				for (deformer in deformerSources) {
					val uuid = uuidOf(deformer.guid) ?: continue
					val id = idStrOf(deformer.id) ?: continue
					put(uuid, id)
				}
			}
		val drawableIdByUuid =
			buildMap {
				for (drawable in drawableSources) {
					val uuid = uuidOf(drawable.guid) ?: continue
					val id = idStrOf(drawable.id) ?: continue
					put(uuid, id)
				}
			}
		val paramIdByUuid =
			buildMap {
				for (param in parameterSources) {
					val uuid = uuidOf(param.guid) ?: continue
					val id = idStrOf(param.id) ?: continue
					put(uuid, id)
				}
			}

		val parameters =
			parameterSources.map { source ->
				Parameter(
					id = idStrOf(source.id).orEmpty(),
					name = source.name ?: idStrOf(source.id).orEmpty(),
					min = source.minValue,
					max = source.maxValue,
					default = source.defaultValue,
					repeat = source.isRepeat,
					blend = (source.paramType as? Type) == Type.MORPH_TARGET,
				)
			}

		val parameterLinks =
			buildList {
				var sourceIndex = 0
				while (sourceIndex < parameterSources.size) {
					val source = parameterSources[sourceIndex]
					val nextSource = parameterSources.getOrNull(sourceIndex + 1)
					if (source.combined && nextSource != null) {
						val horizontalId = idStrOf(source.id)
						val verticalId = idStrOf(nextSource.id)
						if (horizontalId != null && verticalId != null) {
							add(ParameterLink(horizontalId, verticalId))
						}
						sourceIndex += 2
					} else {
						sourceIndex += 1
					}
				}
			}

		val parameterGroupByUuid =
			buildMap {
				val groups = (modelSource.parameterGroupSet as? CParameterGroupSet)?._groups
				for (group in elementsOf(groups).filterIsInstance<CParameterGroup>()) {
					val uuid = uuidOf(group.guid) ?: continue
					put(uuid, group)
				}
			}
		val parameterTree =
			buildParameterTree(modelSource.rootParameterGroup as? CParameterGroup, parameterGroupByUuid, paramIdByUuid)

		val renderIndexByUuid = partsTreeRenderOrder(modelSource, partSources)

		fun orgChildrenOf(childGuids: Any?): List<ChildRef> =
			elementsOf(childGuids).mapNotNull { childGuid ->
				val childUuid = uuidOf(childGuid) ?: return@mapNotNull null
				drawableIdByUuid[childUuid]?.let { return@mapNotNull ChildRef.MeshRef(it) }
				partIdByUuid[childUuid]?.let { return@mapNotNull ChildRef.PartRef(it) }
				null
			}

		fun partStaticDrawOrder(part: CPartSource): Int =
			elementsOf(part.keyforms).filterIsInstance<CPartForm>().firstOrNull()?.drawOrder ?: part.defaultOrder_forEditor

		fun isPre53Part(part: CPartSource): Boolean = part.colorComposition == null

		fun resolvedPartOpacity(rawOpacity: Float, isPre53: Boolean): Float =
			if (isPre53 && rawOpacity == 0f) 1f else rawOpacity

		fun partChannelsOf(part: CPartSource): Channels {
			val bundled =
				buildGrid(part.keyformGridSource, part.keyforms, paramIdByUuid) { form ->
					(form as? CPartForm)?.let {
						BundledPartForm(
							drawOrder = it.drawOrder.toFloat(),
							opacity = resolvedPartOpacity(it.opacity, isPre53Part(part)),
							multiply = colorRgbOf(it.multiplyColor) ?: Rgb.White,
							screen = colorRgbOf(it.screenColor) ?: Rgb.Black,
						)
					}
				}
					?.takeIf { it.axes.isNotEmpty() } ?: return emptyMap()
			return channelsOf(
				Channel.DRAW_ORDER to bundled.asChannelTrack { form -> ChannelValue.Scalar(form.drawOrder) },
				Channel.OPACITY to bundled.asChannelTrack { form -> ChannelValue.Scalar(form.opacity) },
				Channel.MULTIPLY_COLOR to bundled.asChannelTrack { form -> ChannelValue.Color(form.multiply) },
				Channel.SCREEN_COLOR to bundled.asChannelTrack { form -> ChannelValue.Color(form.screen) },
			)
		}

		fun partCompositeOf(source: CPartSource): Composite {
			val firstForm = elementsOf(source.keyforms).filterIsInstance<CPartForm>().firstOrNull()
			return Composite(
				blend = colorBlendOfToken((source.colorComposition as? ColorComposition)?.name),
				alphaBlend = alphaBlendOfToken((source.alphaComposition as? AlphaComposition)?.name),
				maskedBy = resolveGuids(source.clipGuidList, drawableIdByUuid),
				invertMask = source.invertClippingMask,
				opacity = firstForm?.let { resolvedPartOpacity(it.opacity, isPre53Part(source)) } ?: 1f,
				multiply = colorRgbOf(firstForm?.multiplyColor) ?: Rgb.White,
				screen = colorRgbOf(firstForm?.screenColor) ?: Rgb.Black,
			)
		}

		val parts =
			userPartSources.map { source ->
				Part(
					id = idStrOf(source.id).orEmpty(),
					name = source.localName ?: idStrOf(source.id).orEmpty(),
					children = orgChildrenOf(source._childGuids),
					visible = source.isVisible,
					sketch = source.isSketch,
					selectable = !source.isLocked,
					groupMode =
						when {
							source.useOffscreen -> GroupMode.ISOLATED
							source.enableDrawOrderGroup -> GroupMode.GROUPED
							else -> GroupMode.PASS_THROUGH
						},
					drawOrder = partStaticDrawOrder(source),
					channels = partChannelsOf(source),
					composite = partCompositeOf(source),
					shapes =
						blendShapeBindingsOf(source.keyformMorphTargetSet, source.keyforms, paramIdByUuid) { form ->
							(form as? CPartForm)?.let {
								PartShape(
									drawOrder = it.drawOrder.toFloat(),
									opacity = resolvedPartOpacity(it.opacity, isPre53Part(source)),
									multiply = colorRgbOf(it.multiplyColor) ?: Rgb.White,
									screen = colorRgbOf(it.screenColor) ?: Rgb.Black,
								)
							}
						},
				)
			}

		val deformers =
			deformerSources.mapNotNull { source ->
				val id = idStrOf(source.id) ?: return@mapNotNull null
				val name = source.localName ?: idStrOf(source.id).orEmpty()
				val parent = deformerIdByUuid[uuidOf(source.targetDeformerGuid)]
				val partId = partIdByUuid[uuidOf(source.parentGuid)]
				when (source) {
					is CWarpDeformerSource -> {
						val fanned = buildGrid(source.keyformGridSource, source.keyforms, paramIdByUuid, ::warpForm)?.fanOutWarp()
						Deformer.Warp(
							id = id,
							name = name,
							parent = parent,
							part = partId,
							rows = source.row,
							columns = source.col,
							bilinear = source.isQuadTransform,
							lattice = fanned?.geometry,
							channels = fanned?.channels ?: emptyMap(),
							selectable = !source.isLocked,
							visible = source.isVisible,
							shapes =
								blendShapeBindingsOf(source.keyformMorphTargetSet, source.keyforms, paramIdByUuid, ::warpMorphForm),
						)
					}
					is CRotationDeformerSource -> {
						val fanned = buildGrid(source.keyformGridSource, source.keyforms, paramIdByUuid, ::rotationForm)?.fanOutRotation()
						Deformer.Rotation(
							id = id,
							name = name,
							parent = parent,
							part = partId,
							baseAngle = source.baseAngle,
							handleLength = source.handleLengthOnCanvas.takeIf { it.isFinite() && it > 0f },
							pivot = fanned?.geometry,
							channels = fanned?.channels ?: emptyMap(),
							selectable = !source.isLocked,
							visible = source.isVisible,
							shapes =
								blendShapeBindingsOf(source.keyformMorphTargetSet, source.keyforms, paramIdByUuid, ::rotationMorphForm),
						)
					}
					else -> null
				}
			}

		val runtimeTarget = runtimeTargetOfCmo3Target(Cmo3TargetVersion.fromVersionNo(modelSource.targetVersionNo as? Int))
		val applyMeshBlendDrawOrder = runtimeTarget.supports(RuntimeFeature.ExtendedBlendShapes)
		val defaultByParameter = parameters.associate { it.id to it.default }
		val orderedDrawableSources = drawableSources.sortedByDescending { renderIndexByUuid[uuidOf(it.guid)] ?: Int.MAX_VALUE }
		val atlasIngest = cmo3AtlasIngest(modelSource)
		val rests = if (restOnCanvas) null else restsOf(orderedDrawableSources, paramIdByUuid, deformerIdByUuid, parameters, deformers)

		val meshes =
			orderedDrawableSources.mapIndexed { sourceIndex, source ->
				val geometry = meshOf(source, rests?.get(sourceIndex))
				val basePositions = geometry?.positions?.shared()
				val fannedMesh =
					buildGrid(source.keyformGridSource, source.keyforms, paramIdByUuid) { form ->
						meshForm(form, basePositions)
					}?.fanOutMesh()
				val id = idStrOf(source.id).orEmpty()
				val meshChannels = fannedMesh?.channels ?: emptyMap()
				val fixedBlendDrawOrder =
					if (applyMeshBlendDrawOrder) {
						null
					} else {
						meshChannels.scalarAt(Channel.DRAW_ORDER, RigIR.DEFAULT_DRAW_ORDER.toFloat(), { paramId ->
							defaultByParameter[paramId] ?: 0f
						})
					}
				val fixedBlendOpacity =
					if (applyMeshBlendDrawOrder) {
						null
					} else {
						meshChannels.scalarAt(Channel.OPACITY, 1f, { paramId ->
							defaultByParameter[paramId] ?: 0f
						})
					}
				Mesh(
					id = id,
					name = source.localName ?: id,
					parent = deformerIdByUuid[uuidOf(source.targetDeformerGuid)],
					blend = colorBlendOfToken((source.colorComposition as? ColorComposition)?.name),
					alphaBlend = alphaBlendOfToken((source.alphaComposition as? AlphaComposition)?.name),
					maskedBy = resolveGuids(source.clipGuidList, drawableIdByUuid),
					invertMask = source.invertClippingMask,
					culling = source.culling,
					visible = source.isVisible,
					selectable = !source.isLocked,
					userData = source.userData.orEmpty(),
					geometry = geometry,
					offsets = fannedMesh?.geometry,
					channels = meshChannels,
					shapes =
						blendShapeBindingsOf(source.keyformMorphTargetSet, source.keyforms, paramIdByUuid) { form ->
							meshMorphForm(form, basePositions, fixedBlendDrawOrder, fixedBlendOpacity)
						},
					tile = atlasIngest.tileIdByDrawableId[id],
				)
			}

		val rootPartId =
			partSources.firstOrNull { uuidOf(it.guid) == rootPartUuid }
				?.let { idStrOf(it.id) }

		val uidToIndexByDrawableId =
			buildMap {
				for (source in drawableSources) {
					val id = idStrOf(source.id) ?: continue
					val pointUid = editableMeshOf(source)?.pointUid as? IntArray ?: continue
					put(id, buildMap { pointUid.forEachIndexed { vertexIndex, uid -> put(uid, vertexIndex) } })
				}
			}
		val seamRecords =
			elementsOf((modelSource.affecterSourceSet as? CAffecterSourceSet)?._sources)
				.filterIsInstance<CGlueSource>()
				.mapNotNull { glue -> seamRecordOf(glue, drawableIdByUuid, uidToIndexByDrawableId, paramIdByUuid) }
		val liftedMeshes = CubismSeamLifter.lift(meshes, seamRecords)

		val rootChildrenFromTree = orgChildrenOf((rootPart as? CPartSource)?._childGuids)
		val placedDrawableIds =
			buildSet {
				rootChildrenFromTree.forEach { child -> if (child is ChildRef.MeshRef) add(child.id) }
				parts.forEach { part -> part.children.forEach { child -> if (child is ChildRef.MeshRef) add(child.id) } }
			}
		val rootChildren =
			rootChildrenFromTree + liftedMeshes.mapNotNull { mesh -> if (mesh.id in placedDrawableIds) null else ChildRef.MeshRef(mesh.id) }

		val canvas = modelSource.canvas as? CImageCanvas
		val canvasWidth = (canvas?.pixelWidth ?: 0).toFloat()
		val canvasHeight = (canvas?.pixelHeight ?: 0).toFloat()
		val modelInfo = modelSource.modelInfo as? CModelInfo
		val originPoint = modelInfo?.originInPixels as? CPoint
		val hasOrigin = originPoint != null && (originPoint.x != 0 || originPoint.y != 0)
		val originCanvasX = if (hasOrigin) originPoint.x.toFloat() else canvasWidth / 2f
		val originCanvasY = if (hasOrigin) originPoint.y.toFloat() else canvasHeight / 2f
		val pixelsPerUnit = modelInfo?.pixelsPerUnit?.takeIf { it.isFinite() && it > 0f }

		val rendersFromSourceLayers = (modelSource.textureManager as? CTextureManager)?.isTextureInputModelImageMode ?: false

		val model =
			RigIR(
				canvas =
					Canvas(
						width = canvasWidth,
						height = canvasHeight,
						originX = originCanvasX,
						originY = -originCanvasY,
						pixelsPerUnit = pixelsPerUnit,
					),
				parameters = parameters,
				parameterLinks = parameterLinks,
				parameterTree = parameterTree,
				parts = parts,
				rootChildren = rootChildren,
				rootPart = rootPartId,
				deformers = deformers,
				meshes = liftedMeshes,
				glues = emptyList(),
				textures = atlasIngest.textures,
				authoring = Authoring(
					runtime = runtimeTarget.name,
					rendersFromSourceLayers = rendersFromSourceLayers,
					sources = atlasIngest.sources,
					paths = Cmo3DeformPaths.read(drawableSources),
				),
			)
		val withRenderRoot = model.withDerivedRenderRoot()
		val ir = if (compactChannels) withRenderRoot.withChannelsCompacted() else withRenderRoot
		return Cmo3ImportedDocument(ir, atlasIngest)
	}

	private fun buildParameterTree(
		rootGroup: CParameterGroup?,
		groupByUuid: Map<String, CParameterGroup>,
		paramIdByUuid: Map<String, String>,
	): List<ParameterNode> {
		if (rootGroup == null) {
			return emptyList()
		}
		val visited = HashSet<String>()

		fun childrenOf(group: CParameterGroup): List<ParameterNode> =
			buildList {
				for (childGuid in elementsOf(group._childGuids)) {
					val uuid = uuidOf(childGuid) ?: continue
					val paramId = paramIdByUuid[uuid]
					if (paramId != null) {
						add(ParameterNode.Param(paramId))
						continue
					}
					val childGroup = groupByUuid[uuid] ?: continue
					if (!visited.add(uuid)) {
						continue
					}
					add(
						ParameterNode.Group(
							id = idStrOf(childGroup.id).orEmpty(),
							name = childGroup.name ?: idStrOf(childGroup.id).orEmpty(),
							open = childGroup.folderIsOpened,
							children = childrenOf(childGroup),
							label = Cmo3SkeletonBuilder.parameterLabelColorOf(childGroup.labelColor as? CLabelColor),
						),
					)
				}
			}

		return childrenOf(rootGroup)
	}

	internal fun editableMeshOf(source: CArtMeshSource): GEditableMesh2? =
		elementsOf(source._extensions).filterIsInstance<CEditableMeshExtension>().firstOrNull()?.editableMesh as? GEditableMesh2

	internal fun readSeamRecords(modelSource: CModelSource): List<CubismSeamRecord> {
		val parameterSources =
			elementsOf((modelSource.parameterSourceSet as? CParameterSourceSet)?._sources)
				.filterIsInstance<CParameterSource>()
		val drawableSources =
			elementsOf((modelSource.drawableSourceSet as? CDrawableSourceSet)?._sources)
				.filterIsInstance<CArtMeshSource>()
		val drawableIdByUuid =
			buildMap {
				for (drawable in drawableSources) {
					val uuid = uuidOf(drawable.guid) ?: continue
					val id = idStrOf(drawable.id) ?: continue
					put(uuid, id)
				}
			}
		val paramIdByUuid =
			buildMap {
				for (param in parameterSources) {
					val uuid = uuidOf(param.guid) ?: continue
					val id = idStrOf(param.id) ?: continue
					put(uuid, id)
				}
			}
		val uidToIndexByDrawableId =
			buildMap {
				for (source in drawableSources) {
					val id = idStrOf(source.id) ?: continue
					val pointUid = editableMeshOf(source)?.pointUid as? IntArray ?: continue
					put(id, buildMap { pointUid.forEachIndexed { vertexIndex, uid -> put(uid, vertexIndex) } })
				}
			}
		return elementsOf((modelSource.affecterSourceSet as? CAffecterSourceSet)?._sources)
			.filterIsInstance<CGlueSource>()
			.mapNotNull { glue -> seamRecordOf(glue, drawableIdByUuid, uidToIndexByDrawableId, paramIdByUuid) }
	}

	private fun seamRecordOf(
		glue: CGlueSource,
		drawableIdByUuid: Map<String, String>,
		uidToIndexByDrawableId: Map<String, Map<Int, Int>>,
		paramIdByUuid: Map<String, String>,
	): CubismSeamRecord? {
		val meshA = drawableIdByUuid[uuidOf(glue.targetArtMeshA_guid)] ?: return null
		val meshB = drawableIdByUuid[uuidOf(glue.targetArtMeshB_guid)] ?: return null
		val weights = glue.weights as? FloatArray ?: return null
		val uids = glue.bindVertexUids as? LongArray ?: return null
		val uidToIndexA = uidToIndexByDrawableId[meshA] ?: return null
		val uidToIndexB = uidToIndexByDrawableId[meshB] ?: return null
		val pairCount = minOf(weights.size, uids.size) / 2
		val pairs = ArrayList<CubismSeamPair>(pairCount)
		for (pairIndex in 0 until pairCount) {
			val indexA = uidToIndexA[uids[pairIndex * 2].toInt()] ?: continue
			val indexB = uidToIndexB[uids[pairIndex * 2 + 1].toInt()] ?: continue
			pairs.add(CubismSeamPair(indexA, indexB, weights[pairIndex * 2], weights[pairIndex * 2 + 1]))
		}
		val intensityTrack =
			buildGrid(glue.keyformGridSource, glue.keyforms, paramIdByUuid) { form -> (form as? CGlueForm)?.intensity }
				?.takeIf { it.axes.isNotEmpty() }
				?.asChannelTrack { intensity -> ChannelValue.Scalar(intensity) }
		val morphGuids =
			elementsOf((glue.keyformMorphTargetSet as? KeyFormMorphTargetSet)?._morphTargets)
				.filterIsInstance<KeyFormMorphTarget>()
				.mapNotNull { uuidOf(it.keyformGuid) }
				.toSet()
		val staticIntensity =
			if (intensityTrack == null) {
				elementsOf(glue.keyforms)
					.filterIsInstance<CGlueForm>()
					.firstOrNull { uuidOf(it.guid) !in morphGuids }
					?.intensity ?: 1f
			} else {
				1f
			}
		val shapes =
			blendShapeBindingsOf(glue.keyformMorphTargetSet, glue.keyforms, paramIdByUuid) { form ->
				(form as? CGlueForm)?.intensity
			}
		return CubismSeamRecord(
			id = idStrOf(glue.id),
			meshA = meshA,
			meshB = meshB,
			pairs = pairs,
			channels = channelsOf(Channel.GLUE_INTENSITY to intensityTrack),
			intensity = staticIntensity,
			shapes = shapes,
		)
	}

	public fun elementsOf(collection: Any?): List<Any?> =
		when (collection) {
			is Map<*, *> -> collection.values.toList()
			is Iterable<*> -> collection.toList()
			is Array<*> -> collection.toList()
			else -> emptyList()
		}

	private fun partsTreeRenderOrder(modelSource: CModelSource, partSources: List<CPartSource>): Map<String, Int> {
		val partByUuid = partSources.mapNotNull { part -> uuidOf(part.guid)?.let { it to part } }.toMap()
		val rootPart = modelSource.rootPart
		val rootUuid = (rootPart as? CPartSource)?.let { uuidOf(it.guid) } ?: uuidOf(rootPart)
		val order = HashMap<String, Int>()
		val visited = HashSet<String>()
		var nextIndex = 0

		fun walk(uuid: String) {
			if (!visited.add(uuid)) {
				return
			}
			order[uuid] = nextIndex++
			val part = partByUuid[uuid] ?: return
			for (child in elementsOf(part._childGuids)) {
				val childUuid = uuidOf(child) ?: continue
				walk(childUuid)
			}
		}

		if (rootUuid != null) {
			walk(rootUuid)
		}
		return order
	}

	private fun <T> resolveGuids(guidList: Any?, index: Map<String, T>): List<T> =
		elementsOf(guidList).mapNotNull { index[uuidOf(it)] }

	public fun uuidOf(value: Any?): String? = (value as? Guid)?.uuid?.takeIf { it.isNotEmpty() }

	public fun idStrOf(value: Any?): String? = (value as? Id)?.idstr?.takeIf { it.isNotEmpty() }

	private fun colorRgbOf(value: Any?): Rgb? =
		(value as? CFloatColor)?.let { Rgb(it.red, it.green, it.blue) }

	/**
	 * Where each of [sources] rests: at one of its keys. Those are in the space of the parent deformer, as the rest of a
	 * [Mesh] is; the base of a source is on the canvas, in pixels, and shows the art as drawn. The key is the default one,
	 * unless that distorts the art where another does not: a mouth that is closed by default has a flat default key. Then
	 * it is the nearest to the default of those that do not. Null for a source without a key to rest at.
	 */
	private fun restsOf(
		sources: List<CArtMeshSource>,
		paramIdByUuid: Map<String, String>,
		deformerIdByUuid: Map<String, String>,
		parameters: List<Parameter>,
		deformers: List<Deformer>,
	): List<FloatArray?> {
		val keysOfSources =
			sources.map { source ->
				val base = source.positions as? FloatArray
				buildGrid(source.keyformGridSource, source.keyforms, paramIdByUuid) { form ->
					((form as? CArtMeshForm)?.positions as? FloatArray)?.takeIf { it.size == base?.size }
				}?.takeIf { it.cells.isNotEmpty() }
			}
		// Each key as a mesh of its own, so that one evaluation puts them all on the canvas.
		val keysAsMeshes =
			keysOfSources.flatMapIndexed { sourceIndex, keys ->
				val parent = deformerIdByUuid[uuidOf(sources[sourceIndex].targetDeformerGuid)]
				keys?.cells.orEmpty().mapIndexed { keyIndex, key ->
					Mesh("$sourceIndex/$keyIndex", "", parent, geometry = MeshGeometry(Floats.wrap(key.form), Floats.Empty, Ints.Empty), offsets = null)
				}
			}
		val onCanvas = meshesOnCanvas(RigIR(Canvas(0f, 0f), parameters, deformers = deformers, meshes = keysAsMeshes))
		val defaultByParameter = parameters.associate { it.id to it.default }
		return keysOfSources.mapIndexed { sourceIndex, keys ->
			if (keys == null) return@mapIndexed null
			val base = sources[sourceIndex].positions as FloatArray
			val distortions = keys.cells.indices.map { keyIndex -> onCanvas["$sourceIndex/$keyIndex"]?.let { distortion(base, it) } ?: 1.0 }
			val defaultCoordinate = keys.defaultCoordinate(defaultByParameter)
			fun stepsFromDefault(keyIndex: Int): Int {
				val coordinate = keys.cells[keyIndex].coordinate
				return defaultCoordinate.indices.sumOf { axisIndex -> abs(coordinate[axisIndex] - defaultCoordinate[axisIndex]) }
			}
			val least = distortions.min()
			val rest = keys.cells.indices.filter { distortions[it] <= least + DISTORTED }.minWith(compareBy(::stepsFromDefault, { distortions[it] }))
			keys.cells[rest].form.takeIf { points -> points.all { it.isFinite() } }
		}
	}

	/** The mesh of [source] at rest in [rest]; on its base when that has another number of vertices. */
	private fun meshOf(source: CArtMeshSource, rest: FloatArray?): MeshGeometry? {
		val base = source.positions as? FloatArray ?: return null
		val positions = rest?.takeIf { it.size == base.size } ?: base
		val storedUvs = source.uvs as? FloatArray ?: FloatArray(0)
		val indices = source.indices as? IntArray ?: IntArray(0)
		val uvs =
			if (hasAtlasRegion(source)) {
				storedUvs
			} else {
				imageResourceUvs(storedUvs, source.texture as? GTexture2D)
			}
		return MeshGeometry(Floats.wrap(positions), Floats.wrap(uvs), Ints.wrap(indices))
	}

	internal fun hasAtlasRegion(source: CArtMeshSource): Boolean {
		val extension = elementsOf(source._extensions).filterIsInstance<CTextureInputExtension>().firstOrNull() ?: return false
		return elementsOf(extension._textureInputs).any { it is CTextureInput_TextureAtlasRegion }
	}

	private fun imageResourceUvs(logicalUvs: FloatArray, texture: GTexture2D?): FloatArray {
		val affine = texture?.transformImageResource01toLogical01 as? CAffine ?: return logicalUvs
		val determinant = affine.m00 * affine.m11 - affine.m01 * affine.m10
		val isIdentity =
			affine.m00 == 1f && affine.m01 == 0f && affine.m02 == 0f && affine.m10 == 0f && affine.m11 == 1f && affine.m12 == 0f
		if (isIdentity || determinant == 0f) {
			return logicalUvs
		}
		val result = FloatArray(logicalUvs.size)
		var componentIndex = 0
		while (componentIndex + 1 < logicalUvs.size) {
			val logicalU = logicalUvs[componentIndex] - affine.m02
			val logicalV = logicalUvs[componentIndex + 1] - affine.m12
			result[componentIndex] = (affine.m11 * logicalU - affine.m01 * logicalV) / determinant
			result[componentIndex + 1] = (-affine.m10 * logicalU + affine.m00 * logicalV) / determinant
			componentIndex += 2
		}
		return result
	}

	private fun <TForm : Any> buildGrid(
		gridSource: Any?,
		forms: Any?,
		paramIdByUuid: Map<String, String>,
		cellPayload: (Any) -> TForm?,
	): KeyGrid<TForm>? {
		val grid = gridSource as? KeyformGridSource ?: return null
		val bindings = elementsOf(grid.keyformBindings).filterIsInstance<KeyformBindingSource>()
		val axes =
			bindings.map { binding ->
				KeyAxis(
					parameter = paramIdByUuid[uuidOf(binding.parameterGuid)] ?: "",
					keys = Floats.wrap(floatKeys(binding.keys)),
				)
			}
		val axisOfBinding = bindings.withIndex().associate { (index, binding) -> binding to index }
		val formByUuid = formPool(forms)
		val cells =
			elementsOf(grid.keyformsOnGrid).filterIsInstance<KeyformOnGrid>().mapNotNull { cell ->
				val form = formByUuid[uuidOf(cell.keyformGuid)] ?: return@mapNotNull null
				val payload = cellPayload(form) ?: return@mapNotNull null
				val coordinate = IntArray(axes.size)
				val keyList = (cell.accessKey as? KeyformGridAccessKey)?._keyOnParameterList
				for (keyOnParameter in elementsOf(keyList).filterIsInstance<KeyOnParameter>()) {
					val axisIndex = axisOfBinding[keyOnParameter.binding] ?: continue
					coordinate[axisIndex] = keyOnParameter.keyIndex
				}
				KeyCell(Ints.wrap(coordinate), payload)
			}
		return KeyGrid(axes, cells)
	}

	private fun floatKeys(keys: Any?): FloatArray {
		val values = elementsOf(keys)
		return FloatArray(values.size) { (values[it] as? Number)?.toFloat() ?: 0f }
	}

	private fun formGuid(form: Any?): Any? = (form as? ACForm)?.guid

	private fun formPool(forms: Any?): Map<String?, Any?> = elementsOf(forms).associateBy { uuidOf(formGuid(it)) }

	private fun <TForm : Any> blendShapeBindingsOf(
		morphTargetSet: Any?,
		forms: Any?,
		paramIdByUuid: Map<String, String>,
		formPayload: (Any) -> TForm?,
	): List<BlendBinding<TForm>> {
		val set = morphTargetSet as? KeyFormMorphTargetSet ?: return emptyList()
		val targets = elementsOf(set._morphTargets).filterIsInstance<KeyFormMorphTarget>()
		if (targets.isEmpty()) {
			return emptyList()
		}
		val formByUuid = formPool(forms)
		val constraints =
			elementsOf((set.blendWeightConstraintSet as? MorphTargetBlendWeightConstraintSet)?._constraints)
				.filterIsInstance<MorphTargetBlendWeightConstraint>()
		return targets.groupBy { uuidOf(it.parameterGuid) }.mapNotNull { (parameterUuid, group) ->
			val parameterId = parameterUuid?.let(paramIdByUuid::get) ?: return@mapNotNull null
			val neutralValue = 0f
			val payloadByKey =
				group.mapNotNull { target ->
					val form = formByUuid[uuidOf(target.keyformGuid)] ?: return@mapNotNull null
					val payload = formPayload(form) ?: return@mapNotNull null
					target.keyValue to payload
				}.toMap()
			if (payloadByKey.isEmpty()) {
				return@mapNotNull null
			}
			val keys = (payloadByKey.keys + neutralValue).sorted()
			BlendBinding(
				parameter = parameterId,
				keys = Floats.wrap(keys.toFloatArray()),
				neutralIndex = keys.indexOf(neutralValue),
				shapes = keys.map { key -> payloadByKey[key] },
				limits = blendWeightLimitsOf(constraints, parameterUuid, paramIdByUuid),
			)
		}
	}

	private fun blendWeightLimitsOf(
		collection: List<MorphTargetBlendWeightConstraint>,
		morphTargetParameterUuid: String,
		paramIdByUuid: Map<String, String>,
	): List<BlendLimit> =
		collection
			.filter { uuidOf(it.morphTargetParameterGuid) == morphTargetParameterUuid }
			.groupBy { uuidOf(it.constraintParameterGuid) }
			.mapNotNull { (constraintUuid, records) ->
				val parameterId = constraintUuid?.let(paramIdByUuid::get) ?: return@mapNotNull null
				BlendLimit(
					parameter = parameterId,
					points =
						records
							.sortedBy { it.constraintParameterValue }
							.map { BlendLimitPoint(it.constraintParameterValue, it.blendWeight) },
				)
			}

	private fun meshForm(form: Any, base: FloatArray?): BundledMeshForm? {
		val artForm = form as? CArtMeshForm ?: return null
		val positions = artForm.positions as? FloatArray ?: return null
		return BundledMeshForm(
			deltas = Floats.wrap(deltaVsBase(base, positions)),
			drawOrder = artForm.drawOrder.toFloat(),
			opacity = artForm.opacity,
			multiply = colorRgbOf(artForm.multiplyColor) ?: Rgb.White,
			screen = colorRgbOf(artForm.screenColor) ?: Rgb.Black,
		)
	}

	private fun meshMorphForm(
		form: Any,
		base: FloatArray?,
		fixedDrawOrder: Float? = null,
		fixedOpacity: Float? = null,
	): MeshShape? {
		val artForm = form as? CArtMeshForm ?: return null
		val positions = artForm.positions as? FloatArray ?: return null
		return MeshShape(
			deltas = Floats.wrap(deltaVsBase(base, positions)),
			drawOrder = fixedDrawOrder ?: artForm.drawOrder.toFloat(),
			opacity = fixedOpacity ?: artForm.opacity,
			multiply = colorRgbOf(artForm.multiplyColor) ?: Rgb.White,
			screen = colorRgbOf(artForm.screenColor) ?: Rgb.Black,
		)
	}

	private fun warpForm(form: Any): BundledWarpForm? {
		val warp = form as? CWarpDeformerForm ?: return null
		val positions = warp.positions as? FloatArray ?: return null
		return BundledWarpForm(
			points = Floats.wrap(positions),
			opacity = warp.opacity,
			multiply = colorRgbOf(warp.multiplyColor) ?: Rgb.White,
			screen = colorRgbOf(warp.screenColor) ?: Rgb.Black,
		)
	}

	private fun warpMorphForm(form: Any): LatticeShape? {
		val warp = form as? CWarpDeformerForm ?: return null
		val positions = warp.positions as? FloatArray ?: return null
		return LatticeShape(
			points = Floats.wrap(positions),
			opacity = warp.opacity,
			multiply = colorRgbOf(warp.multiplyColor) ?: Rgb.White,
			screen = colorRgbOf(warp.screenColor) ?: Rgb.Black,
		)
	}

	private fun rotationForm(form: Any): BundledRotationForm? {
		val rotation = form as? CRotationDeformerForm ?: return null
		return BundledRotationForm(
			x = rotation.originX,
			y = rotation.originY,
			angle = rotation.angle,
			scale = rotation.scale,
			flipX = rotation.isReflectX,
			flipY = rotation.isReflectY,
			opacity = rotation.opacity,
			multiply = colorRgbOf(rotation.multiplyColor) ?: Rgb.White,
			screen = colorRgbOf(rotation.screenColor) ?: Rgb.Black,
		)
	}

	private fun rotationMorphForm(form: Any): PivotShape? {
		val rotation = form as? CRotationDeformerForm ?: return null
		return PivotShape(
			x = rotation.originX,
			y = rotation.originY,
			angle = rotation.angle,
			scale = rotation.scale,
			flipX = rotation.isReflectX,
			flipY = rotation.isReflectY,
			opacity = rotation.opacity,
			multiply = colorRgbOf(rotation.multiplyColor) ?: Rgb.White,
			screen = colorRgbOf(rotation.screenColor) ?: Rgb.Black,
		)
	}

	private fun deltaVsBase(base: FloatArray?, positions: FloatArray): FloatArray {
		if (base == null || base.size != positions.size) {
			return positions.copyOf()
		}
		return FloatArray(positions.size) { positions[it] - base[it] }
	}
}

public class Cmo3ImportedDocument(
	public val ir: RigIR,
	public val atlasIngest: Cmo3AtlasIngest,
)
