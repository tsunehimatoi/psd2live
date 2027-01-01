/** Three-layer mouth deformation rig, pose evaluation, and parameter binding builders. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Which mouth modules a project builds, with their values as fractions. */
data class MouthOptions(
	val early: Float = 0.35f, val formStrength: Float = 1f,
	val curve: MouthCurve = MouthCurve.preset("smile"), val exactClose: Boolean = true,
	val vowels: Boolean = false, val capture: Boolean = false,
	val jaw: Boolean = false, val jawShare: Float = 0.15f,
	val depth: Boolean = false, val depthAmount: Float = 1f,
	val spring: Boolean = false,
	/** Whether the art has a tongue to put out. */
	val tongue: Boolean = false,
	/**
	 * How much of its height a layered mouth's inside keeps when the lips shut, with lip layers over it to hide it: 0
	 * closes it into the lips' line, 1 leaves it as drawn behind the lips.
	 */
	val inside: Float = 0.5f,
	/** How far the opening goes, of the drawing: past 1 the mouth opens on beyond it, a shout. */
	val reach: Float = 1f,
	/** How much wider a full smile spreads the teeth, for rigs that widen them; none by default. */
	val teethWiden: Float = 0f,
	/** How much a mouth half open narrows before widening to the drawing, for mouths that open as a small o first. */
	val narrow: Float = 0f,
)

/**
 * Three-layer mouth deformation rig for [fit] (layered cel-line mouths, layered lip-skin mouths, invisible-clip mouths,
 * and single-layer whole mouths).
 *
 * Layer 1 transfers normalized 65-station lip contours onto the character's rest lip strokes or inner mouth rims with
 * exact neutral restoration (`open = 1, form = 0` -> zero delta), concentric seam closure when shut, maxilla-anchored
 * jaw rise on wide-open lip-skin artwork, Frenet stroke thickness preservation, seamless perioral skin coupling, and
 * anatomical maxilla/mandible teeth plus wry-mouth orthogonal tooth-row tilt.
 * Layer 2 spans a 25-axis principal deformation subspace (`MouthThreeLayerModel`).
 * Layer 3 drives `(Form × OpenY [× PressLipOpen])` plus vowels and bilateral/unilateral facial capture bindings.
 */
class MouthRig(val fit: MouthFit, val options: MouthOptions, lineWidth: Float? = null) {
	/**
	 * User-space pose controls evaluated through the three-layer lip model onto [fit]'s target frame.
	 */
	data class Pose(
		val open: Float,
		val form: Float = 0f,
		val press: Float = 0f,
		val mouthX: Float = 0f,
		val width: Float = 0f,
		val funnel: Float = 0f,
		val shrug: Float = 0f,
		val jaw: Float = 0f,
		val cheek: Float = 0f,
		val tongueOut: Float = 0f,
		val cornerLUp: Float = 0f,
		val cornerLDown: Float = 0f,
		val cornerRUp: Float = 0f,
		val cornerRDown: Float = 0f,
		val cornerLOut: Float = 0f,
		val cornerROut: Float = 0f,
		val puckerL: Float = 0f,
		val puckerR: Float = 0f,
	)

	/**
	 * How each part of a mouth follows the posed lip contours:
	 * - [WHOLE], [WHOLE_TIGHT]: a single-layer whole mouth (with or without generated lip ribbons).
	 * - [OPENING]: the inner-mouth opening and clipping mask, mapped cleanly onto `[u1, l1]`.
	 * - [INSIDE]: an interior highlight/fill that retains [MouthOptions.inside] of its height behind lip skin.
	 * - [UPPER_LINE], [LOWER_LINE]: cel-shaded lip strokes preserving Frenet thickness and joined corner tips.
	 * - [UPPER_LIP], [LOWER_LIP]: painted lip-skin patches with 1D rim parameter and seamless outer blend into the face.
	 * - [UPPER_TEETH], [LOWER_TEETH]: maxillary/mandibular teeth with symmetric rigid hold plus wry orthogonal tilt.
	 * - [TONGUE], [PROTRUDING_TONGUE]: clipped inner tongue and unclipped protruding tongue mesh for `ParamTongueOut`.
	 * - [DEEP]: deep back-of-mouth fill clipped to the opening.
	 */
	enum class Follow {
		WHOLE, WHOLE_TIGHT, OPENING, INSIDE,
		UPPER_LINE, LOWER_LINE, UPPER_LIP, LOWER_LIP,
		UPPER_TEETH, LOWER_TEETH, TONGUE, PROTRUDING_TONGUE, DEEP,
	}

	internal val model = MouthThreeLayerModel.DEFAULT
	internal val stations = model.stations
	internal val uDense = model.uDense
	internal val midIdx = stations / 2
	internal val h = fit.opening

	/** The opening's keys: [OPEN_KEYS], and the [MouthOptions.reach] past the drawing where it goes on. */
	val openKeys: FloatArray = if (options.reach > 1.001f) OPEN_KEYS + options.reach else OPEN_KEYS
	private val band = min(0.045f, h * 0.18f)
	internal val line = lineWidth ?: 0f
	internal val gap = if (options.exactClose) 0f else (1.2f / fit.width).coerceIn(0.004f, 0.04f)

	internal val customCurveDelta: FloatArray? = run {
		val defSmile = MouthCurve.preset("smile")
		if (options.curve == defSmile) null
		else FloatArray(stations) { i ->
			val u = uDense[i]
			(options.curve.yAt(u) - defSmile.yAt(u)) * h * 0.6f
		}
	}

	internal class TargetGeom(
		val isLayeredArt: Boolean,
		val hasLines: Boolean,
		val centerX: Float,
		val centerY: Float,
		val exX: Float,
		val exY: Float,
		val widthPx: Float,
		val u0World: FloatArray,
		val l0World: FloatArray,
		val u0LocalNorm: FloatArray,
		val l0LocalNorm: FloatArray,
		val u0LocPx: FloatArray,
		val l0LocPx: FloatArray,
		val uxMono0: FloatArray,
		val lxMono0: FloatArray,
		val xiU0: FloatArray,
		val xiL0: FloatArray,
		val tU0: FloatArray,
		val nU0: FloatArray,
		val tL0: FloatArray,
		val nL0: FloatArray,
		val linePx: Float,
		val h0Px: Float,
		val ap0MidPx: Float,
		val openColsXLoc: FloatArray,
		val openTopYLoc: FloatArray,
		val openBotYLoc: FloatArray,
		val upperLipBoundsLocal: Bounds?,
		val lowerLipBoundsLocal: Bounds?,
		val tongueBoundsLocal: Bounds?,
		val hUtVis0: Float,
		val utSideReserve: Float,
		val hLtVis0: Float,
		val u0MouthU: FloatArray,
		val u0MouthV: FloatArray,
		val l0MouthU: FloatArray,
		val l0MouthV: FloatArray,
	) {
		val eyX: Float get() = -exY
		val eyY: Float get() = exX

		fun toLocalPx(rigX: Float, rigY: Float): Pair<Float, Float> {
			val dx = rigX - centerX
			val dy = rigY - centerY
			return (dx * exX + dy * exY) to (dx * eyX + dy * eyY)
		}

		fun localDeltaToRig(dxLoc: Float, dyLoc: Float): Pair<Float, Float> =
			(dxLoc * exX + dyLoc * eyX) to (dxLoc * exY + dyLoc * eyY)

		fun localPxToRig(xLoc: Float, yLoc: Float): Pair<Float, Float> =
			(centerX + xLoc * exX + yLoc * eyX) to (centerY + xLoc * exY + yLoc * eyY)
	}

	internal fun drawnUpper(u: Float) = MouthFit.sample(fit.upper, u) - fit.baseline(u)
	internal fun drawnLower(u: Float) = MouthFit.sample(fit.lower, u) - fit.baseline(u)

	internal val target: TargetGeom = buildTargetGeom()
	private val middleX = FloatArray(stations) { .5f * (target.uxMono0[it] + target.lxMono0[it]) }

	/** Closing joins material columns at one seam station even when the lips have different arc lengths. */
	internal fun posedStation(sourceAt: Float, xRig: Float, yRig: Float, ep: EvaluatedPose): Float {
		val x = target.toLocalPx(xRig, yRig).first
		val common = MouthRigMath.interp1D(x.coerceIn(middleX.first(), middleX.last()), middleX, uDense)
		return common + (sourceAt - common) * ep.restContourWeight
	}

	// A whole mouth has no authored closed lip line. Its open contour's midpoint is not a closed-mouth drawing.
	internal val closedMidlineLocal: FloatArray? = if (target.isLayeredArt) null else FloatArray(stations) { i ->
		MouthCurve.preset("smile").yAt(uDense[i]) * fit.opening * 0.6f * fit.width / target.widthPx
	}

	internal class EvaluatedPose(
		val pose: Pose,
		val u1World: FloatArray,
		val l1World: FloatArray,
		val u1LocPx: FloatArray,
		val l1LocPx: FloatArray,
		val usLocPx: FloatArray,
		val lsLocPx: FloatArray,
		val u1MouthU: FloatArray,
		val u1MouthV: FloatArray,
		val l1MouthU: FloatArray,
		val l1MouthV: FloatArray,
		val tU1: FloatArray,
		val nU1: FloatArray,
		val tL1: FloatArray,
		val nL1: FloatArray,
		val closing: FloatArray,
		val restContourWeight: Float,
		val xScale: Float,
		val shiftXPx: Float,
		val openRatio: Float,
		val openSym: Float,
		val duSymMid: Float,
		val dlSymMid: Float,
		val hasAsym: Boolean,
		val dyUtSymMid: Float,
		val dyLtSymMid: Float,
		val utCubic: FloatArray,
		val ltCubic: FloatArray,
		val tngAsymCubic: FloatArray,
		val axU: Float,
		val kxUt: Float,
		val sinThetaUt: Float,
		val cosThetaUt: Float,
		val yUtPivot: Float,
		val axL: Float,
		val kxLt: Float,
		val sinThetaLt: Float,
		val cosThetaLt: Float,
		val yLtPivot: Float,
		val tongueDx: Float,
		val dxxMean: Float,
	)

	// Reference maxillary shut hold computed once from neutral shut & neutral half-open
	internal val maxillaShutHoldPx: Float by lazy { computeMaxillaShutHoldPx() }

	private val poseCache = java.util.concurrent.ConcurrentHashMap<Pose, EvaluatedPose>()
	internal val closedLineContours = java.util.concurrent.ConcurrentHashMap<Float, MouthThreeLayerModel.TransferredCurves>()

	internal fun eval(pose: Pose): EvaluatedPose = poseCache.computeIfAbsent(pose) { computePose(it) }

	internal val shutEval: EvaluatedPose by lazy { eval(pose(0f, 0f)) }

	internal val skinField by lazy { buildSkinField() }
	internal val skinPoses = java.util.concurrent.ConcurrentHashMap<Pair<Pose, Float>, MouthSkinField.Posed>()
	internal val closedSkinField by lazy { buildClosedSkinField() }
	internal val closedSkinPoses = java.util.concurrent.ConcurrentHashMap<Pair<Pose, Float>, MouthSkinField.Posed>()

	internal fun rigDeltaToMouth(dxRig: Float, dyRig: Float): Pair<Float, Float> {
		val invW = 1f / fit.width.coerceAtLeast(1e-4f)
		val du = (dxRig * fit.axisX + dyRig * fit.axisY) * invW
		val dv = (dxRig * (-fit.axisY) + dyRig * fit.axisX) * invW
		return du to dv
	}

	/** The lip edges of [pose] at [u] (of the drawing), below the corners' line. */
	fun edges(pose: Pose, u: Float): Pair<Float, Float> {
		val ep = eval(pose)
		val uc = u.coerceIn(0f, 1f)
		val f = uc * (stations - 1)
		val i = f.toInt().coerceAtMost(stations - 2)
		val t = f - i
		val duV = (ep.u1MouthV[i] - target.u0MouthV[i]) * (1f - t) + (ep.u1MouthV[i + 1] - target.u0MouthV[i + 1]) * t
		val dlV = (ep.l1MouthV[i] - target.l0MouthV[i]) * (1f - t) + (ep.l1MouthV[i + 1] - target.l0MouthV[i + 1]) * t
		val weight = if (target.isLayeredArt) 1f else ep.restContourWeight
		val upperRest = target.u0MouthV[i] * (1f - t) + target.u0MouthV[i + 1] * t
		val lowerRest = target.l0MouthV[i] * (1f - t) + target.l0MouthV[i + 1] * t
		// Carry the source sampling residual only while open; otherwise it reopens a closed target at steep corners.
		var top = if (target.isLayeredArt) drawnUpper(uc) + duV else upperRest + duV + (drawnUpper(uc) - upperRest) * weight
		var bottom = if (target.isLayeredArt) drawnLower(uc) + dlV else lowerRest + dlV + (drawnLower(uc) - lowerRest) * weight
		if (bottom < top) {
			val m = 0.5f * (top + bottom)
			top = m; bottom = m
		}
		return top to bottom
	}

	/**
	 * Whole-mouth point displacement in `(u, v)` frame for single-layer mouths and generated lip ribbons.
	 */
	fun move(u: Float, v: Float, pose: Pose, tight: Boolean = false): Pair<Float, Float> {
		val ep = eval(pose)
		val uc = u.coerceIn(0f, 1f)
		val r = v - fit.baseline(u)
		val u0 = drawnUpper(uc)
		val l0 = drawnLower(uc)
		val (u1, l1) = edges(pose, uc)
		val bandEff = if (tight) 0f else band
		val tb = min(bandEff, max(0f, l0 - u0) * 0.3f)
		val ratio = ((edges(pose, 0.5f).let { it.second - it.first }) / h.coerceAtLeast(1e-4f)).coerceIn(0f, 1.5f)
		fun beyond(d: Float): Float {
			val keep = d.coerceIn(-bandEff, bandEff)
			return keep + (d - keep) * ratio
		}
		fun posedUAt(at: Float, upper: Boolean): Float {
			val f = at.coerceIn(0f, 1f) * (stations - 1)
			val idx = f.toInt().coerceAtMost(stations - 2)
			val frac = f - idx
			val arr = if (upper) ep.u1MouthU else ep.l1MouthU
			return arr[idx] * (1f - frac) + arr[idx + 1] * frac
		}
		val uLeft = 0.5f * (ep.u1MouthU.first() + ep.l1MouthU.first())
		val uRight = 0.5f * (ep.u1MouthU.last() + ep.l1MouthU.last())
		val widthScale = (uRight - uLeft).coerceAtLeast(0.2f)

		if (r < u0 || r > l0) {
			val upper = r < u0
			val (at, dx, dy) = nearestEdge(if (upper) ::drawnUpper else ::drawnLower, u, r)
			val length = hypot(dx, dy)
			val k = if (length < 1e-6f) 1f else beyond(length) / length
			val edge = edges(pose, at).let { if (upper) it.first else it.second }
			val un = posedUAt(at, upper) + dx * k * widthScale
			return (un - u) to (fit.baseline(un) + edge + dy * k - v)
		}
		val (r1, sBlend) = when {
			r <= u0 + tb -> (u1 + beyond(r - u0)) to 0f
			r >= l0 - tb -> (l1 + beyond(r - l0)) to 1f
			else -> {
				val inTop = u1 + tb
				val inBottom = max(l1 - tb, inTop)
				val t = ((r - (u0 + tb)) / ((l0 - tb) - (u0 + tb)).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
				(inTop + (inBottom - inTop) * t) to t
			}
		}
		val uTop = posedUAt(uc, true)
		val uBot = posedUAt(uc, false)
		val un = uTop * (1f - sBlend) + uBot * sBlend + (u - uc) * widthScale
		val vn = fit.baseline(un) + r1
		return (un - u) to (vn - v)
	}

	/** Where a point at ([u], [v]) of a layer that follows the lips as [follow] goes in [pose], as a change in the frame. */
	fun moveAs(follow: Follow, u: Float, v: Float, pose: Pose): Pair<Float, Float> = moveAsInternal(follow, u, v, pose, chin = 0.6f)

	private fun moveAsInternal(follow: Follow, u: Float, v: Float, pose: Pose, chin: Float, teethDepthVal: Float = 0f): Pair<Float, Float> = if (pose == Pose(open = 1f)) 0f to 0f else when (follow) {
		Follow.WHOLE -> move(u, v, pose)
		Follow.WHOLE_TIGHT -> move(u, v, pose, tight = true)
		Follow.OPENING -> openingMove(u, v, pose)
		Follow.INSIDE -> openingMove(u, v, pose).let { (du, dv) ->
			du to dv * (1f - options.inside.coerceIn(0f, 1f) * EyeRig.hump(u.coerceIn(0f, 1f)).coerceAtLeast(0f))
		}
		Follow.UPPER_LINE -> strokeMove(true, u, v, pose)
		Follow.LOWER_LINE -> strokeMove(false, u, v, pose)
		Follow.UPPER_LIP -> lipSkinMove(true, u, v, pose, chin)
		Follow.LOWER_LIP -> lipSkinMove(false, u, v, pose, chin)
		Follow.UPPER_TEETH -> teethAt(u, v, pose, upper = true, depth = teethDepthVal)
		Follow.LOWER_TEETH -> teethAt(u, v, pose, upper = false, depth = 0f)
		Follow.TONGUE -> tongueMove(u, v, pose, protruding = false)
		Follow.PROTRUDING_TONGUE -> tongueMove(u, v, pose, protruding = true)
		Follow.DEEP -> deepMove(pose)
	}

	fun teeth(u: Float, pose: Pose, upper: Boolean, depth: Float = 0f): Pair<Float, Float> {
		val uc = u.coerceIn(0f, 1f)
		val vDefault = fit.baseline(u) + if (upper) drawnUpper(uc) + 0.04f else drawnLower(uc) - 0.04f
		return teethAt(u, vDefault, pose, upper, depth)
	}

	internal fun nearestEdge(edge: (Float) -> Float, u: Float, r: Float): Triple<Float, Float, Float> {
		var best = 0f; var bestDistance = Float.MAX_VALUE
		for (k in 0..NEAREST_STEPS) {
			val at = k.toFloat() / NEAREST_STEPS
			val dx = u - at; val dy = r - edge(at)
			val distance = dx * dx + dy * dy
			if (distance < bestDistance) { bestDistance = distance; best = at }
		}
		return Triple(best, u - best, r - edge(best))
	}

	/** The mouth at [form] (−1 pout … 1 smile) and [open] (0 … 1). */
	fun pose(form: Float, open: Float): Pose = Pose(open = open, form = form)

	/** The vowel poses lip sync drives, each over the closed mouth (and openness-limited when combined with `ParamMouthOpenY`). */
	fun vowel(name: Char): Pose = when (name) {
		'A' -> Pose(open = 0.92f, form = 0.06f, shrug = 0.10f)
		'I' -> Pose(open = 0.32f, form = 0.75f, width = 0.55f)
		'U' -> Pose(open = 0.34f, form = -0.35f, funnel = 0.95f, width = -0.65f)
		'E' -> Pose(open = 0.54f, form = 0.35f, width = 0.30f)
		else -> Pose(open = 0.72f, form = -0.45f, funnel = 0.85f, width = -0.45f)
	}

	/**
	 * [pose] (at [open]) with the lips pressed ([press] < 0) or parted ([press] > 0).
	 */
	fun pressed(pose: Pose, press: Float, open: Float): Pose = pose.copy(open = open, press = press)

	private fun teethDepth(positions: FloatArray): Float {
		var depth = 0f
		for (i in positions.indices step 2) {
			val (u, v) = fit.toMouth(positions[i], positions[i + 1])
			if (abs(u - 0.5f) > 0.2f) continue
			depth = max(depth, v - fit.baseline(u) - drawnUpper(u.coerceIn(0f, 1f)))
		}
		return depth
	}

	internal fun form(positions: FloatArray, frame: Bounds, pose: Pose, follow: Follow = Follow.WHOLE, chin: Float = 0.6f, closedLip: Boolean = false): MeshOffsets {
		val depth = if (follow == Follow.UPPER_TEETH) teethDepth(positions) else 0f
		return form(positions, frame) { u, v ->
			if (closedLip && (follow == Follow.UPPER_LIP || follow == Follow.LOWER_LIP)) {
				lipSkinMoveClosed(follow == Follow.UPPER_LIP, u, v, pose, chin)
			} else moveAsInternal(follow, u, v, pose, chin, depth)
		}
	}

	internal fun form(positions: FloatArray, frame: Bounds, change: (Float, Float) -> Pair<Float, Float>): MeshOffsets {
		val out = FloatArray(positions.size)
		val invW = 1f / frame.width.coerceAtLeast(1e-4f)
		val invH = 1f / frame.height.coerceAtLeast(1e-4f)
		for (i in positions.indices step 2) {
			val (u, v) = fit.toMouth(positions[i], positions[i + 1])
			val (du, dv) = change(u, v)
			val (dx, dy) = fit.canvasDelta(du, dv)
			out[i] = dx * invW
			out[i + 1] = dy * invH
		}
		return meshOffsets(out)
	}

	internal fun faceForm(positions: FloatArray, frame: Bounds, pose: Pose, chin: Float): MeshOffsets {
		val ep = eval(pose)
		val out = FloatArray(positions.size)
		val invW = 1f / frame.width.coerceAtLeast(1e-4f)
		val invH = 1f / frame.height.coerceAtLeast(1e-4f)
		for (i in positions.indices step 2) {
			val (xLoc, yLoc) = target.toLocalPx(positions[i], positions[i + 1])
			val (dxLoc, dyLoc) = lippedFaceMoveLocal(xLoc, yLoc, ep, chin)
			val (dxRig, dyRig) = target.localDeltaToRig(dxLoc, dyLoc)
			out[i] = dxRig * invW
			out[i + 1] = dyRig * invH
		}
		return meshOffsets(out)
	}

	/** [positions] (x, y pairs) where the mouth at rest - shut - holds them, a layer moving as [follow]. */
	fun atRest(positions: FloatArray, follow: Follow, chin: Float = 0.6f): FloatArray {
		if ((follow == Follow.UPPER_LIP || follow == Follow.LOWER_LIP) && isClosedDrawnLip(follow == Follow.UPPER_LIP, positions)) {
			return positions.copyOf()
		}
		val rest = pressed(pose(0f, 0f), 0f, 0f)
		val depth = if (follow == Follow.UPPER_TEETH) teethDepth(positions) else 0f
		return FloatArray(positions.size).also { out ->
			for (i in positions.indices step 2) {
				val (u, v) = fit.toMouth(positions[i], positions[i + 1])
				val (du, dv) = moveAsInternal(follow, u, v, rest, chin, depth)
				val (dx, dy) = fit.canvasDelta(du, dv)
				out[i] = positions[i] + dx; out[i + 1] = positions[i + 1] + dy
			}
		}
	}

	/** [positions] of a lip-skin mouth's underlying `FACE` mesh at shut rest, matching [faceGrid] seamlessly. */
	fun atRestFace(positions: FloatArray, chin: Float): FloatArray {
		val ep = shutEval
		return FloatArray(positions.size).also { out ->
			for (i in positions.indices step 2) {
				val (xLoc, yLoc) = target.toLocalPx(positions[i], positions[i + 1])
				val (dxLoc, dyLoc) = lippedFaceMoveLocal(xLoc, yLoc, ep, chin)
				val (dxRig, dyRig) = target.localDeltaToRig(dxLoc, dyLoc)
				out[i] = positions[i] + dxRig
				out[i + 1] = positions[i + 1] + dyRig
			}
		}
	}

	/** A mouth layer's grid: its form by its openness. Deltas are over the parent [frame]; the layer moves as [follow]. */
	fun grid(positions: FloatArray, frame: Bounds, mouthForm: String, mouthOpen: String, follow: Follow = Follow.WHOLE, chin: Float = 0.6f): KeyGrid<MeshOffsets> {
		val closedLip = (follow == Follow.UPPER_LIP || follow == Follow.LOWER_LIP) && isClosedDrawnLip(follow == Follow.UPPER_LIP, positions)
		return keyed(mouthForm, mouthOpen) { pose -> form(positions, frame, pose, follow, chin, closedLip) }
	}

	/** A lip-skin mouth's shared perioral + jaw grid on `FACE`, matching `UPPER_LIP`/`LOWER_LIP` outer borders with zero seam. */
	fun faceGrid(positions: FloatArray, frame: Bounds, mouthForm: String, mouthOpen: String, chin: Float): KeyGrid<MeshOffsets> =
		keyed(mouthForm, mouthOpen) { pose -> faceForm(positions, frame, pose, chin) }

	/**
	 * A grid over the form and the openness - and with the face capture, the lips pressed or parted ([pressed]).
	 */
	fun <T> keyed(mouthForm: String, mouthOpen: String, form: (Pose) -> T): KeyGrid<T> {
		val cells = ArrayList<KeyCell<T>>()
		val presses = if (options.capture) PRESS_KEYS else floatArrayOf(0f)
		for ((p, press) in presses.withIndex()) for ((o, open) in openKeys.withIndex()) for ((f, value) in FORM_KEYS.withIndex()) {
			val pose = pressed(pose(value, open), press, open)
			cells += KeyCell(Ints.wrap(if (options.capture) intArrayOf(f, o, p) else intArrayOf(f, o)), form(pose))
		}
		val axes = listOf(KeyAxis(mouthForm, Floats.wrap(FORM_KEYS)), KeyAxis(mouthOpen, Floats.wrap(openKeys))) +
			if (options.capture) listOf(KeyAxis(PRESS_OPEN, Floats.wrap(PRESS_KEYS))) else emptyList()
		return KeyGrid(axes, cells)
	}

	/** Where the point ([x], [y]) of the mouth (in the rig's space) goes in [pose]. */
	fun point(x: Float, y: Float, pose: Pose): Pair<Float, Float> {
		val (u, v) = fit.toMouth(x, y)
		val (du, dv) = move(u, v, pose, tight = true)
		val (dx, dy) = fit.canvasDelta(du, dv)
		return (x + dx) to (y + dy)
	}

	/** Maps authored lip material through its fitted curve and local stroke frame. */
	fun strokePoint(upper: Boolean, x: Float, y: Float, pose: Pose): Pair<Float, Float> {
		val (u, v) = fit.toMouth(x, y)
		val (du, dv) = strokeMove(upper, u, v, pose)
		val (dx, dy) = fit.canvasDelta(du, dv)
		return (x + dx) to (y + dy)
	}

	/**
	 * Generated strokes bind to the opening's curves, not to the material frame of an authored lip.
	 * Source contour residuals vanish on closure, including at the shared seam's end stations.
	 * Ribbon thickness is applied afterwards by MouthOutlineStroke and never contributes to the opening.
	 */
	fun strokeCenterPoint(upper: Boolean, x: Float, y: Float, pose: Pose): Pair<Float, Float> {
		val ep = eval(pose)
		val source = if (upper) target.u0World else target.l0World
		val moved = if (upper) ep.u1World else ep.l1World
		val columns = if (upper) target.uxMono0 else target.lxMono0
		val localX = target.toLocalPx(x, y).first
		val sourceAt = MouthRigMath.interp1D(localX.coerceIn(columns.first(), columns.last()), columns, uDense)
		fun sample(curve: FloatArray, at: Float): Pair<Float, Float> {
			val f = at.coerceIn(0f, 1f) * (stations - 1)
			val i = f.toInt().coerceAtMost(stations - 2)
			val t = f - i
			return (curve[i * 2] * (1f - t) + curve[(i + 1) * 2] * t) to
				(curve[i * 2 + 1] * (1f - t) + curve[(i + 1) * 2 + 1] * t)
		}
		val rest = sample(source, sourceAt)
		val posed = sample(moved, posedStation(sourceAt, x, y, ep))
		return (posed.first + (x - rest.first) * ep.restContourWeight) to
			(posed.second + (y - rest.second) * ep.restContourWeight)
	}

	/**
	 * A drawn closed mouth's grid: it bends with the form - corners up into a smile, down into a pout - narrowing or
	 * widening about its middle. It shows only while the mouth is shut.
	 */
	fun closedGrid(positions: FloatArray, frame: Bounds, mouthForm: String): KeyGrid<MeshOffsets> =
		KeyGrid(listOf(KeyAxis(mouthForm, Floats.wrap(FORM_KEYS))), FORM_KEYS.mapIndexed { f, formVal ->
			KeyCell(Ints.values(f), form(positions, frame) { u, v -> closedMove(u, v, pose(formVal, 0f)) })
		})

	/**
	 * The mouth's additive shapes (vowels + bilateral & unilateral facial capture + tongue-out).
	 */
	fun shapes(
		positions: FloatArray,
		frame: Bounds,
		closedLayer: Boolean,
		visible: (Boolean) -> Float,
		tongue: Boolean = false,
		follow: Follow = Follow.WHOLE,
		mouthOpen: String = "ParamMouthOpenY",
		chin: Float = 0.6f,
	): List<BlendBinding<MeshShape>> {
		val innerCaptureAtOpen = !closedLayer && (follow == Follow.UPPER_TEETH || follow == Follow.LOWER_TEETH ||
			follow == Follow.TONGUE || follow == Follow.PROTRUDING_TONGUE)
		val closedLip = (follow == Follow.UPPER_LIP || follow == Follow.LOWER_LIP) && isClosedDrawnLip(follow == Follow.UPPER_LIP, positions)
		val baseFn: (Pose) -> FloatArray = { pose ->
			(if (closedLayer) form(positions, frame) { u, v -> closedMove(u, v, pose) }
			else form(positions, frame, pose, follow, chin, closedLip)).deltas.shared()
		}
		return buildShapeBindings(baseFn, innerCaptureAtOpen, pressKeyed = !closedLayer, visible = visible, mouthOpen = mouthOpen) +
			buildTongueShapes(positions, frame, closedLayer, follow, visible, mouthOpen, chin) +
			if (options.capture && follow in setOf(Follow.UPPER_LIP, Follow.LOWER_LIP)) listOf(
				BlendBinding(CHEEK_PUFF, Floats.values(0f, 1f), 0, listOf(null,
					meshShape(baseFn(pose(0f, 0f).copy(cheek = 1f)), opacity = Float.NaN)))) else emptyList()
	}

	/**
	 * Companion unclipped protruding tongue bindings (`<tongueId>_Out`): completely transparent (`0f`) at rest and on all
	 * non-tongue bindings, ramping to [sourceOpacity] on `ParamTongueOut > 0` while keeping `ParamTongueOut` a pure
	 * blend shape parameter.
	 */
	fun protrudingTongueShapes(
		positions: FloatArray,
		frame: Bounds,
		sourceOpacity: Float,
		mouthOpen: String = "ParamMouthOpenY",
		chin: Float = 0.6f,
	): List<BlendBinding<MeshShape>> {
		val baseFn: (Pose) -> FloatArray = { pose -> form(positions, frame, pose, Follow.PROTRUDING_TONGUE, chin).deltas.shared() }
		val nonTongue = buildShapeBindings(baseFn, innerCaptureAtOpen = true, pressKeyed = true, visible = { Float.NaN }, mouthOpen = mouthOpen)
		if (!options.capture || !options.tongue) return nonTongue
		val poseEarly = Pose(open = 0.48f, width = -0.05f, tongueOut = 0.12f)
		val poseFull = Pose(open = 0.56f, width = -0.05f, tongueOut = 1f)
		val tngBinding = BlendBinding(
			TONGUE_OUT,
			Floats.values(0f, 0.12f, 1f),
			0,
			listOf(
				null,
				meshShape(baseFn(poseEarly), opacity = sourceOpacity),
				meshShape(baseFn(poseFull), opacity = sourceOpacity),
			),
		)
		return nonTongue + tngBinding
	}

	/**
	 * The same shapes for a mesh whose deltas at a pose [deltas] gives (such as a generated lip ribbon).
	 */
	fun shapes(
		deltas: (Pose) -> FloatArray,
		pressKeyed: Boolean = true,
		visible: (Boolean) -> Float,
		mouthOpen: String = "ParamMouthOpenY",
	): List<BlendBinding<MeshShape>> = buildShapeBindings(deltas, innerCaptureAtOpen = false, pressKeyed = pressKeyed, visible = visible, mouthOpen = mouthOpen)

	/**
	 * Lower-face jaw, cheek-puff, and (when [lippedSkin] is true) shared perioral rim-follow shapes on `FACE`.
	 */
	fun faceShapes(
		positions: FloatArray,
		frame: Bounds,
		chin: Float,
		nose: Boolean,
		mouthOpen: String,
		spring: String?,
		lippedSkin: Boolean = false,
	): List<BlendBinding<MeshShape>> = buildFaceShapes(positions, frame, chin, nose, mouthOpen, spring, lippedSkin)

	/**
	 * The mouth's inside lagging behind its lips as the head turns (`mouth.interior-depth`).
	 */
	fun depthShapes(positions: FloatArray, frame: Bounds, depth: Float, angleX: String, angleY: String): List<BlendBinding<MeshShape>> =
		buildDepthShapes(positions, frame, depth, angleX, angleY)

	companion object {
		/** The openness where the lips part and a drawn closed mouth hands over to the open one. */
		const val SWAP = 0.05f
		private const val NEAREST_STEPS = 96
		val OPEN_KEYS = floatArrayOf(0f, SWAP, 0.25f, 0.5f, 1f)
		val PRESS_KEYS = floatArrayOf(-1f, 0f, 1f)
		val FORM_KEYS = floatArrayOf(-1f, -0.5f, 0f, 0.5f, 1f)

		val VOWELS = listOf('A', 'I', 'U', 'E', 'O').map { it to "Param$it" }
		const val MOUTH_X = "ParamMouthX"
		const val CORNER_L = "ParamMouthCornerL"
		const val CORNER_R = "ParamMouthCornerR"
		const val PUCKER_WIDEN = "ParamMouthPuckerWiden"
		const val PUCKER_WIDEN_L = "ParamMouthPuckerWidenL"
		const val PUCKER_WIDEN_R = "ParamMouthPuckerWidenR"
		const val SHRUG = "ParamMouthShrug"
		const val FUNNEL = "ParamMouthFunnel"
		const val PRESS_OPEN = "ParamMouthPressLipOpen"
		const val CHEEK_PUFF = "ParamCheekPuff"
		const val JAW_OPEN = "ParamJawOpen"
		const val TONGUE_OUT = "ParamTongueOut"
		const val SPRING = "ParamMouthSpring"
		/** The shapes that open the mouth: they show its open parts and hide a drawn closed mouth. */
		val OPENING = VOWELS.map { it.second }.toSet() + PRESS_OPEN + TONGUE_OUT + FUNNEL
	}
}
