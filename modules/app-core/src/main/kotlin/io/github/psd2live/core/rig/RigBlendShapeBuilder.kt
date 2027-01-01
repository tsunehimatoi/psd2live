/**
 * Builds additive blend shapes and mood/opacity channel grids for rig modules
 * (eyes, brows, mouth, head turn, neck, and bust).
 */
package io.github.psd2live.core

import io.github.psd2live.core.recipe.of
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.*
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.cos
import kotlin.math.sin

/**
 * [shapes] whose forms carry [drawable]'s own draw order, opacity and colors: a blend shape adds the difference
 * between its form and the drawable's default state, so a form left at Cubism's defaults would also move the mesh in
 * the draw order (an eye white rising over its iris) or change its opacity. Rig modules' shapes move only the mesh.
 */
internal fun RigBuilder.neutralized(shapes: List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>>, drawable: Drawable) : List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> {
	// A form whose opacity is not a number keeps the drawable's opacity at rest, its channel's included; a mouth
	// shape that opens the mouth names the share of the drawable's opacity it shows at.
	val restPose = { id: ParameterId -> if (id == StandardParameters.EYE_L_OPEN || id == StandardParameters.EYE_R_OPEN) 1f else 0f }
	val rest by lazy {
		drawable.channelGrids.scalarAt(FormChannel.OPACITY, drawable.opacity, restPose)
	}
	// The draw order and colors at rest too: a shape that leaves them adds nothing to them.
	val restOrder by lazy { drawable.channelGrids.scalarAt(FormChannel.DRAW_ORDER, drawable.drawOrder, restPose) }
	val restMultiply by lazy { drawable.channelGrids.colorAt(FormChannel.MULTIPLY_COLOR, drawable.multiplyColor, restPose) }
	val restScreen by lazy { drawable.channelGrids.colorAt(FormChannel.SCREEN_COLOR, drawable.screenColor, restPose) }
	// The head's turn shapes move the mesh from wherever its own keys hold it at rest (a mouth shut, say): a blend shape
	// adds the difference from the rest pose, so they carry the rest pose's deltas.
	val restDeltas by lazy {
		io.github.psd2live.rig.model.meshGridDefaultDeltas(drawable) { id ->
			if (id == StandardParameters.EYE_L_OPEN || id == StandardParameters.EYE_R_OPEN) 1f else 0f
		}
	}
	val mouthControlledOpacity = drawable.channelGrids[FormChannel.OPACITY]?.axes
		?.all { it.parameterId == StandardParameters.MOUTH_OPEN } != false
	return shapes.map { binding ->
		val opening = mouthControlledOpacity && binding.parameterId.raw in io.github.psd2live.algorithms.binding.MouthRig.OPENING
		val relative = binding.parameterId == StandardParameters.ANGLE_X || binding.parameterId == StandardParameters.ANGLE_Y ||
			binding.parameterId == StandardParameters.ANGLE_Z
		binding.copy(forms = binding.forms.map { form ->
			form?.let {
				val opacity = when {
					it.opacity.isNaN() -> rest
					opening -> it.opacity * drawable.opacity
					else -> rest
				}
				val base = if (relative) restDeltas?.takeIf { r -> r.size == it.positionDeltas.size } else null
				val deltas = if (base == null) it.positionDeltas else FloatArray(it.positionDeltas.size) { i -> it.positionDeltas[i] + base[i] }
				io.github.psd2live.rig.model.MeshForm(deltas, restOrder, opacity, restMultiply, restScreen)
			}
		})
	}
}

/** The additive shapes the rig modules give [layer]'s mesh: the eyes' and brows' ([eyeBlendShapes]) and the mouth's. */
internal fun RigBuilder.moduleBlendShapes(layer: ClassifiedLayer, data: MeshData, frame: Bounds, context: RigContext, config: PipelineConfig,
                              parent: DeformerId?, meshCache: PreviewMeshCache? = null) :
	List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> =
	eyeBlendShapes(layer, data, frame, context.fittedEyes(config), context.fittedBrows(config),
        sidedCoupling = (config.recipe.modules["brow.lid-coupling"]?.version ?: 1) >= 5) + mouthBlendShapes(layer, data, frame, context.fittedMouth(config)) +
		(if (context.faceTurn(config) != null && styled(layer)) styleTurnShapes(layer, data.rigPositions, frame, context, config, meshCache)
		else headTurnShapes(layer, turnPositions(layer, data.rigPositions, context.fittedMouth(config)), frame, context.headTurn(config).takeUnless { turnsWithMouth(parent) ||
			parent != null && (parent == faceContourId || parent in context.underFace) && context.faceTurn(config) != null })) +
		bustShapes(layer, data.rigPositions, frame, context, config) +
		neckShapes(layer, data.rigPositions, frame, context, config)

/**
 * The neck sharing the head's tilt (`face.neck`): Angle Z turns the head about its pivot, and each point of the neck
 * goes the same way by how near the head it is - all of it at the neck's top, none at its base. A shadow on the
 * neck goes wholly with the head.
 */
internal fun RigBuilder.neckShapes(layer: ClassifiedLayer, positions: FloatArray, frame: Bounds, context: RigContext, config: PipelineConfig) :
	List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> {
	if (layer.semantic.tag != SemanticTag.NECK) return emptyList()
	val m = io.github.psd2live.document.settings.RigModules
	if (!m.builds(m.FACE_NECK, config, RecipeSubject.of(context.analysis))) return emptyList()
	val (px, py) = context.faceRig.coordinateSpace.toCanvas(context.faceRig.centerX, context.faceRig.mouthLineY)
	val neck = context.analysis.layers.filter { it.semantic.tag == SemanticTag.NECK && it.semantic.role == null && it.opaquePixels > 0 }
		.map { it.bounds }.reduceOrNull(Bounds::union) ?: layer.bounds
	val shadow = layer.semantic.role == PartRole.SHADOW
	fun form(degrees: Float) = io.github.psd2live.rig.model.MeshForm(FloatArray(positions.size).also { out ->
		// A positive angle turns the head counter-clockwise on the canvas.
		val a = Math.toRadians(degrees.toDouble()).toFloat()
		for (i in 0 until positions.size / 2) {
			val x = positions[i * 2]; val y = positions[i * 2 + 1]
			val w = if (shadow) 1f else ((neck.bottom - y) / neck.height.coerceAtLeast(1f)).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
			val dx = x - px; val dy = y - py
			val rx = dx * kotlin.math.cos(a) + dy * kotlin.math.sin(a); val ry = -dx * kotlin.math.sin(a) + dy * kotlin.math.cos(a)
			out[i * 2] = (rx - dx) * w / frame.width.coerceAtLeast(1e-4f); out[i * 2 + 1] = (ry - dy) * w / frame.height.coerceAtLeast(1e-4f)
		}
	}, opacity = Float.NaN)
	return listOf(io.github.psd2live.rig.model.BlendShapeBinding(StandardParameters.ANGLE_Z, floatArrayOf(-30f, 0f, 30f), 1, listOf(form(-30f), null, form(30f))))
}

/**
 * Side locks passing behind the face at the turn's end (`face.depth-turn`): a lock beside the face on the side the
 * head turns away from drops behind the face as the turn passes 40 degrees, as it would go round the cheek.
 */
internal fun RigBuilder.sideLocksBehind(drawables: List<Drawable>, classified: Map<DrawableId, ClassifiedLayer>, context: RigContext,
                            config: PipelineConfig) : List<Drawable> {
	if (context.headTurn(config) == null) return drawables
	val face = drawables.filter { classified[it.id]?.semantic?.tag == SemanticTag.FACE }.minOfOrNull { it.drawOrder } ?: return drawables
	return drawables.map { drawable ->
		val layer = classified[drawable.id] ?: return@map drawable
		if (layer.semantic.role != PartRole.SIDE || layer.semantic.tag != SemanticTag.FRONT_HAIR) return@map drawable
        RigIrMapper.meshFromIr(io.github.psd2live.algorithms.binding.DepthTurnMotion.sideLock(RigIrMapper.meshToIr(drawable), face,
            layer.centroidX >= context.faceRig.coordinateSpace.toCanvas(context.faceRig.centerX, context.faceRig.centerY).first))
	}
}

/** The chest's bounce on the clothes over it (`body.bust`): tops that are not sleeves or skirts, and what hangs on them. */
internal fun RigBuilder.bustShapes(layer: ClassifiedLayer, positions: FloatArray, frame: Bounds, context: RigContext, config: PipelineConfig) :
	List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> {
	if (layer.semantic.tag != SemanticTag.TOPWEAR && layer.semantic.tag != SemanticTag.NECKWEAR) return emptyList()
	if (layer.semantic.role == PartRole.SLEEVE || layer.semantic.role == PartRole.SKIRT || layer.semantic.role == PartRole.RIBBON ||
		layer.semantic.role == PartRole.PENDANT) return emptyList()
	val m = io.github.psd2live.document.settings.RigModules
	if (!m.builds(m.BODY_BUST, config, RecipeSubject.of(context.analysis))) return emptyList()
	val torso = context.stance.torso
	return io.github.psd2live.core.fit.BustRig(torso.centerX, torso.shoulderY, torso.waistY, torso.halfWidth, config.recipe.value(m.BODY_BUST.id, "bounce") / 100f)
		.shapes(positions, frame, "ParamBustY", "ParamBustX", rigid = layer.semantic.role == PartRole.RIGID).map(RigIrMapper::meshBindingFromIr)
}

/**
 * Where the head turns [layer]'s points from: where they rest. A fitted mouth rests shut, its lips drawn apart and
 * met; turned from where they were drawn, the shut lips would part again as the head turned.
 */
internal fun RigBuilder.turnPositions(layer: ClassifiedLayer, positions: FloatArray, mouth: io.github.psd2live.core.fit.FittedMouth?) : FloatArray {
	val rig = mouth?.rig ?: return positions
	if (layer.semantic.tag == SemanticTag.FACE && layer.semantic.role == null && mouth.lipped && !rig.fit.hasLines)
		return rig.atRestFace(positions, mouth.chin)
	if (!mouth.covers(layer) || layer.semantic.tag == SemanticTag.MOUTH_CLOSE) return positions
	return rig.atRest(positions, mouth.follow(layer), mouth.chin)
}

/** Whether the turn's style draws [layer] outside the face's warp: the hair, and headwear and earwear worn whole. */
internal fun RigBuilder.styled(layer: ClassifiedLayer) : Boolean = when (layer.semantic.tag) {
	SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR, SemanticTag.EARWEAR -> true
	SemanticTag.HEADWEAR -> layer.semantic.role != PartRole.RIBBON && layer.semantic.role != PartRole.PENDANT && layer.semantic.role != PartRole.ANIMAL
	else -> false
}

/**
 * A [styled] mesh's turn by the turn's style ([RigContext.faceTurn]) over Angle X and Angle Y, less the head
 * container's own move: the hair by its role fields ([io.github.psd2live.core.fit.HairTurn]), headwear and earwear
 * whole ([io.github.psd2live.core.fit.FeatureTurn.whole]). The turn and the look add; a corner's own change is the face's alone.
 */
internal fun RigBuilder.styleTurnShapes(layer: ClassifiedLayer, positions: FloatArray, frame: Bounds, context: RigContext, config: PipelineConfig,
                            meshCache: PreviewMeshCache?) :
    List<BlendShapeBinding<MeshForm>> {
    val turn = context.faceTurn(config) ?: return emptyList()
    val hairDepth = if (layer.semantic.tag == SemanticTag.FRONT_HAIR && layer.semantic.role == PartRole.SHADOW) {
        context.hairCarrier(layer)?.let { carrier ->
            val carrierFrame = context.parentAndFrame(carrier, config).second
            val aligned = context.headSpaceFor(carrier, config)
            val mesh = buildGridMesh(carrier, carrierFrame, aligned, config, meshCache, MeshResolution.unitScale(config, context.analysis.source))
            io.github.psd2live.core.fit.HairTurn.depthProfile(mesh.rigPositions)
        }
    } else null
    val styleTag = io.github.psd2live.algorithms.binding.DepthTurnMotion.styleTag(layer.semantic.tag.name, layer.semantic.role?.name)
    return io.github.psd2live.algorithms.binding.DepthTurnMotion.styledShapes(styleTag, positions, frame, context.head,
        turnContainer(context.faceRig.centerX, context.faceRig.mouthLineY, config.headTurnStrength, config.rigTuning), turn, hairDepth = hairDepth).map(RigIrMapper::meshBindingFromIr)
}

/** [layer]'s shapes turning the head in depth, on the shell of the head it lies on ([headShell]). */
internal fun RigBuilder.headTurnShapes(layer: ClassifiedLayer, positions: FloatArray, frame: Bounds, turn: io.github.psd2live.core.fit.HeadTurn?) :
	List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> {
	val shell = headShell(layer) ?: return emptyList()
	return turn?.shapes(positions, frame, shell, StandardParameters.ANGLE_X.raw, StandardParameters.ANGLE_Y.raw).orEmpty().map(RigIrMapper::meshBindingFromIr)
}

/** The shell of the head [layer] lies on as the head turns, or null for a layer the head does not carry. */
internal fun RigBuilder.headShell(layer: ClassifiedLayer) =
    io.github.psd2live.algorithms.binding.DepthTurnMotion.shell(layer.semantic.tag.name, layer.semantic.role?.name)

/**
 * The mouth modules' shapes on [layer]: the vowels and face capture on the mouth's own layers, the inside's depth on
 * its teeth, tongue and dark, and the jaw on the face, the skin below the mouth and the nose.
 */
internal fun RigBuilder.mouthBlendShapes(layer: ClassifiedLayer, data: MeshData, frame: Bounds, mouth: io.github.psd2live.core.fit.FittedMouth?) :
	List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> {
	val rig = mouth?.rig ?: return emptyList()
	val tag = layer.semantic.tag
	if (mouth.covers(layer)) {
		val closedLayer = tag == SemanticTag.MOUTH_CLOSE
		val depth = when (mouth.follow(layer)) {
			io.github.psd2live.algorithms.binding.MouthRig.Follow.UPPER_TEETH -> 0.06f
			io.github.psd2live.algorithms.binding.MouthRig.Follow.LOWER_TEETH -> 0.1f
			io.github.psd2live.algorithms.binding.MouthRig.Follow.TONGUE -> 0.16f
			io.github.psd2live.algorithms.binding.MouthRig.Follow.DEEP -> 0.2f
			// A layered mouth's opening clips the rest and keeps to its lines: turned it would show past them.
			io.github.psd2live.algorithms.binding.MouthRig.Follow.INSIDE, io.github.psd2live.algorithms.binding.MouthRig.Follow.OPENING -> 0f
			// A separate inside behind the drawn mouth.
			else -> if (tag == SemanticTag.MOUTH_OPEN && mouth.result.layers.any { it.semantic.tag == SemanticTag.MOUTH }) 0.12f else 0f
		}
		return rig.shapes(data.rigPositions, frame, closedLayer, { opens -> if (!opens) Float.NaN else if (closedLayer) 0f else 1f }, tag == SemanticTag.TONGUE,
			mouth.follow(layer), chin = mouth.chin).map(RigIrMapper::meshBindingFromIr) +
			(if (depth > 0f) rig.depthShapes(data.rigPositions, frame, depth, StandardParameters.ANGLE_X.raw, StandardParameters.ANGLE_Y.raw).map(RigIrMapper::meshBindingFromIr) else emptyList())
	}
	if (layer.semantic.role != null && layer.semantic.role != PartRole.SHADOW) return emptyList()
	val below = tag == SemanticTag.FACE_DETAIL && rig.fit.toMouth(layer.centroidX, layer.centroidY).second > 0f
	if (tag != SemanticTag.FACE && tag != SemanticTag.NOSE && !below) return emptyList()
	return rig.faceShapes(data.rigPositions, frame, mouth.chin, tag == SemanticTag.NOSE, StandardParameters.MOUTH_OPEN.raw,
		if (rig.options.spring) io.github.psd2live.algorithms.binding.MouthRig.SPRING else null,
		lippedSkin = tag == SemanticTag.FACE && layer.semantic.role == null && mouth.lipped && !rig.fit.hasLines).map(RigIrMapper::meshBindingFromIr)
}

/** The bounds of a mesh's canvas points (x, y pairs). */
internal fun RigBuilder.rigBounds(points: FloatArray) : Bounds {
	var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
	for (i in points.indices step 2) { x0 = minOf(x0, points[i]); x1 = maxOf(x1, points[i]); y0 = minOf(y0, points[i + 1]); y1 = maxOf(y1, points[i + 1]) }
	return Bounds(x0, y0, x1, y1)
}

/** The additive shapes the eye modules give [layer]'s mesh: the lids' gaze, emotions and aftershock, a highlight's drift. */
internal fun RigBuilder.eyeBlendShapes(layer: ClassifiedLayer, data: MeshData, frame: Bounds, eyes: io.github.psd2live.core.fit.FittedEyes?,
                           brows: Map<Side, io.github.psd2live.core.fit.BrowRig>, sidedCoupling: Boolean) :
	List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> {
	val tag = layer.semantic.tag
    // Legacy consumers of an explicit coupling v5 must project the same side coverage.
    fun options(eyes: io.github.psd2live.core.fit.FittedEyes, side: Side) =
        if (sidedCoupling && side !in brows && eyes.options.browCoupling) eyes.options.copy(browCoupling = false) else eyes.options
	if (tag == SemanticTag.EYEBROW && layer.semantic.role == null) {
		val brow = brows[layer.semantic.side] ?: return emptyList()
		val left = layer.semantic.side == Side.LEFT
		return brow.shapes(data.rigPositions, frame, if (left) "ParamBrowLX" else "ParamBrowRX",
			if (left) "ParamBrowLForm" else "ParamBrowRForm", (if (left) StandardParameters.EYE_L_OPEN else StandardParameters.EYE_R_OPEN).raw,
			eyes?.options?.wide == true && eyes.rigs.isNotEmpty(),
			if (eyes?.options?.smile == true && eyes.rigs[layer.semantic.side] != null) io.github.psd2live.core.fit.EyeModules.smile(layer.semantic.side) else null,
			if (left) "ParamBrowLSpring" else "ParamBrowRSpring").map(RigIrMapper::meshBindingFromIr)
	}
	if (layer.semantic.side == Side.NONE && eyes != null && (tag == SemanticTag.EYEWHITE || tag == SemanticTag.EYELASH)) {
		val owner = List(data.rigPositions.size / 2) { i -> eyes.sideAt(layer.source.id.raw, data.rigPositions[i * 2], data.rigPositions[i * 2 + 1]) }
		return eyes.rigs.flatMap { (side, eye) -> io.github.psd2live.core.fit.EyeModules.lidShapes(
			io.github.psd2live.core.fit.EyeModules.meshOf(tag.name, layer.semantic.role?.name)!!, side, data.rigPositions, frame, eye, options(eyes, side), layer.source.id.raw)
			.map(RigIrMapper::meshBindingFromIr).map { shape -> shape.copy(forms = shape.forms.map { form -> form?.let { io.github.psd2live.rig.model.MeshForm(it.positionDeltas.mapIndexed { i, delta ->
				if (owner[i / 2] == side) delta else 0f }.toFloatArray()) } }) }
		}
	}
	val eye = eyes?.rigs?.get(layer.semantic.side) ?: return emptyList()
	return when {
		tag == SemanticTag.EYEWHITE || tag == SemanticTag.EYELASH -> io.github.psd2live.core.fit.EyeModules.lidShapes(
			io.github.psd2live.core.fit.EyeModules.meshOf(tag.name, layer.semantic.role?.name)!!, layer.semantic.side, data.rigPositions, frame, eye, options(eyes, layer.semantic.side), layer.source.id.raw).map(RigIrMapper::meshBindingFromIr)
		tag == SemanticTag.IRIDES && layer.semantic.role == PartRole.HIGHLIGHT ->
			io.github.psd2live.core.fit.EyeModules.highlightShapes(data.rigPositions, frame, eye.fit.iris ?: layer.bounds, eyes.options).map(RigIrMapper::meshBindingFromIr)
		tag == SemanticTag.IRIDES -> io.github.psd2live.core.fit.EyeModules.pupilShapes(layer.semantic.side, data.rigPositions, frame,
			eye.fit.iris ?: layer.bounds, options(eyes, layer.semantic.side)).map(RigIrMapper::meshBindingFromIr)
		else -> emptyList()
	}
}

/**
 * [grids] with the mouth's inside shading with the opening (`mouth.interior-depth`): the tongue and
 * a separate dark of the mouth darker while the mouth is barely open, brightening to as drawn at full opening.
 */
internal fun RigBuilder.withMouthShading(grids: ChannelGrids, context: RigContext, config: PipelineConfig, layer: ClassifiedLayer) : ChannelGrids {
	val mouth = context.fittedMouth(config) ?: return grids
	val rig = mouth.rig ?: return grids
	if (!rig.options.depth || !mouth.covers(layer) || FormChannel.MULTIPLY_COLOR in grids.gridsByChannel) return grids
	val follow = mouth.follow(layer)
	// The teeth stay white; the tongue and the dark of the mouth shade.
	val inside = follow == io.github.psd2live.algorithms.binding.MouthRig.Follow.TONGUE ||
		follow == io.github.psd2live.algorithms.binding.MouthRig.Follow.DEEP || follow == io.github.psd2live.algorithms.binding.MouthRig.Follow.INSIDE ||
		follow == io.github.psd2live.algorithms.binding.MouthRig.Follow.OPENING ||
		layer.semantic.tag == SemanticTag.MOUTH_OPEN && layer.semantic.role == null && mouth.result.layers.any { it.semantic.tag == SemanticTag.MOUTH }
	if (!inside) return grids
	return ChannelGrids(grids.gridsByChannel + (FormChannel.MULTIPLY_COLOR to grid(listOf(axis(StandardParameters.MOUTH_OPEN, 0f, 0.25f, 1f))) { v ->
		val k = when { v[0] <= 0f -> 0.72f; v[0] < 1f -> 0.82f; else -> 1f }
		ChannelValue.Color(io.github.psd2live.rig.model.ColorRgb(k, k * 0.97f, k * 0.97f))
	}))
}

/**
 * [grids] with the face's moods (`expression.cheek`, `expression.gloom`) where [layer] has no channel of its own for
 * them: the skin warms with the cheek - blush layers most, ears a little - and darkens and cools with gloom, its
 * highlights going out.
 */
internal fun RigBuilder.withMoodChannels(grids: ChannelGrids, context: RigContext, config: PipelineConfig, layer: ClassifiedLayer) : ChannelGrids {
	val m = io.github.psd2live.document.settings.RigModules
	val subject = RecipeSubject.of(context.analysis)
	val cheek = m.builds(m.EXPRESSION_CHEEK, config, subject); val gloom = m.builds(m.EXPRESSION_GLOOM, config, subject)
	if (!cheek && !gloom) return grids
	val tag = layer.semantic.tag; val role = layer.semantic.role
	val skin = tag == SemanticTag.FACE || tag == SemanticTag.NOSE || tag == SemanticTag.EARS || tag == SemanticTag.FACE_DETAIL && role != PartRole.HIGHLIGHT
	val warmth = when {
		tag == SemanticTag.FACE_DETAIL && role == PartRole.BLUSH -> 0.3f
		tag == SemanticTag.FACE || tag == SemanticTag.NOSE -> 0.06f
		tag == SemanticTag.EARS -> 0.05f
		else -> 0f
	} * config.recipe.value(m.EXPRESSION_CHEEK.id, "strength") / 100f
	val dark = (if (skin) 1f else 0f) * config.recipe.value(m.EXPRESSION_GLOOM.id, "strength") / 100f
    return RigIrMapper.channelGridsFromIr(io.github.psd2live.algorithms.binding.MoodChannels.apply(RigIrMapper.channelGridsToIr(grids), warmth, dark,
        role == PartRole.HIGHLIGHT, cheek, gloom, layer.source.opacity.coerceIn(0f, 1f)))
}

/** [grids] with the opacity the eye modules give [layer] ([io.github.psd2live.core.fit.EyeModules.opacity]) where it has none of its own. */
internal fun RigBuilder.withEyeOpacity(grids: ChannelGrids, context: RigContext, config: PipelineConfig, layer: ClassifiedLayer) : ChannelGrids {
	if (grids.gridsByChannel.containsKey(FormChannel.OPACITY)) return grids
	val eyes = context.fittedEyes(config) ?: return grids
	val eye = eyes.rigs[layer.semantic.side] ?: return grids
	val opacity = io.github.psd2live.core.fit.EyeModules.opacity(layer.semantic.tag.name, layer.semantic.role?.name, layer.semantic.side, eye, eyes.options)?.let(RigIrMapper::channelGridFromIr) ?: return grids
	return ChannelGrids(grids.gridsByChannel + (FormChannel.OPACITY to opacity))
}
