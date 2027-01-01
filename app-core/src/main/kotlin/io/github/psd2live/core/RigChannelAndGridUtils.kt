package io.github.psd2live.core

import io.github.psd2live.core.recipe.of
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.core.recipe.turnStyle
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.ExpressionChannels
import io.github.psd2live.core.RigSourceMeasurements.meshFramedAnalysis
import io.github.psd2live.core.RigSourceMeasurements.faceTags
import io.github.psd2live.algorithms.binding.ScaffoldParts
import io.github.psd2live.core.fit.handles
import io.github.psd2live.core.fit.moved
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.edit.withDeformerDeleted
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.max
import io.github.psd2live.document.settings.RigTuning

internal fun RigBuilder.sourceExpressions(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    staggered: Boolean = io.github.psd2live.document.settings.RigModules.let {
        it.builds(it.EXPRESSION_TOGGLES, config, RecipeSubject.of(analysis))
    },
) : ExpressionChannels.Catalog {
    val layers = analysis.layers.mapNotNull { layer ->
        val override = config.layerOverrides[layer.source.id.raw]
        val type = override?.type ?: layer.semantic.type
        val parameter = (override?.parameter ?: layer.semantic.parameter).trim()
        if (type == LayerType.PRESET || parameter.isBlank()) null else
            ExpressionChannels.Layer(parameter, if (type == LayerType.SWITCH) override?.switchId ?: layer.semantic.switchId else null)
    }
    return ExpressionChannels.catalog(layers, staggered)
}

internal fun RigBuilder.sourceChannels(layer: ClassifiedLayer, context: RigContext, config: PipelineConfig,
                           switchKeys: Map<String, FloatArray>, stages: RigStageCache?) : ChannelGrids {
    val override = config.layerOverrides[layer.source.id.raw]
    if (config.meshOnly && (override?.type ?: layer.semantic.type) == LayerType.PRESET) return ChannelGrids.Empty
    val layeredMouth = context.fittedMouth(config)?.let { it.rig?.fit?.layered != null && it.covers(layer) } == true
    val closedLineSwap = layer.semantic.role == PartRole.CLOSED_LINE && context.fittedMouth(config)?.rig != null
    val channels = channelStage(layer, override, switchKeys, config.rigTuning, context.hasClosedMouth, stages,
        eyeSwap(context, config, layer), mouthSwap(context, config, layer), eyeOpenMax(context, config), layeredMouth, closedLineSwap)
    return withEyeOpacity(channels, context, config, layer)
        .let { withMoodChannels(it, context, config, layer) }.let { withMouthShading(it, context, config, layer) }
}

/**
 * Whether [layer] swaps with a drawn closed-eye line at the fitted eye's swap key: the closed line itself, and the
 * lashes and lower lash of an eye whose closed line the fit lies the closed lid on ([io.github.psd2live.algorithms.binding.EyeRig.SWAP]).
 */
/** Whether [layer] is a part of the fitted mouth, whose closed and open parts hand over at [io.github.psd2live.algorithms.binding.MouthRig.SWAP]. */
internal fun RigBuilder.mouthSwap(context: RigContext, config: PipelineConfig, layer: ClassifiedLayer) : Boolean =
	context.fittedMouth(config)?.let { it.closedLine && it.covers(layer) } == true

internal fun RigBuilder.eyeSwap(context: RigContext, config: PipelineConfig, layer: ClassifiedLayer) : Boolean {
	val tag = layer.semantic.tag
	if (tag != SemanticTag.EYE_CLOSE && tag != SemanticTag.EYELASH) return false
	if (tag == SemanticTag.EYELASH && layer.semantic.role != null && layer.semantic.role != PartRole.LOWER) return false
	return context.fittedEyes(config)?.rigs?.get(layer.semantic.side)?.fit?.closed != null
}

/** [buildChannels] under a key of what it reads. */
internal fun RigBuilder.channelStage(layer: ClassifiedLayer, override: LayerClassificationOverride?, switchParamKeys: Map<String, FloatArray>,
                         tuning: RigTuning, closedMouth: Boolean, stages: RigStageCache?, eyeSwap: Boolean = false, mouthSwap: Boolean = false, eyeOpenMax: Float = 1f, layeredMouth: Boolean = false, closedLineSwap: Boolean = false) : ChannelGrids {
	if (stages == null) return buildChannels(layer, override, switchParamKeys, tuning, closedMouth, eyeSwap, mouthSwap, eyeOpenMax, layeredMouth, closedLineSwap)
	val parameter = (override?.parameter ?: layer.semantic.parameter).trim()
	val key = listOf(override?.type ?: layer.semantic.type, parameter, override?.switchId ?: layer.semantic.switchId,
		switchParamKeys[parameter]?.toList(), layer.semantic.tag, layer.semantic.side, layer.semantic.role, tuning.teethFade, closedMouth, eyeSwap, mouthSwap, eyeOpenMax, layeredMouth, closedLineSwap)
	return stages.get(RigStageCache.CHANNELS, 256, key) { buildChannels(layer, override, switchParamKeys, tuning, closedMouth, eyeSwap, mouthSwap, eyeOpenMax, layeredMouth, closedLineSwap) }
}

/**
 * A hair kind the model preset simulates drops its legacy sway: the physics warp unwraps into the follow
 * warp, which has the same frame, and its parameter goes, so the simulation bake is the only motion. The
 * parameter goes first: that collapses the warp to its rest lattice, which the unwrap then maps through.
 */
/**
 * The hair chains [config] builds (`hair/chains`): one per hair layer of [analysis] in the rig's space, the bangs
 * free below the brows, side locks and the back hair below the eyes. Hair a cloth simulation moves keeps it.
 */
internal fun RigBuilder.hairChainsImpl(analysis: PipelineAnalysis, faceRig: NinePoseFaceRig, config: PipelineConfig) : List<io.github.psd2live.core.fit.HairChain> =
	hairOnlyChains(analysis, faceRig, config) + clothChains(analysis, config) + creatureChains(analysis, config)

/** Animal ears, tails and wings (`outfit.creature`); a skeleton moving tails and wings keeps them. */
internal fun RigBuilder.creatureChains(analysis: PipelineAnalysis, config: PipelineConfig) : List<io.github.psd2live.core.fit.HairChain> {
	val m = io.github.psd2live.document.settings.RigModules
	if (config.meshOnly || !m.builds(m.OUTFIT_CREATURE, config, RecipeSubject.of(analysis))) return emptyList()
	val skeleton = config.rigEdits.skeleton?.enabled == true
	val swing = config.recipe.value(m.OUTFIT_CREATURE.id, "swing") / 100f
	return io.github.psd2live.core.fit.HairChain.plan(analysis.layers, Float.MAX_VALUE, { kind, frame ->
		if (kind == io.github.psd2live.core.fit.HairKind.EAR) frame.bottom - frame.height * 0.15f else frame.top + frame.height * 0.1f
	}, swing, 0.5f, kindOf = { layer ->
		io.github.psd2live.core.fit.HairKind.partOf(layer)?.takeIf { !(skeleton && layer.semantic.tag in SkeletonAutoBuilder.limbTags) }
	})
}

/**
 * The clothing chains [config] builds: a skirt (`outfit.skirt`) free a little below its waistband, ribbons and
 * pendants (`outfit.ribbons`) from near their top.
 */
internal fun RigBuilder.clothChains(analysis: PipelineAnalysis, config: PipelineConfig) : List<io.github.psd2live.core.fit.HairChain> {
	if (config.meshOnly) return emptyList()
	val m = io.github.psd2live.document.settings.RigModules
	val subject = RecipeSubject.of(analysis)
	val skirt = m.builds(m.OUTFIT_SKIRT, config, subject); val ribbons = m.builds(m.OUTFIT_RIBBONS, config, subject)
	if (!skirt && !ribbons) return emptyList()
	return io.github.psd2live.core.fit.HairChain.plan(analysis.layers, Float.MAX_VALUE, { kind, frame ->
		when (kind) {
			io.github.psd2live.core.fit.HairKind.SKIRT -> frame.top + frame.height * 0.12f
			io.github.psd2live.core.fit.HairKind.RIBBON -> frame.top + frame.height * 0.1f
			else -> frame.top
		}
	}, 1f, 0.5f, kindOf = { layer ->
		io.github.psd2live.core.fit.HairKind.clothOf(layer)?.takeIf { if (it == io.github.psd2live.core.fit.HairKind.SKIRT) skirt else ribbons }
	}).map { chain ->
		chain.copy(strength = config.recipe.value((if (chain.kind == io.github.psd2live.core.fit.HairKind.SKIRT) m.OUTFIT_SKIRT else m.OUTFIT_RIBBONS).id, "swing") / 100f)
	}
}

internal fun RigBuilder.hairOnlyChains(analysis: PipelineAnalysis, faceRig: NinePoseFaceRig, config: PipelineConfig) : List<io.github.psd2live.core.fit.HairChain> {
	if (config.recipe.base("hair") !== io.github.psd2live.document.settings.RigModules.HAIR_CHAINS || config.meshOnly) return emptyList()
	val layers = analysis.layers.filter { layer ->
		!(layer.semantic.tag == SemanticTag.FRONT_HAIR && config.hairSimulationFront) && !(layer.semantic.tag == SemanticTag.BACK_HAIR && config.hairSimulationBack)
	}.map { it.riggedIn(analysis.anchors, faceRig.coordinateSpace) }
	val eye = faceRig.eyeLineY; val r = faceRig.radiusY
	return io.github.psd2live.core.fit.HairChain.plan(layers, faceRig.radiusX * 2f, { kind, frame ->
		when (kind) {
			io.github.psd2live.core.fit.HairKind.FRONT -> (eye - 0.45f * r).coerceIn(frame.top, frame.bottom)
			io.github.psd2live.core.fit.HairKind.SIDE -> (eye - 0.2f * r).coerceIn(frame.top, frame.bottom)
			io.github.psd2live.core.fit.HairKind.BACK -> eye.coerceIn(frame.top, frame.bottom)
			io.github.psd2live.core.fit.HairKind.TAIL -> frame.top + frame.height * 0.08f
			io.github.psd2live.core.fit.HairKind.AHOGE -> frame.bottom - frame.height * 0.1f
			else -> frame.top
		}
	}, config.recipe.baseValue("hair", "swing") / 100f, config.recipe.baseValue("hair", "softness") / 100f)
}

/** Resolve a source expression that names an existing hair-chain axis without building the chain warps. */
internal fun RigBuilder.expressionHairParametersImpl(analysis: PipelineAnalysis, config: PipelineConfig, cache: PreviewMeshCache) : List<Parameter> {
	val measured = meshFramedAnalysis(analysis.copy(layers = analysis.layers.filter { it.source !is MouthLipLayer }), config, cache)
	val face = NinePoseFaceRig.from(measured.calibration ?: measured, config.rigTuning)
	return chainParameters(hairOnlyChains(measured, face, config))
}

internal fun RigBuilder.withoutLegacyHairSway(puppet: PuppetModel, config: PipelineConfig) : PuppetModel {
	var model = puppet
	val chains = config.recipe.base("hair") === io.github.psd2live.document.settings.RigModules.HAIR_CHAINS && !config.meshOnly
	if (config.hairSimulationFront || chains && model.deformers.any { it.id == frontHairPhysicsWarpId }) {
		model = model.withParameterDeleted(StandardParameters.HAIR_FRONT).withDeformerDeleted(frontHairPhysicsWarpId)
	}
	if (config.hairSimulationBack || chains && model.deformers.any { it.id == backHairPhysicsWarpId }) {
		model = model.withParameterDeleted(StandardParameters.HAIR_BACK).withDeformerDeleted(backHairPhysicsWarpId)
	}
	return model
}

internal fun RigBuilder.buildChannels(
	layer: ClassifiedLayer,
	override: LayerClassificationOverride?,
	switchParamKeys: Map<String, FloatArray>,
	tuning: RigTuning,
	/** Whether a closed mouth layer draws the mouth at rest; see [RigContext.hasClosedMouth]. */
	closedMouth: Boolean,
	/** Whether the layer swaps with the drawn closed-eye line at the fitted eye's swap key; see [eyeSwap]. */
	eyeSwap: Boolean = false,
	/** Whether the layer belongs to the fitted mouth, whose closed and open parts hand over at its swap key; see [mouthSwap]. */
	mouthSwap: Boolean = false,
	eyeOpenMax: Float = 1f,
	layeredMouth: Boolean = false,
	closedLineSwap: Boolean = false,
) : ChannelGrids {
	val type = override?.type ?: layer.semantic.type
	val baseOpacity = layer.source.opacity.coerceIn(0f, 1f)
	// Teeth, tongue and an open mouth fade in over the first teethFade percent of the opening.
	val fadeIn = (tuning.teethFade / 100f).coerceAtLeast(0.01f)
	val swapKeys = floatArrayOf(0f, io.github.psd2live.algorithms.binding.MouthRig.SWAP, 1f)
	fun mouthSwapGrid(visibleWhenClosed: Boolean) =
		scalarGrid(StandardParameters.MOUTH_OPEN, swapKeys) { open -> if ((open == 0f) == visibleWhenClosed) baseOpacity else 0f }
	fun mouthFadeGrid() =
		scalarGrid(StandardParameters.MOUTH_OPEN, floatArrayOf(0f, fadeIn, 1f)) { open -> (open / fadeIn).coerceIn(0f, 1f) * baseOpacity }
	val opacityGrid = when (type) {
        LayerType.TOGGLE, LayerType.SWITCH -> io.github.psd2live.algorithms.binding.ExpressionChannels.opacity(
            io.github.psd2live.algorithms.binding.ExpressionChannels.Layer(
                (override?.parameter ?: layer.semantic.parameter).trim(),
                if (type == LayerType.SWITCH) override?.switchId ?: layer.semantic.switchId else null), switchParamKeys)?.let(RigIrMapper::channelGridFromIr)
		LayerType.PRESET -> {
			when (layer.semantic.tag) {
				SemanticTag.EYE_CLOSE -> io.github.psd2live.core.fit.EyeModules.drawingOpacity(layer.semantic.side, true, eyeSwap, eyeOpenMax).let(RigIrMapper::channelGridFromIr)
				SemanticTag.EYELASH -> if (!eyeSwap) null else
					io.github.psd2live.core.fit.EyeModules.drawingOpacity(layer.semantic.side, false, true, eyeOpenMax).let(RigIrMapper::channelGridFromIr)
				SemanticTag.MOUTH_CLOSE -> if (baseOpacity <= 0f) null
					else if (mouthSwap) mouthSwapGrid(visibleWhenClosed = true)
					else scalarGrid(StandardParameters.MOUTH_OPEN, floatArrayOf(0f, 1f)) { (1f - it) * baseOpacity }
				// A fitted mouth beside a drawn closed one shuts into it: the open drawing hands over as the lips part.
				SemanticTag.MOUTH -> if (baseOpacity <= 0f) null
					else if (closedLineSwap) mouthSwapGrid(visibleWhenClosed = true)
					else if (!mouthSwap) null
					else mouthSwapGrid(visibleWhenClosed = false)
				SemanticTag.TONGUE, SemanticTag.TOOTH_T, SemanticTag.TOOTH_B ->
					if (baseOpacity <= 0f || (layeredMouth && !mouthSwap)) null else mouthFadeGrid()
				// Beside a closed mouth the open one only flattens at rest, and it and its lip ribbons (which copy
				// its channels) showed as a second, differently coloured line under the closed mouth. Alone it
				// is the only mouth there is and stays.
				SemanticTag.MOUTH_OPEN -> if (baseOpacity <= 0f) null
					else if (mouthSwap) mouthSwapGrid(visibleWhenClosed = false)
					else if (!closedMouth) null
					else mouthFadeGrid()
				else -> null
			}
		}
	}
	return opacityGrid?.let { ChannelGrids(mapOf(FormChannel.OPACITY to it)) } ?: ChannelGrids.Empty
}

internal fun RigBuilder.scalarGrid(parameter: ParameterId, keys: FloatArray, value: (Float) -> Float) : KeyformGrid<ChannelValue> =
	oneDimGrid(parameter, keys) { key -> ChannelValue.Scalar(value(key)) }

/** The range shared by a fitted eye's geometry and drawing visibility tracks. */
internal fun RigBuilder.eyeOpenMax(context: RigContext, config: PipelineConfig) : Float =
	if (context.fittedEyes(config)?.let { it.options.wide && it.rigs.isNotEmpty() } == true) 2f else 1f

/** A widening fitted eye opens up to 2; other projects retain the standard ranges. */
internal fun RigBuilder.standardParametersImpl(context: RigContext, config: PipelineConfig) : List<Parameter> {
	val wide = eyeOpenMax(context, config) > 1f
	// A fitted mouth opening on past its drawing opens as far as it reaches.
	val reach = context.fittedMouth(config)?.rig?.openKeys?.last()?.takeIf { it > 1f }
	return StandardParameters.all.map {
		when {
			wide && (it.id == StandardParameters.EYE_L_OPEN || it.id == StandardParameters.EYE_R_OPEN) -> it.copy(max = 2f)
			reach != null && it.id == StandardParameters.MOUTH_OPEN -> it.copy(max = reach)
			else -> it
		}
	}
}

/** The parameters the rig modules [config] builds add ([io.github.psd2live.document.settings.RigModules.parameters]). */
internal fun RigBuilder.moduleParametersImpl(context: RigContext, config: PipelineConfig, chains: List<io.github.psd2live.core.fit.HairChain>) : List<Parameter> {
	val eyesFitted = context.fittedEyes(config)?.rigs?.isNotEmpty() == true
	return io.github.psd2live.document.settings.RigModules.parameters(config, RecipeSubject.of(context.analysis))
		.filter { eyesFitted || !it.id.startsWith("ParamEye") }
		.map { Parameter(ParameterId(it.id), tr(it.nameKey), it.min, it.max, it.default) } +
		chainParameters(chains)
}

internal fun RigBuilder.chainParameters(chains: List<io.github.psd2live.core.fit.HairChain>) : List<Parameter> =
	chains.flatMap { chain ->
		val prefix = chain.kind.prefix + chain.kind.word + chain.index
		chain.parameters.map { p ->
			val label = io.github.psd2live.algorithms.binding.ChainLabels.formatParameter(
				chain.kind.word, chain.index, p.raw.removePrefix(prefix),
			) { key -> if (key == "segment") tr("model.chain.segment", "{segment}") else tr("model.chain.$key") }
			Parameter(p, tr("model.parameter.hairChain", label), -1f, 1f, 0f)
		}
	}

internal fun RigBuilder.ninePoseAxes() : List<KeyformAxis> = listOf(
	axis(StandardParameters.ANGLE_X, *NinePoseFaceRig.angleXKeys),
	axis(StandardParameters.ANGLE_Y, *NinePoseFaceRig.angleYKeys),
)

internal fun RigBuilder.featureWarpId(region: FaceRegion) : DeformerId {
	val feature = when (region.feature) {
		FaceFeature.EYE -> "EyeShape"
		FaceFeature.IRIS -> "IrisPreserve"
		FaceFeature.BROW -> "BrowShape"
		FaceFeature.NOSE -> "NoseShape"
		FaceFeature.MOUTH -> "MouthShape"
		FaceFeature.EAR -> "EarOcclusion"
	}
	return DeformerId("Deform$feature${sideToken(region.side)}")
}

internal fun RigBuilder.gazeWarpId(region: FaceRegion) : DeformerId = DeformerId("DeformEyeGaze${sideToken(region.side)}")

internal fun RigBuilder.featureDisplayName(region: FaceRegion) : String {
	val feature = when (region.feature) {
		FaceFeature.EYE -> tr("model.feature.eye")
		FaceFeature.IRIS -> tr("model.feature.iris")
		FaceFeature.BROW -> tr("model.feature.brow")
		FaceFeature.NOSE -> tr("model.feature.nose")
		FaceFeature.MOUTH -> tr("model.feature.mouth")
		FaceFeature.EAR -> tr("model.feature.ear")
	}
	return if (region.side == Side.NONE) feature else tr("model.feature.name", sideDisplay(region.side), feature)
}

internal fun RigBuilder.sideToken(side: Side) : String = when (side) {
	Side.LEFT -> "L"
	Side.RIGHT -> "R"
	Side.NONE -> "Both"
}

internal fun RigBuilder.sideDisplay(side: Side) : String = tr("side.${side.name.lowercase()}")

internal fun RigBuilder.uniqueDrawableId(layer: ClassifiedLayer, counts: MutableMap<String, Int>) : DrawableId {
	val side = when (layer.semantic.side) { Side.LEFT -> "L"; Side.RIGHT -> "R"; Side.NONE -> "" }
	val rawBase = if (layer.semantic.tag == SemanticTag.UNKNOWN) "Layer" else layer.semantic.tag.name.lowercase().replace('_', ' ')
	val base = rawBase.split(' ').joinToString("") { word -> word.replaceFirstChar(Char::uppercaseChar) }
	val key = "ArtMesh$base$side"
	val ordinal = counts.merge(key, 1, Int::plus) ?: 1
	return DrawableId(if (ordinal == 1) key else "$key$ordinal")
}

/**
 * The drawable blend of a source layer. Screen keeps its own (Cubism 5.3) mode; a target runtime older than 5.3
 * degrades it to Add on export and reports it (`Moc3VersionDowngrade`), so it is never silently drawn as Normal.
 */
internal fun RigBuilder.blendMode(blend: LayerBlend) : BlendMode = when (blend) {
	LayerBlend.Add, LayerBlend.AddGlow, LayerBlend.LinearLight -> BlendMode.AdditivePremultiplied
	LayerBlend.Multiply, LayerBlend.LinearBurn, LayerBlend.ColorBurn -> BlendMode.MultiplyPremultiplied
	LayerBlend.Screen -> BlendMode.Screen
	else -> BlendMode.Normal
}

internal fun RigBuilder.scaffoldSlotImpl(layer: ClassifiedLayer, anchors: RigAnchors) : ScaffoldParts.Slot = when (inferredGroup(layer, anchors)) {
	LayerGroup.HEAD -> when {
		layer.semantic.tag == SemanticTag.BACK_HAIR -> ScaffoldParts.Slot.BACK_HAIR
		layer.semantic.tag in faceTags -> ScaffoldParts.Slot.FACE
		layer.semantic.tag == SemanticTag.FRONT_HAIR -> ScaffoldParts.Slot.FRONT_HAIR
		else -> ScaffoldParts.Slot.ACCESSORIES
	}
	LayerGroup.EXTRA -> ScaffoldParts.Slot.EXTRA
	LayerGroup.UNKNOWN -> ScaffoldParts.Slot.UNKNOWN
	else -> ScaffoldParts.Slot.BODY
}

internal fun RigBuilder.inferredGroupImpl(layer: ClassifiedLayer, anchors: RigAnchors) : LayerGroup =
	if (layer.semantic.tag.group != LayerGroup.UNKNOWN) layer.semantic.tag.group
	else if (layer.bounds.centerY <= anchors.face.bottom) LayerGroup.HEAD else LayerGroup.BODY

internal fun RigBuilder.layerVisibility(config: PipelineConfig, layerId: String, fallback: Boolean) : Boolean {
	config.layerVisibility[layerId]?.let { return it }
	val parentId = when {
		layerId.endsWith(":l") || layerId.endsWith(":r") -> layerId.dropLast(2)
		else -> null
	}
	return parentId?.let(config.layerVisibility::get) ?: fallback
}

internal fun RigBuilder.mapBounds(child: Bounds, parent: Bounds) : Bounds = Bounds(
	normalizeX(child.left, parent), normalizeY(child.top, parent),
	normalizeX(child.right, parent), normalizeY(child.bottom, parent),
)

internal fun RigBuilder.normalizeX(x: Float, frame: Bounds) : Float = (x - frame.left) / frame.width.coerceAtLeast(1e-4f)

internal fun RigBuilder.normalizeY(y: Float, frame: Bounds) : Float = (y - frame.top) / frame.height.coerceAtLeast(1e-4f)

internal fun RigBuilder.axis(parameter: ParameterId, vararg keys: Float) = KeyformAxis(parameter, keys)

internal fun <T> RigBuilder.oneDimGrid(parameter: ParameterId, keys: FloatArray, form: (Float) -> T) : KeyformGrid<T> =
	KeyformGrid(listOf(KeyformAxis(parameter, keys)), keys.indices.map { index -> KeyformCell(intArrayOf(index), form(keys[index])) })

internal fun <T> RigBuilder.grid(axes: List<KeyformAxis>, form: (FloatArray) -> T) : KeyformGrid<T> {
	val cells = mutableListOf<KeyformCell<T>>()
	fun visit(axisIndex: Int, coordinate: IntArray, values: FloatArray) {
		if (axisIndex == axes.size) {
			cells += KeyformCell(coordinate.copyOf(), form(values.copyOf()))
			return
		}
		for (keyIndex in axes[axisIndex].keys.indices) {
			coordinate[axisIndex] = keyIndex
			values[axisIndex] = axes[axisIndex].keys[keyIndex]
			visit(axisIndex + 1, coordinate, values)
		}
	}
	visit(0, IntArray(axes.size), FloatArray(axes.size))
	return KeyformGrid(axes, cells)
}

internal fun RigBuilder.warpGrid(
	axes: List<KeyformAxis>,
	columns: Int,
	rows: Int,
	point: (u: Float, v: Float, values: FloatArray) -> Pair<Float, Float>,
) : KeyformGrid<WarpLatticeForm> = grid(axes) { values ->
	val controlPoints = FloatArray((columns + 1) * (rows + 1) * 2)
	var index = 0
	for (row in 0..rows) for (column in 0..columns) {
		val result = point(column.toFloat() / columns, row.toFloat() / rows, values)
		controlPoints[index++] = result.first
		controlPoints[index++] = result.second
	}
	WarpLatticeForm(controlPoints)
}

/** A lattice of [columns] by [rows] cells with each point placed by [point] from its (u, v). */
internal fun RigBuilder.lattice(columns: Int, rows: Int, point: (u: Float, v: Float) -> DoubleArray) : WarpLatticeForm {
	val controlPoints = FloatArray((columns + 1) * (rows + 1) * 2)
	var index = 0
	for (row in 0..rows) for (column in 0..columns) {
		val p = point(column.toFloat() / columns, row.toFloat() / rows)
		controlPoints[index++] = p[0].toFloat()
		controlPoints[index++] = p[1].toFloat()
	}
	return WarpLatticeForm(controlPoints)
}

/** Lattice sizes of the body warps: the body turns across its width, the lean only pitches about the waist. */
internal const val BODY_COLUMNS = 12
internal const val BODY_ROWS = 14
internal const val LEAN_COLUMNS = 8
internal const val LEAN_ROWS = 12

/** Columns of the legs warp, a few per leg. */
internal const val LEG_COLUMNS = 8

internal fun RigBuilder.defaultChainAttachmentImpl(layer: ClassifiedLayer, context: RigContext, skeletonEnabled: Boolean) : Pair<String, Bounds> {
	val (parentId, parentFrame) = defaultParentAndFrame(
		layer,
		context.faceRig,
		context.analysis.anchors,
		context.character,
		context.head,
		context.face,
		context.frontHair,
		context.backHair,
		skeletonEnabled,
		context.stance.legsFrame,
		context.bodyFrame,
	)
	return parentId.raw to parentFrame
}

internal fun RigBuilder.wouldCreateCycleImpl(sourceId: String, targetId: String, deformerById: Map<String, Deformer>, parentOverrides: Map<String, String?>) : Boolean {
	if (sourceId == targetId) return true
	var current: String? = targetId
	val visited = mutableSetOf(sourceId)
	while (current != null) {
		if (!visited.add(current)) return true
		val override = if (parentOverrides.containsKey(current)) {
			parentOverrides[current]?.takeIf { it.isNotBlank() && !it.equals("root", true) }
		} else {
			deformerById[current]?.parent?.raw
		}
		current = override
	}
	return false
}
