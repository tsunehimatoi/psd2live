/** Deformer construction helpers for torso, head, face, feature, hair, and arm hang warps. */
package io.github.psd2live.core

import io.github.psd2live.core.RigBuilder.Identity

import io.github.psd2live.core.recipe.of
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.core.recipe.turnStyle
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.algorithms.binding.LegacyBodyMotion
import io.github.psd2live.algorithms.binding.TorsoFrame
import io.github.psd2live.core.RigSourceMeasurements.faceTags
import io.github.psd2live.algorithms.binding.ScaffoldArms
import io.github.psd2live.algorithms.binding.ScaffoldBody
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.algorithms.binding.ScaffoldPairs
import io.github.psd2live.core.fit.handles
import io.github.psd2live.core.fit.moved
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.buildRigDeformerWorlds
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import io.github.psd2live.document.settings.RigTuning

/**
 * The torso of [analysis]: the skeleton's upper body bone when there is one - it runs from the waist up
 * to the shoulders - else the shoulder and hip lines the layers give, across the topwear.
 */
internal fun RigBuilder.torsoFrameImpl(analysis: PipelineAnalysis, character: Bounds, skeleton: SkeletonSpec?) : TorsoFrame {
	val anchors = analysis.anchors
	val topwear = analysis.layers.filter { it.semantic.tag == SemanticTag.TOPWEAR && it.opaquePixels > 0 }
		.map { it.bounds }.reduceOrNull(Bounds::union)
	val torsoBone = skeleton?.takeIf { it.enabled }?.bones?.firstOrNull { it.role == BoneRole.UPPER_BODY && it.length >= 1f }
	val centerX = torsoBone?.headX ?: topwear?.centerX ?: anchors.chinX
	val shoulderY = (torsoBone?.let { minOf(it.headY, it.tailY) } ?: anchors.shoulderY).coerceIn(character.top, character.bottom)
	val minimum = character.height * 0.05f
	val waistY = (torsoBone?.let { maxOf(it.headY, it.tailY) } ?: anchors.hipY)
		.coerceIn(shoulderY + minimum, maxOf(character.bottom, shoulderY + minimum))
	val halfWidth = (topwear?.width?.times(0.4f) ?: (anchors.face.width * 0.45f)).coerceAtLeast(1f)
	return TorsoFrame(centerX, shoulderY, waistY, halfWidth)
}

internal fun RigBuilder.headContainerPointImpl(head: Bounds, originX: Float, originY: Float, u: Float, v: Float, angleX: Float, angleY: Float, strength: Float, tuning: RigTuning) : Pair<Float, Float> {
    return turnContainer(originX, originY, strength, tuning).point(head, u, v, angleX, angleY)
}

internal fun RigBuilder.turnContainer(x: Float, y: Float, strength: Float, tuning: RigTuning) =
    io.github.psd2live.algorithms.binding.DepthTurnMotion.Container(x, y, strength,
        tuning.headShellTurn, tuning.headShellCrown, tuning.headShellTilt)

/**
 * How hair below the chin answers the head's tilt: the head turns about ([pivotX], [pivotY]) by Angle Z degrees,
 * and a point below [chinY] turns back by [hold] of that, easing in from the chin over six times the chin's depth
 * below the pivot.
 */
data class HairRoll(val pivotX: Float, val pivotY: Float, val chinY: Float, val hold: Float) {
    fun turnBack(x: Float, y: Float, bottom: Float, angleZ: Float) =
        io.github.psd2live.algorithms.binding.HairFollowMotion.Roll(pivotX, pivotY, chinY, hold).turnBack(x, y, bottom, angleZ)
}

internal fun RigBuilder.hairFollowPointImpl(inHead: Bounds, u: Float, v: Float, angleX: Float, angleY: Float, yawParallax: Float, pitchParallax: Float, yawPerspective: Float) = io.github.psd2live.algorithms.binding.HairFollowMotion.point(
    inHead, u, v, angleX, angleY, yawParallax, pitchParallax, yawPerspective)

internal fun RigBuilder.hairPhysicsPointImpl(u: Float, v: Float, swing: Float, normalizedSway: Float, normalizedCurl: Float) : Pair<Float, Float> {
	val tipWeight = v * v * v
	val lateral = swing * normalizedSway * tipWeight
	// A left/right pendulum has the same shortening in either direction. Squaring also keeps the
	// neutral derivative continuous, unlike abs(swing).
	val lift = swing * swing * normalizedCurl * tipWeight
	return (u + lateral) to (v - lift)
}

internal fun RigBuilder.buildDeformers(
	analysis: PipelineAnalysis,
	stance: BodyStance,
	bodyFrame: Bounds,
	rigLayerById: Map<String, ClassifiedLayer>,
	faceRig: NinePoseFaceRig,
	character: Bounds,
	head: Bounds,
	faceFrame: Bounds,
	frontHair: Bounds?,
	backHair: Bounds?,
	headPartId: PartId,
	facePartId: PartId,
	frontHairPartId: PartId,
	backHairPartId: PartId,
	headAccessoryPartId: PartId,
	bodyPartId: PartId,
	extraPartId: PartId,
	config: PipelineConfig,
	neutralScaffold: Boolean,
) : DeformerBuildResult {
	val bodyWarps = if (!neutralScaffold) bodyWarps(stance, bodyFrame, bodyPartId)
        else ScaffoldBody.build(bodyFrame, scaffoldStanding(stance), { tr(it) }).map(RigIrMapper::deformerFromIr)

	val deformers = bodyWarps.toMutableList<Deformer>()
	val pairFrames = mutableMapOf<String, Bounds>()
	val pairedParentByLayerId = mutableMapOf<String, Pair<DeformerId, Bounds>>()
	if (neutralScaffold) {
		val input = scaffoldHeadInput(bodyFrame, head, faceFrame, faceRig, frontHair, backHair,
            config.featureDisplacementEnabled, frontSway = true, backSway = true)
		val generated = ScaffoldHead.build(input, { tr(it) })
		deformers += generated.deformers.map(RigIrMapper::deformerFromIr).map { deformer ->
			val removedParameter = when {
				deformer.id == frontHairPhysicsWarpId && config.hairSimulationFront -> StandardParameters.HAIR_FRONT
				deformer.id == backHairPhysicsWarpId && config.hairSimulationBack -> StandardParameters.HAIR_BACK
				else -> null
			}
			if (removedParameter == null || deformer !is Deformer.Warp) deformer else {
				// Removing the last parameter axis drops its grid before reparenting. Keep that
				// behavior with one default cell, avoiding an extra identity-warp round trip.
				val form = requireNotNull(deformer.geometryGrid).cells.single().form
				deformer.copy(geometryGrid = KeyformGrid(listOf(KeyformAxis(removedParameter, floatArrayOf(0f))),
					listOf(KeyformCell(intArrayOf(0), form))))
			}
		}
		for (id in listOf(eyesWarpId, browsWarpId, earsWarpId)) generated.frames[id.raw]?.let { pairFrames[id.raw] = it }
		RigBuildProfile.count("modifier direct neutral heads")
	} else {
		val torso = torsoFrame(analysis, character, config.rigEdits.skeleton)
		val breathGrid = warpGrid(
			listOf(axis(StandardParameters.BODY_Z, -10f, 0f, 10f), axis(StandardParameters.BREATH, 0f, 0.5f, 1f)),
			columns = 4,
			rows = 6,
		) { u, v, values ->
			LegacyBodyMotion.secondaryPoint(bodyFrame, torso, u, v, values[0], values[1], config.bodyStrength, stance.tuning)
		}
		val breath = Deformer.Warp(breathWarpId, tr("model.deformer.breath"), DeformerId(BodyStance.leanWarpId), bodyPartId, 6, 4, true, breathGrid)

		val headPivotX = faceRig.centerX
		val headPivotY = faceRig.mouthLineY
		val headPivotCanvas = faceRig.coordinateSpace.toCanvas(headPivotX, headPivotY)
		val headPivotLocalX = normalizeX(headPivotCanvas.first, bodyFrame)
		val headPivotLocalY = normalizeY(headPivotCanvas.second, bodyFrame)
		// The head grows and shrinks with the lean and the proportions, which a warp cannot pass on to a rotation.
		val rotationGrid = grid(listOf(axis(StandardParameters.ANGLE_Z, -30f, 0f, 30f)) + leanAxes()) { values ->
			val scale = stance.leanScale(headPivotCanvas.second.toDouble(), values[1], values[2]).toFloat()
			RotationPivotForm(headPivotLocalX, headPivotLocalY, values[0], scale)
		}
		val rotation = Deformer.Rotation(
			headRotationId,
			tr("model.deformer.headRotation"),
			breathWarpId,
			headPartId,
			faceRig.initialAngleZ,
			rotationGrid,
		)

		// A real head container separates skull-following content from the facial surface.  It is the
		// sole pixel-space child of the rotation deformer; all descendants use ordinary normalized
		// warp coordinates.  Face, front hair and back hair are siblings below this node.
		val headGrid = warpGrid(ninePoseAxes(), columns = 4, rows = 5) { u, v, values ->
			headContainerPoint(head, headPivotX, headPivotY, u, v, values[0], values[1], config.headTurnStrength, config.rigTuning)
		}
		val headContainer = Deformer.Warp(headWarpId, tr("model.deformer.headContainer"), headRotationId, headPartId, 5, 4, true, headGrid)

		val faceGrid = warpGrid(
			ninePoseAxes(),
			columns = 8,
			rows = 8,
		) { u, v, values ->
			val canvasX = faceFrame.left + u * faceFrame.width
			val canvasY = faceFrame.top + v * faceFrame.height
			val projected = faceRig.surfacePoint(canvasX, canvasY, values[0], values[1], config.headTurnStrength)
			normalizeX(projected.first, head) to normalizeY(projected.second, head)
		}
		val face = Deformer.Warp(faceWarpId, tr("model.deformer.face"), headWarpId, facePartId, 8, 8, true, faceGrid)

		// Identity at neutral, in the face's normalized space: the parent surface is inherited
		// exactly once. Both directional bows affect every row/column, not just the center knot.
		val displacementGrid = warpGrid(ninePoseAxes(), columns = 8, rows = 8) { u, v, values ->
			featureDisplacementPoint(u, v, values[0], values[1], config.headTurnStrength, config.rigTuning,
				faceFrame.width / faceFrame.height.coerceAtLeast(1e-4f))
		}
		val displacement = Deformer.Warp(featureDisplacementId, tr("model.deformer.featureDisplacement"),
			faceWarpId, facePartId, 8, 8, true, displacementGrid)
		val socketY = normalizeY(faceRig.eyeLineY, faceFrame).coerceIn(0.05f, 0.95f)
		val contourGrid = warpGrid(
			listOf(axis(StandardParameters.ANGLE_X, *NinePoseFaceRig.angleXKeys)), columns = 8, rows = 16,
		) { u, v, values -> faceContourPoint(u, v, values[0], config.headTurnStrength, socketY, config.rigTuning) }
		val contour = Deformer.Warp(faceContourId, tr("model.deformer.faceContour"),
			faceWarpId, facePartId, 16, 8, true, contourGrid)
		deformers += listOf(breath, rotation, headContainer, face, contour)
		if (config.featureDisplacementEnabled) deformers += displacement

		val displacedParent = if (config.featureDisplacementEnabled) featureDisplacementId else faceWarpId
		fun addPairedRegionWarp(feature: FaceFeature, warpId: DeformerId, nameKey: String, parentId: DeformerId): Bounds? {
			val left = faceRig.regions.firstOrNull { it.feature == feature && it.side == Side.LEFT }
			val right = faceRig.regions.firstOrNull { it.feature == feature && it.side == Side.RIGHT }
			val bounds = if (left != null && right != null) left.bounds.union(right.bounds).expanded(0.04f) else null
			if (bounds != null) {
				deformers += identityWarp(warpId, tr(nameKey), parentId, bounds, faceFrame, facePartId, rows = 3, columns = 4)
				pairFrames[warpId.raw] = bounds
			}
			return bounds
		}
		val eyesBounds = addPairedRegionWarp(FaceFeature.EYE, eyesWarpId, "model.deformer.eyes", displacedParent)
		val browsBounds = addPairedRegionWarp(FaceFeature.BROW, browsWarpId, "model.deformer.brows", displacedParent)
		val earsBounds = addPairedRegionWarp(FaceFeature.EAR, earsWarpId, "model.deformer.ears", faceWarpId)

		val primaryRegions = faceRig.regions.filter { it.feature != FaceFeature.IRIS }
		for (region in primaryRegions) {
			val (parent, parentFrame) = when (region.feature) {
				FaceFeature.EYE -> if (eyesBounds != null) eyesWarpId to eyesBounds else displacedParent to faceFrame
				FaceFeature.BROW -> if (browsBounds != null) browsWarpId to browsBounds else displacedParent to faceFrame
				FaceFeature.EAR -> if (earsBounds != null) earsWarpId to earsBounds else faceWarpId to faceFrame
				else -> {
					val p = if (config.featureDisplacementEnabled && region.feature == FaceFeature.MOUTH)
						featureDisplacementId else faceWarpId
					p to faceFrame
				}
			}
			deformers += featureWarp(faceRig, region, parent, parentFrame, facePartId, config, headTurnOf(analysis, faceRig, config))
		}
		for (irisRegion in faceRig.regions.filter { it.feature == FaceFeature.IRIS }) {
			val eyeRegion = faceRig.regionFor(FaceFeature.EYE, irisRegion.side) ?: continue
			val irisShape = featureWarp(
				faceRig,
				irisRegion,
				featureWarpId(eyeRegion),
				eyeRegion.bounds,
				facePartId,
				config,
			)
			deformers += irisShape
			deformers += gazeWarp(irisRegion, irisShape.id, facePartId, config.rigTuning, io.github.psd2live.document.settings.RigModules.let { it.builds(it.EYE_GAZE_LID, config, RecipeSubject.of(analysis)) })
		}
		frontHair?.let { frame ->
			deformers += hairFollowWarp(
				frontHairFollowWarpId,
				tr("model.deformer.frontHairFollow"),
				frame,
				head,
				frontHairPartId,
				-config.rigTuning.frontHairTurn / 100f,
				-config.rigTuning.frontHairTilt / 100f,
				yawPerspective = config.rigTuning.frontHairPerspective / 100f,
				roll = HairRoll(headPivotCanvas.first, headPivotCanvas.second, faceFrame.bottom, config.rigTuning.hairRollHold / 100f),
			)
			deformers += hairPhysicsWarp(
				frontHairPhysicsWarpId,
				tr("model.deformer.frontHairPhysics"),
				StandardParameters.HAIR_FRONT,
				frontHairFollowWarpId,
				frame,
				frontHairPartId,
				rows = 4,
				swayRatio = config.rigTuning.frontHairSway / 100f,
				curlRatio = config.rigTuning.frontHairCurl / 100f,
			)
		}
		backHair?.let { frame ->
			deformers += hairFollowWarp(backHairFollowWarpId, tr("model.deformer.backHairFollow"), frame, head, backHairPartId,
				-config.rigTuning.backHairTurn / 100f, -config.rigTuning.backHairTilt / 100f,
				roll = HairRoll(headPivotCanvas.first, headPivotCanvas.second, faceFrame.bottom, config.rigTuning.hairRollHold / 100f))
			deformers += hairPhysicsWarp(
				backHairPhysicsWarpId,
				tr("model.deformer.backHairPhysics"),
				StandardParameters.HAIR_BACK,
				backHairFollowWarpId,
				frame,
				backHairPartId,
				rows = 6,
				swayRatio = config.rigTuning.backHairSway / 100f,
				curlRatio = config.rigTuning.backHairCurl / 100f,
			)
		}

	}

	val candidateLayers = analysis.layers.filter { layer ->
		layer.opaquePixels > 0 &&
			(layer.semantic.side == Side.LEFT || layer.semantic.side == Side.RIGHT) &&
			!(config.rigEdits.skeleton?.enabled == true && layer.semantic.tag in SkeletonAutoBuilder.limbTags) &&
			!isHandledByFaceRegion(layer, faceRig)
	}.map { layer ->
		val (parent, frame) = defaultParentAndFrame(layer, faceRig, analysis.anchors, character, head, faceFrame, frontHair, backHair,
			config.rigEdits.skeleton?.enabled == true, stance.legsFrame, bodyFrame)
		val part = when {
			layer.semantic.tag == SemanticTag.FRONT_HAIR -> frontHairPartId
			layer.semantic.tag == SemanticTag.BACK_HAIR -> backHairPartId
			layer.semantic.tag in faceTags -> facePartId
			inferredGroup(layer, analysis.anchors) == LayerGroup.HEAD -> headAccessoryPartId
			inferredGroup(layer, analysis.anchors) == LayerGroup.EXTRA -> extraPartId
			else -> bodyPartId
		}
		ScaffoldPairs.Layer(layer.source.id.raw, layer.source.name, layer.semantic.tag.name, layer.semantic.side,
			rigLayerById.getValue(layer.source.id.raw).bounds, parent.raw, frame, part.raw)
	}
	for (pair in ScaffoldPairs.build(candidateLayers, deformers.mapTo(HashSet()) { it.id.raw }, { tr("model.deformer.pair", it) })) {
		deformers += RigIrMapper.deformerFromIr(pair.warp) as Deformer.Warp
		pairFrames[pair.warp.id] = pair.bounds
		for (layerId in pair.layerIds) pairedParentByLayerId[layerId] = DeformerId(pair.warp.id) to pair.bounds
	}

	// Each hair layer hangs in a chain of its own under the hair's follow and sway.
	val chains = hairChains(analysis, faceRig, config)
	for (chain in chains) {
		if (chain.layerId in pairedParentByLayerId) continue
		val layer = analysis.layers.firstOrNull { it.source.id.raw == chain.layerId } ?: continue
		val (parentId, parentFrame) = defaultParentAndFrame(layer, faceRig, analysis.anchors, character, head, faceFrame, frontHair, backHair,
			config.rigEdits.skeleton?.enabled == true, stance.legsFrame, bodyFrame)
		val id = DeformerId(chain.warpId)
		val rows = io.github.psd2live.core.fit.HairChain.ROWS; val columns = io.github.psd2live.core.fit.HairChain.COLUMNS
		val part = when {
			layer.semantic.tag == SemanticTag.FRONT_HAIR -> frontHairPartId
			layer.semantic.tag == SemanticTag.BACK_HAIR -> backHairPartId
			inferredGroup(layer, analysis.anchors) == LayerGroup.HEAD -> headAccessoryPartId
			else -> bodyPartId
		}
		val warp = identityWarp(id, tr(when (chain.kind.prefix) { "ParamHair" -> "model.deformer.hairChain"; "ParamCloth" -> "model.deformer.clothChain"; else -> "model.deformer.partChain" },
			layer.source.name),
			parentId, chain.frame, parentFrame, part, rows = rows, columns = columns)
		val rest = FloatArray((rows + 1) * (columns + 1) * 2).also { points ->
			var i = 0
			for (row in 0..rows) for (column in 0..columns) {
				points[i++] = chain.frame.left + chain.frame.width * column / columns
				points[i++] = chain.frame.top + chain.frame.height * row / rows
			}
		}
		deformers += warp.copy(blendShapes = chain.shapes(rest, rows, columns) { points ->
			FloatArray(points.size) { k -> if (k % 2 == 0) normalizeX(points[k], parentFrame) else normalizeY(points[k], parentFrame) }
		})
		pairFrames[id.raw] = chain.frame
		pairedParentByLayerId[chain.layerId] = id to chain.frame
	}
	// A hair's shadows and highlights ride the chain of the hair they lie on.
	if (chains.isNotEmpty()) {
		val rigLayers = analysis.layers.associate { it.source.id.raw to (rigLayerById[it.source.id.raw] ?: it) }
		for (layer in analysis.layers) {
			if (layer.semantic.tag != SemanticTag.FRONT_HAIR && layer.semantic.tag != SemanticTag.BACK_HAIR) continue
			if (layer.semantic.role != PartRole.SHADOW && layer.semantic.role != PartRole.HIGHLIGHT) continue
			if (layer.source.id.raw in pairedParentByLayerId) continue
			val owner = io.github.psd2live.core.fit.HairChain.owner(rigLayers.getValue(layer.source.id.raw), chains, rigLayers) ?: continue
			if (deformers.none { it.id.raw == owner.warpId }) continue
			pairedParentByLayerId[layer.source.id.raw] = DeformerId(owner.warpId) to owner.frame
		}
	}

	if (config.rigEdits.skeleton?.enabled != true) {
		fun parent(layer: ClassifiedLayer) = defaultParentAndFrame(layer, faceRig, analysis.anchors, character, head, faceFrame,
			frontHair, backHair, false, stance.legsFrame, bodyFrame)
		if (neutralScaffold) {
			val layers = analysis.layers.filter { it.semantic.tag == SemanticTag.HANDWEAR && it.semantic.side != Side.NONE && it.opaquePixels > 0 }
				.map { layer ->
					val (id, frame) = pairedParentByLayerId[layer.source.id.raw] ?: parent(layer)
					ScaffoldArms.Layer(layer.source.id.raw, layer.source.name, layer.semantic.side,
						rigLayerById.getValue(layer.source.id.raw).bounds, ScaffoldArms.Parent(id.raw, frame))
				}
			val available = buildRigDeformerWorlds(deformers, { 0f }, { 0f }).keys.mapTo(HashSet()) { it.raw }
			for (arm in ScaffoldArms.build(layers, available, bodyPartId.raw, { tr("model.deformer.armHang", it) })) {
				deformers += RigIrMapper.deformerFromIr(arm.warp)
				pairFrames[arm.warp.id] = arm.bounds
				for (id in arm.layerIds) pairedParentByLayerId[id] = DeformerId(arm.warp.id) to arm.bounds
			}
		} else {
			val armSwing = io.github.psd2live.document.settings.RigModules.let { it.builds(it.BODY_ARMS, config, RecipeSubject.of(analysis)) }
			deformers += armHangWarps(analysis, stance, rigLayerById, deformers, pairedParentByLayerId, pairFrames, bodyPartId, armSwing, ::parent)
		}
	}

	return DeformerBuildResult(deformers, pairFrames, pairedParentByLayerId)
}

/**
 * A warp for each arm on Body X and the body's lean and proportions, as artists give each arm a warp of its
 * own: an arm hangs straight down from its shoulder whatever the body does ([BodyStance.armPoint]), but
 * drawn beside the torso and the skirt it would bend with the body in the body and lean warps - drawn
 * larger and lower on the side the torso turns toward. At each key its lattice holds every point where
 * the arm puts the point it covers at rest, read back through its parent as the body leans there. The
 * arm's layers move under it: [parents] and [frames] receive it.
 */
internal fun RigBuilder.armHangWarps(
	analysis: PipelineAnalysis,
	stance: BodyStance,
	rigLayerById: Map<String, ClassifiedLayer>,
	deformers: List<Deformer>,
	parents: MutableMap<String, Pair<DeformerId, Bounds>>,
	frames: MutableMap<String, Bounds>,
	partId: PartId,
	swing: Boolean = false,
	defaultParent: (ClassifiedLayer) -> Pair<DeformerId, Bounds>,
) : List<Deformer.Warp> {
	val sidedArms = listOf(Side.LEFT, Side.RIGHT).mapNotNull { side ->
		val arms = analysis.layers.filter { it.semantic.tag == SemanticTag.HANDWEAR && it.semantic.side == side && it.opaquePixels > 0 }
		if (arms.isEmpty()) null else side to arms
	}
	if (sidedArms.isEmpty()) return emptyList()
	val axes = listOf(axis(StandardParameters.BODY_X, -10f, 0f, 10f)) + leanAxes()
	val combos = axes[0].keys.indices.flatMap { a ->
		axes[1].keys.indices.flatMap { b -> axes[2].keys.indices.map { c -> intArrayOf(a, b, c) } }
	}
	val worlds = combos.map { c ->
		val values = axes.indices.associate { axes[it].parameterId to axes[it].keys[c[it]] }
		buildRigDeformerWorlds(deformers, { values[it] ?: 0f }, { 0f })
	}
	val torso = stance.torso
	val warps = ArrayList<Deformer.Warp>()
	for ((side, arms) in sidedArms) {
		val hosts = arms.map { parents[it.source.id.raw] ?: defaultParent(it) }.distinct()
		val (parentId, parentFrame) = hosts.singleOrNull() ?: continue
		if (worlds.any { it[parentId] == null }) continue
		val union = arms.map { rigLayerById.getValue(it.source.id.raw).bounds }.reduce(Bounds::union)
		val frame = union.expanded(0.06f)
		val shoulderX = torso.centerX + (if (frame.centerX >= torso.centerX) 1f else -1f) * torso.halfWidth
		val rest = mapBounds(frame, parentFrame)
		val cells = combos.mapIndexed { n, c ->
			val bodyX = axes[0].keys[c[0]]
			val lean = axes[1].keys[c[1]]
			val size = axes[2].keys[c[2]]
			val world = worlds[n].getValue(parentId)
			val points = FloatArray((ARM_HANG_COLUMNS + 1) * (ARM_HANG_ROWS + 1) * 2)
			for (row in 0..ARM_HANG_ROWS) for (column in 0..ARM_HANG_COLUMNS) {
				val i = (row * (ARM_HANG_COLUMNS + 1) + column) * 2
				val u = column.toFloat() / ARM_HANG_COLUMNS
				val v = row.toFloat() / ARM_HANG_ROWS
				val local = floatArrayOf(rest.left + u * rest.width, rest.top + v * rest.height)
				if (bodyX == 0f && lean == 0f && size == 0f) { points[i] = local[0]; points[i + 1] = local[1]; continue }
				val target = stance.armPoint((frame.left + u * frame.width).toDouble(), (frame.top + v * frame.height).toDouble(),
					shoulderX.toDouble(), lean, size, bodyX)
				val back = SkeletonRig.inverse(world, target[0].toFloat(), target[1].toFloat(), local)
				points[i] = back[0]
				points[i + 1] = back[1]
			}
			KeyformCell(c, WarpLatticeForm(points))
		}
		val id = DeformerId("DeformArmHang_" + (if (side == Side.LEFT) "L" else "R"))
		// The arm's swing (`body.arms`): turned about the shoulder, more toward the hand, as a hanging arm lags.
		val shapes = if (!swing) emptyList() else listOf(RigIrMapper.warpBindingFromIr(io.github.psd2live.algorithms.binding.ArmSwingMotion.shape(
			if (side == Side.LEFT) "L" else "R", ARM_HANG_ROWS, ARM_HANG_COLUMNS, frame, parentFrame, shoulderX,
		)))
		warps += Deformer.Warp(id, tr("model.deformer.armHang", arms.first().source.name),
			parentId, partId, ARM_HANG_ROWS, ARM_HANG_COLUMNS, true, KeyformGrid(axes, cells), blendShapes = shapes)
		frames[id.raw] = frame
		for (layer in arms) parents[layer.source.id.raw] = id to frame
	}
	return warps
}

/** An arm's hang warp: columns across the arm and rows down it. */
private const val ARM_HANG_COLUMNS = 3
private const val ARM_HANG_ROWS = 6

internal fun RigBuilder.identityWarp(
	id: DeformerId,
	name: String,
	parent: DeformerId,
	frame: Bounds,
	parentFrame: Bounds,
	partId: PartId,
	rows: Int = 3,
	columns: Int = 3,
) : Deformer.Warp = RigIrMapper.deformerFromIr(ScaffoldPairs.identityWarp(id.raw, name, parent.raw, frame, parentFrame, partId.raw, rows, columns)) as Deformer.Warp

internal fun RigBuilder.isHandledByFaceRegionImpl(layer: ClassifiedLayer, faceRig: NinePoseFaceRig) : Boolean = when (layer.semantic.tag) {
	SemanticTag.IRIDES -> faceRig.regionFor(FaceFeature.IRIS, layer.semantic.side) != null
	SemanticTag.EYEWHITE, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE ->
		faceRig.regionFor(FaceFeature.EYE, layer.semantic.side) != null
	SemanticTag.EYEBROW -> faceRig.regionFor(FaceFeature.BROW, layer.semantic.side) != null
	SemanticTag.EARS, SemanticTag.EARWEAR -> faceRig.regionFor(FaceFeature.EAR, layer.semantic.side) != null
	SemanticTag.NOSE -> faceRig.regionFor(FaceFeature.NOSE, layer.semantic.side) != null
	SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN, SemanticTag.MOUTH_CLOSE,
	SemanticTag.TOOTH_T, SemanticTag.TOOTH_B, SemanticTag.TONGUE ->
		faceRig.regionFor(FaceFeature.MOUTH, layer.semantic.side) != null
	else -> false
}

/** A local inward socket on the left silhouette, inherited by skin only. */
internal fun RigBuilder.faceContourPointImpl(u: Float, v: Float, angleX: Float, strength: Float, socketY: Float, tuning: RigTuning) : Pair<Float, Float> {
	val turn = (-angleX / 30f * strength).coerceIn(0f, 1f)
	val distance = (abs(v - socketY) / 0.18f).coerceIn(0f, 1f)
	val horizontal = (u / 0.35f).coerceIn(0f, 1f)
	// Two joined cubic Bezier segments have zero tangent at the socket and support edges.
	val socket = BezierWarp.cubic(1f, 1f, 0f, 0f, distance)
	val edge = BezierWarp.cubic(1f, 1f, 0f, 0f, horizontal)
	return (u + turn * tuning.faceContour / 100f * socket * edge) to v
}

internal fun RigBuilder.featureDisplacementPointImpl(u: Float, v: Float, angleX: Float, angleY: Float, strength: Float, tuning: RigTuning, aspectRatio: Float) : Pair<Float, Float> {
	val yaw = (angleX / 30f * strength).coerceIn(-1f, 1f)
	val pitch = (angleY / 20f * strength).coerceIn(-1f, 1f)
	// Cubic Bezier with endpoints 0 and handles 4/3 peaks at 1 at t=1/2.
	fun bow(t: Float): Float = BezierWarp.cubic(0f, 4f / 3f, 4f / 3f, 0f, t)
	val x = 0.5f + (u - 0.5f) * (1f - tuning.displacementNarrow / 100f * abs(yaw)) +
		yaw * (0.025f + tuning.displacementShift / 100f * bow(v))
	// Up: compress the whole height down toward the bottom, with extra compression
	// in the upper half. Down: compress only the lower half up toward the middle.
	// The squared half profiles are cubic Beziers with zero slope at their join.
	fun compressedV(value: Float): Float {
		fun halfCompression(t: Float) = BezierWarp.cubic(0f, 0f, 1f / 3f, 1f, t)
		return if (pitch > 0f) {
			value + pitch * (0.08f * (1f - value) +
				0.10f * halfCompression((1f - 2f * value).coerceAtLeast(0f)))
		} else {
			value + pitch * 0.10f * halfCompression((2f * value - 1f).coerceAtLeast(0f))
		}
	}
	// Canvas Y grows downwards; negative AngleY is a downward look (U-shaped rows).
	val y = compressedV(v) - pitch * (0.020f + tuning.displacementTilt / 100f * bow(u))
	// In canvas coordinates positive rotation is clockwise. Upper-left/lower-right
	// have yaw*pitch < 0. Rotate the entire curved surface about its displaced center;
	// pure horizontal/vertical poses stay unchanged. Correct for non-square face frames.
	val radians = -yaw * pitch * (tuning.displacementTwist * PI.toFloat() / 180f)
	val centerX = 0.5f + yaw * 0.080f
	val centerY = compressedV(0.5f) - pitch * 0.070f
	val dx = (x - centerX) * aspectRatio
	val dy = y - centerY
	val cosine = cos(radians)
	val sine = sin(radians)
	return (centerX + (dx * cosine - dy * sine) / aspectRatio) to
		(centerY + dx * sine + dy * cosine)
}

/** The head turning in depth under [config] (`face.depth-turn`), or null when the recipe leaves it out. */
internal fun RigBuilder.headTurnOf(analysis: PipelineAnalysis, faceRig: NinePoseFaceRig, config: PipelineConfig) : io.github.psd2live.core.fit.HeadTurn? {
	val m = io.github.psd2live.document.settings.RigModules
	if (!m.builds(m.FACE_DEPTH_TURN, config, RecipeSubject.of(analysis))) return null
	val shell = headTurnMeasurements(faceRig, config)
	return io.github.psd2live.core.fit.HeadTurn(shell[0], shell[1], shell[2], shell[3], shell[4], shell[5], shell[6])
}

internal fun RigBuilder.headTurnMeasurementsImpl(faceRig: NinePoseFaceRig, config: PipelineConfig) : List<Float> {
	val depth = io.github.psd2live.document.settings.RigModules.FACE_DEPTH_TURN.id
	return listOf(faceRig.centerX, faceRig.centerY, faceRig.radiusX, faceRig.radiusY,
		config.recipe.value(depth, "turn") / 100f * config.headTurnStrength,
		config.recipe.value(depth, "depth") / 100f, faceRig.chinY)
}

/**
 * Whether [parent] is the mouth's warp, which turns the whole mouth with the head ([featureWarp]): the layers under
 * it take no turn of their own, so lips met at rest stay met however the head turns.
 */
internal fun RigBuilder.turnsWithMouth(parent: DeformerId?) : Boolean = parent != null && parent.raw.startsWith("DeformMouthShape")

internal fun RigBuilder.featureWarp(
	faceRig: NinePoseFaceRig,
	region: FaceRegion,
	parent: DeformerId,
	parentFrame: Bounds,
	part: PartId,
	config: PipelineConfig,
	turn: io.github.psd2live.core.fit.HeadTurn? = null,
) : Deformer.Warp {
	val inParent = mapBounds(region.bounds, parentFrame)
	val (columns, rows) = when (region.feature) {
		// An eye's turn squeezes it unevenly across - most at one end - and its iris's warp inside it has to stay
		// within it: columns enough to draw that.
		FaceFeature.EYE -> 8 to 4
		FaceFeature.MOUTH -> 4 to 3
		FaceFeature.NOSE -> 3 to 4
		else -> 3 to 3
	}
	// The mouth turns in depth as one, in its warp: each of its layers turned apart would go its own way, and lips met
	// at rest would part. The nine poses' offset stays linear between their keys, as their own keys would give it.
	val mouthTurn = turn?.takeIf { region.feature == FaceFeature.MOUTH }
	val axes = if (mouthTurn == null) ninePoseAxes() else listOf(axis(StandardParameters.ANGLE_X, *io.github.psd2live.core.fit.HeadTurn.YAW_KEYS),
		axis(StandardParameters.ANGLE_Y, *io.github.psd2live.core.fit.HeadTurn.PITCH_KEYS))
	fun ninePose(u: Float, v: Float, yaw: Float, pitch: Float): Pair<Float, Float> {
		fun bracket(keys: FloatArray, value: Float): Pair<Int, Float> {
			val i = (0 until keys.size - 1).firstOrNull { value <= keys[it + 1] } ?: (keys.size - 2)
			return i to ((value - keys[i]) / (keys[i + 1] - keys[i])).coerceIn(0f, 1f)
		}
		val (i, s) = bracket(NinePoseFaceRig.angleXKeys, yaw); val (j, t) = bracket(NinePoseFaceRig.angleYKeys, pitch)
		var x = 0f; var y = 0f
		val wa0 = 1f - s; val wa1 = s
		val wb0 = 1f - t; val wb1 = t
		if (wa0 * wb0 != 0f) {
			val o = faceRig.featureOffset(region.feature, region.bounds, u, v, NinePoseFaceRig.angleXKeys[i], NinePoseFaceRig.angleYKeys[j], config.headTurnStrength)
			x += wa0 * wb0 * o.first; y += wa0 * wb0 * o.second
		}
		if (wa0 * wb1 != 0f) {
			val o = faceRig.featureOffset(region.feature, region.bounds, u, v, NinePoseFaceRig.angleXKeys[i], NinePoseFaceRig.angleYKeys[j + 1], config.headTurnStrength)
			x += wa0 * wb1 * o.first; y += wa0 * wb1 * o.second
		}
		if (wa1 * wb0 != 0f) {
			val o = faceRig.featureOffset(region.feature, region.bounds, u, v, NinePoseFaceRig.angleXKeys[i + 1], NinePoseFaceRig.angleYKeys[j], config.headTurnStrength)
			x += wa1 * wb0 * o.first; y += wa1 * wb0 * o.second
		}
		if (wa1 * wb1 != 0f) {
			val o = faceRig.featureOffset(region.feature, region.bounds, u, v, NinePoseFaceRig.angleXKeys[i + 1], NinePoseFaceRig.angleYKeys[j + 1], config.headTurnStrength)
			x += wa1 * wb1 * o.first; y += wa1 * wb1 * o.second
		}
		return x to y
	}
	val geometry = warpGrid(axes, columns, rows) { u, v, values ->
		val offset = if (mouthTurn == null) faceRig.featureOffset(region.feature, region.bounds, u, v, values[0], values[1], config.headTurnStrength)
			else ninePose(u, v, values[0], values[1]).let { (x, y) ->
				val (dx, dy) = mouthTurn.delta(region.bounds.left + u * region.bounds.width, region.bounds.top + v * region.bounds.height,
					io.github.psd2live.core.fit.HeadShell.SKIN, values[0], values[1])
				(x + dx) to (y + dy)
			}
		(inParent.left + u * inParent.width + offset.first / parentFrame.width.coerceAtLeast(1e-4f)) to
			(inParent.top + v * inParent.height + offset.second / parentFrame.height.coerceAtLeast(1e-4f))
	}
	val channels = if (region.feature == FaceFeature.EAR) {
		ChannelGrids(
			mapOf(
				FormChannel.OPACITY to scalarGrid(StandardParameters.ANGLE_X, NinePoseFaceRig.angleXKeys) { angle ->
					faceRig.earOpacity(region.bounds, angle, config.headTurnStrength)
				},
			),
		)
	} else ChannelGrids.Empty
	return Deformer.Warp(
		featureWarpId(region),
		featureDisplayName(region),
		parent,
		part,
		rows,
		columns,
		true,
		geometry,
		channels,
	)
}

/** Head-angle following for one hair depth plane; deliberately independent of the face warp. */
internal fun RigBuilder.hairFollowWarp(
	id: DeformerId,
	name: String,
	frame: Bounds,
	head: Bounds,
	part: PartId,
	yawParallax: Float,
	pitchParallax: Float,
	yawPerspective: Float = 0f,
	roll: HairRoll? = null,
) : Deformer.Warp {
	val inHead = mapBounds(frame, head)
	// Hair reaching below the chin bends with Angle Z rather than swinging out whole: its lower rows turn back.
	val bends = roll != null && roll.hold > 0f && frame.bottom > roll.chinY + frame.height * 0.1f
	val grid = warpGrid(
		if (bends) ninePoseAxes() + axis(StandardParameters.ANGLE_Z, -30f, 0f, 30f) else ninePoseAxes(),
		3,
		4,
	) { u, v, values ->
		val point = hairFollowPoint(inHead, u, v, values[0], values[1], yawParallax, pitchParallax, yawPerspective)
		if (!bends) point else {
			val (dx, dy) = requireNotNull(roll).turnBack(frame.left + u * frame.width, frame.top + v * frame.height, frame.bottom, values[2])
			point.first + dx / head.width to point.second + dy / head.height
		}
	}
	return Deformer.Warp(id, name, headWarpId, part, 4, 3, true, grid)
}

/**
 * StretchyStudio/Hiyori-style hair-tip warp.  The root row is pinned exactly; cubic falloff
 * keeps the upper mass stable and concentrates the physics response at the tips.  Magnitude is
 * based on min(width,height), preventing a short, wide fringe from floating as one skull chunk.
 */
internal fun RigBuilder.hairPhysicsWarp(
	id: DeformerId,
	name: String,
	parameter: ParameterId,
	parent: DeformerId,
	frame: Bounds,
	part: PartId,
	rows: Int,
	swayRatio: Float,
	curlRatio: Float,
) : Deformer.Warp {
	val scale = minOf(frame.width, frame.height).coerceAtLeast(1f)
	val normalizedSway = scale / frame.width.coerceAtLeast(1f) * swayRatio
	val normalizedCurl = scale / frame.height.coerceAtLeast(1f) * curlRatio
	val grid = warpGrid(listOf(axis(parameter, -1f, 0f, 1f)), columns = 3, rows = rows) { u, v, values ->
		hairPhysicsPoint(u, v, values[0], normalizedSway, normalizedCurl)
	}
	return Deformer.Warp(id, name, parent, part, rows, 3, true, grid)
}

internal fun RigBuilder.faceTurnAndLeanImpl(context: RigContext, config: PipelineConfig, stages: RigStageCache?) : List<Deformer> {
    val turned = faceTurnStage(context.deformers, context, config, stages)
    return stages?.get(RigStageCache.LEAN, 8, Identity(turned, config.rigTuning)) { withFaceLean(turned, config.rigTuning) }
        ?: withFaceLean(turned, config.rigTuning)
}

/**
 * The face's warp and its skin's warp keyed on the face's turn ([RigContext.faceTurn]) instead of the nine poses: at
 * every key the face's warp holds the field's moves at its lattice, and the skin's warp under it, finer, what the
 * face's lattice is too coarse for - the outline straightening, folding and swinging. Each lattice point is put where,
 * through the warps above it at that key, it lands where the field sends it. Without a field, [deformers] as they are.
 */
internal fun RigBuilder.faceTurnStage(deformers: List<Deformer>, context: RigContext, config: PipelineConfig, stages: RigStageCache?) : List<Deformer> {
	if (stages == null) return withFaceTurn(deformers, context, config)
	if (context.faceTurn(config) == null) return deformers
	val marks = context.faceLandmarks(config)
	// Content keys: unrelated recipe modules must not solve the same facial lattices again.
	val key = listOf(deformers.map(io.github.psd2live.rig.model.RigIrMapper::deformerToIr),
		context.head, context.face, faceSignature(context.faceRig), config.rigTuning, config.headTurnStrength,
		RigModules.turnStyle(config), marks.points, marks.contour, marks.measures,
		context.fittedEyes(config)?.fitting?.fits.orEmpty().keys, context.fittedBrows(config).keys,
		deformers.map { it.parent?.let { parent -> context.resolveFrame(parent, config) } }, context.underFace)
	return stages.get("face-turn", 64, key) {
		RigBuildProfile.stage("scaffold: face turn (built)") { withFaceTurn(deformers, context, config) }
	}
}

internal fun RigBuilder.withFaceTurn(deformers: List<Deformer>, context: RigContext, config: PipelineConfig) : List<Deformer> {
    val turn = context.faceTurn(config) ?: return deformers
    fun sides(values: Set<Side>) = values.filter { it == Side.LEFT || it == Side.RIGHT }
        .mapTo(hashSetOf()) { if (it == Side.LEFT) "L" else "R" }
    return io.github.psd2live.algorithms.binding.DepthTurnMotion.deformers(deformers.map(RigIrMapper::deformerToIr), turn, context.head, context.face,
        turnContainer(context.faceRig.centerX, context.faceRig.mouthLineY, config.headTurnStrength, config.rigTuning),
        deformers.mapNotNull { it.parent }.distinct().mapNotNull { parent ->
            context.resolveFrame(parent, config)?.let { parent.raw to it }
        }.toMap(), context.underFace.mapTo(HashSet()) { it.raw }, sides(context.fittedEyes(config)?.fitting?.fits.orEmpty().keys),
        sides(context.fittedBrows(config).keys), context.faceLandmarks(config)).map(RigIrMapper::deformerFromIr)
}

/**
 * The head's warps keyed on Angle Y with the lean joining their axes, so the face bows with the body:
 * leaning in it turns down by [RigTuning.faceLeanDown] degrees of Angle Y, leaning back up by [RigTuning.faceLeanUp].
 * At each lean key a cell holds the warp's own lattice at Angle Y moved so, read between its keys as
 * the runtime would and held at its ends; every such warp moves alike, so the face turns as one.
 */
internal fun RigBuilder.withFaceLeanImpl(deformers: List<Deformer>, tuning: RigTuning) : List<Deformer> =
	LegacyBodyMotion.withFaceLean(deformers.map(RigIrMapper::deformerToIr), tuning.bodyMotion()).map(RigIrMapper::deformerFromIr)

/** The lean warp's axes: the lean and the proportions, three keys each. */
internal fun RigBuilder.leanAxesImpl() : List<KeyformAxis> =
	listOf(axis(StandardParameters.BODY_LEAN, -10f, 0f, 10f), axis(StandardParameters.PROPORTION, -10f, 0f, 10f))
