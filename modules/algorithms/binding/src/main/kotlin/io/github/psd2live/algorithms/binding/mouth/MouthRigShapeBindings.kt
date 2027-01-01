/** Blend-shape binding builders for vowels, capture, tongue-out, face coupling, and depth parallax. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshShape
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal fun MouthRig.buildTongueShapes(
	positions: FloatArray,
	frame: Bounds,
	closedLayer: Boolean,
	follow: MouthRig.Follow,
	visible: (Boolean) -> Float,
	mouthOpen: String,
	chin: Float,
): List<BlendBinding<MeshShape>> {
	if (!options.capture || !options.tongue) return emptyList()
	val openPose = MouthRig.Pose(open = 0.56f, width = -0.05f, tongueOut = 1f)
	val closedLip = (follow == MouthRig.Follow.UPPER_LIP || follow == MouthRig.Follow.LOWER_LIP) && isClosedDrawnLip(follow == MouthRig.Follow.UPPER_LIP, positions)
	val deltas = if (closedLayer) form(positions, frame) { u, v -> closedMove(u, v, openPose) }.deltas.shared()
		else form(positions, frame, openPose, follow, chin, closedLip).deltas.shared()
	val isTongueMesh = follow == MouthRig.Follow.TONGUE || follow == MouthRig.Follow.PROTRUDING_TONGUE
	val limits = if (isTongueMesh || closedLayer) emptyList() else listOf(
		BlendLimit(mouthOpen, listOf(
			BlendLimitPoint(0f, 1f),
			BlendLimitPoint(0.55f, 0.25f),
			BlendLimitPoint(1f, 0.08f),
		)),
	)
	return listOf(BlendBinding(MouthRig.TONGUE_OUT, Floats.values(0f, 1f), 0, listOf(null, meshShape(deltas, opacity = visible(true))), limits = limits))
}

internal fun MouthRig.buildShapeBindings(
	deltas: (MouthRig.Pose) -> FloatArray,
	innerCaptureAtOpen: Boolean,
	pressKeyed: Boolean,
	visible: (Boolean) -> Float,
	mouthOpen: String,
): List<BlendBinding<MeshShape>> = buildList {
	fun shapeOf(pose: MouthRig.Pose, opens: Boolean): MeshShape = meshShape(deltas(pose), opacity = visible(opens))
	val rest = pose(0f, 0f)
	val restDeltas by lazy { deltas(rest) }
	val openRef = MouthRig.Pose(open = 0.30f)
	val openRefDeltas by lazy { deltas(openRef) }

	fun captureForm(poseAtZero: MouthRig.Pose): MeshShape {
		if (!innerCaptureAtOpen) return shapeOf(poseAtZero, false)
		val posedAtOpen = deltas(poseAtZero.copy(open = 0.30f))
		val combined = FloatArray(restDeltas.size) { i -> restDeltas[i] + (posedAtOpen[i] - openRefDeltas[i]) }
		return meshShape(combined, opacity = visible(false))
	}

	if (options.vowels) {
		for ((name, id) in MouthRig.VOWELS) {
			val vLimits = listOf(BlendLimit(mouthOpen, vowelLimitPoints(name)))
			add(BlendBinding(id, Floats.values(0f, 1f), 0, listOf(null, shapeOf(vowel(name), true)), limits = vLimits))
		}
	}
	if (options.capture) {
		val symKeys = Floats.values(-1f, 0f, 1f)
		val uniKeys = Floats.values(0f, 1f)
		add(BlendBinding(MouthRig.MOUTH_X, symKeys, 1, listOf(
			captureForm(rest.copy(mouthX = -1f)), null, captureForm(rest.copy(mouthX = 1f)),
		)))
		add(BlendBinding(MouthRig.CORNER_L, symKeys, 1, listOf(
			captureForm(rest.copy(cornerLDown = 1f)), null, captureForm(rest.copy(cornerLUp = 1f)),
		)))
		add(BlendBinding(MouthRig.CORNER_R, symKeys, 1, listOf(
			captureForm(rest.copy(cornerRDown = 1f)), null, captureForm(rest.copy(cornerRUp = 1f)),
		)))
		add(BlendBinding(MouthRig.PUCKER_WIDEN, symKeys, 1, listOf(
			captureForm(rest.copy(width = -1f)), null, captureForm(rest.copy(width = 1f)),
		)))
		add(BlendBinding(MouthRig.PUCKER_WIDEN_L, symKeys, 1, listOf(
			captureForm(rest.copy(puckerL = 1f)), null, captureForm(rest.copy(cornerLOut = 1f)),
		)))
		add(BlendBinding(MouthRig.PUCKER_WIDEN_R, symKeys, 1, listOf(
			captureForm(rest.copy(puckerR = 1f)), null, captureForm(rest.copy(cornerROut = 1f)),
		)))
		add(BlendBinding(MouthRig.SHRUG, uniKeys, 0, listOf(
			null, captureForm(rest.copy(shrug = 1f)),
		)))
		val funnelLimits = listOf(BlendLimit(mouthOpen, listOf(
			BlendLimitPoint(0f, 1f),
			BlendLimitPoint(0.45f, 0.65f),
			BlendLimitPoint(0.95f, 0.35f),
		)))
		add(BlendBinding(MouthRig.FUNNEL, uniKeys, 0, listOf(
			null, shapeOf(MouthRig.Pose(open = 0.34f, funnel = 1f, width = -0.35f), true),
		), limits = funnelLimits))
		val jawLimits = listOf(BlendLimit(mouthOpen, listOf(
			BlendLimitPoint(0f, 1f),
			BlendLimitPoint(0.25f, 0.17f),
			BlendLimitPoint(0.55f, 0f),
		)))
		add(BlendBinding(MouthRig.JAW_OPEN, uniKeys, 0, listOf(
			null, shapeOf(rest.copy(jaw = 1f), false),
		), limits = jawLimits))
		if (pressKeyed) {
			val shows = visible(true)
			if (!shows.isNaN()) add(BlendBinding(MouthRig.PRESS_OPEN, uniKeys, 0, listOf(null, meshShape(restDeltas, opacity = shows))))
		} else {
			add(BlendBinding(MouthRig.PRESS_OPEN, symKeys, 1, listOf(
				shapeOf(pressed(rest, -1f, 0f), false), null, shapeOf(pressed(rest, 1f, 0f), true),
			)))
		}
	}
}

internal fun MouthRig.buildFaceShapes(
	positions: FloatArray,
	frame: Bounds,
	chin: Float,
	nose: Boolean,
	mouthOpen: String,
	spring: String?,
	lippedSkin: Boolean,
): List<BlendBinding<MeshShape>> {
	if (lippedSkin && !nose) {
		val baseFn: (MouthRig.Pose) -> FloatArray = { pose -> faceForm(positions, frame, pose, chin).deltas.shared() }
		return buildList {
			addAll(buildShapeBindings(baseFn, innerCaptureAtOpen = false, pressKeyed = true, visible = { Float.NaN }, mouthOpen = mouthOpen))
			if (options.capture && options.tongue) {
				val openPose = MouthRig.Pose(open = 0.56f, width = -0.05f, tongueOut = 1f)
				val limits = listOf(BlendLimit(mouthOpen, listOf(
					BlendLimitPoint(0f, 1f),
					BlendLimitPoint(0.55f, 0.25f),
					BlendLimitPoint(1f, 0.08f),
				)))
				add(BlendBinding(MouthRig.TONGUE_OUT, Floats.values(0f, 1f), 0, listOf(null, meshShape(baseFn(openPose), opacity = Float.NaN)), limits = limits))
			}
			if (options.capture) {
				add(BlendBinding(MouthRig.CHEEK_PUFF, Floats.values(0f, 1f), 0, listOf(
					null, meshShape(baseFn(pose(0f, 0f).copy(cheek = 1f)), opacity = Float.NaN),
				)))
			}
			if (options.jaw && spring != null) {
				val restD = baseFn(pose(0f, 0f))
				val openD = baseFn(pose(0f, 1f))
				fun springForm(scale: Float) = meshShape(
					FloatArray(restD.size) { i -> restD[i] + scale * (openD[i] - restD[i]) },
					opacity = Float.NaN,
				)
				add(BlendBinding(spring, Floats.values(-1f, 0f, 1f), 1, listOf(springForm(-0.35f), null, springForm(0.35f))))
			}
		}
	}

	return buildList {
		val drop = options.jawShare * h
		fun weight(v: Float) = ((v - 0.02f) / (chin - 0.02f).coerceAtLeast(0.05f)).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
		fun jaw(amount: Float) = meshShape(form(positions, frame) { u, v ->
			if (nose) 0f to amount * drop * 0.08f
			else weight(v).let { w -> -(u - 0.5f) * 0.25f * amount * drop * w to amount * drop * w }
		}.deltas.shared(), opacity = Float.NaN)
		if (options.jaw) {
			add(if (options.reach > 1.001f) BlendBinding(mouthOpen, Floats.values(0f, 1f, options.reach), 0, listOf(null, jaw(1f), jaw(options.reach)))
				else BlendBinding(mouthOpen, Floats.values(0f, 1f), 0, listOf(null, jaw(1f))))
			if (spring != null) add(BlendBinding(spring, Floats.values(-1f, 0f, 1f), 1, listOf(jaw(-0.35f), null, jaw(0.35f))))
		}
		if (options.capture) {
			val jawLimits = listOf(BlendLimit(mouthOpen, listOf(
				BlendLimitPoint(0f, 1f),
				BlendLimitPoint(0.25f, 0.17f),
				BlendLimitPoint(0.55f, 0f),
			)))
			add(BlendBinding(MouthRig.JAW_OPEN, Floats.values(0f, 1f), 0, listOf(null, jaw(1.2f)), limits = jawLimits))
		}
		if (options.capture && !nose) add(BlendBinding(MouthRig.CHEEK_PUFF, Floats.values(0f, 1f), 0, listOf(null, meshShape(form(positions, frame) { u, v ->
			val side = u - 0.5f
			val across = ((abs(side) - 0.35f) / 0.6f).coerceIn(0f, 1f)
			val down = (1f - abs(v - 0.15f) / 0.75f).coerceIn(0f, 1f)
			val w = sin(across * PI.toFloat() / 2f) * down * down
			(if (side >= 0f) 1f else -1f) * 0.1f * w to 0.02f * w
		}.deltas.shared(), opacity = Float.NaN))))
	}
}

internal fun MouthRig.buildDepthShapes(
	positions: FloatArray,
	frame: Bounds,
	depth: Float,
	angleX: String,
	angleY: String,
): List<BlendBinding<MeshShape>> {
	if (!options.depth) return emptyList()
	val d = depth * options.depthAmount
	fun shift(du: Float, dv: Float) = meshShape(form(positions, frame) { _, _ -> du to dv }.deltas.shared(), opacity = Float.NaN)
	val yaw = sin(Math.toRadians(30.0)).toFloat() * d
	val angleKeys = Floats.values(-30f, 0f, 30f)
	return listOf(
		BlendBinding(angleX, angleKeys, 1, listOf(shift(yaw * (if (fit.axisX >= 0f) 1f else -1f), 0f), null,
			shift(-yaw * (if (fit.axisX >= 0f) 1f else -1f), 0f))),
		BlendBinding(angleY, angleKeys, 1, listOf(shift(0f, -yaw * 0.6f), null, shift(0f, yaw * 0.6f))),
	)
}

private fun vowelLimitPoints(name: Char): List<BlendLimitPoint> = when (name) {
	'A' -> listOf(
		BlendLimitPoint(0f, 1f),
		BlendLimitPoint(0.55f, 0.45f),
		BlendLimitPoint(0.95f, 0.08f),
	)
	'I' -> listOf(
		BlendLimitPoint(0f, 1f),
		BlendLimitPoint(0.35f, 0.55f),
		BlendLimitPoint(0.85f, 0.30f),
	)
	'U' -> listOf(
		BlendLimitPoint(0f, 1f),
		BlendLimitPoint(0.35f, 0.60f),
		BlendLimitPoint(0.85f, 0.30f),
	)
	'E' -> listOf(
		BlendLimitPoint(0f, 1f),
		BlendLimitPoint(0.45f, 0.50f),
		BlendLimitPoint(0.85f, 0.22f),
	)
	else -> listOf(
		BlendLimitPoint(0f, 1f),
		BlendLimitPoint(0.45f, 0.55f),
		BlendLimitPoint(0.85f, 0.28f),
	)
}
