package io.github.psd2live.core

import io.github.psd2live.core.recipe.of
import io.github.psd2live.core.recipe.turnStyle
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.BindingProjection
import io.github.psd2live.algorithms.binding.MouthOutlineOwner
import io.github.psd2live.core.fit.handles
import io.github.psd2live.core.fit.moved
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.DeformPathPoint
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import io.github.psd2live.document.settings.RigTuning

/**
 * Stage `mesh:<layer>`: [buildDrawableMesh] through the pipeline's [RigStageCache], under a key of exactly what
 * it reads - the layer's metadata and pixels, its rig-space footprint, its parent and that parent's frame, the
 * head space, the eye whites it closes against, the face rig for an eye layer, the mesh scale, the layer's own
 * mesh override and the settings [meshConfig] keeps.
 */
internal fun RigBuilder.meshStage(
	layer: ClassifiedLayer,
	rigLayer: ClassifiedLayer,
	context: RigContext,
	parentId: DeformerId?,
	parentFrame: Bounds,
	headSpace: HeadCoordinateSpace?,
	config: PipelineConfig,
	meshConfig: PipelineConfig,
	meshCache: PreviewMeshCache?,
) : LayerMeshParts {
	val build = {
		RigBuildProfile.stage("mesh: layer mesh + keyforms (built)") {
			buildDrawableMesh(layer, rigLayer, context, parentId, parentFrame, headSpace, config, meshCache)
		}
	}
	val stages = stagesOf(meshCache) ?: return build()
	val tag = rigLayer.semantic.tag
	val eyeGeometry = tag in eyeMeshTags || tag == SemanticTag.EYEBROW
	val mouthGeometry = tag in io.github.psd2live.core.fit.FittedMouth.TAGS ||
		tag == SemanticTag.FACE || tag == SemanticTag.FACE_DETAIL || tag == SemanticTag.NOSE
	val localEyes = if (eyeGeometry) context.fittedEyes(config)?.let { eyes ->
		val fits = if (rigLayer.semantic.side == Side.NONE || tag == SemanticTag.EYEBROW)
			eyes.rigs.entries.map { it.key to it.value.fit } else eyes.rigs[rigLayer.semantic.side]?.fit
		fits to eyes.options
	} else null
	val localBrow = if (tag == SemanticTag.EYEBROW) context.fittedBrows(config)[rigLayer.semantic.side]?.cacheKey else null
	val localMouth = if (mouthGeometry) context.fittedMouth(config)?.let {
		listOf(it.rig?.fit, it.rig?.options, it.chin, it.covers(rigLayer), it.layered, it.lipped, rigLayer.source.clipped,
			it.result.layers.any { layer -> layer.semantic.tag == SemanticTag.MOUTH })
	} else null
	val styledMesh = styled(rigLayer)
	val mountedOnFace = parentId != null && (parentId == faceContourId || parentId in context.underFace)
	val styledFace = (styledMesh || mountedOnFace) && context.faceTurn(config) != null
	val styledTurn = if (styledMesh && styledFace) context.head to context.faceLandmarks(config) else null
	val key = MeshKey(layer.meta(), layer.source.raster.width, layer.source.raster.height,
		MeshResolution.input(layer.source, config.meshTrace, MeshResolution.unitScale(config, context.analysis.source), config.alphaCoverageFor(layer.source.id.raw)).key,
		rigLayer.bounds, rigLayer.centroidX, rigLayer.centroidY, parentId, parentFrame, headSpace,
		listOf(rigLayer.semantic, if (eyeGeometry) faceSignature(context.faceRig) else null, localEyes, localBrow, localMouth, context.headTurn(config)?.let {
			listOf(faceSignature(context.faceRig), headShell(rigLayer), io.github.psd2live.document.settings.RigModules.FACE_DEPTH_TURN.let { m ->
				m.knobs.map { config.recipe.value(m.id, it.id) } }, config.headTurnStrength, styledFace, styledTurn)
		}),
		matchingEyeWhiteBounds(rigLayer, context.eyeWhiteLayers),
		MeshResolution.unitScale(config, context.analysis.source), meshConfigFor(rigLayer, meshConfig), config.meshOverrides[layer.source.id.raw],
		io.github.psd2live.i18n.I18n.currentLanguage.tag)
	return stages.get(RigStageCache.MESH, maxOf(1024, context.analysis.layers.size + 128), key, build)
}

internal fun RigBuilder.meshConfigFor(layer: ClassifiedLayer, config: PipelineConfig) : PipelineConfig {
    // Styled hair and accessories use the captured head landmarks, not the eye, brow or mouth module switches.
    if (styled(layer)) return config.copy(recipe = config.recipe.copy(modules = config.recipe.modules.filterKeys {
        it == "face.depth-turn"
    }))
    val tag = layer.semantic.tag
    val localAreas = when {
        tag in eyeMeshTags -> setOf("eye")
        tag == SemanticTag.EYEBROW -> setOf("eye", "brow")
        tag in io.github.psd2live.core.fit.FittedMouth.TAGS ||
            tag == SemanticTag.FACE || tag == SemanticTag.FACE_DETAIL || tag == SemanticTag.NOSE -> setOf("mouth")
        else -> emptySet()
    }
    if (localAreas.isNotEmpty()) return config.copy(recipe = config.recipe.copy(modules = config.recipe.modules.filterKeys {
        it == "face.depth-turn" || it.substringBefore('.') in localAreas
    }))
    // These tags have no eye/brow/mouth-local geometry. Neck shadows can still turn with the
    // head; chest and neck motion remain explicit inputs along with all frames in MeshKey.
    if (layer.semantic.tag !in setOf(SemanticTag.TOPWEAR, SemanticTag.BOTTOMWEAR, SemanticTag.HANDWEAR,
            SemanticTag.LEGWEAR, SemanticTag.FOOTWEAR, SemanticTag.NECKWEAR, SemanticTag.NECK)) return config
    return config.copy(recipe = config.recipe.copy(modules = config.recipe.modules.filterKeys {
        it in setOf("body.bust", "face.neck", "face.depth-turn")
    }))
}

internal data class MeshKey(
	val layer: LayerMeta, val width: Int, val height: Int, val input: List<Any>,
	val rigBounds: Bounds, val rigCentroidX: Float, val rigCentroidY: Float,
	val parent: DeformerId?, val parentFrame: Bounds, val headSpace: HeadCoordinateSpace?,
	val face: List<Any?>?, val eyeWhites: List<Bounds>, val unitScale: Float,
	val config: PipelineConfig, val override: MeshSettings?, val language: String,
)

/** Every value of [rig], which has no equality of its own. */
internal fun RigBuilder.faceSignature(rig: NinePoseFaceRig) : List<Any?> = listOf(rig.face, rig.centerX, rig.centerY, rig.radiusX, rig.radiusY,
	rig.eyeLineY, rig.noseLineY, rig.mouthLineY, rig.chinX, rig.chinY, rig.regions, rig.coordinateSpace, rig.tuning)

/**
 * Builds every piece of one layer's rig geometry: the stored mesh, its mouth outline and the
 * keyforms that move it. [layer] carries the pixels and bounds; [context] supplies the frames,
 * the face rig and the eye whites that the resulting geometry is expressed in.
 *
 * A null [parentId] leaves the mesh in canvas space, which is what the runtime expects from a
 * drawable that hangs under no deformer at all.
 */
internal fun RigBuilder.buildDrawableMesh(
	layer: ClassifiedLayer,
	rigLayer: ClassifiedLayer,
	context: RigContext,
	parentId: DeformerId?,
	parentFrame: Bounds,
	headSpace: HeadCoordinateSpace?,
	config: PipelineConfig,
	meshCache: PreviewMeshCache?,
	useSeed: Boolean = true,
) : LayerMeshParts {
	val originalMeshData = buildGridMesh(
		layer,
		parentFrame,
		headSpace,
		config,
		meshCache,
		MeshResolution.unitScale(config, context.analysis.source),
		useSeed = useSeed,
	)
	// A mouth drawn in layers has its own lines and no generated outline: each of its layers keeps the mesh traced
	// round its art, so the opening's mesh covers all of it and nothing behind shows past its edge.
	val outlineMouth = config.mouthOutlineEnabled && !config.meshOnly &&
		layer.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && context.fittedMouth(config)?.layered != true
	val meshData = if (outlineMouth) {
		mouthContourMesh(originalMeshData, layer, parentFrame, headSpace)
	} else originalMeshData
	val mesh = if (parentId != null) {
		meshData.mesh
	} else {
		DrawableMesh(meshData.rigPositions, meshData.mesh.uvs, meshData.mesh.indices)
	}
	val mouthAperture = mouthApertureFor(rigLayer)
	val mouthPaths = if (outlineMouth) {
		MouthOutlineOwner.paths(layer.source.id.raw, RigIrMapper.drawableMeshToIr(meshData.mesh)).map {
			DeformPath(it.id, DrawableId(it.mesh), it.points.map { p -> DeformPathPoint(p.a, p.b, p.c, p.wa, p.wb, p.wc, p.corner) }, it.width, it.hardness, it.closed, it.editLevel)
		}
	} else emptyList()
	val geometryGrid = if (config.meshOnly) {
		zeroMeshGrid(mesh.positions.size)
	} else {
		buildDrawableGeometry(
			rigLayer,
			meshData,
			parentFrame,
			context.faceRig,
			matchingEyeWhiteBounds(rigLayer, context.eyeWhiteLayers),
			mouthAperture,
			config,
			mouthPaths,
			context.fittedEyes(config),
			context.fittedBrows(config),
			context.fittedMouth(config),
		)
	}
	return LayerMeshParts(
		mesh,
		meshData,
		mouthAperture,
		mouthPaths,
		geometryGrid,
		headSpace,
		neutralValidationBounds(layer, meshData, mouthAperture, headSpace, config.meshOnly, config),
		if (config.meshOnly) emptyList() else moduleBlendShapes(rigLayer, meshData, parentFrame, context, config, parentId, meshCache),
	)
}

/** Preserves local mouth detail on large canvases; the mesher floors spacing at six units. */
internal fun RigBuilder.fittedMouthUnitScaleImpl(layer: ClassifiedLayer, context: RigContext, config: PipelineConfig) : Float {
	val documentUnit = MeshResolution.unitScale(config, context.analysis.source)
	val mouthWidth = context.fittedMouth(config)?.rig?.fit?.width
	return if (mouthWidth == null || layer.semantic.tag !in CharacterAnalyzer.MOUTH_TAGS || layer.source.id.raw in config.meshOverrides) documentUnit
	else minOf(documentUnit, maxOf(1f, mouthWidth / (32f * 6f)))
}

/** Uses the fitted recipe's mesh density and the native aligned source coordinates. */
internal fun RigBuilder.fittedMouthSourceMeshImpl(layer: ClassifiedLayer, context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache) : MeshData {
	val (parent, frame) = context.parentAndFrame(layer, config)
	val space = context.headSpaceFor(layer, config)
	val unitScale = fittedMouthUnitScale(layer, context, config)
	val contour = config.mouthOutlineEnabled && layer.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) &&
		context.fittedMouth(config)?.layered != true
	val placement = atlas.placementByLayerId.getValue(layer.source.id.raw)
	val page = atlas.pages[placement.page].image
	RigBuildProfile.count("source fitting: mouth mesh requests")
	val build = {
		RigBuildProfile.stage("source fitting: mouth mesh") {
			val raw = buildGridMesh(layer, frame, space, config, cache, unitScale)
			val data = if (contour) mouthContourMesh(raw, layer, frame, space) else raw
			val positions = if (parent == null) data.rigPositions else data.mesh.positions
			val uvs = LayerTexture.packed(layer, placement, page.width, page.height).bind(data.mesh.uvs)
			MeshData(DrawableMesh(positions, uvs, data.mesh.indices), data.rigPositions)
		}
	}
	val stages = stagesOf(cache) ?: return build()
	// All consumers read these arrays as captured source geometry. Motion settings only affect the frame
	// and whether the contour replaces the source boundary.
	val key = listOf(layer, parent == null, frame, space, unitScale, meshSettings(layer, config), config.meshTrace,
		config.alphaCoverageFor(layer.source.id.raw), config.alphaThresholdFor(layer.source.id.raw), contour, placement, page.width, page.height)
	return stages.get("fitted mouth source mesh", maxOf(256, context.analysis.layers.size + 128), key, build)
}

internal fun RigBuilder.meshLoweringSource(layer: ClassifiedLayer, context: RigContext, config: PipelineConfig,
                               atlas: PackedAtlas, cache: PreviewMeshCache, channels: Drawable) : Drawable {
	val aligned = context.rigLayer(layer)
	val (parent, frame) = context.parentAndFrame(layer, config)
	val parts = buildDrawableMesh(layer, aligned, context, parent, frame, context.headSpaceFor(layer, config), config, cache)
	val placement = atlas.placementByLayerId.getValue(layer.source.id.raw)
	val texture = LayerTexture.packed(layer, placement, atlas)
	val mesh = DrawableMesh(parts.mesh.positions, texture.bind(parts.mesh.uvs), parts.mesh.indices)
	val native = channels.copy(name = layer.source.name, parentDeformerId = parent, mesh = mesh, geometryGrid = parts.geometryGrid,
		texturePage = placement.page)
	return native.copy(blendShapes = neutralized(parts.blendShapes, native))
}

/** Source meshes and frames needed by clothing attachment residuals. */
internal fun RigBuilder.attachmentBindingSourceImpl(analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache, ids: Map<String, DrawableId>) : Pair<PuppetModel, List<io.github.psd2live.core.fit.HairChain>> {
    RigBuildProfile.count("modifier attachment source builds")
    val prepared = if (config.mouthOutlineEnabled) MouthLipLayers.prepare(analysis, config, cache) else analysis
    val context = rigContext(prepared, config, cache)
    val layers = context.analysis.layers.associateBy { it.source.id.raw }
    val deformers = faceTurnAndLean(context, config, stagesOf(cache))
    val chains = hairChains(context.analysis, context.faceRig, config)
        .filter { chain -> context.deformers.any { it.id.raw == chain.warpId } }
    val meshes = ids.map { (layerId, meshId) ->
        val layer = layers.getValue(layerId)
        val seed = Drawable(meshId, layer.source.name, null, BlendMode.Normal, emptyList(), null, null, opacity = layer.source.opacity)
        meshLoweringSource(layer, context, config, atlas, cache, seed)
    }
    val model = PuppetModel(parameters = standardParameters(context, config) + moduleParameters(context, config, chains),
        parts = emptyList(), deformers = deformers, drawables = meshes, rootChildren = emptyList(), rootPartId = null,
        canvasWidth = analysis.source.widthPx.toFloat(), canvasHeight = analysis.source.heightPx.toFloat(),
        worldOriginX = analysis.source.widthPx * .5f, worldOriginY = -analysis.source.heightPx * .5f)
    return CubismBlendShapes.lawful(withoutLegacyHairSway(model, config)) to chains
}

/** Projects the closed-mouth fallback's source meshes and arm frames without building the complete rig. */
internal fun RigBuilder.closedMouthShellProjectionImpl(context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache, material: PuppetModel, layers: Map<String, ClassifiedLayer>, kept: Set<ParameterId>, includeFaceLean: Boolean, chains: List<io.github.psd2live.core.fit.HairChain>, includeMouthShading: Boolean, includeLayeredTongueKeys: Boolean, lowerShapes: Boolean) : PuppetModel {
	val switches = sourceExpressions(context.analysis, config, staggered = false).switchKeys
	val originals = material.drawables.associateBy { it.id.raw }
	val drawables = layers.map { (id, layer) ->
		val grids = withEyeOpacity(buildChannels(layer, config.layerOverrides[layer.source.id.raw], switches,
			config.rigTuning, context.hasClosedMouth, eyeSwap(context, config, layer), mouthSwap(context, config, layer),
			eyeOpenMax(context, config), context.fittedMouth(config)?.let { it.rig?.fit?.layered != null && it.covers(layer) } == true),
			context, config, layer)
		val channels = if (includeMouthShading) withMouthShading(grids, context, config, layer) else grids
		val original = originals.getValue(id).copy(channelGrids = channels)
		meshLoweringSource(layer, context, config, atlas, cache, original)
	}
	val parameters = standardParameters(context, config) + moduleParameters(context, config, chains)
	val deformers = if (includeFaceLean) faceTurnAndLean(context, config, stagesOf(cache)) else context.deformers
	// The workspace binding keeps source meshes, but the native protruding tongue also defines parameter keys.
	val tongueCopies = if (includeLayeredTongueKeys) protrudingTongues(drawables,
		layers.mapKeys { (id, _) -> DrawableId(id) }, context, config, context.fittedMouth(config)).map { it.second }
	else emptyList()
	val model = material.copy(parameters = parameters, deformers = deformers, drawables = drawables + tongueCopies,
		parameterTree = StandardParameters.tree(), parameterLinks = emptyList())
	val source = withoutLegacyHairSway(model, config)
	if (!lowerShapes) return source
	val projected = CubismBlendShapes.lawful(source)
	val generatedIds = tongueCopies.mapTo(hashSetOf()) { it.id }
	return RigIrMapper.fromIr(BindingProjection.retain(RigIrMapper.toIr(projected.copy(drawables = projected.drawables.filterNot { it.id in generatedIds })),
		kept.mapTo(HashSet()) { it.raw }, mapOf(StandardParameters.MOUTH_OPEN.raw to 1f)))
}

/** Raw mouth topology for the outline binding, before replacing the opening with shared columns. */
internal fun RigBuilder.mouthOutlineSourceMeshImpl(layer: ClassifiedLayer, alignment: HeadCoordinateSpace?, config: PipelineConfig, cache: PreviewMeshCache?, unitScale: Float) : MeshData = buildGridMesh(layer, Bounds(0f, 0f, 1f, 1f), alignment, config, cache, unitScale)

internal fun RigBuilder.buildGridMeshImpl(layer: ClassifiedLayer, parentFrame: Bounds, headSpace: HeadCoordinateSpace?, config: PipelineConfig, meshCache: PreviewMeshCache?, unitScale: Float, useSeed: Boolean) : MeshData {
	val (settings, unitSpacing) = meshSettings(layer, config)
	val effectiveSpacing = unitSpacing * unitScale

	// Authored tooth layers may contain several disconnected teeth. Keep their complete texture;
	// the mouth clipping id supplies the visible boundary.
	if (layer.semantic.tag in setOf(SemanticTag.TOOTH_T, SemanticTag.TOOTH_B)) {
		return buildRectangularFallbackMesh(layer, parentFrame, headSpace, effectiveSpacing)
	}
	val adaptive = MeshResolution.mesh(MeshResolution.input(layer.source, config.meshTrace, unitScale, config.alphaCoverageFor(layer.source.id.raw)), config.alphaThresholdFor(layer.source.id.raw), settings, meshCache)
	if (adaptive != null) {
		val positions = FloatArray(adaptive.positions.size)
		val canvas = FloatArray(adaptive.positions.size)
		val uvs = FloatArray(adaptive.positions.size)
		for (index in adaptive.positions.indices step 2) {
			// Edge rows may overhang the raster, like manually placed vertices; UVs extrapolate linearly.
			val localX = adaptive.positions[index]
			val localY = adaptive.positions[index + 1]
			val canvasX = layer.source.bounds.left + localX
			val canvasY = layer.source.bounds.top + localY
			val rigPoint = headSpace?.toAligned(canvasX, canvasY) ?: (canvasX to canvasY)
			positions[index] = normalizeX(rigPoint.first, parentFrame)
			positions[index + 1] = normalizeY(rigPoint.second, parentFrame)
			canvas[index] = rigPoint.first
			canvas[index + 1] = rigPoint.second
			// Layer offsets, bound to the atlas by UvBinding.
			uvs[index] = localX
			uvs[index + 1] = localY
		}
		return MeshData(DrawableMesh(positions, uvs, adaptive.indices), canvas, adaptive.structureEdges, adaptive.edgeBandEdges)
	}
	return buildRectangularFallbackMesh(layer, parentFrame, headSpace, effectiveSpacing)
}

/** Conservative fallback for pathological alpha masks or degenerate one-pixel slivers. */
internal fun RigBuilder.buildRectangularFallbackMesh(
	layer: ClassifiedLayer,
	parentFrame: Bounds,
	headSpace: HeadCoordinateSpace?,
	effectiveSpacing: Float,
) : MeshData {
	val width = if (layer.source.bounds.width > 0) layer.source.bounds.width else max(1, layer.source.raster.width)
	val height = if (layer.source.bounds.height > 0) layer.source.bounds.height else max(1, layer.source.raster.height)
	val columns = ceil(width / effectiveSpacing).toInt().coerceIn(1, 18)
	val rows = ceil(height / effectiveSpacing).toInt().coerceIn(1, 24)
	val count = (columns + 1) * (rows + 1)
	val positions = FloatArray(count * 2)
	val canvas = FloatArray(count * 2)
	val uvs = FloatArray(count * 2)
	var vertex = 0
	for (row in 0..rows) {
		val v = row.toFloat() / rows
		for (column in 0..columns) {
			val u = column.toFloat() / columns
			val canvasX = layer.source.bounds.left + u * width
			val canvasY = layer.source.bounds.top + v * height
			val rigPoint = headSpace?.toAligned(canvasX, canvasY) ?: (canvasX to canvasY)
			positions[vertex * 2] = normalizeX(rigPoint.first, parentFrame)
			positions[vertex * 2 + 1] = normalizeY(rigPoint.second, parentFrame)
			canvas[vertex * 2] = rigPoint.first
			canvas[vertex * 2 + 1] = rigPoint.second
			uvs[vertex * 2] = u * width
			uvs[vertex * 2 + 1] = v * height
			vertex++
		}
	}
	val indices = IntArray(columns * rows * 6)
	var index = 0
	for (row in 0 until rows) for (column in 0 until columns) {
		val a = row * (columns + 1) + column
		val b = a + 1
		val c = a + columns + 1
		val d = c + 1
		indices[index++] = a
		indices[index++] = c
		indices[index++] = b
		indices[index++] = b
		indices[index++] = c
		indices[index++] = d
	}
	return MeshData(DrawableMesh(positions, uvs, indices), canvas)
}

internal fun RigBuilder.buildDrawableGeometry(
	layer: ClassifiedLayer,
	data: MeshData,
	parentFrame: Bounds,
	faceRig: NinePoseFaceRig,
	eyeWhiteBounds: List<Bounds>,
	mouthAperture: Bounds?,
    config: PipelineConfig,
    mouthPaths: List<DeformPath> = emptyList(),
	eyes: io.github.psd2live.core.fit.FittedEyes? = null,
	brows: Map<Side, io.github.psd2live.core.fit.BrowRig> = emptyMap(),
	mouth: io.github.psd2live.core.fit.FittedMouth? = null,
) : KeyformGrid<MeshDeltaForm> {
	val tag = layer.semantic.tag
	mouth?.rig?.takeIf { mouth.covers(layer) }?.let { rig ->
		return RigIrMapper.meshGridFromIr(if (tag == SemanticTag.MOUTH_CLOSE) rig.closedGrid(data.rigPositions, parentFrame, StandardParameters.MOUTH_FORM.raw)
			else rig.grid(data.rigPositions, parentFrame, StandardParameters.MOUTH_FORM.raw, StandardParameters.MOUTH_OPEN.raw, mouth.follow(layer), mouth.chin))
	}
	if (tag == SemanticTag.FACE && layer.semantic.role == null && mouth?.lipped == true && mouth.rig != null && !mouth.rig.fit.hasLines)
		return RigIrMapper.meshGridFromIr(mouth.rig.faceGrid(data.rigPositions, parentFrame, StandardParameters.MOUTH_FORM.raw, StandardParameters.MOUTH_OPEN.raw, mouth.chin))
	return when (tag) {
		SemanticTag.EYEWHITE, SemanticTag.EYELASH ->
			(if (layer.semantic.side == Side.NONE && eyes != null) io.github.psd2live.core.fit.EyeModules.pairedLidGrid(
				io.github.psd2live.core.fit.EyeModules.meshOf(tag.name, layer.semantic.role?.name)!!, layer.source.id.raw, data.rigPositions, parentFrame, eyes.motion)?.let(RigIrMapper::meshGridFromIr) else null)
			?: eyes?.rigs?.get(layer.semantic.side)?.let { eye ->
				RigIrMapper.meshGridFromIr(io.github.psd2live.core.fit.EyeModules.lidGrid(io.github.psd2live.core.fit.EyeModules.meshOf(tag.name, layer.semantic.role?.name)!!,
					layer.semantic.side, data.rigPositions, parentFrame, eye, eyes.options, layer.source.id.raw))
			} ?: eyeClosureGrid(layer, data, parentFrame, faceRig, eyeWhiteBounds, config.rigTuning)
		SemanticTag.EYE_CLOSE -> eyes?.rigs?.get(layer.semantic.side)?.let { eye ->
			io.github.psd2live.core.fit.EyeModules.closedLineGrid(layer.semantic.side, data.rigPositions, parentFrame, eye, eyes.options)?.let(RigIrMapper::meshGridFromIr)
		} ?: zeroMeshGrid(data.mesh.positions.size)
		// Blink does not key the iris directly. The independent physics output supplies a small,
		// delayed squash/stretch while eye-white clipping removes it as the lid closes.
		SemanticTag.IRIDES -> eyes?.rigs?.get(layer.semantic.side)?.let { eye ->
			io.github.psd2live.core.fit.EyeModules.irisGrid(layer.semantic.side, data.rigPositions, parentFrame, rigBounds(data.rigPositions), eye, eyes.options) { x, y, v ->
				irisJellyPoint(x, y, layer.centroidX, layer.centroidY, v, config.rigTuning)
			}?.let(RigIrMapper::meshGridFromIr)
		} ?: irisJellyGrid(layer, data, parentFrame, config.rigTuning)
		SemanticTag.EYEBROW -> brows[layer.semantic.side]?.takeIf { layer.semantic.role == null }?.let { brow ->
			val left = layer.semantic.side == Side.LEFT
			RigIrMapper.meshGridFromIr(brow.grid(data.rigPositions, parentFrame, (if (left) StandardParameters.BROW_L_Y else StandardParameters.BROW_R_Y).raw,
				if (left) "ParamBrowLAngle" else "ParamBrowRAngle"))
		} ?: eyebrowGrid(layer, data, parentFrame, config.rigTuning)
		SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN -> mouthWholeGrid(data, parentFrame, mouthAperture ?: layer.bounds, config, mouthPaths)
		SemanticTag.MOUTH_CLOSE, SemanticTag.TOOTH_T, SemanticTag.TOOTH_B, SemanticTag.TONGUE ->
			zeroMeshGrid(data.mesh.positions.size)
		else -> zeroMeshGrid(data.mesh.positions.size)
	}
}

internal fun RigBuilder.eyeClosureGrid(
	layer: ClassifiedLayer,
	data: MeshData,
	frame: Bounds,
	faceRig: NinePoseFaceRig,
	eyeWhiteBounds: List<Bounds>,
	tuning: RigTuning,
) : KeyformGrid<MeshDeltaForm> {
	val parameter = if (layer.semantic.side == Side.LEFT) StandardParameters.EYE_L_OPEN else StandardParameters.EYE_R_OPEN
	// Column sampling is defined in the source raster's canvas X axis.  Once the head has been
	// aligned, the alpha-weighted centroid remains correct while that column function no longer is.
	val eyelashCenterline = if (layer.semantic.tag == SemanticTag.EYELASH && faceRig.initialAngleZ == 0f) {
		eyelashCenterline(layer)
	} else null
	val openKeys = floatArrayOf(0f, 1f)
	val axes = if (layer.semantic.side == Side.NONE) {
		listOf(axis(StandardParameters.EYE_L_OPEN, *openKeys), axis(StandardParameters.EYE_R_OPEN, *openKeys))
	} else listOf(axis(parameter, *openKeys))
	return grid(axes) { values ->
		val delta = FloatArray(data.mesh.positions.size)
		for (vertex in data.mesh.positions.indices step 2) {
			val canvasX = data.rigPositions[vertex]
			val canvasY = data.rigPositions[vertex + 1]
			val openness = when (layer.semantic.side) {
				Side.LEFT -> values[0]
				Side.RIGHT -> values[0]
				Side.NONE -> if (canvasX >= faceRig.centerX) values[0] else values[1]
			}
			val whiteBounds = eyeWhiteBounds.minByOrNull { abs(it.centerX - canvasX) } ?: layer.bounds
			val closed = eyeClosurePoint(
				canvasX,
				canvasY,
				layer.bounds,
				whiteBounds,
				layer.semantic.tag,
				eyelashCenterline?.let { sampleCenterline(it, layer, canvasX) } ?: layer.centroidY,
				tuning,
			)
			delta[vertex] = (closed.first - canvasX) / frame.width.coerceAtLeast(1e-4f) * (1f - openness)
			delta[vertex + 1] = (closed.second - canvasY) / frame.height.coerceAtLeast(1e-4f) * (1f - openness)
		}
		MeshDeltaForm(delta)
	}
}

/**
 * Closed eyes share one curve derived from the eye-white bounds.  The common centre line is what
 * keeps the shrunken white behind the lash. Every eyelash vertex in the same vertical slice is
 * measured from the alpha-weighted source centreline, so the texture follows the target curve
 * instead of adding its authored curvature on top of it.
 */
internal fun RigBuilder.eyeClosurePointImpl(sourceX: Float, sourceY: Float, layerBounds: Bounds, eyeWhiteBounds: Bounds, tag: SemanticTag, sourceAnchorY: Float, tuning: RigTuning) : Pair<Float, Float> {
	val halfWidth = (eyeWhiteBounds.width * 0.5f).coerceAtLeast(1e-4f)
	val normalizedX = ((sourceX - eyeWhiteBounds.centerX) / halfWidth).coerceIn(-1f, 1f)
	val arch = max(0f, 1f - normalizedX * normalizedX)
	// By default the trough sits at 72% of the eye-white height and the endpoints at 34%: a deep U
	// whose corners move little.
	val edgeY = eyeWhiteBounds.top + eyeWhiteBounds.height * tuning.blinkCorner / 100f
	val curveY = edgeY + max(1.5f, eyeWhiteBounds.height * tuning.blinkDepth / 100f) * arch
	val layerHeight = layerBounds.height.coerceAtLeast(1f)
	val verticalScale = when (tag) {
		SemanticTag.EYELASH -> tuning.eyelashSquash / 100f
		SemanticTag.EYEWHITE -> (1.2f / layerHeight).coerceIn(0.015f, 0.55f)
		else -> (1.2f / layerHeight).coerceIn(0.015f, 0.55f)
	}
	return sourceX to curveY + (sourceY - sourceAnchorY) * verticalScale
}

/** Alpha-weighted centre of every source column, with transparent gaps linearly bridged. */
internal fun RigBuilder.eyelashCenterlineImpl(layer: ClassifiedLayer) : FloatArray? {
	val width = layer.source.raster.width
	val height = layer.source.raster.height
	if (width <= 0 || height <= 0) return null
	val rgba = layer.source.raster.rgba
	val result = FloatArray(width) { Float.NaN }
	for (x in 0 until width) {
		var weightSum = 0f
		var weightedY = 0f
		for (y in 0 until height) {
			val alpha = (rgba[(y * width + x) * 4 + 3].toInt() and 0xff).toFloat()
			if (alpha == 0f) continue
			weightSum += alpha
			weightedY += (y + 0.5f) * alpha
		}
		if (weightSum > 0f) result[x] = layer.source.bounds.top + weightedY / weightSum
	}
	val first = result.indexOfFirst { !it.isNaN() }
	if (first < 0) return null
	for (x in 0 until first) result[x] = result[first]
	var previous = first
	for (x in first + 1 until width) {
		if (result[x].isNaN()) continue
		val gap = x - previous
		if (gap > 1) {
			val start = result[previous]
			val end = result[x]
			for (step in 1 until gap) result[previous + step] = start + (end - start) * step / gap
		}
		previous = x
	}
	for (x in previous + 1 until width) result[x] = result[previous]
	return result
}

internal fun RigBuilder.sampleCenterline(centerline: FloatArray, layer: ClassifiedLayer, canvasX: Float) : Float {
	val sourceX = (canvasX - layer.source.bounds.left).coerceIn(0f, (centerline.size - 1).toFloat())
	val left = sourceX.toInt()
	val right = (left + 1).coerceAtMost(centerline.lastIndex)
	return centerline[left] + (centerline[right] - centerline[left]) * (sourceX - left)
}

internal fun <T> RigBuilder.selectMatchingCandidates(
	source: LayerSemantic,
	candidates: List<T>,
	includeAllOnNoneSide: Boolean = false,
	semanticOf: (T) -> LayerSemantic,
) : List<T> {
	val exact = candidates.filter { s ->
		val cand = semanticOf(s)
		cand.side == source.side && cand.variant == source.variant
	}
	if (exact.isNotEmpty()) return exact
	val sameSide = candidates.filter { semanticOf(it).side == source.side }
	if (sameSide.isNotEmpty()) return sameSide
	if (includeAllOnNoneSide && source.side == Side.NONE) return candidates
	val unspecified = candidates.filter { semanticOf(it).side == Side.NONE }
	return unspecified.ifEmpty { candidates }
}

internal fun RigBuilder.matchingEyeWhiteBoundsImpl(layer: ClassifiedLayer, eyeWhites: List<ClassifiedLayer>) : List<Bounds> {
	if (eyeWhites.isEmpty()) return listOf(layer.bounds)
	val candidates = selectMatchingCandidates(layer.semantic, eyeWhites, includeAllOnNoneSide = true) { it.semantic }
	if (layer.semantic.side == Side.NONE && candidates.size > 1) return candidates.map { it.bounds }
	return listOfNotNull(nearestLayer(layer, candidates)?.bounds)
}

internal fun RigBuilder.eyebrowGrid(layer: ClassifiedLayer, data: MeshData, frame: Bounds, tuning: RigTuning) : KeyformGrid<MeshDeltaForm> {
	val parameter = if (layer.semantic.side == Side.LEFT) StandardParameters.BROW_L_Y else StandardParameters.BROW_R_Y
	return oneDimGrid(parameter, floatArrayOf(-1f, 0f, 1f)) { value ->
		val delta = FloatArray(data.mesh.positions.size)
		val dy = -value * layer.bounds.height * tuning.browLift / 100f / frame.height
		for (index in 1 until delta.size step 2) delta[index] = dy
		MeshDeltaForm(delta)
	}
}

internal fun RigBuilder.irisJellyGrid(layer: ClassifiedLayer, data: MeshData, frame: Bounds, tuning: RigTuning) : KeyformGrid<MeshDeltaForm> =
	oneDimGrid(StandardParameters.EYE_BALL_FORM, floatArrayOf(-1f, 0f, 1f)) { value ->
		val delta = FloatArray(data.mesh.positions.size)
		for (index in data.rigPositions.indices step 2) {
			val sourceX = data.rigPositions[index]
			val sourceY = data.rigPositions[index + 1]
			val target = irisJellyPoint(sourceX, sourceY, layer.centroidX, layer.centroidY, value, tuning)
			delta[index] = (target.first - sourceX) / frame.width.coerceAtLeast(1e-4f)
			delta[index + 1] = (target.second - sourceY) / frame.height.coerceAtLeast(1e-4f)
		}
		MeshDeltaForm(delta)
	}

/** A restrained squash/stretch: vertical rebound is stronger than horizontal compensation. */
internal fun RigBuilder.irisJellyPointImpl(sourceX: Float, sourceY: Float, pivotX: Float, pivotY: Float, jelly: Float, tuning: RigTuning) : Pair<Float, Float> {
	val amount = jelly.coerceIn(-1f, 1f)
	val scaleX = 1f - amount * tuning.irisJellySquash / 100f
	val scaleY = 1f + amount * tuning.irisJellyStretch / 100f
	return pivotX + (sourceX - pivotX) * scaleX to pivotY + (sourceY - pivotY) * scaleY
}
