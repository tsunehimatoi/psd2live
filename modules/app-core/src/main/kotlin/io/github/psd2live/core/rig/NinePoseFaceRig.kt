/**
 * Nine-pose (AngleX x AngleY) face deformation model computing low-frequency
 * surface roll and per-feature perspective corrections.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.binding.LegacyFaceMotion
import io.github.psd2live.algorithms.binding.LegacyFaceTuning
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.algorithms.binding.Bounds as BindingBounds
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import kotlin.math.max
import io.github.psd2live.document.settings.RigTuning

/** Semantic regions that receive a second, feature-specific pass after the face-surface warp. */
enum class FaceFeature {
	EYE,
	IRIS,
	BROW,
	NOSE,
	MOUTH,
	EAR,
}

data class FaceRegion(
	val feature: FaceFeature,
	val side: Side,
	val bounds: Bounds,
)

/**
 * Nine-pose (AngleX × AngleY = 3 × 3) face model.
 *
 * This is deliberately not a camera projection.  It implements the hand-rigging decomposition
 * documented by the user: surface position (T), asymmetric volume (V), view-dependent redraw (S),
 * and an explicit corner interaction term Cxy.  The global surface supplies the low-frequency face
 * latitude/longitude motion; child feature deformers add the high-frequency drawing corrections.
 */
class NinePoseFaceRig(
	val face: Bounds,
	val centerX: Float,
	val centerY: Float,
	val radiusX: Float,
	val radiusY: Float,
	val eyeLineY: Float,
	val noseLineY: Float,
	val mouthLineY: Float,
	val chinX: Float,
	val chinY: Float,
	val regions: List<FaceRegion>,
	val coordinateSpace: HeadCoordinateSpace = HeadCoordinateSpace.Identity,
	/** How far the turn and the tilt move the face and each feature. */
	val tuning: RigTuning = RigTuning(),
) {
	val initialAngleZ: Float get() = coordinateSpace.angleDegrees
	private val legacyMotion = LegacyFaceMotion(centerX, centerY, radiusX, radiusY, tuning.toLegacyFaceTuning())

	companion object {
		val angleXKeys = floatArrayOf(-30f, 0f, 30f)
		val angleYKeys = floatArrayOf(-20f, 0f, 20f)

		fun from(analysis: PipelineAnalysis, tuning: RigTuning = RigTuning()): NinePoseFaceRig {
			val initialAngleZ = HeadOrientationEstimator.estimate(analysis.layers, analysis.anchors.face)
			val coordinateSpace = HeadCoordinateSpace(
				initialAngleZ,
				analysis.anchors.faceCenterX,
				analysis.anchors.faceCenterY,
			)
			val nonEmpty = analysis.layers.filter { it.opaquePixels > 0 }.map { layer ->
				val center = coordinateSpace.toAligned(layer.centroidX, layer.centroidY)
				layer.copy(
					bounds = coordinateSpace.boundsToAligned(layer.bounds),
					centroidX = center.first,
					centroidY = center.second,
				)
			}
			val face = coordinateSpace.boundsToAligned(analysis.anchors.face)

			fun unionOrNull(layers: List<ClassifiedLayer>): Bounds? =
				layers.map { it.bounds }.takeIf { it.isNotEmpty() }?.reduce(Bounds::union)

			fun groupedRegions(feature: FaceFeature, layers: List<ClassifiedLayer>, padding: Float): List<FaceRegion> =
				layers.groupBy { it.semantic.side }.map { (side, grouped) ->
					FaceRegion(feature, side, grouped.map { it.bounds }.reduce(Bounds::union).expanded(padding))
				}

			val irisLayers = nonEmpty.filter { it.semantic.tag == SemanticTag.IRIDES }
			val eyeBaseLayers = nonEmpty.filter {
				it.semantic.tag in setOf(SemanticTag.EYEWHITE, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE)
			}
			val eyeSeed = if (eyeBaseLayers.isNotEmpty()) eyeBaseLayers else irisLayers
			val baseEyeRegions = eyeSeed.groupBy { it.semantic.side }.map { (side, grouped) ->
				val sameSideIris = irisLayers.filter { iris ->
					iris.semantic.side == side || (side == Side.NONE && eyeSeed.none { it.semantic.side != Side.NONE })
				}
				val bounds = (grouped + sameSideIris).distinctBy { it.source.id.raw }.map { it.bounds }.reduce(Bounds::union)
				FaceRegion(FaceFeature.EYE, side, bounds.expanded(0.18f))
			}
			val irisRegions = groupedRegions(FaceFeature.IRIS, irisLayers, 0.28f)
			// An unsided iris still needs a real eye frame if the user skips naming/splitting.
			// regionFor() can synthesize this union, but a synthesized-only frame leaves the
			// iris warp pointing at a deformer that neither the native nor shared scaffold emits.
			val eyeRegions = if (irisRegions.any { it.side == Side.NONE } &&
				baseEyeRegions.isNotEmpty() && baseEyeRegions.none { it.side == Side.NONE }) {
				baseEyeRegions + FaceRegion(FaceFeature.EYE, Side.NONE, baseEyeRegions.map { it.bounds }.reduce(Bounds::union))
			} else baseEyeRegions
			val browRegions = groupedRegions(
				FaceFeature.BROW,
				nonEmpty.filter { it.semantic.tag == SemanticTag.EYEBROW },
				0.22f,
			)
			val noseRegions = groupedRegions(
				FaceFeature.NOSE,
				nonEmpty.filter { it.semantic.tag == SemanticTag.NOSE },
				0.30f,
			)
			val mouthRegions = groupedRegions(
				FaceFeature.MOUTH,
				nonEmpty.filter { it.semantic.tag in CharacterAnalyzer.MOUTH_TAGS },
				0.22f,
			)
			val earRegions = groupedRegions(
				FaceFeature.EAR,
				nonEmpty.filter { it.semantic.tag == SemanticTag.EARS || it.semantic.tag == SemanticTag.EARWEAR },
				0.12f,
			)
			val regions = eyeRegions + irisRegions + browRegions + noseRegions + mouthRegions + earRegions

			val pairedEyes = eyeRegions.filter { it.side != Side.NONE }
			val eyeBounds = unionOrNull(eyeSeed + irisLayers)
			val eyeCenterX = when {
				pairedEyes.size >= 2 -> pairedEyes.map { it.bounds.centerX }.average().toFloat()
				eyeBounds != null -> eyeBounds.centerX
				else -> coordinateSpace.toAligned(analysis.anchors.faceCenterX, analysis.anchors.faceCenterY).first
			}
			val eyeLineY = eyeBounds?.centerY ?: (face.top + face.height * 0.38f)
			val noseBounds = unionOrNull(nonEmpty.filter { it.semantic.tag == SemanticTag.NOSE })
			val mouthBounds = unionOrNull(nonEmpty.filter { it.semantic.tag in CharacterAnalyzer.MOUTH_TAGS })
			val mouthLineY = mouthBounds?.centerY ?: (face.top + face.height * 0.70f)
			val noseLineY = noseBounds?.centerY ?: (eyeLineY + (mouthLineY - eyeLineY) * 0.52f)
			// A hand-rigged face turns around its eye/nose cage, not the alpha centroid of the skin.
			val centerX = when {
				noseBounds != null -> eyeCenterX * 0.72f + noseBounds.centerX * 0.28f
				mouthBounds != null -> eyeCenterX * 0.82f + mouthBounds.centerX * 0.18f
				else -> eyeCenterX
			}.coerceIn(face.left + face.width * 0.30f, face.right - face.width * 0.30f)
			val centerY = (eyeLineY + (mouthLineY - eyeLineY) * 0.38f)
				.coerceIn(face.top + face.height * 0.30f, face.top + face.height * 0.58f)
			val radiusX = max(centerX - face.left, face.right - centerX).coerceAtLeast(1f)
			val radiusY = max(centerY - face.top, face.bottom - centerY).coerceAtLeast(1f)
			val chinX = when {
				mouthBounds != null -> centerX * 0.68f + mouthBounds.centerX * 0.32f
				else -> centerX
			}
			return NinePoseFaceRig(
				face = face,
				centerX = centerX,
				centerY = centerY,
				radiusX = radiusX,
				radiusY = radiusY,
				eyeLineY = eyeLineY,
				noseLineY = noseLineY,
				mouthLineY = mouthLineY,
				chinX = chinX,
				chinY = face.bottom,
				regions = regions,
				coordinateSpace = coordinateSpace,
				tuning = tuning,
			)
		}
	}

	fun regionFor(feature: FaceFeature, side: Side): FaceRegion? {
		val candidates = regions.filter { it.feature == feature }
		return candidates.firstOrNull { it.side == side }
			?: candidates.firstOrNull { it.side == Side.NONE }
			?: if (side == Side.NONE && candidates.isNotEmpty()) {
				FaceRegion(feature, Side.NONE, candidates.map { it.bounds }.reduce(Bounds::union))
			} else null
	}

	/** Low-frequency facial surface: horizontal/vertical budget redistribution plus Cxy. */
	fun surfacePoint(canvasX: Float, canvasY: Float, angleX: Float, angleY: Float, strength: Float): Pair<Float, Float> =
		legacyMotion.surfacePoint(canvasX, canvasY, angleX, angleY, strength)

	/** High-frequency per-feature correction in pixels, evaluated at one local lattice point. */
	fun featureOffset(
		feature: FaceFeature,
		region: Bounds,
		u: Float,
		v: Float,
		angleX: Float,
		angleY: Float,
		strength: Float,
	): Pair<Float, Float> = legacyMotion.featureOffset(
		feature.toScaffoldFeature(),
		region.toBindingBounds(),
		u,
		v,
		angleX,
		angleY,
		strength,
	)

	fun earOpacity(region: Bounds, angleX: Float, strength: Float): Float =
		legacyMotion.earOpacity(region.toBindingBounds(), angleX, strength)

	private fun FaceFeature.toScaffoldFeature(): ScaffoldHead.Feature = when (this) {
		FaceFeature.EYE -> ScaffoldHead.Feature.EYE
		FaceFeature.IRIS -> ScaffoldHead.Feature.IRIS
		FaceFeature.BROW -> ScaffoldHead.Feature.BROW
		FaceFeature.NOSE -> ScaffoldHead.Feature.NOSE
		FaceFeature.MOUTH -> ScaffoldHead.Feature.MOUTH
		FaceFeature.EAR -> ScaffoldHead.Feature.EAR
	}

	private fun Bounds.toBindingBounds(): BindingBounds = BindingBounds(left, top, right, bottom)

	private fun RigTuning.toLegacyFaceTuning(): LegacyFaceTuning = LegacyFaceTuning(
		faceTurn = faceTurn,
		faceTurnBase = faceTurnBase,
		faceTilt = faceTilt,
		faceLift = faceLift,
		faceArch = faceArch,
		faceCorner = faceCorner,
		faceOutsideFollow = faceOutsideFollow,
		yawEase = yawEase,
		pitchEase = pitchEase,
		featurePlane = featurePlane,
		headShellTurn = headShellTurn,
		headShellCrown = headShellCrown,
		headShellTilt = headShellTilt,
		faceContour = faceContour,
		faceLeanDown = faceLeanDown,
		faceLeanUp = faceLeanUp,
		displacementShift = displacementShift,
		displacementNarrow = displacementNarrow,
		displacementTilt = displacementTilt,
		displacementTwist = displacementTwist,
		eyeFarShrink = eyeFarShrink,
		eyeNearGrow = eyeNearGrow,
		eyeShift = eyeShift,
		eyeTilt = eyeTilt,
		eyeLidCurve = eyeLidCurve,
		eyeTiltStretch = eyeTiltStretch,
		irisShift = irisShift,
		irisKeepWidth = irisKeepWidth,
		irisTilt = irisTilt,
		browFarShrink = browFarShrink,
		browNearGrow = browNearGrow,
		browShift = browShift,
		browTilt = browTilt,
		mouthShift = mouthShift,
		mouthCornerLag = mouthCornerLag,
		mouthNearLag = mouthNearLag,
		mouthTurnArch = mouthTurnArch,
		mouthTilt = mouthTilt,
		noseShift = noseShift,
		noseTilt = noseTilt,
		earFade = earFade,
		earFarShrink = earFarShrink,
		earShift = earShift,
		frontHairTurn = frontHairTurn,
		frontHairTilt = frontHairTilt,
		frontHairPerspective = frontHairPerspective,
		backHairTurn = backHairTurn,
		backHairTilt = backHairTilt,
		hairRollHold = hairRollHold,
	)
}
