package io.github.psd2live.core

import io.github.psd2live.core.RigBuilder.Identity

import io.github.psd2live.core.recipe.of
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.core.recipe.turnStyle
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.MouthStrokeMesh
import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.algorithms.binding.MouthOutlineOwner
import io.github.psd2live.core.fit.handles
import io.github.psd2live.core.fit.moved
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import io.github.psd2live.document.settings.RigTuning

/** The generated mouth-outline layers of [analysis], keyed by the id their drawable is built from. */
internal fun RigBuilder.generatedMouthLipsImpl(analysis: PipelineAnalysis) : Map<String, ClassifiedLayer> =
	analysis.layers.filter { it.source is MouthLipLayer }.associateBy { it.source.id.raw }

/**
 * The ribbons that outline [layer]'s mouth, rasterized into their own generated layers.
 *
 * They are derived geometry: [mouthOutline] walks the same contour the fill mesh is built on, so a
 * paint commit that repaints the mouth has to rebuild them with it, or the ribbons keep the shape
 * of the mouth they were drawn for and their texture coordinates leave the slice their regenerated
 * layer was packed into.
 */
internal fun RigBuilder.mouthLips(
	owner: Drawable,
	layer: ClassifiedLayer,
	data: MeshData,
	parentFrame: Bounds,
	aperture: Bounds?,
	headSpace: HeadCoordinateSpace?,
	atlas: PackedAtlas,
	generatedLips: Map<String, ClassifiedLayer>,
	config: PipelineConfig,
	rig: io.github.psd2live.algorithms.binding.MouthRig? = null,
	turn: io.github.psd2live.core.fit.HeadTurn? = null,
) : List<MouthLip> {
	if (!config.mouthOutlineEnabled || config.meshOnly || aperture == null) return emptyList()
	return (0..1).mapNotNull { side ->
		val lipLayer = generatedLips[MouthLipLayer.idFor(layer.source.id.raw, side)] ?: return@mapNotNull null
		// Only a ribbon whose layer has texture is built; where it landed is the binding's business.
		if (lipLayer.source.id.raw !in atlas.placementByLayerId) return@mapNotNull null
		val (lip, path) = mouthOutline(
			owner,
			data,
			parentFrame,
			aperture,
			config,
			side,
			lipLayer,
			headSpace,
			rig,
			turn,
		)
		MouthLip(lip, owner.id, lipLayer, path, neutralLipBounds(data, aperture, config, side, headSpace, lipLayer.bounds))
	}
}

internal fun <T> RigBuilder.withTongueEntries(values: Map<String, T>, tongues: List<Pair<DrawableId, Drawable>>) : Map<String, T> =
    values + tongues.associate { (owner, copy) -> copy.id.raw to values.getValue(owner.raw) }

internal fun RigBuilder.sourceMasks(maskSources: List<Drawable>, maskTargets: List<Drawable>,
                        classifiedByDrawable: Map<DrawableId, ClassifiedLayer>, context: RigContext, config: PipelineConfig,
                        fittedMouth: io.github.psd2live.core.fit.FittedMouth?, ribbons: Set<DrawableId>) : List<Drawable> {
    // The mouth's inside clips what is in the mouth; a layered mouth's lips and lines lie over it and clip nothing.
    val allMouthMasks = maskSources.filter { drawable ->
        drawable.id !in ribbons &&
        classifiedByDrawable.getValue(drawable.id).let { layer -> layer.semantic.tag in MOUTH_BASE_TAGS &&
            layer.semantic.role == null && !layer.source.clipped }
    }
    val visibleMouthMasks = allMouthMasks.filter { it.isVisible }.ifEmpty { allMouthMasks }
    val mouthMasks = visibleMouthMasks.filter { classifiedByDrawable.getValue(it.id).source.opacity > 0f }.ifEmpty { visibleMouthMasks }
    // A highlight or shadow lying inside the opening is in the mouth too, and so is what is clipped onto it: the inside's base.
    fun inMouth(layer: ClassifiedLayer) = layer.semantic.tag in CharacterAnalyzer.MOUTH_COMPONENT_TAGS ||
        fittedMouth != null && layer.semantic.tag in MOUTH_BASE_TAGS && (layer.semantic.role != null || layer.source.clipped) && fittedMouth.covers(layer) &&
        fittedMouth.follow(layer).let { it == io.github.psd2live.algorithms.binding.MouthRig.Follow.DEEP || it == io.github.psd2live.algorithms.binding.MouthRig.Follow.INSIDE ||
            it == io.github.psd2live.algorithms.binding.MouthRig.Follow.OPENING }
    val skinClip = io.github.psd2live.document.settings.RigModules.let { it.builds(it.FACE_SKIN_CLIP, config, RecipeSubject.of(context.analysis)) }
    val faceMasks = if (!skinClip) emptyList() else maskSources.filter { classifiedByDrawable.getValue(it.id).semantic.tag == SemanticTag.FACE }
    val neckClip = io.github.psd2live.document.settings.RigModules.let { it.builds(it.FACE_NECK, config, RecipeSubject.of(context.analysis)) }
    val neckMasks = if (!neckClip) emptyList() else maskSources.filter { classifiedByDrawable.getValue(it.id).semantic.let { s -> s.tag == SemanticTag.NECK && s.role == null } }
    val faceBounds = faceMasks.map { classifiedByDrawable.getValue(it.id).bounds }.reduceOrNull(Bounds::union)
    // A skin overlay mostly on the face: blush, shading, the bangs' shadow. One reaching well past it is something else.
    fun onSkin(layer: ClassifiedLayer): Boolean {
        val face = faceBounds ?: return false
        val b = layer.bounds
        val w = (minOf(b.right, face.right) - maxOf(b.left, face.left)).coerceAtLeast(0f)
        val h = (minOf(b.bottom, face.bottom) - maxOf(b.top, face.top)).coerceAtLeast(0f)
        return w * h >= 0.85f * b.width * b.height
    }
    return maskTargets.map { drawable ->
        val semantic = classifiedByDrawable.getValue(drawable.id).semantic
        when {
            neckMasks.isNotEmpty() && drawable.maskedBy.isEmpty() && semantic.tag == SemanticTag.NECK && semantic.role == PartRole.SHADOW ->
                drawable.copy(maskedBy = neckMasks.map { it.id })
            faceMasks.isNotEmpty() && drawable.maskedBy.isEmpty() && drawable.id !in ribbons &&
                (semantic.tag == SemanticTag.FACE_DETAIL || semantic.tag == SemanticTag.FRONT_HAIR && semantic.role == PartRole.SHADOW) &&
                onSkin(classifiedByDrawable.getValue(drawable.id)) -> drawable.copy(maskedBy = faceMasks.map { it.id })
            semantic.tag == SemanticTag.IRIDES && drawable.maskedBy.isEmpty() -> {
                val whites = maskSources.filter { classifiedByDrawable.getValue(it.id).semantic.tag == SemanticTag.EYEWHITE }
                val selected = io.github.psd2live.core.fit.EyeOpeningAssociation.select(classifiedByDrawable.getValue(drawable.id),
                    whites.map { classifiedByDrawable.getValue(it.id) }).mapTo(HashSet()) { it.source.id }
                drawable.copy(maskedBy = whites.filter { classifiedByDrawable.getValue(it.id).source.id in selected }.map { it.id })
            }
            inMouth(classifiedByDrawable.getValue(drawable.id)) -> {
                val layer = classifiedByDrawable.getValue(drawable.id)
                val masks = selectMatchingCandidates(semantic, mouthMasks) { classifiedByDrawable.getValue(it.id).semantic }
                val sameGroup = masks.filter { mask ->
                    val mg = classifiedByDrawable.getValue(mask.id).source.groupPath
                    val lg = layer.source.groupPath
                    mg == lg || (mg.isNotEmpty() && lg.startsWith("$mg/")) || (lg.isNotEmpty() && mg.startsWith("$lg/"))
                }.ifEmpty { masks }
                val aperture = io.github.psd2live.algorithms.binding.MouthMaskAssociation.select(layer.bounds, sameGroup) {
                    classifiedByDrawable.getValue(it.id).bounds
                }
                drawable.copy(maskedBy = listOfNotNull(aperture?.id))
            }
            else -> drawable
        }
    }
}

/** Rebuild the native export-only tongue tip from the evaluated source mesh and its fitted mouth. */
internal fun RigBuilder.sourceTongueExportImpl(rig: BuiltRig, analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig) : BuiltRig {
    val cache = PreviewMeshCache()
    val context = rigContext(analysis, config, cache)
    val model = rig.puppet
    val layers = context.analysis.layers.associateBy { it.source.id.raw }
    val classified = model.drawables.mapNotNull { drawable ->
        layers[rig.layerOf(drawable.id.raw)]?.let { drawable.id to it }
    }.toMap().toMutableMap()
    val sourceMeshes = model.drawables.mapNotNull { drawable ->
        val layer = classified[drawable.id] ?: return@mapNotNull null
        // The inner tongue may already sit under a lowered carrier. The tip starts in the source frame.
        if (layer.semantic.tag == SemanticTag.TONGUE) meshLoweringSource(layer, context, config, atlas, cache, drawable)
        else drawable
    }
    val tongues = protrudingTongues(sourceMeshes, classified, context, config, context.fittedMouth(config))
    if (tongues.isEmpty()) return rig
    val byOwner = tongues.toMap()
    val copies = tongues.map { (owner, copy) ->
        require(model.drawables.none { it.id == copy.id }) { "Generated tongue ID already exists: ${copy.id.raw}" }
        classified[copy.id] = classified.getValue(owner)
        copy
    }
    fun children(items: List<OrgChild>): List<OrgChild> = buildList {
        for (item in items) {
            add(item)
            byOwner[(item as? OrgChild.Drawable)?.id]?.let { add(OrgChild.Drawable(it.id)) }
        }
    }
    val placed = placeTongues(model.drawables, copies, classified, context, config)
    val exported = model.copy(drawables = placed,
        parts = model.parts.map { it.copy(children = children(it.children)) },
        rootChildren = children(model.rootChildren)).withDerivedRenderRoot()
    return rig.copy(
        puppet = CubismBlendShapes.lawful(exported),
        layerIdByDrawableId = withTongueEntries(rig.layerIdByDrawableId, tongues),
        pageByDrawableId = withTongueEntries(rig.pageByDrawableId, tongues),
        sourceBoundsByDrawableId = withTongueEntries(rig.sourceBoundsByDrawableId, tongues),
    )
}

internal fun RigBuilder.protrudingTongues(drawables: List<Drawable>, classified: Map<DrawableId, ClassifiedLayer>,
                              context: RigContext, config: PipelineConfig, fittedMouth: io.github.psd2live.core.fit.FittedMouth?) : List<Pair<DrawableId, Drawable>> {
    val rig = fittedMouth?.rig ?: return emptyList()
    if (rig.fit.layered == null || !rig.options.capture || !rig.options.tongue) return emptyList()
    val lowerOrder = drawables.filter { classified[it.id]?.semantic?.role in LOWER_LIP_ROLES }
        .maxOfOrNull { it.drawOrder } ?: return emptyList()
    return drawables.mapNotNull { tongue ->
        val layer = classified.getValue(tongue.id)
        if (layer.semantic.tag != SemanticTag.TONGUE || !fittedMouth.covers(layer)) return@mapNotNull null
        val id = DrawableId("${tongue.id.raw}_Out")
        require(drawables.none { it.id == id }) { "Generated tongue ID already exists: ${id.raw}" }
        val frame = tongue.parentDeformerId?.let { requireNotNull(context.resolveFrame(it, config)) } ?: Bounds(0f, 0f, 1f, 1f)
        val positions = requireNotNull(tongue.mesh).positions
        val rigPositions = FloatArray(positions.size) { i ->
            if (i % 2 == 0) frame.left + positions[i] * frame.width else frame.top + positions[i] * frame.height
        }
        val copy = tongue.copy(id = id, maskedBy = emptyList(), channelGrids = ChannelGrids.Empty, opacity = 0f,
            drawOrder = lowerOrder + 1f, geometryGrid = RigIrMapper.meshGridFromIr(rig.grid(rigPositions, frame, StandardParameters.MOUTH_FORM.raw,
                StandardParameters.MOUTH_OPEN.raw, io.github.psd2live.algorithms.binding.MouthRig.Follow.PROTRUDING_TONGUE, fittedMouth.chin)))
        val shapes = rig.protrudingTongueShapes(rigPositions, frame, layer.source.opacity, chin = fittedMouth.chin).map(RigIrMapper::meshBindingFromIr)
        // Tongue-out reveals a transparent copy. Preserve the authored opacity on that binding.
        val normalized = neutralized(shapes, copy).map { binding ->
            if (binding.parameterId != ParameterId(io.github.psd2live.algorithms.binding.MouthRig.TONGUE_OUT)) binding else {
                val source = shapes.first { it.parameterId == binding.parameterId }
                binding.copy(forms = binding.forms.mapIndexed { index, form -> form?.let {
                    MeshForm(it.positionDeltas, it.drawOrder, source.forms[index]!!.opacity, it.multiplyColor, it.screenColor)
                } })
            }
        }
        tongue.id to copy.copy(blendShapes = normalized)
    }
}

internal fun RigBuilder.placeTongues(drawables: List<Drawable>, tongues: List<Drawable>, classified: Map<DrawableId, ClassifiedLayer>,
                         context: RigContext, config: PipelineConfig) : List<Drawable> {
    val threshold = tongues.minOfOrNull { it.drawOrder }?.minus(1f)
    val needsGap = threshold != null && drawables.any { it.drawOrder > threshold && it.drawOrder < threshold + 2f }
    val ordered = if (!needsGap) drawables else drawables.map { drawable ->
        val layer = classified[drawable.id] ?: return@map drawable
        if (drawable.drawOrder > requireNotNull(threshold) &&
            config.drawOrderOverrides[layer.source.id.raw] == null && config.drawOrderOverrides[drawable.id.raw] == null)
            drawable.copy(drawOrder = drawable.drawOrder + 1f) else drawable
    }
    return sideLocksBehind(ordered + tongues, classified, context, config)
}

/**
 * [mouthLips] under a key of what it reads: the owner drawable and the mesh stage output it outlines (by
 * instance), the frame, the lip layers' metadata, pixels and whether they are packed, and the settings.
 */
internal fun RigBuilder.lipsStage(
	owner: Drawable, layer: ClassifiedLayer, parts: LayerMeshParts, parentFrame: Bounds, atlas: PackedAtlas,
	generatedLips: Map<String, ClassifiedLayer>, config: PipelineConfig, meshConfig: PipelineConfig, stages: RigStageCache?,
	rig: io.github.psd2live.algorithms.binding.MouthRig? = null,
	turn: io.github.psd2live.core.fit.HeadTurn? = null,
) : List<MouthLip> {
	val build = { RigBuildProfile.stage("mesh: mouth lips (built)") {
		mouthLips(owner, layer, parts.data, parentFrame, parts.mouthAperture, parts.headSpace, atlas, generatedLips, config, rig, turn)
	} }
	if (stages == null) return build()
	val lips = (0..1).map { side -> generatedLips[MouthLipLayer.idFor(layer.source.id.raw, side)]?.let { lip ->
		listOf(lip.meta(), RasterDigest.of(lip.source.raster.rgba), lip.source.raster.width, lip.source.raster.height,
			lip.source.id.raw in atlas.placementByLayerId, config.drawOrderOverrides[lip.source.id.raw],
			layerVisibility(config, lip.source.id.raw, lip.source.visible))
	} }
	val key = listOf(owner, layer.source.id.raw, Identity(parts), parentFrame, lips, meshConfig, io.github.psd2live.i18n.I18n.currentLanguage.tag, rig?.fit, rig?.options,
		turn?.let { config.recipe.value(io.github.psd2live.document.settings.RigModules.FACE_DEPTH_TURN.id, "turn") to config.recipe.value(io.github.psd2live.document.settings.RigModules.FACE_DEPTH_TURN.id, "depth") })
	// A kept lip carries the layer of the build that made it; hand out this build's layer of the same content.
	return stages.get(RigStageCache.LIPS, 64, key, build).map { lip ->
		val current = generatedLips[lip.layer.source.id.raw] ?: lip.layer
		if (current === lip.layer) lip else MouthLip(lip.drawable, lip.ownerId, current, lip.path, lip.neutralBounds)
	}
}

/** One generated mouth-outline ribbon: the drawable, the layer it samples, and its deform path. */
class MouthLip constructor(
	val drawable: Drawable,
	/** The mouth drawable this ribbon outlines. */
	val ownerId: DrawableId,
	val layer: ClassifiedLayer,
	val path: DeformPath?,
	val neutralBounds: Bounds,
	/** A rebuilt ribbon's texels on the canvas; null for a generated one. */
	val canvas: FloatArray? = null,
)

/**
 * The mouth bitmap is authored fully open. ParamMouthOpenY=1 preserves it exactly; zero compresses
 * the complete drawable to a seam (zero height when independent lips are enabled). Optional teeth and tongue are intentionally
 * not morphed: the animated mouth drawable clips them and their opacity fades near the closed key.
 * When deform paths are available, they drive the mouth mesh deformation via MLS (DeformPathTools.deformAll).
 */
internal fun RigBuilder.mouthWholeGrid(
    data: MeshData,
    parentFrame: Bounds,
    aperture: Bounds,
    config: PipelineConfig,
    mouthPaths: List<DeformPath> = emptyList(),
) : KeyformGrid<MeshDeltaForm> =
	grid(
		mouthAxes(),
	) { values ->
		val delta = FloatArray(data.mesh.positions.size)
		for (index in data.rigPositions.indices step 2) {
			val sourceX = data.rigPositions[index]
			val sourceY = data.rigPositions[index + 1]
			val target = mouthWholePoint(sourceX, sourceY, aperture, values[0], values[1], config.mouthShape, config.mouthOutlineEnabled, config.mouthCurve, config.rigTuning)
			delta[index] = (target.first - sourceX) / parentFrame.width.coerceAtLeast(1e-4f)
			delta[index + 1] = (target.second - sourceY) / parentFrame.height.coerceAtLeast(1e-4f)
		}
		MeshDeltaForm(delta)
	}

// Shared columns guarantee that the fill and both lip ribbons interpolate identical curves.
internal fun RigBuilder.mouthContourMesh(data: MeshData, layer: ClassifiedLayer, frame: Bounds,
                             space: HeadCoordinateSpace?) : MeshData {
    val contour = io.github.psd2live.algorithms.binding.MouthContour.ownerContour(data.rigPositions, data.mesh.indices) ?: return data
    val source = layer.source
    val mesh = MouthOutlineOwner.mesh(contour,
        io.github.psd2live.core.modifier.ModifierSourceBounds(frame.left, frame.top, frame.right, frame.bottom),
        source.bounds.left.toFloat(), source.bounds.top.toFloat(),
        max(1, source.raster.width).toFloat(), max(1, source.raster.height).toFloat()) { x, y ->
        space?.toCanvas(x, y) ?: (x to y)
    }
    return MeshData(RigIrMapper.drawableMeshFromIr(mesh), contour.positions)
}

internal fun RigBuilder.mouthAxes() : List<KeyformAxis> = listOf(
    axis(StandardParameters.MOUTH_FORM, -1f, 0f, 1f),
    axis(StandardParameters.MOUTH_OPEN, 0f, 0.5f, 1f),
)

/** Reuses the native fitted ribbon motion without building unrelated meshes. */
internal fun RigBuilder.sourceOutlineRibbonImpl(owner: Drawable, layer: ClassifiedLayer, lip: ClassifiedLayer, side: Int, context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache) : Drawable? {
    return sourceOutlineRibbonWithPath(owner, layer, lip, side, context, config, atlas, cache)?.first
}

internal fun RigBuilder.sourceOutlineRibbonWithPathImpl(owner: Drawable, layer: ClassifiedLayer, lip: ClassifiedLayer, side: Int, context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache) : Pair<Drawable, DeformPath?>? {
    val mouth = context.fittedMouth(config)?.takeIf { it.covers(layer) }?.rig ?: return null
    val aperture = mouthApertureFor(context.rigLayer(layer)) ?: return null
    val (parent, frame) = context.parentAndFrame(layer, config)
    val turn = context.headTurn(config).takeUnless {
        context.faceTurn(config) != null && (parent == faceWarpId || parent in context.underFace)
    }
    val mesh = fittedMouthSourceMesh(layer, context, config, atlas, cache)
    return mouthOutline(owner.copy(parentDeformerId = parent), mesh, frame, aperture, config, side, lip,
        context.headSpaceFor(layer, config), mouth, turn)
}

internal fun RigBuilder.mouthOutline(
    owner: Drawable,
    data: MeshData,
    frame: Bounds,
    aperture: Bounds,
    config: PipelineConfig,
    side: Int,
    layer: ClassifiedLayer,
    space: HeadCoordinateSpace?,
    rig: io.github.psd2live.algorithms.binding.MouthRig? = null,
    turn: io.github.psd2live.core.fit.HeadTurn? = null,
) : Pair<Drawable, DeformPath?> {
    val columns = MouthContour.uniformColumns(data, MouthContour.DEFAULT_SEGMENTS)
    val path = MouthContour.crossedPath(columns, side)
    val overlap = MouthContour.overlapCount(columns.size)
    val joins = listOf(overlap, overlap + columns.lastIndex)
    val radius = config.mouthThickness.coerceIn(0.5f, 8f) * 0.5f
    fun normalized(points: FloatArray): FloatArray = FloatArray(points.size) { i ->
        if (i % 2 == 0) normalizeX(points[i], frame) else normalizeY(points[i], frame)
    }
    val rawPositions = MouthStrokeMesh.positions(path, radius, joins)
    val positions = normalized(rawPositions)
    val uvs = FloatArray(rawPositions.size)
    val texWidth = layer.source.raster.width.toFloat()
    val texHeight = layer.source.raster.height.toFloat()
    for (i in 0 until rawPositions.size step 2) {
        val rx = rawPositions[i]
        val ry = rawPositions[i + 1]
        val canvas = space?.toCanvas(rx, ry) ?: (rx to ry)
        val localX = (canvas.first - layer.source.bounds.left).coerceIn(0f, texWidth)
        val localY = (canvas.second - layer.source.bounds.top).coerceIn(0f, texHeight)
        // Layer offsets: UvBinding addresses them to the ribbon's atlas slice.
        uvs[i] = localX
        uvs[i + 1] = localY
    }
    // A fitted mouth carries the ribbon's vertices directly along the lip stroke and shared corner frame.
    val bounds = io.github.psd2live.core.modifier.ModifierSourceBounds(frame.left, frame.top, frame.right, frame.bottom)
    val stroke = io.github.psd2live.algorithms.binding.MouthOutlineStroke(columns, side, config.mouthThickness)
    val geometry = if (rig != null) {
        val grid = rig.keyed(StandardParameters.MOUTH_FORM.raw, StandardParameters.MOUTH_OPEN.raw) { pose ->
            stroke.ribbonDelta(bounds, positions) { upper, x, y -> rig.strokeCenterPoint(upper, x, y, pose) }
        }
        KeyformGrid(grid.axes.map { KeyformAxis(ParameterId(it.parameter), it.keys.shared()) }, grid.cells.map { cell -> KeyformCell(cell.coordinate.shared(), MeshDeltaForm(cell.form)) })
    } else {
        val curve = if (config.mouthShape == "custom") config.mouthCurve else MouthCurve.preset(config.mouthShape)
        val tuning = config.rigTuning
        RigIrMapper.meshGridFromIr(io.github.psd2live.algorithms.binding.MouthOutlineMotion(
            io.github.psd2live.core.modifier.ModifierSourceBounds(aperture.left, aperture.top, aperture.right, aperture.bottom),
            curve.points.map { it.x to it.y },
            io.github.psd2live.algorithms.binding.MouthOutlineMotion.Tuning(tuning.mouthClosedNarrow,
                tuning.mouthFormWiden, tuning.mouthSeam, tuning.mouthSmileBase, tuning.mouthSmile),
        ).ribbonGrid(stroke, bounds, StandardParameters.MOUTH_FORM.raw, StandardParameters.MOUTH_OPEN.raw))
    }
    val indices = MouthStrokeMesh.indices(path.size, joins)
    val ribbon = owner.copy(
        id = DrawableId(owner.id.raw + "_lip_" + side),
        name = layer.source.name,
        mesh = DrawableMesh(positions, uvs, indices),
        geometryGrid = geometry,
        texturePage = 0,
        atlasTileId = PuppetSourceAtlas.tileIdFor(layer.source.id.raw),
        blendMode = BlendMode.Normal,
        isVisible = layerVisibility(config, layer.source.id.raw, layer.source.visible),
        drawOrder = (config.drawOrderOverrides[layer.source.id.raw] ?: (owner.drawOrder + 1f)).coerceIn(0f, 1000f),
        blendShapes = emptyList(),
    )
    // The mouth's shapes, laid along the ribbon's own path; the owner's are for its own mesh.
    val mouthShapes = rig?.shapes({ pose ->
        stroke.ribbonDelta(bounds, positions) { upper, x, y -> rig.strokeCenterPoint(upper, x, y, pose) }
    }, visible = { opens -> if (opens) 1f else Float.NaN }).orEmpty().map(RigIrMapper::meshBindingFromIr)
    val lipDrawable = ribbon.copy(blendShapes = neutralized(mouthShapes + headTurnShapes(layer, rawPositions, frame,
        turn.takeIf { MouthOutlineOwner.headOnMesh(owner.parentDeformerId?.raw) }), ribbon))
    val deformPath = if (columns.size >= 5) {
        val startIdx = overlap
        val endIdx = overlap + columns.lastIndex
        val count = 9
        val span = endIdx - startIdx
        val sampleIdxs = (0 until count).map { i -> startIdx + (i * span + (count - 1) / 2) / (count - 1) }
        val points = sampleIdxs.mapNotNull { idx ->
            val p = path[idx]
            val nx = normalizeX(p.first, frame)
            val ny = normalizeY(p.second, frame)
            try {
                DeformPathTools.bind(positions, indices, nx, ny, corner = (idx == startIdx || idx == endIdx))
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (points.size >= 2) {
            DeformPath(
                id = MouthOutlineOwner.pathId(lipDrawable.id.raw, "lip"),
                drawableId = lipDrawable.id,
                points = points,
                width = DeformPath.DEFAULT_WIDTH,
                hardness = DeformPath.DEFAULT_HARDNESS,
                closed = false,
                editLevel = 2,
            )
        } else null
    } else null
    return lipDrawable to deformPath
}

internal fun RigBuilder.mouthWholePointImpl(sourceX: Float, sourceY: Float, aperture: Bounds, mouthForm: Float, mouthOpen: Float, shape: String, exactClose: Boolean, curve: MouthCurve, tuning: RigTuning) : Pair<Float, Float> {
	val open = mouthOpen.coerceIn(0f, 1f)
	val easedOpen = open * open * (3f - 2f * open)
	val form = mouthForm.coerceIn(-1f, 1f)
	val halfWidth = (aperture.width * 0.5f).coerceAtLeast(1e-4f)
	val normalizedX = ((sourceX - aperture.centerX) / halfWidth).coerceIn(-1.25f, 1.25f)
	val narrow = tuning.mouthClosedNarrow / 100f
	val horizontalScale = 1f - narrow + easedOpen * narrow + form * tuning.mouthFormWiden / 100f
	val targetX = aperture.centerX + (sourceX - aperture.centerX) * horizontalScale
	val seamY = aperture.top + aperture.height * tuning.mouthSeam / 100f
	val closedScale = if (exactClose) 0f else (1.25f / aperture.height.coerceAtLeast(1f)).coerceIn(0.018f, 0.12f)
	val verticalScale = closedScale + easedOpen * (1f - closedScale)
	val cornerWeight = abs(normalizedX).toDouble().pow(1.55).toFloat().coerceAtMost(1.35f)
	val expressionY = -form * aperture.height * (tuning.mouthSmileBase + cornerWeight * tuning.mouthSmile) / 100f * (0.72f + easedOpen * 0.28f)
    val effectiveCurve = if (shape == "custom") curve else MouthCurve.preset(shape)
    val presetY = effectiveCurve.yAt((normalizedX + 1f) * 0.5f) * aperture.height * (1f - easedOpen)
    val targetY = seamY + (sourceY - seamY) * verticalScale + expressionY + presetY
	return targetX to targetY
}

internal fun RigBuilder.mouthApertureForImpl(layer: ClassifiedLayer) : Bounds? {
	if (layer.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && layer.semantic.role == null) return layer.bounds
	return null
}

internal fun RigBuilder.neutralValidationBounds(
	layer: ClassifiedLayer,
	data: MeshData,
	mouthAperture: Bounds?,
	headSpace: HeadCoordinateSpace?,
	meshOnly: Boolean = false,
    config: PipelineConfig = PipelineConfig(),
) : Bounds {
	var left = Float.POSITIVE_INFINITY
	var top = Float.POSITIVE_INFINITY
	var right = Float.NEGATIVE_INFINITY
	var bottom = Float.NEGATIVE_INFINITY
	val isMouth = !meshOnly && layer.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && mouthAperture != null
	for (index in data.rigPositions.indices step 2) {
		val rigPoint = if (isMouth) {
			mouthWholePoint(
				data.rigPositions[index],
				data.rigPositions[index + 1],
				mouthAperture,
				mouthForm = 0f,
				mouthOpen = 0f,
				shape = config.mouthShape,
				exactClose = config.mouthOutlineEnabled,
				curve = config.mouthCurve,
				tuning = config.rigTuning,
			)
		} else {
			data.rigPositions[index] to data.rigPositions[index + 1]
		}
		val point = headSpace?.toCanvas(rigPoint.first, rigPoint.second) ?: rigPoint
		left = minOf(left, point.first)
		top = minOf(top, point.second)
		right = maxOf(right, point.first)
		bottom = maxOf(bottom, point.second)
	}
	return if (left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) {
		Bounds(left, top, right, bottom)
	} else {
		layer.bounds
	}
}

internal fun RigBuilder.neutralLipBounds(
	data: MeshData,
	aperture: Bounds,
	config: PipelineConfig,
	side: Int,
	space: HeadCoordinateSpace?,
	fallback: Bounds,
) : Bounds {
	val columns = MouthContour.uniformColumns(data, MouthContour.DEFAULT_SEGMENTS)
	if (columns.size < 2) return fallback
	val path = MouthContour.crossedPath(columns, side)
	val overlap = MouthContour.overlapCount(columns.size)
	val joins = listOf(overlap, overlap + columns.lastIndex)
	val radius = config.mouthThickness.coerceIn(0.5f, 8f) * 0.5f
	val transformed = path.map { p ->
		mouthWholePoint(p.first, p.second, aperture, 0f, 0f, config.mouthShape, true, config.mouthCurve, config.rigTuning)
	}
	val rawPositions = MouthStrokeMesh.positions(transformed, radius, joins)
	var left = Float.POSITIVE_INFINITY
	var top = Float.POSITIVE_INFINITY
	var right = Float.NEGATIVE_INFINITY
	var bottom = Float.NEGATIVE_INFINITY
	for (i in rawPositions.indices step 2) {
		val canvas = space?.toCanvas(rawPositions[i], rawPositions[i + 1]) ?: (rawPositions[i] to rawPositions[i + 1])
		left = minOf(left, canvas.first)
		top = minOf(top, canvas.second)
		right = maxOf(right, canvas.first)
		bottom = maxOf(bottom, canvas.second)
	}
	return if (left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) {
		Bounds(left, top, right, bottom)
	} else {
		fallback
	}
}

/** Places explicitly named mouth internals directly above their nearest mouth, independent of PSD order. */
internal fun RigBuilder.orderMouthLayersImpl(layers: List<ClassifiedLayer>) : List<ClassifiedLayer> {
	// The teeth and tongue go just behind the mouth's inside they belong to, not a layered mouth's lips or lines; a base
	// clipped onto the inside goes behind them.
	fun clippedBase(layer: ClassifiedLayer) = layer.semantic.tag in MOUTH_BASE_TAGS &&
		layer.semantic.role == null && layer.source.clipped
	val mouths = layers.filter { it.semantic.tag in MOUTH_BASE_TAGS && it.semantic.role == null && !clippedBase(it) }
	if (mouths.isEmpty()) return layers
	val assigned = linkedMapOf<String, MutableList<ClassifiedLayer>>()
	val assignedInternalIds = mutableSetOf<String>()
	for (internal in layers.filter { it.semantic.tag in CharacterAnalyzer.MOUTH_COMPONENT_TAGS || clippedBase(it) }) {
		val mouth = nearestLayer(internal, selectMatchingCandidates(internal.semantic, mouths) { it.semantic }) ?: continue
		assigned.getOrPut(mouth.source.id.raw) { mutableListOf() } += internal
		assignedInternalIds += internal.source.id.raw
	}
	return buildList {
		for (layer in layers) {
			if (layer.source.id.raw in assignedInternalIds) continue
			assigned[layer.source.id.raw]
				.orEmpty()
				.sortedWith(compareBy<ClassifiedLayer> { mouthInternalPriority(it.semantic.tag) }.thenBy { it.source.order })
				.forEach(::add)
			add(layer)
		}
	}
}

internal fun RigBuilder.nearestLayer(source: ClassifiedLayer, candidates: List<ClassifiedLayer>) : ClassifiedLayer? =
	candidates.minByOrNull { candidate ->
		val dx = candidate.bounds.centerX - source.bounds.centerX
		val dy = candidate.bounds.centerY - source.bounds.centerY
		dx * dx + dy * dy
	}

internal fun RigBuilder.mouthInternalPriority(tag: SemanticTag) : Int = when (tag) {
	SemanticTag.TOOTH_T, SemanticTag.TOOTH_B -> 0
	SemanticTag.TONGUE -> 1
	SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN -> 3
	else -> 2
}
