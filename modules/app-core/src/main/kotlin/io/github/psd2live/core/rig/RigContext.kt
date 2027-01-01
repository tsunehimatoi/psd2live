/** Holds shared rig frames, fitted features, scaffold data, and stage caching for a rig build. */
package io.github.psd2live.core

import io.github.psd2live.core.RigBuilder.Identity

import io.github.psd2live.core.recipe.of
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.core.recipe.turnStyle
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.core.RigSourceMeasurements.meshFramedAnalysis
import io.github.psd2live.core.RigSourceMeasurements.faceTags
import io.github.psd2live.algorithms.binding.ScaffoldBody
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.core.fit.handles
import io.github.psd2live.core.fit.moved
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.art.isEffectivelyVisible
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.DeformPath

internal data class DeformerBuildResult(
	val deformers: List<Deformer>,
	val pairFrames: Map<String, Bounds>,
	val pairedParentByLayerId: Map<String, Pair<DeformerId, Bounds>>,
)

/** Everything one layer contributes to the rig: its stored mesh, keyforms and mouth outline. */
internal class LayerMeshParts(
	/** The mesh as it is stored on the drawable: parent-local, or canvas positions with no parent. */
	val mesh: DrawableMesh,
	/** Un-normalized source geometry, still carrying the canvas position of every vertex. */
	val data: MeshData,
	val mouthAperture: Bounds?,
	val mouthPaths: List<DeformPath>,
	val geometryGrid: KeyformGrid<MeshDeltaForm>,
	/** The space the layer's geometry was aligned into, or null when it was left in canvas space. */
	val headSpace: HeadCoordinateSpace?,
	val neutralBounds: Bounds,
	/** The additive shapes rig modules give the mesh ([eyeBlendShapes]). */
	val blendShapes: List<io.github.psd2live.rig.model.BlendShapeBinding<io.github.psd2live.rig.model.MeshForm>> = emptyList(),
)

/**
 * Everything a rig derives from its analysis before a single mesh is built: the frames the
 * deformers were fitted to, the face rig, the head space and the deformers themselves.
 *
 * The frames are the reason this is derived once and kept. Every mesh vertex is stored as a 0..1
 * position inside its parent deformer's frame, so a rig stays coherent only while all of its
 * meshes are normalized against the same frames its deformers were laid out on. Deriving a second
 * context from an edited analysis moves the head, face or hair frame as soon as one painted layer's
 * bounds change, and every mesh built from the moved frame is silently rescaled against the
 * deformers that stayed put.
 */
class RigContext constructor(
	/** The rigged analysis with the generated mouth-lip layers stripped, exactly as [build] sees it. */
	val analysis: PipelineAnalysis,
	val character: Bounds,
	val head: Bounds,
	val face: Bounds,
	val frontHair: Bounds?,
	val backHair: Bounds?,
	val headSpace: HeadCoordinateSpace,
	val faceRig: NinePoseFaceRig,
	val eyeWhiteLayers: List<ClassifiedLayer>,
	private val frameByDeformer: Map<String, Bounds>,
	private val pairedParentByLayerId: Map<String, Pair<DeformerId, Bounds>>,
	private val skeletonEnabled: Boolean,
	/** Whether native deformers were generated. Source measurements can request alignment separately. */
	val deformersEnabled: Boolean,
	val deformers: List<Deformer>,
	/** How the figure stands, which places the body, lean and legs warps. */
	val stance: BodyStance,
	/** The frame the body warps span: the body's own parts and the neck. */
	val bodyFrame: Bounds,
    private val sharedStages: RigStageCache? = null,
	/** Explicit aligned observations for source skin capture, with no native motion or ancestry. */
	val sourceMeasurementsOnly: Boolean = false,
) {
	/** A closed mouth draws the mouth at rest, so an open mouth beside it fades out there; see [buildChannels]. */
	val hasClosedMouth: Boolean = analysis.layers.any { it.semantic.tag == SemanticTag.MOUTH && it.opaquePixels > 0 }

	private val recipeSubject by lazy { RecipeSubject.of(analysis) }
	private val fittedEyes = java.util.concurrent.ConcurrentHashMap<Identity, io.github.psd2live.core.fit.FittedEyes>()
	private val hairLayersById by lazy { analysis.layers.associateBy { it.source.id.raw } }
	private val hairCarriers by lazy {
		RigDepthTurnSource.shadowCarriers(hairLayersById, analysis.source.groups
			.filter { !it.visible || it.opacity <= 0f }.mapTo(hashSetOf()) { it.path })
	}

	fun hairCarrier(layer: ClassifiedLayer): ClassifiedLayer? =
		hairCarriers[layer.source.id.raw]?.let(hairLayersById::get)

    private class SourceFitValue<T>(val value: T)

    private fun <T> sourceFit(kind: String, key: Any, build: () -> T): T {
        val compute = { SourceFitValue(RigBuildProfile.stage("source fitting: $kind") { build() }) }
        return (if (RigStageCache.enabled && sharedStages != null) sharedStages.get("source fitting: $kind", 64, key, compute)
            else compute()).value
    }

    /** Artwork measurements are shared across modifier templates; motion options do not change source pixels. */
    private fun sourceEyes(space: HeadCoordinateSpace?) = sourceFit("eyes", listOf(analysis.layers, faceRig.centerX, space)) {
        io.github.psd2live.core.fit.EyeFitting.fit(analysis.layers, faceRig.centerX) { x, y -> space?.toAligned(x, y) ?: (x to y) }
    }

	/**
	 * The eyes of the `eye/fitted` base under [config], fitted once per set of its values; null when the recipe
	 * builds the eyes another way. An eye the fit could not read is left out, and its layers fall back to the legacy rig.
	 */
	fun fittedEyes(config: PipelineConfig): io.github.psd2live.core.fit.FittedEyes? {
		if (config.recipe.base("eye") !== io.github.psd2live.document.settings.RigModules.EYE_FITTED) return null
		return fittedEyes.getOrPut(Identity(config)) {
			val space = analysis.layers.firstOrNull { it.semantic.tag == SemanticTag.EYEWHITE && it.opaquePixels > 0 }?.let { headSpaceFor(it, config) }
			fitEyes(config, space)
		}
	}

	/** Source lid fade needs the same numeric fit, but no generated parent hierarchy or cached native fit. */
	fun fittedEyesForSourceLidFade(config: PipelineConfig): io.github.psd2live.core.fit.FittedEyes? {
		check(!deformersEnabled && deformers.isEmpty() && !sourceMeasurementsOnly && !skeletonEnabled)
		require(config.parentOverrides.isEmpty() && config.rigEdits.skeleton?.enabled != true) {
			"Source lid fade measurements require inferred parents without a skeleton"
		}
		if (config.recipe.base("eye") !== io.github.psd2live.document.settings.RigModules.EYE_FITTED) return null
		val firstWhite = analysis.layers.firstOrNull { it.semantic.tag == SemanticTag.EYEWHITE && it.opaquePixels > 0 }
		val space = headSpace.takeIf { config.generateDeformers && !config.meshOnly && firstWhite != null &&
			RigBuilder.inferredGroup(firstWhite, analysis.anchors) == LayerGroup.HEAD }
		return fitEyes(config, space)
	}

	private fun fitEyes(config: PipelineConfig, space: HeadCoordinateSpace?): io.github.psd2live.core.fit.FittedEyes {
		val values = io.github.psd2live.document.settings.RigModules.EYE_FITTED.knobs.map { config.recipe.baseValue("eye", it.id) }
		val options = eyeOptions(config)
		val toRig = { x: Float, y: Float -> space?.toAligned(x, y) ?: (x to y) }
		val result = sourceEyes(space)
		val fits = result.fits.mapValues { (side, drawn) -> drawn.moved(rigMoves(config, if (side == Side.LEFT) "eye.L" else "eye.R", toRig)) }
		val artwork = sourceFit("eye artwork", listOf(analysis.layers, fits, config.recipe.eyeParts, space)) {
			io.github.psd2live.core.fit.EyeArtworkFitting.fit(analysis.layers, fits, config.recipe.eyeParts, toRig)
		}
		return io.github.psd2live.core.fit.FittedEyes(result, fits.mapValues { (side, drawn) ->
			val fit = drawn.copy(artwork = artwork[side])
			io.github.psd2live.algorithms.binding.EyeRig(fit, values[0] / 100f, values[1] / 100f, values[2] / 100f,
				smileArc = options.smileArc, smilePush = options.smilePush, wideLift = options.wideLift)
		}, options)
	}

	/** [feature]'s handle moves in [config], carried from canvas pixels into the rig's space by [toRig]. */
	fun rigMoves(config: PipelineConfig, feature: String, toRig: (Float, Float) -> Pair<Float, Float>): Map<String, io.github.psd2live.core.fit.RigMove> {
		val moves = config.recipe.moves(feature)
		if (moves.isEmpty()) return emptyMap()
		val (ox, oy) = toRig(0f, 0f)
		return moves.mapValues { (_, move) -> toRig(move.dx, move.dy).let { (x, y) -> (x - ox) to (y - oy) } }
	}

	/** Which eye modules [config] builds on this art, with their values. */
	fun eyeOptions(config: PipelineConfig): io.github.psd2live.core.fit.EyeOptions {
		val recipe = config.recipe
		fun on(module: io.github.psd2live.document.settings.RigModule) = io.github.psd2live.document.settings.RigModules.builds(module, config, recipeSubject)
		fun value(module: io.github.psd2live.document.settings.RigModule, knob: String) = recipe.value(module.id, knob) / 100f
		val m = io.github.psd2live.document.settings.RigModules
		return io.github.psd2live.core.fit.EyeOptions(
			smile = on(m.EYE_SMILE), smileArc = 0.12f * value(m.EYE_SMILE, "arch"), smilePush = value(m.EYE_SMILE, "push"),
			wide = on(m.EYE_WIDE), wideLift = value(m.EYE_WIDE, "lift"),
			gaze = on(m.EYE_GAZE_LID), gazeFollow = value(m.EYE_GAZE_LID, "follow"),
			emotion = on(m.EYE_EMOTION), emotionStrength = value(m.EYE_EMOTION, "strength"),
			lidFade = on(m.EYE_LID_FADE),
			aftershock = on(m.EYE_AFTERSHOCK), softness = value(m.EYE_AFTERSHOCK, "softness"),
			highlight = on(m.EYE_HIGHLIGHT), parallax = value(m.EYE_HIGHLIGHT, "parallax"),
			squash = on(m.EYE_SQUASH),
			browCoupling = on(m.BROW_LID), browStrength = value(m.BROW_LID, "strength") * (1f + 0.6f * browCover),
			cheekPush = on(m.MOUTH_CHEEK_LID) && config.recipe.base("mouth") === m.MOUTH_FITTED, cheekStrength = value(m.MOUTH_CHEEK_LID, "strength"),
		)
	}

	/**
	 * How much of the brows the bangs in front of them hide, 0 … 1: a hidden brow can show little of a mood, so the lids
	 * coupled to it carry more of it.
	 */
	val browCover: Float by lazy {
		val brows = analysis.layers.filter { it.semantic.tag == SemanticTag.EYEBROW && it.semantic.role == null && it.opaquePixels > 0 }
		val bangs = analysis.layers.filter { it.semantic.tag == SemanticTag.FRONT_HAIR && it.opaquePixels > 0 }
		var seen = 0; var hidden = 0
		for (brow in brows) {
			val raster = brow.source.raster; val bounds = brow.source.bounds
			for (y in 0 until raster.height step 2) for (x in 0 until raster.width step 2) {
				if ((raster.rgba[(y * raster.width + x) * 4 + 3].toInt() and 0xff) < 96) continue
				seen++
				val cx = bounds.left + x * bounds.width / raster.width.toFloat(); val cy = bounds.top + y * bounds.height / raster.height.toFloat()
				// Lower source orders lie in front.
				if (bangs.any { hair ->
						val b = hair.source.bounds; val r = hair.source.raster
						val hx = ((cx - b.left) * r.width / b.width.coerceAtLeast(1)).toInt(); val hy = ((cy - b.top) * r.height / b.height.coerceAtLeast(1)).toInt()
						hair.source.order < brow.source.order && hx in 0 until r.width && hy in 0 until r.height &&
							(r.rgba[(hy * r.width + hx) * 4 + 3].toInt() and 0xff) >= 160
					}) hidden++
			}
		}
		if (seen == 0) 0f else hidden.toFloat() / seen
	}

	private val headTurns = java.util.concurrent.ConcurrentHashMap<Identity, java.util.Optional<io.github.psd2live.core.fit.HeadTurn>>()

	/** The head turning in depth under [config] (`face.depth-turn`), or null when the recipe leaves it out. */
	fun headTurn(config: PipelineConfig): io.github.psd2live.core.fit.HeadTurn? = headTurns.getOrPut(Identity(config)) {
		java.util.Optional.ofNullable(RigBuilder.headTurnOf(analysis, faceRig, config))
	}.orElse(null)

	private val faceTurns = java.util.concurrent.ConcurrentHashMap<Identity, java.util.Optional<io.github.psd2live.core.fit.FaceTurn>>()

	/** The deformers under the face's warp: what the face's turn ([faceTurn]) carries, and nothing else turns. */
	val underFace: Set<DeformerId> by lazy {
		check(!sourceMeasurementsOnly) { "Source skin measurements do not provide generated deformer ancestry" }
		val byParent = deformers.groupBy { it.parent }
		val out = HashSet<DeformerId>()
		fun walk(id: DeformerId) { for (c in byParent[id].orEmpty()) if (out.add(c.id)) walk(c.id) }
		walk(RigBuilder.faceWarpId)
		out
	}

	/**
	 * The face's turn drawn by the turn's style ([io.github.psd2live.core.fit.FaceTurn]) when the depth turn is built and
	 * the face has what the style needs; null otherwise, and the face then turns as it did.
	 */
	fun faceTurn(config: PipelineConfig): io.github.psd2live.core.fit.FaceTurn? = faceTurns.getOrPut(Identity(config)) {
		val m = io.github.psd2live.document.settings.RigModules
		if (!m.builds(m.FACE_DEPTH_TURN, config, recipeSubject)) java.util.Optional.empty()
		else java.util.Optional.ofNullable(io.github.psd2live.core.fit.FaceTurn(faceLandmarks(config), m.turnStyle(config)).takeIf { it.usable })
	}.orElse(null)

	/** The head's feature points read off the art ([io.github.psd2live.core.fit.FaceLandmarking]), in the rig's space. */
	private val landmarks = java.util.concurrent.ConcurrentHashMap<Identity, io.github.psd2live.core.fit.FaceLandmarks>()
    fun faceLandmarks(config: PipelineConfig): io.github.psd2live.core.fit.FaceLandmarks = landmarks.getOrPut(Identity(config)) {
        val eyes = fittedEyes(config)?.fitting
        val brows = fittedBrows(config).mapValues { it.value.fit }
        val mouth = fittedMouth(config)?.rig?.fit
        val coveringHair = analysis.layers.filter {
            it.semantic.tag == SemanticTag.FRONT_HAIR && it.semantic.role !in setOf(PartRole.SHADOW, PartRole.HIGHLIGHT, PartRole.AHOGE) &&
                it.source.opacity >= .5f && !it.source.clipped && it.opaquePixels > 0 &&
                config.layerVisibility[it.source.id.raw] != false && analysis.source.isEffectivelyVisible(it.source)
        }
        val build = { io.github.psd2live.core.fit.FaceLandmarking.read(analysis.layers, eyes, brows, mouth, faceRig.centerX, coveringHair) {
            x, y -> faceRig.coordinateSpace.toAligned(x, y)
        } }
        val key = listOf(analysis.layers, eyes?.fits, eyes?.reasons, eyes?.level, brows, mouth, RigBuilder.faceSignature(faceRig), coveringHair)
        if (RigStageCache.enabled && sharedStages != null) sharedStages.get("face landmarks", 32, key, build) else build()
    }

	private val fittedMouths = java.util.concurrent.ConcurrentHashMap<Identity, io.github.psd2live.core.fit.FittedMouth>()

	/** The mouth of the `mouth/fitted` base under [config]; null when the recipe builds the mouth another way. */
	fun fittedMouth(config: PipelineConfig): io.github.psd2live.core.fit.FittedMouth? {
		if (config.recipe.base("mouth") !== io.github.psd2live.document.settings.RigModules.MOUTH_FITTED) return null
		return fittedMouths.getOrPut(Identity(config)) {
			val m = io.github.psd2live.document.settings.RigModules
			fun on(module: io.github.psd2live.document.settings.RigModule) = m.builds(module, config, recipeSubject)
			fun value(module: io.github.psd2live.document.settings.RigModule, knob: String) = config.recipe.value(module.id, knob) / 100f
			val options = io.github.psd2live.core.fit.MouthOptions(
				early = config.recipe.baseValue("mouth", "early") / 100f, formStrength = config.recipe.baseValue("mouth", "form") / 100f,
				curve = if (config.mouthShape == "custom") config.mouthCurve else MouthCurve.preset(config.mouthShape),
				exactClose = config.mouthOutlineEnabled,
				vowels = on(m.MOUTH_VOWEL), capture = on(m.MOUTH_CAPTURE),
				jaw = on(m.MOUTH_JAW), jawShare = value(m.MOUTH_JAW, "share"),
				depth = on(m.MOUTH_DEPTH), depthAmount = value(m.MOUTH_DEPTH, "depth"),
				spring = on(m.MOUTH_SPRING), tongue = on(m.MOUTH_TONGUE), inside = config.recipe.baseValue("mouth", "inside") / 100f,
				reach = config.recipe.baseValue("mouth", "reach") / 100f, teethWiden = config.recipe.baseValue("mouth", "teeth") / 100f,
				narrow = config.recipe.baseValue("mouth", "narrow") / 100f)
			val mouth = analysis.layers.firstOrNull { it.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && it.semantic.role == null && it.opaquePixels > 0 }
			val space = mouth?.let { headSpaceFor(it, config) }
			val toRig = { x: Float, y: Float -> space?.toAligned(x, y) ?: (x to y) }
			val level = fittedEyes(config)?.fitting?.level ?: sourceEyes(space).level
			val drawn = sourceFit("mouth", listOf(analysis.layers, level, space)) {
                io.github.psd2live.core.fit.MouthFitting.fit(analysis.layers, level, toRig)
            }
			val result = io.github.psd2live.core.fit.MouthFitting.Result(drawn.fit?.moved(rigMoves(config, "mouth", toRig)), drawn.reason, drawn.layers)
			val source = result.fit?.let { io.github.psd2live.algorithms.binding.MouthSourceContext(it, options, sourceFit("mouth line width", listOf(it, analysis.layers, space)) {
                io.github.psd2live.core.fit.MouthFitting.lineWidth(it, analysis.layers, toRig)
            }) }
			val rig = source?.rig()
			io.github.psd2live.core.fit.FittedMouth(result, rig, rig?.let { chinDepth(it, config) } ?: 0.6f, analysis.layers, source)
		}
	}

	/**
	 * How far down the face its bottom reaches below the mouth, in the mouth's frame: where the jaw's drop is
	 * whole. A quarter of the face's height below the corners when the face can not be read.
	 */
	private fun chinDepth(rig: io.github.psd2live.algorithms.binding.MouthRig, config: PipelineConfig): Float {
		val face = analysis.layers.filter { it.semantic.tag == SemanticTag.FACE && it.opaquePixels > 0 }.maxByOrNull { it.opaquePixels }
			?: return 0.6f
		val space = headSpaceFor(face, config)
		val raster = face.source.raster; val bounds = face.source.bounds
		RigBuildProfile.count("source fitting: mouth chin requests")
		return sourceFit("mouth chin", listOf(raster, bounds, space, rig.fit)) {
			var deepest = 0f
			for (y in 0 until raster.height step 2) for (x in 0 until raster.width step 2) {
				if ((raster.rgba[(y * raster.width + x) * 4 + 3].toInt() and 0xff) < 128) continue
				val canvasX = bounds.left + x * bounds.width / raster.width.toFloat()
				val canvasY = bounds.top + y * bounds.height / raster.height.toFloat()
				val (rx, ry) = space?.toAligned(canvasX, canvasY) ?: (canvasX to canvasY)
				val (u, v) = rig.fit.toMouth(rx, ry)
				if (u in 0f..1f && v > deepest) deepest = v
			}
			deepest.coerceIn(0.2f, 3f)
		}
	}

	private val fittedBrows = java.util.concurrent.ConcurrentHashMap<Identity, Map<Side, io.github.psd2live.core.fit.BrowRig>>()

	/** The brows of the `brow/fitted` base under [config], by side; empty when the recipe builds the brows another way. */
	fun fittedBrows(config: PipelineConfig): Map<Side, io.github.psd2live.core.fit.BrowRig> {
		if (config.recipe.base("brow") !== io.github.psd2live.document.settings.RigModules.BROW_FITTED) return emptyMap()
		return fittedBrows.getOrPut(Identity(config)) {
			val m = io.github.psd2live.document.settings.RigModules
			val options = io.github.psd2live.core.fit.BrowOptions(
				shape = m.builds(m.BROW_SHAPE, config, recipeSubject), shapeStrength = config.recipe.value(m.BROW_SHAPE.id, "strength") / 100f,
				blink = m.builds(m.BROW_BLINK, config, recipeSubject), blinkDip = config.recipe.value(m.BROW_BLINK.id, "dip") / 100f,
				spring = m.builds(m.BROW_SPRING, config, recipeSubject))
			val lift = config.recipe.baseValue("brow", "lift") / 100f
			val (fits, eyes) = fittedBrowMeasurements(config)
			fits.mapValues { (side, fit) ->
				// The brow travels about half the height of the eye below it; without a fitted eye, a quarter of its length.
				val travel = eyes?.rigs?.get(side)?.let { it.opening * it.fit.width * lift } ?: (fit.length * 0.25f * lift / 0.45f)
				io.github.psd2live.core.fit.BrowRig(fit, travel, options)
			}
		}
	}

	/** Capture corrected source measurements independently of brow motion options and lift. */
	fun fittedBrowMeasurements(config: PipelineConfig): Pair<Map<Side, io.github.psd2live.core.fit.BrowFit>, io.github.psd2live.core.fit.FittedEyes?> {
		val brows = analysis.layers.filter { it.semantic.tag == SemanticTag.EYEBROW && it.opaquePixels > 0 && it.semantic.role == null && it.semantic.side != Side.NONE }
		val space = brows.firstOrNull()?.let { headSpaceFor(it, config) }
		val toRig = { x: Float, y: Float -> space?.toAligned(x, y) ?: (x to y) }
		val eyes = fittedEyes(config)
		val level = eyes?.fitting?.level ?: sourceEyes(space).level
		val fits = brows.groupBy { it.semantic.side }.mapNotNull { (side, layers) ->
			val layer = layers.filterNot { PartRoles.isAuthoredBrowCover(it.source.name) }
				.ifEmpty { layers }.maxBy { it.opaquePixels }
			val fit = sourceFit("brows", listOf(layer, level, faceRig.centerX, space)) {
				io.github.psd2live.core.fit.fitBrow(layer, level, faceRig.centerX, toRig)
			}?.moved(rigMoves(config, if (side == Side.LEFT) "brow.L" else "brow.R", toRig)) ?: return@mapNotNull null
			side to fit
		}.toMap()
		return fits to eyes
	}

	/** Replace only artwork while keeping every existing deformer and normalization frame. */
	fun withArtwork(input: PipelineAnalysis): RigContext = RigContext(
		analysis = input.copy(
			layers = input.layers.filter { it.source !is MouthLipLayer },
			anchors = analysis.anchors,
			calibration = analysis.calibration,
		),
		character = character,
		head = head,
		face = face,
		frontHair = frontHair,
		backHair = backHair,
		headSpace = headSpace,
		faceRig = faceRig,
		eyeWhiteLayers = eyeWhiteLayers,
		frameByDeformer = frameByDeformer,
		pairedParentByLayerId = pairedParentByLayerId,
		skeletonEnabled = skeletonEnabled,
		deformersEnabled = deformersEnabled,
		deformers = deformers,
		stance = stance,
		bodyFrame = bodyFrame,
        sharedStages = sharedStages,
		sourceMeasurementsOnly = sourceMeasurementsOnly,
	)

	/** Keep the same numeric observations, adding only static parent/frame metadata for skin. */
	fun withSourceSkinFrames(frames: Map<String, Bounds>, parents: Map<String, Pair<DeformerId, Bounds>>): RigContext {
		require(!deformersEnabled && deformers.isEmpty() && !skeletonEnabled)
		return RigContext(analysis, character, head, face, frontHair, backHair, headSpace, faceRig, eyeWhiteLayers,
			frameByDeformer + frames, parents, skeletonEnabled = false, deformersEnabled = false,
			deformers = emptyList(), stance = stance, bodyFrame = bodyFrame, sharedStages = sharedStages,
			sourceMeasurementsOnly = true)
	}
	/** The layer expressed in the coordinate system its mesh and its keyforms are authored in. */
	fun rigLayer(layer: ClassifiedLayer): ClassifiedLayer =
		if (skeletonEnabled && layer.semantic.tag in SkeletonAutoBuilder.limbTags) layer
		else RigBuilder.riggedLayerIn(layer, analysis.anchors, headSpace)

	/**
	 * The space head layers are aligned into, or null when the layer stays in canvas space. A layer an
	 * override re-parents is aligned by where it hangs - under the head rotation or not - since the head
	 * deformers' frames are aligned and the others' are not, whatever the layer depicts.
	 */
	fun headSpaceFor(layer: ClassifiedLayer, config: PipelineConfig): HeadCoordinateSpace? {
		if ((!deformersEnabled && !sourceMeasurementsOnly) || skeletonEnabled && layer.semantic.tag in SkeletonAutoBuilder.limbTags) return null
		val head = if (config.parentOverrides.containsKey(layer.source.id.raw)) underHeadRotation(parentAndFrame(layer, config).first, config)
			else RigBuilder.inferredGroup(layer, analysis.anchors) == LayerGroup.HEAD
		return if (head) headSpace else null
	}

	private fun underHeadRotation(parentId: DeformerId?, config: PipelineConfig): Boolean {
		var id = parentId?.raw ?: return false
		val seen = HashSet<String>()
		while (seen.add(id)) {
			if (id == RigBuilder.headRotationId.raw) return true
			id = deformers.firstOrNull { it.id.raw == id }?.parent?.raw ?: return false
		}
		return false
	}

	/**
	 * The deformer [layer] hangs under and the frame that deformer was fitted to. An override
	 * re-parents the layer and may name an ancestor warp the user created; everything else takes
	 * the automatically paired deformer, or the parent its semantic tag implies.
	 */
	fun parentAndFrame(layer: ClassifiedLayer, config: PipelineConfig): Pair<DeformerId?, Bounds> {
		if (sourceMeasurementsOnly) require(layer.semantic.tag in setOf(SemanticTag.FACE, SemanticTag.NOSE,
			SemanticTag.EARS, SemanticTag.FACE_DETAIL)) { "Source skin framing cannot bind ${layer.semantic.tag}" }
		val paired = pairedParentByLayerId[layer.source.id.raw] ?: inferredParentAndFrame(layer, config)
		if (!config.parentOverrides.containsKey(layer.source.id.raw)) return paired
		val parentId = config.parentOverrides[layer.source.id.raw]
			?.takeIf { it.isNotBlank() && !it.equals("root", true) }
			?.let(::DeformerId)
			?: return null to character
		return parentId to (resolveFrame(parentId, config) ?: error("Unknown parent coordinate frame: ${parentId.raw}"))
	}

	/**
	 * The frame a deformer normalizes its children against, or null when this rig has none for it.
	 * A deformer the user created has no frame of its own here, so its children inherit the nearest
	 * ancestor that does; a deformer from somewhere other than [build] - an imported rig's - inherits
	 * nothing, and the caller has to recover the frame from the geometry it is replacing.
	 */
	fun resolveFrame(parentId: DeformerId, config: PipelineConfig): Bounds? {
		// The head rotation's children are head-aligned pixels from its pivot, as the head container's lattice is.
		if (parentId == RigBuilder.headRotationId && (sourceMeasurementsOnly || deformers.any { it.id == RigBuilder.headRotationId && it is Deformer.Rotation }))
			return Bounds(faceRig.centerX, faceRig.mouthLineY, faceRig.centerX + 1f, faceRig.mouthLineY + 1f)
		var id = parentId.raw
		val seen = mutableSetOf<String>()
		while (id !in frameByDeformer && seen.add(id)) {
			// The torso bend is an identity lattice over the breath warp; a bone's rotation takes the canvas.
			if (id.startsWith("DeformSkelTorso")) return bodyFrame
			if (id.startsWith("DeformSkel") || config.rigEdits.skeleton?.bones?.any { it.deformerId == id } == true) {
				return character
			}
			return null
		}
		return frameByDeformer[id]
	}

	private fun inferredParentAndFrame(layer: ClassifiedLayer, config: PipelineConfig): Pair<DeformerId, Bounds> =
		RigBuilder.defaultParentAndFrame(layer, faceRig, analysis.anchors, character, head, face, frontHair, backHair,
			config.rigEdits.skeleton?.enabled == true, stance.legsFrame.takeIf { deformersEnabled || sourceMeasurementsOnly }, bodyFrame)
}

/**
 * Derives the rig context of [inputAnalysis].
 *
 * Call it once per rig build and keep the result: two contexts derived from different analyses
 * describe the same deformers' frames only while every layer bound that feeds them is unchanged.
 */
/** One feature handle where it sits on the canvas ([io.github.psd2live.document.settings.FeatureHandles]). */
data class FeatureHandle(val feature: String, val handle: String, val x: Float, val y: Float)

/**
 * The feature handles of [analysis] under [config], on the canvas: the fitted eyes', brows' and mouth's, moved as the
 * recipe moves them. Empty for features the recipe does not fit.
 */
internal fun RigBuilder.featureHandlesImpl(analysis: PipelineAnalysis, config: PipelineConfig) : List<FeatureHandle> {
	val context = rigContext(analysis, config)
	fun canvas(layer: ClassifiedLayer?, point: Pair<Float, Float>): Pair<Float, Float> =
		layer?.let { context.headSpaceFor(it, config) }?.toCanvas(point.first, point.second) ?: point
	val eyeLayer = analysis.layers.firstOrNull { it.semantic.tag == SemanticTag.EYEWHITE && it.opaquePixels > 0 }
	val mouthLayer = analysis.layers.firstOrNull { it.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && it.semantic.role == null && it.opaquePixels > 0 }
	val browLayer = analysis.layers.firstOrNull { it.semantic.tag == SemanticTag.EYEBROW && it.opaquePixels > 0 }
	fun handles(feature: String, layer: ClassifiedLayer?, points: Map<String, Pair<Float, Float>>) = points.map { (handle, p) ->
		val (x, y) = canvas(layer, p); FeatureHandle(feature, handle, x, y)
	}
	return context.fittedEyes(config)?.rigs.orEmpty().flatMap { (side, rig) ->
		handles(if (side == Side.LEFT) "eye.L" else "eye.R", eyeLayer, rig.fit.handles())
	} + context.fittedBrows(config).flatMap { (side, rig) ->
		handles(if (side == Side.LEFT) "brow.L" else "brow.R", browLayer, rig.fit.handles())
	} + context.fittedMouth(config)?.rig?.let { handles("mouth", mouthLayer, it.fit.handles()) }.orEmpty()
}

internal fun RigBuilder.rigContextImpl(inputAnalysis: PipelineAnalysis, config: PipelineConfig, meshCache: PreviewMeshCache?, neutralScaffold: Boolean) : RigContext {
	val resolution = PrimitiveResolution.of(config.rigEdits)
	val analysis = RigBuildProfile.stage("context: mesh footprints + anchors") { meshFramedAnalysis(inputAnalysis.copy(
		layers = resolution.aggregates(inputAnalysis.layers.filter { it.source !is MouthLipLayer }),
	), config, meshCache, resolution) }
	val layout = analysis.calibration ?: analysis
	val scaffold = scaffold(analysis, config, stagesOf(meshCache), neutralScaffold)
	// The eye whites carry their layers, which a reused scaffold must not hand out from an older analysis.
	val eyeWhiteLayers = layout.layers.map { it.riggedIn(layout.anchors, scaffold.faceRig.coordinateSpace) }
		.filter { it.semantic.tag == SemanticTag.EYEWHITE && it.opaquePixels > 0 }
	return RigContext(
		analysis,
		scaffold.character,
		scaffold.head,
		scaffold.face,
		scaffold.frontHair,
		scaffold.backHair,
		scaffold.faceRig.coordinateSpace,
		scaffold.faceRig,
		eyeWhiteLayers,
		scaffold.frameByDeformer,
		scaffold.deformers.pairedParentByLayerId,
		config.rigEdits.skeleton?.enabled == true,
		scaffold.deformersEnabled,
		scaffold.deformers.deformers,
		scaffold.stance,
		scaffold.bodyFrame,
        stagesOf(meshCache),
	)
}

/**
 * Source-skin observation path. Native frame measurements are retained, but animated
 * scaffold construction is skipped. Static pair identities use the frozen allocator over the complete
 * source inventory, in source order. Its identity lattices are discarded, not serialized as motion.
 * Only Spring v10, Cheek v5 and Gloom v5 source capture uses this path; ordinary rig contexts are unchanged.
 */
/**
 * What a rig derives from its mesh-framed analysis before any mesh: the frames, the face rig, the body's
 * stance and frame and the deformers. It reads only the layers' metadata (roles, names, order, footprints),
 * the anchors and the settings, never their pixels. The frames are cheap and derived every build; the
 * deformers are a stage of their own ([DeformerKey]).
 */
internal class Scaffold(
	val character: Bounds,
	val head: Bounds,
	val face: Bounds,
	val frontHair: Bounds?,
	val backHair: Bounds?,
	val faceRig: NinePoseFaceRig,
	val deformersEnabled: Boolean,
	val stance: BodyStance,
	val bodyFrame: Bounds,
	val deformers: DeformerBuildResult,
	val frameByDeformer: Map<String, Bounds>,
)

internal fun RigBuilder.scaffold(analysis: PipelineAnalysis, config: PipelineConfig, stages: RigStageCache?, neutralScaffold: Boolean) : Scaffold {
	val faceStart = System.nanoTime()
	val character = analysis.anchors.character
	val layout = analysis.calibration ?: analysis
	val faceRig = NinePoseFaceRig.from(layout, config.rigTuning)
	val headSpace = faceRig.coordinateSpace
	val rigLayerById = analysis.layers.associate { layer ->
		layer.source.id.raw to layer.riggedIn(analysis.anchors, headSpace)
	}
	val layoutRigLayers = layout.layers.map { it.riggedIn(layout.anchors, headSpace) }
	val headCandidates = layout.layers
		.filter { inferredGroup(it, analysis.anchors) == LayerGroup.HEAD && it.opaquePixels > 0 }
		.map { it.inHeadSpace(headSpace) }
	val head = if (headCandidates.isEmpty()) faceRig.face else headCandidates.map { it.bounds }.reduce(Bounds::union).expanded(0.025f)
	val faceCandidates = layoutRigLayers.filter { it.semantic.tag in faceTags && it.opaquePixels > 0 }
	val face = (faceCandidates.map { it.bounds } + faceRig.face)
		.reduce(Bounds::union)
		.expanded(0.025f)
	val frontHairCandidates = layoutRigLayers.filter { it.semantic.tag == SemanticTag.FRONT_HAIR && it.opaquePixels > 0 }
	val backHairCandidates = layoutRigLayers.filter { it.semantic.tag == SemanticTag.BACK_HAIR && it.opaquePixels > 0 }
	val frontHair = frontHairCandidates.map { it.bounds }.takeIf { it.isNotEmpty() }?.reduce(Bounds::union)?.expanded(0.04f)
	val backHair = backHairCandidates.map { it.bounds }.takeIf { it.isNotEmpty() }?.reduce(Bounds::union)?.expanded(0.04f)

	if (RigBuildProfile.recording) RigBuildProfile.add("scaffold: face rig + frames", System.nanoTime() - faceStart)
	val bodyStart = System.nanoTime()
	val deformersEnabled = !config.meshOnly && config.generateDeformers
	val stance = BodyStanceSource.of(analysis, character, config.rigEdits.skeleton, config.bodyStrength, config.rigTuning)
	val bodyFrame = bodyFrame(analysis, stance, faceRig, character, head, face, frontHair, backHair, config.rigEdits.skeleton?.enabled == true)
	if (RigBuildProfile.recording) RigBuildProfile.add("scaffold: stance + body frame", System.nanoTime() - bodyStart)
	val deformerResult = if (deformersEnabled) stages?.get(RigStageCache.DEFORMERS, 8,
		deformerKey(analysis, rigLayerById, stance, bodyFrame, faceRig, character, head, face, frontHair, backHair, config) to neutralScaffold) {
		deformerStage(analysis, stance, bodyFrame, rigLayerById, faceRig, character, head, face, frontHair, backHair, config, neutralScaffold)
	} ?: deformerStage(analysis, stance, bodyFrame, rigLayerById, faceRig, character, head, face, frontHair, backHair, config, neutralScaffold) else {
		DeformerBuildResult(emptyList(), emptyMap(), emptyMap())
	}

	val frameByDeformer = mutableMapOf<String, Bounds>()
	frameByDeformer[bodyWarpId.raw] = bodyFrame
	frameByDeformer[BodyStance.leanWarpId] = bodyFrame
	stance.legsFrame?.let { frameByDeformer[BodyStance.legsWarpId] = it }
	frameByDeformer[breathWarpId.raw] = bodyFrame
	frameByDeformer[headRotationId.raw] = character
	frameByDeformer[headWarpId.raw] = head
	frameByDeformer[faceWarpId.raw] = face
	frameByDeformer[faceContourId.raw] = face
	frameByDeformer[featureDisplacementId.raw] = face
	for (region in faceRig.regions) {
		frameByDeformer[featureWarpId(region).raw] = region.bounds
		if (region.feature == FaceFeature.IRIS) {
			frameByDeformer[gazeWarpId(region).raw] = region.bounds
		}
	}
	frontHair?.let {
		frameByDeformer[frontHairFollowWarpId.raw] = it
		frameByDeformer[frontHairPhysicsWarpId.raw] = it
	}
	backHair?.let {
		frameByDeformer[backHairFollowWarpId.raw] = it
		frameByDeformer[backHairPhysicsWarpId.raw] = it
	}
	frameByDeformer.putAll(deformerResult.pairFrames)
	return Scaffold(character, head, face, frontHair, backHair, faceRig, deformersEnabled, stance, bodyFrame, deformerResult, frameByDeformer)
}

/** A layer's metadata: everything about it the scaffold and the mesh stages read except its pixels. */
internal data class LayerMeta(
	val id: String, val name: String, val groupPath: String, val order: Int, val sourceBounds: io.github.psd2live.document.art.LayerBounds,
	val semantic: LayerSemantic, val bounds: Bounds, val centroidX: Float, val centroidY: Float, val opaquePixels: Int,
)

/**
 * The settings a generation stage may read, and only those: the mesh, mouth, rig strength, tuning and recipe settings,
 * the generation mode and the runtime target. Everything else - the skeleton (the deformers key the part they
 * read of it themselves, [deformerSkeleton]), the journal and static edits, per-layer maps (a stage that reads one layer's entry keys it itself),
 * the generation inputs, visibility, draw orders, texture, physics, motion and export settings - is left at
 * its default, so changing it keeps the stages' outputs.
 */
internal fun RigBuilder.stageConfig(config: PipelineConfig) : PipelineConfig = PipelineConfig(
	meshOuterMargin = config.meshOuterMargin, meshEdgeMode = config.meshEdgeMode, meshEdgeWidth = config.meshEdgeWidth,
	meshMaxEdgeDistance = config.meshMaxEdgeDistance, meshInteriorDensity = config.meshInteriorDensity,
	meshFillAlgorithm = config.meshFillAlgorithm, meshSuppressBoundaryDiagonals = config.meshSuppressBoundaryDiagonals,
	meshFillParameters = config.meshFillParameters, meshUnits = config.meshUnits, meshTrace = config.meshTrace, meshWrap = config.meshWrap,
	meshAlphaCoverage = config.meshAlphaCoverage,
	alphaThreshold = config.alphaThreshold, headTurnStrength = config.headTurnStrength, bodyStrength = config.bodyStrength, rigTuning = config.rigTuning,
	recipe = config.recipe,
	meshOnly = config.meshOnly, generateDeformers = config.generateDeformers, featureDisplacementEnabled = config.featureDisplacementEnabled,
	mouthOutlineEnabled = config.mouthOutlineEnabled, mouthShape = config.mouthShape, mouthCurve = config.mouthCurve,
	mouthColor = config.mouthColor, mouthThickness = config.mouthThickness,
	hairSimulationFront = config.hairSimulationFront, hairSimulationBack = config.hairSimulationBack, runtimeTarget = config.runtimeTarget,
	rigEdits = RigEditOverlay.Empty,
)

internal fun RigBuilder.deformerStage(
	analysis: PipelineAnalysis, stance: BodyStance, bodyFrame: Bounds, rigLayerById: Map<String, ClassifiedLayer>,
	faceRig: NinePoseFaceRig, character: Bounds, head: Bounds, face: Bounds, frontHair: Bounds?, backHair: Bounds?, config: PipelineConfig, neutralScaffold: Boolean,
) : DeformerBuildResult = RigBuildProfile.stage("scaffold: deformers (built)") {
	buildDeformers(analysis, stance, bodyFrame, rigLayerById, faceRig, character, head, face, frontHair, backHair,
		PartId("PartHead"), PartId("PartFace"), PartId("PartHairFront"), PartId("PartHairBack"), PartId("PartHeadAccessories"),
		PartId("PartBody"), PartId("PartExtra"), config, neutralScaffold)
}

/**
 * What [buildDeformers] reads: the stance, the frames and the face rig by value, the anchors (a layer's
 * group and default parent), every sided layer (the paired and arm warps: its metadata and rig-space
 * bounds, in analysis order), the topwear (the torso) and the settings. A layer without a side and not
 * topwear reaches the deformers only through the frames, so its role or mesh can change and the deformers
 * stay the same instances.
 */
internal data class DeformerKey(
	val stance: String, val bodyFrame: Bounds, val character: Bounds, val head: Bounds, val face: Bounds,
	val frontHair: Bounds?, val backHair: Bounds?, val faceRig: List<Any?>, val anchors: RigAnchors,
	val sided: List<Pair<LayerMeta, Bounds>>, val topwear: List<Bounds>, val config: PipelineConfig,
	/** The part of the skeleton the deformers read ([deformerSkeleton]); the config carries none of it. */
	val skeleton: List<Any?>?, val language: String,
)

internal fun RigBuilder.deformerKey(
	analysis: PipelineAnalysis, rigLayerById: Map<String, ClassifiedLayer>, stance: BodyStance, bodyFrame: Bounds,
	faceRig: NinePoseFaceRig, character: Bounds, head: Bounds, face: Bounds, frontHair: Bounds?, backHair: Bounds?, config: PipelineConfig,
) = DeformerKey(stance.contentKey, bodyFrame, character, head, face, frontHair, backHair, faceSignature(faceRig), analysis.anchors,
	analysis.layers.filter { it.semantic.side == Side.LEFT || it.semantic.side == Side.RIGHT }
		.map { it.meta() to rigLayerById.getValue(it.source.id.raw).bounds },
	analysis.layers.filter { it.semantic.tag == SemanticTag.TOPWEAR && it.opaquePixels > 0 }.map { it.bounds },
	deformerConfig(config), deformerSkeleton(config.rigEdits.skeleton), io.github.psd2live.i18n.I18n.currentLanguage.tag)

/** Mesh-local expressions and lip artwork do not change the shared deformer scaffold. */
internal fun RigBuilder.deformerConfig(config: PipelineConfig) : PipelineConfig {
    val m = io.github.psd2live.document.settings.RigModules
    val modules = setOf(m.FACE_DEPTH_TURN.id, m.EYE_GAZE_LID.id, m.BODY_ARMS.id,
        m.OUTFIT_SKIRT.id, m.OUTFIT_RIBBONS.id, m.OUTFIT_CREATURE.id)
    return PipelineConfig(bodyStrength = config.bodyStrength, headTurnStrength = config.headTurnStrength,
        rigTuning = config.rigTuning, meshOnly = config.meshOnly,
        featureDisplacementEnabled = config.featureDisplacementEnabled,
        hairSimulationFront = config.hairSimulationFront, hairSimulationBack = config.hairSimulationBack,
        recipe = config.recipe.copy(modules = config.recipe.modules.filterKeys { it in modules }),
        rigEdits = RigEditOverlay.Empty)
}

/**
 * What [buildDeformers] reads of the skeleton: whether it is on and, through [torsoFrame], the joints of its
 * first usable upper body bone. The stance, which reads more of it, keys by its own content. Any other bone,
 * a binding, a pose or a weight keeps the deformers.
 */
internal fun RigBuilder.deformerSkeleton(skeleton: SkeletonSpec?) : List<Any?>? = skeleton?.takeIf { it.enabled }?.let { spec ->
	listOf(spec.bones.firstOrNull { it.role == BoneRole.UPPER_BODY && it.length >= 1f }?.let { listOf(it.headX, it.headY, it.tailX, it.tailY) })
}

/** The pipeline's stage cache, unless stage caching is off ([RigStageCache.enabled]). */
internal fun RigBuilder.stagesOfImpl(meshCache: PreviewMeshCache?) : RigStageCache? = meshCache?.stages?.takeIf { RigStageCache.enabled }

/** The deformer a layer's semantic tag implies, and the frame that deformer was fitted to. */
internal fun RigBuilder.defaultParentAndFrame(
	layer: ClassifiedLayer,
	faceRig: NinePoseFaceRig,
	anchors: RigAnchors,
	character: Bounds,
	head: Bounds,
	faceFrame: Bounds,
	frontHair: Bounds?,
	backHair: Bounds?,
	skeletonEnabled: Boolean = false,
	legsFrame: Bounds? = null,
	bodyFrame: Bounds = character,
) : Pair<DeformerId, Bounds> = when (layer.semantic.tag) {
	SemanticTag.FACE -> faceContourId to faceFrame
	SemanticTag.IRIDES -> faceRig.regionFor(FaceFeature.IRIS, layer.semantic.side)?.let { gazeWarpId(it) to it.bounds }
		?: (faceWarpId to faceFrame)
	SemanticTag.EYEWHITE, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE ->
		faceRig.regionFor(FaceFeature.EYE, layer.semantic.side)?.let { featureWarpId(it) to it.bounds } ?: (faceWarpId to faceFrame)
	SemanticTag.EYEBROW -> faceRig.regionFor(FaceFeature.BROW, layer.semantic.side)?.let { featureWarpId(it) to it.bounds }
		?: (faceWarpId to faceFrame)
	SemanticTag.NOSE -> faceRig.regionFor(FaceFeature.NOSE, layer.semantic.side)?.let { featureWarpId(it) to it.bounds }
		?: (faceWarpId to faceFrame)
	SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN, SemanticTag.MOUTH_CLOSE,
	SemanticTag.TOOTH_T, SemanticTag.TOOTH_B, SemanticTag.TONGUE ->
		faceRig.regionFor(FaceFeature.MOUTH, layer.semantic.side)?.let { featureWarpId(it) to it.bounds } ?: (faceWarpId to faceFrame)
	SemanticTag.EARS, SemanticTag.EARWEAR -> faceRig.regionFor(FaceFeature.EAR, layer.semantic.side)?.let { featureWarpId(it) to it.bounds }
		?: (faceWarpId to faceFrame)
	SemanticTag.FRONT_HAIR -> frontHair?.let { frontHairPhysicsWarpId to it } ?: (headWarpId to head)
	SemanticTag.BACK_HAIR -> backHair?.let { backHairPhysicsWarpId to it } ?: (headWarpId to head)
	// The legs stand on the floor apart from the body: nothing that moves the body reaches the feet.
	SemanticTag.LEGWEAR, SemanticTag.FOOTWEAR -> legsFrame?.let { DeformerId(BodyStance.legsWarpId) to it } ?: (breathWarpId to bodyFrame)
	else -> when {
		layer.semantic.tag in faceTags -> faceWarpId to faceFrame
		inferredGroup(layer, anchors) == LayerGroup.HEAD && !(skeletonEnabled && layer.semantic.tag in SkeletonAutoBuilder.limbTags) ->
			headWarpId to head
		else -> breathWarpId to bodyFrame
	}
}

/**
 * The frame the body warps span: every part that hangs on the breath warp - the torso and its clothes,
 * the arms, a skirt, a tail - with the torso itself and the neck the head turns on, never the head, its
 * hair or the legs. A rotation passes on only its pivot, so the head needs nothing of it but the neck.
 */
internal fun RigBuilder.bodyFrame(
	analysis: PipelineAnalysis,
	stance: BodyStance,
	faceRig: NinePoseFaceRig,
	character: Bounds,
	head: Bounds,
	face: Bounds,
	frontHair: Bounds?,
	backHair: Bounds?,
	skeletonEnabled: Boolean,
) : Bounds {
	val torso = stance.torso
	val parts = analysis.layers.filter { layer ->
		layer.opaquePixels > 0 && defaultParentAndFrame(layer, faceRig, analysis.anchors, character, head, face, frontHair, backHair,
			skeletonEnabled, stance.legsFrame).first == breathWarpId
	}.map { it.bounds }
	val pivotY = faceRig.coordinateSpace.toCanvas(faceRig.centerX, faceRig.mouthLineY).second
	val neck = Bounds(torso.centerX - torso.halfWidth, minOf(pivotY, torso.shoulderY) - torso.length * 0.1f,
		torso.centerX + torso.halfWidth, torso.waistY)
	val union = (parts + neck).reduce(Bounds::union)
	val padX = union.width * 0.04f
	val padY = union.height * 0.03f
	return Bounds(union.left - padX, union.top - padY, union.right + padX, union.bottom + padY)
}

internal fun RigBuilder.scaffoldStandingImpl(stance: BodyStance) : ScaffoldBody.Standing? = stance.legsFrame?.let { frame ->
    ScaffoldBody.Standing(frame, stance.legs.map { leg ->
        ScaffoldBody.Leg(ScaffoldBody.Joint(leg.hipX, leg.hipY), ScaffoldBody.Joint(leg.kneeX, leg.kneeY),
            ScaffoldBody.Joint(leg.ankleX, leg.ankleY), leg.floorY)
    }, stance.tuning.kneesInRest.toDouble())
}

internal fun RigBuilder.scaffoldHeadInputImpl(body: Bounds, head: Bounds, face: Bounds, rig: NinePoseFaceRig, front: Bounds?, back: Bounds?, displacement: Boolean, frontSway: Boolean, backSway: Boolean) : ScaffoldHead.Input {
    val pivot = rig.coordinateSpace.toCanvas(rig.centerX, rig.mouthLineY)
    return ScaffoldHead.Input(body, head, face, ScaffoldHead.Point(rig.centerX, rig.mouthLineY),
        ScaffoldHead.Point(pivot.first, pivot.second), rig.initialAngleZ, displacement,
        rig.regions.map { region ->
            val side = tr("side.${region.side.name.lowercase()}")
            val feature = tr("model.feature.${region.feature.name.lowercase()}")
            ScaffoldHead.Region(ScaffoldHead.Feature.valueOf(region.feature.name), region.side, region.bounds,
                if (region.side == Side.NONE) feature else tr("model.feature.name", side, feature),
                if (region.feature == FaceFeature.IRIS) tr("model.deformer.gaze", side) else null)
        }, front?.let { ScaffoldHead.Hair(it, frontSway) }, back?.let { ScaffoldHead.Hair(it, backSway) })
}

/** Existing semantic branches a Layout-only preview can try, from most specific to broadest. */
internal fun RigBuilder.layoutPreviewParentsImpl(analysis: PipelineAnalysis, config: PipelineConfig, layers: List<ClassifiedLayer>) : Map<String, List<DeformerId>> {
	val measured = scaffold(analysis, config.copy(generateDeformers = false), stages = null, neutralScaffold = true)
	val anchors = analysis.anchors
	return layers.associate { layer ->
		val (preferred, _) = defaultParentAndFrame(layer, measured.faceRig, anchors, measured.character,
			measured.head, measured.face, measured.frontHair, measured.backHair, config.rigEdits.skeleton?.enabled == true,
			measured.stance.legsFrame, measured.bodyFrame)
		val fallback = when {
			layer.semantic.tag in faceTags -> listOf(faceWarpId, headWarpId, headRotationId)
			inferredGroup(layer, anchors) == LayerGroup.HEAD -> listOf(headWarpId, headRotationId)
			layer.semantic.tag in setOf(SemanticTag.LEGWEAR, SemanticTag.FOOTWEAR) -> listOf(DeformerId(BodyStance.legsWarpId))
			else -> listOf(breathWarpId, DeformerId(BodyStance.leanWarpId), bodyWarpId)
		}
		layer.source.id.raw to (listOf(preferred) + fallback).distinct()
	}
}
