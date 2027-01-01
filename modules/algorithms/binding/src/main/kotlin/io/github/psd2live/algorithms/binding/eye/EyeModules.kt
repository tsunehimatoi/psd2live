/** Fitted eye module options and keygrid/shape builders for lids, irises, and highlights. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape

/**
 * Which eye modules a project builds on its fitted eyes, with their values (the knobs, as fractions). Strength values
 * are 1 at the module's default.
 */
data class EyeOptions(
	val smile: Boolean = false, val smileArc: Float = 0.12f, val smilePush: Float = 0.5f,
	val wide: Boolean = false, val wideLift: Float = 0.1f,
	val gaze: Boolean = false, val gazeFollow: Float = 1f,
	val emotion: Boolean = false, val emotionStrength: Float = 1f,
	val lidFade: Boolean = false,
	val aftershock: Boolean = false, val softness: Float = 1f,
	val highlight: Boolean = false, val parallax: Float = 1f,
	val squash: Boolean = false,
	val browCoupling: Boolean = false, val browStrength: Float = 1f,
	val cheekPush: Boolean = false, val cheekStrength: Float = 1f,
)

/**
 * The geometry and channels the eye modules give the meshes of a fitted eye ([EyeRig]): the openness axis (widened to 2
 * by `eye.wide`) and the smile axis (`eye.smile`) of the lids, the additive shapes of the gaze (`eye.gaze-lid`), the
 * emotions (`eye.emotion`) and the blink's aftershock (`eye.aftershock`), the closed line bending into a smile, the
 * iris squashing as the lid closes (`eye.squash`), the highlights drifting against the
 * head's turn (`eye.highlight`) and the lid lines fading before the lid closes (`eye.lid-fade`).
 */
object EyeModules {
	const val EYE_BALL_L_X = "ParamEyeBallLX"
	const val EYE_BALL_L_Y = "ParamEyeBallLY"
	const val EYE_BALL_R_X = "ParamEyeBallRX"
	const val EYE_BALL_R_Y = "ParamEyeBallRY"
	const val EYE_L_SMILE = "ParamEyeLSmile"
	const val EYE_R_SMILE = "ParamEyeRSmile"
	const val EYE_L_FORM = "ParamEyeLForm"
	const val EYE_R_FORM = "ParamEyeRForm"
	const val EYE_L_SQUINT = "ParamEyeLSquint"
	const val EYE_R_SQUINT = "ParamEyeRSquint"
	const val EYE_L_BOUNCE = "ParamEyeLBounce"
	const val EYE_R_BOUNCE = "ParamEyeRBounce"
	private const val EYE_L_OPEN = "ParamEyeLOpen"
	private const val EYE_R_OPEN = "ParamEyeROpen"
	private const val EYE_BALL_X = "ParamEyeBallX"
	private const val EYE_BALL_Y = "ParamEyeBallY"
	private const val EYE_BALL_FORM = "ParamEyeBallForm"
	private const val ANGLE_X = "ParamAngleX"
	private const val MOUTH_FORM = "ParamMouthForm"
	private const val ANGLE_Y = "ParamAngleY"

	fun open(side: Side) = if (side == Side.LEFT) EYE_L_OPEN else EYE_R_OPEN
	fun smile(side: Side) = if (side == Side.LEFT) EYE_L_SMILE else EYE_R_SMILE
	private fun form(side: Side) = if (side == Side.LEFT) EYE_L_FORM else EYE_R_FORM
	private fun squint(side: Side) = if (side == Side.LEFT) EYE_L_SQUINT else EYE_R_SQUINT
	private fun bounce(side: Side) = if (side == Side.LEFT) EYE_L_BOUNCE else EYE_R_BOUNCE

	/** How a lid layer follows its eye; null for a layer the lids do not move. */
	fun meshOf(tag: String, role: String?): EyeRig.EyeMesh? = when {
		tag == "EYEWHITE" -> EyeRig.EyeMesh.WHITE
		tag != "EYELASH" -> null
		role == "LOWER" -> EyeRig.EyeMesh.LOWER_LASH
		followsLidSkin(role) -> EyeRig.EyeMesh.SKIN
		else -> EyeRig.EyeMesh.UPPER_LASH
	}

	internal fun followsLidSkin(role: String?): Boolean = role == "LID" || role == "SHADOW" || role == "EYE_DETAIL"

	/** The openness keys of [eye], with the widened eye's beyond 1. */
	fun openKeys(eye: EyeRig, options: EyeOptions): FloatArray = if (options.wide) eye.keys + floatArrayOf(1.5f, 2f) else eye.keys

	/** The closed drawing and liner handover, held explicitly through the entire openness range. */
	fun drawingOpacity(side: Side, closedLine: Boolean, swap: Boolean, maxOpen: Float): KeyGrid<ChannelValue> {
		val basic = if (swap) floatArrayOf(0f, EyeRig.SWAP, 1f) else floatArrayOf(0f, 1f)
		val keys = if (maxOpen > 1f) basic + maxOpen else basic
		return KeyGrid(listOf(KeyAxis(open(side), Floats.wrap(keys))), keys.mapIndexed { i, value ->
			val alpha = if (!closedLine) { if (value == 0f) 0f else 1f }
				else if (swap) { if (value == 0f) 1f else 0f }
				else (1f - value).coerceIn(0f, 1f)
			KeyCell(Ints.values(i), ChannelValue.Scalar(alpha))
		})
	}

	/**
	 * A lid mesh's grid: the openness keys, by the smile when the eye smiles. [positions] are the mesh's canvas points
	 * in the rig's space, [frame] the parent frame the deltas are normalized by.
	 */
	fun lidGrid(mesh: EyeRig.EyeMesh, side: Side, positions: FloatArray, frame: Bounds, eye: EyeRig, options: EyeOptions, layerId: String? = null): KeyGrid<MeshOffsets> {
		val keys = openKeys(eye, options)
		val axes = listOfNotNull(KeyAxis(open(side), Floats.wrap(keys)), if (options.smile) KeyAxis(smile(side), Floats.values(0f, 1f)) else null)
		val smiles = if (options.smile) floatArrayOf(0f, 1f) else floatArrayOf(0f)
		val cells = ArrayList<KeyCell<MeshOffsets>>()
		for ((s, smileValue) in smiles.withIndex()) for ((o, open) in keys.withIndex()) {
			val pose = if (smileValue == 0f || open > 1f) eye.pose(open) else eye.smilePose(open)
			cells += KeyCell(Ints.wrap(if (options.smile) intArrayOf(o, s) else intArrayOf(o)),
				if (open == 1f && smileValue == 0f) meshOffsets(FloatArray(positions.size)) else form(mesh, positions, frame, eye, pose, layerId))
		}
		return KeyGrid(axes, cells)
	}

	/** A dual-eye source mesh retains its vertices and independently keyed left and right material. */
	fun pairedLidGrid(mesh: EyeRig.EyeMesh, layerId: String, positions: FloatArray, frame: Bounds, eyes: FittedEyeMotion): KeyGrid<MeshOffsets>? {
		if (eyes.rigs.isEmpty()) return null
		val owner = IntArray(positions.size / 2) { i ->
			eyes.rigs.keys.indexOf(eyes.sideAt(layerId, positions[i * 2], positions[i * 2 + 1]))
		}
		val grids = eyes.rigs.map { (side, eye) -> lidGrid(mesh, side, positions, frame, eye, eyes.options, layerId) }
		var cells = listOf(KeyCell(Ints.Empty, meshOffsets(FloatArray(positions.size))))
		for ((index, grid) in grids.withIndex()) cells = cells.flatMap { prefix -> grid.cells.map { cell ->
			val delta = prefix.form.deltas.toArray()
			for (i in delta.indices) if (owner[i / 2] == index) delta[i] = cell.form.deltas[i]
			KeyCell(Ints.wrap(prefix.coordinate.shared() + cell.coordinate.shared()), meshOffsets(delta))
		} }
		return KeyGrid(grids.flatMap { it.axes }, cells)
	}

	private fun form(mesh: EyeRig.EyeMesh, positions: FloatArray, frame: Bounds, eye: EyeRig, pose: EyeRig.Pose, layerId: String? = null): MeshOffsets {
		val delta = FloatArray(positions.size)
		for (i in positions.indices step 2) {
			val (dx, dy) = eye.move(mesh, positions[i], positions[i + 1], pose, layerId)
			delta[i] = dx / frame.width.coerceAtLeast(1e-4f); delta[i + 1] = dy / frame.height.coerceAtLeast(1e-4f)
		}
		return meshOffsets(delta)
	}

	/** An additive shape keyed on [parameter] at [keys], its forms at each key from [poseAt] (null at the neutral key). */
	private fun shape(parameter: String, keys: FloatArray, neutral: Int, mesh: EyeRig.EyeMesh, positions: FloatArray, frame: Bounds,
	                  eye: EyeRig, limit: BlendLimit?, layerId: String? = null, poseAt: (Float) -> EyeRig.Pose): BlendBinding<MeshShape> =
		BlendBinding(parameter, Floats.wrap(keys), neutral, keys.mapIndexed { i, key ->
			if (i == neutral) null else meshShape(form(mesh, positions, frame, eye, poseAt(key), layerId).deltas.shared())
		}, listOfNotNull(limit))

	/**
	 * A lid mesh's additive shapes: the lids following the gaze, the emotion and squint, and the blink's aftershock.
	 * Each fades out as the eye closes ([BlendLimit] on the openness), so a shut eye keeps its closed line.
	 */
	fun lidShapes(mesh: EyeRig.EyeMesh, side: Side, positions: FloatArray, frame: Bounds, eye: EyeRig, options: EyeOptions, layerId: String? = null): List<BlendBinding<MeshShape>> {
		val h = eye.opening
		val hump = EyeRig::hump
		val fade = BlendLimit(open(side), listOf(BlendLimitPoint(eye.crease, 0f), BlendLimitPoint((eye.crease + 1f) / 2f, 1f)))
		// u runs from the inner corner (0) to the outer one (1).
		return buildList {
			if (options.gaze) {
				val k = options.gazeFollow
				add(shape(EYE_BALL_Y, floatArrayOf(-1f, 0f, 1f), 1, mesh, positions, frame, eye, fade, layerId) { y ->
					// Looking up the upper lid lifts with the eye; looking down it drops further and the lower lid follows a little.
					if (y > 0f) eye.shape({ u -> -0.14f * k * h * hump(u) }, { u -> -0.05f * k * h * hump(u) })
					else eye.shape({ u -> 0.22f * k * h * hump(u) }, { u -> 0.06f * k * h * hump(u) })
				})
				add(shape(EYE_BALL_X, floatArrayOf(-1f, 0f, 1f), 1, mesh, positions, frame, eye, fade, layerId) { x ->
					// The lid's peak leans toward where the eye looks. The canvas's x runs one way, the eye frame's u the other on one side.
					val toward = x * (if (eye.fit.axisX >= 0f) 1f else -1f)
					eye.shape({ u -> -0.06f * k * h * hump(u) * (u - 0.5f) * 2f * toward }, { 0f })
				})
			}
			if (options.gaze && side != Side.NONE) {
				val x = if (side == Side.LEFT) EYE_BALL_L_X else EYE_BALL_R_X
				val y = if (side == Side.LEFT) EYE_BALL_L_Y else EYE_BALL_R_Y
				addAll(toList().filter { it.parameter == EYE_BALL_X || it.parameter == EYE_BALL_Y }
					.map { it.copy(parameter = if (it.parameter == EYE_BALL_X) x else y) })
			}
			if (options.emotion) {
				val k = options.emotionStrength
				add(shape(form(side), floatArrayOf(-1f, 0f, 1f), 1, mesh, positions, frame, eye, fade, layerId) { f ->
					if (f > 0f) eye.shape(
						// Angry: the inner half of the upper lid presses down and the lid flattens; the lower lid tightens.
						{ u -> 0.32f * k * h * hump(u) * (1.15f - u) }, { u -> -0.08f * k * h * hump(u) })
					else eye.shape(
						// Sad: the inner end of the upper lid lifts while the outer end droops.
						{ u -> k * h * hump(u) * (-0.18f * (1f - u) + 0.22f * u) }, { u -> -0.04f * k * h * hump(u) })
				})
				add(shape(squint(side), floatArrayOf(0f, 1f), 0, mesh, positions, frame, eye, fade, layerId) {
					// Squinting: the lower lid pushes up, the upper one comes down a little.
					eye.shape({ u -> 0.1f * k * h * hump(u) }, { u -> -0.32f * k * h * hump(u) })
				})
			}
			if (options.cheekPush) {
				val k = options.cheekStrength
				add(shape(MOUTH_FORM, floatArrayOf(-1f, 0f, 1f), 1, mesh, positions, frame, eye, fade, layerId) { f ->
					// A smile lifts the cheeks, which push the lower lid up and lean on the upper one a little.
					val s = f.coerceAtLeast(0f)
					eye.shape({ u -> 0.04f * k * s * h * hump(u) }, { u -> -0.16f * k * s * h * hump(u) })
				})
			}
			if (options.browCoupling) {
				val k = options.browStrength
				val y = if (side == Side.LEFT) "ParamBrowLY" else "ParamBrowRY"
				val angle = if (side == Side.LEFT) "ParamBrowLAngle" else "ParamBrowRAngle"
				add(shape(y, floatArrayOf(-1f, 0f, 1f), 1, mesh, positions, frame, eye, fade, layerId) { b ->
					// The brow and the upper lid are one skin: lowered, the brow presses the lid down and flat; raised, it lifts it.
					if (b < 0f) eye.shape({ u -> 0.16f * k * h * hump(u) * (1.1f - 0.4f * u) }, { 0f })
					else eye.shape({ u -> -0.1f * k * h * hump(u) }, { 0f })
				})
				add(shape(angle, floatArrayOf(-1f, 0f, 1f), 1, mesh, positions, frame, eye, fade, layerId) { a ->
					// Knitted (inner end down), the inner lid follows into a glare; worried (inner end up), it lifts.
					eye.shape({ u -> -0.14f * k * a * h * hump(u) * (1f - u) * 1.6f }, { 0f })
				})
			}
			if (options.aftershock) {
				val k = options.softness
				add(shape(bounce(side), floatArrayOf(-1f, 0f, 1f), 1, mesh, positions, frame, eye, null, layerId) { b ->
					// The lid overshoots and settles after a blink; the lashes flick with it.
					eye.shape({ u -> -0.09f * k * b * h * hump(u) }, { u -> 0.02f * k * b * h * hump(u) })
				})
			}
		}
	}

	/**
	 * The drawn closed line of a smiling eye: bent from its drawn downward arc onto the smile's upward one, along the
	 * smile axis; null when the eye does not smile or draws no closed line.
	 */
	fun closedLineGrid(side: Side, positions: FloatArray, frame: Bounds, eye: EyeRig, options: EyeOptions): KeyGrid<MeshOffsets>? {
		val drawn = eye.fit.closed ?: return null
		if (!options.smile) return null
		val bent = FloatArray(positions.size)
		for (i in positions.indices step 2) {
			val (u, _) = eye.fit.toEye(positions[i], positions[i + 1])
			val (dx, dy) = eye.fit.canvasDelta(0f, EyeFit.sample(eye.smileStrokeClosed, u) - EyeFit.sample(drawn, u))
			bent[i] = dx / frame.width.coerceAtLeast(1e-4f); bent[i + 1] = dy / frame.height.coerceAtLeast(1e-4f)
		}
		return KeyGrid(listOf(KeyAxis(smile(side), Floats.values(0f, 1f))),
			listOf(KeyCell(Ints.values(0), meshOffsets(FloatArray(positions.size))), KeyCell(Ints.values(1), meshOffsets(bent))))
	}

	/**
	 * An iris's grid: its jelly ([jelly] gives a point's place at a jelly value) by the openness - squashed toward its
	 * bottom as the lid closes (`eye.squash`). Widening the lids keeps the drawn iris size and position: pupil changes
	 * belong to the separate expression shapes. Null when squashing is off.
	 */
	fun irisGrid(side: Side, positions: FloatArray, frame: Bounds, iris: Bounds, eye: EyeRig, options: EyeOptions,
	             jelly: (Float, Float, Float) -> Pair<Float, Float>): KeyGrid<MeshOffsets>? {
		if (!options.squash) return null
		val opens = buildList {
			if (options.squash) { add(0f); add(eye.crease) }
			add(1f)
			if (options.wide) add(2f)
		}.toFloatArray()
		val jellies = floatArrayOf(-1f, 0f, 1f)
		val cells = ArrayList<KeyCell<MeshOffsets>>()
		for ((o, open) in opens.withIndex()) for ((j, value) in jellies.withIndex()) {
			val scaleY = when {
				open < 1f -> 0.82f + 0.18f * (open / eye.crease).coerceIn(0f, 1f)
				else -> 1f
			}
			val delta = FloatArray(positions.size)
			for (i in positions.indices step 2) {
				val (jx, jy) = jelly(positions[i], positions[i + 1], value)
				val x = jx
				val y = iris.bottom + (jy - iris.bottom) * scaleY
				delta[i] = (x - positions[i]) / frame.width.coerceAtLeast(1e-4f); delta[i + 1] = (y - positions[i + 1]) / frame.height.coerceAtLeast(1e-4f)
			}
			cells += KeyCell(Ints.values(j, o), meshOffsets(delta))
		}
		return KeyGrid(listOf(KeyAxis(EYE_BALL_FORM, Floats.wrap(jellies)), KeyAxis(open(side), Floats.wrap(opens))), cells)
	}

	/**
	 * A highlight's shapes (`eye.highlight`): it drifts against the head's turn, as a reflection of a light that stays
	 * put, by up to a fifth of its iris's width at full turn.
	 */
	/**
	 * The pupil's share of the mood (`brow.lid-coupling`): raised brows - surprise - draw the iris in a little, lowered
	 * brows let it open, about the iris's middle ([iris]).
	 */
	fun pupilShapes(side: Side, positions: FloatArray, frame: Bounds, iris: Bounds, options: EyeOptions): List<BlendBinding<MeshShape>> {
		if (!options.browCoupling) return emptyList()
		fun scaled(k: Float) = meshShape(FloatArray(positions.size) { i ->
			if (i % 2 == 0) (positions[i] - iris.centerX) * (k - 1f) / frame.width.coerceAtLeast(1e-4f)
			else (positions[i] - iris.centerY) * (k - 1f) / frame.height.coerceAtLeast(1e-4f)
		})
		val y = if (side == Side.LEFT) "ParamBrowLY" else "ParamBrowRY"
		val k = 0.08f * options.browStrength
		return listOf(BlendBinding(y, Floats.values(-1f, 0f, 1f), 1, listOf(scaled(1f + k * 0.5f), null, scaled(1f - k))))
	}

	fun highlightShapes(positions: FloatArray, frame: Bounds, iris: Bounds, options: EyeOptions): List<BlendBinding<MeshShape>> {
		if (!options.highlight) return emptyList()
		fun shift(dx: Float, dy: Float) = meshShape(FloatArray(positions.size) { i ->
			if (i % 2 == 0) dx / frame.width.coerceAtLeast(1e-4f) else dy / frame.height.coerceAtLeast(1e-4f)
		})
		val reach = 0.2f * iris.width * options.parallax
		return listOf(
			BlendBinding(ANGLE_X, Floats.values(-30f, 0f, 30f), 1, listOf(shift(reach, 0f), null, shift(-reach, 0f))),
			BlendBinding(ANGLE_Y, Floats.values(-20f, 0f, 20f), 1, listOf(shift(0f, -0.6f * reach), null, shift(0f, 0.6f * reach))),
		)
	}

	/**
	 * The opacity of an eye layer the modules fade: lid lines and shadows (`LID`, `SHADOW`) sink into
	 * the closing lid well before it shuts (`eye.lid-fade`); highlights go out before the white folds over them
	 * (`eye.highlight`). Null for other layers.
	 */
	fun opacity(tag: String, role: String?, side: Side, eye: EyeRig, options: EyeOptions): KeyGrid<ChannelValue>? {
		val keys = when {
			options.lidFade && tag == "EYELASH" && (role == "LID" || role == "SHADOW") ->
				floatArrayOf(0f, eye.crease + 0.15f, 0.75f, 1f) to floatArrayOf(0f, 0f, 1f, 1f)
			options.highlight && tag == "IRIDES" && role == "HIGHLIGHT" ->
				floatArrayOf(0f, eye.crease, (eye.crease + 1f) / 2f, 1f) to floatArrayOf(0f, 0f, 1f, 1f)
			else -> return null
		}
		val opens = if (options.wide) keys.first + 2f else keys.first
		val values = if (options.wide) keys.second + keys.second.last() else keys.second
		return KeyGrid(listOf(KeyAxis(open(side), Floats.wrap(opens))),
			opens.indices.map { KeyCell(Ints.values(it), ChannelValue.Scalar(values[it])) })
	}
}
