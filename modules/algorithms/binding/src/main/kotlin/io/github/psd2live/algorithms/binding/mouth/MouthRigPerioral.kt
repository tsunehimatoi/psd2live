/** Perioral skin field, jaw/cheek coupling, and lip-skin deformation helpers for MouthRig. */
package io.github.psd2live.algorithms.binding

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal fun MouthRig.faceBaseMoveLocal(xLoc: Float, yLoc: Float, ep: MouthRig.EvaluatedPose, chin: Float): Pair<Float, Float> {
	val w = target.widthPx
	val vx = xLoc / max(w, 1e-4f)
	val vy = yLoc / max(w, 1e-4f)
	var dx = 0f
	var dy = 0f
	if (options.jaw || abs(ep.pose.jaw) > 1e-6f) {
		val chinSpan = max(0.35f, chin * 2.2f)
		val tJaw = ((vy - 0.22f) / chinSpan).coerceIn(0f, 1f)
		val wJaw = tJaw * tJaw * (3f - 2f * tJaw) * exp(-0.32f * vx * vx)
		val openJawTerm = if (options.jaw && target.isLayeredArt) 0.14f * (max(0f, ep.openRatio - 0.2f) - 0.8f) else 0f
		val jawAmt = (openJawTerm + 0.24f * ep.pose.jaw) * target.h0Px
		dy += wJaw * jawAmt
		dx += -vx * 0.10f * wJaw * jawAmt
	}
	if (ep.pose.cheek > 1e-5f) {
		val across = ((abs(vx) - 0.32f) / 0.85f).coerceIn(0f, 1f)
		val down = (1f - abs(vy - 0.18f) / 0.95f).coerceIn(0f, 1f)
		val wc = sin(0.5f * PI.toFloat() * across) * down * down
		dx += (if (vx >= 0f) 1f else -1f) * 0.11f * w * ep.pose.cheek * wc
		dy += 0.02f * w * ep.pose.cheek * wc
	}

	return dx to dy
}

internal fun MouthRig.buildSkinField(): MouthSkinField? {
	val upper = target.upperLipBoundsLocal
	val lower = target.lowerLipBoundsLocal
	if (!target.isLayeredArt || upper == null || lower == null) return null
	var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
	var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
	for (i in 0 until stations) {
		minX = min(minX, min(target.u0LocPx[i * 2], target.l0LocPx[i * 2]))
		maxX = max(maxX, max(target.u0LocPx[i * 2], target.l0LocPx[i * 2]))
		minY = min(minY, min(target.u0LocPx[i * 2 + 1], target.l0LocPx[i * 2 + 1]))
		maxY = max(maxY, max(target.u0LocPx[i * 2 + 1], target.l0LocPx[i * 2 + 1]))
	}
	val w = target.widthPx
	val perioral = Bounds(minX - 0.25f * w, minY - 0.22f * w, maxX + 0.25f * w, maxY + 0.28f * w)
	return MouthSkinField(target.u0LocPx, target.l0LocPx, upper.union(lower).union(perioral))
}

internal fun MouthRig.buildClosedSkinField(): MouthSkinField? {
	val upper = target.upperLipBoundsLocal
	val lower = target.lowerLipBoundsLocal
	if (!target.isLayeredArt || upper == null || lower == null) return null
	val seamU = shutEval.u1LocPx
	val seamL = shutEval.l1LocPx
	var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
	var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
	for (i in 0 until stations) {
		minX = min(minX, min(seamU[i * 2], seamL[i * 2]))
		maxX = max(maxX, max(seamU[i * 2], seamL[i * 2]))
		minY = min(minY, min(seamU[i * 2 + 1], seamL[i * 2 + 1]))
		maxY = max(maxY, max(seamU[i * 2 + 1], seamL[i * 2 + 1]))
	}
	val w = target.widthPx
	val perioral = Bounds(minX - 0.25f * w, minY - 0.22f * w, maxX + 0.25f * w, maxY + 0.28f * w)
	return MouthSkinField(seamU, seamL, upper.union(lower).union(perioral))
}

internal fun MouthRig.isClosedDrawnLip(upper: Boolean, positions: FloatArray): Boolean {
	if (!target.isLayeredArt || closedSkinField == null) return false
	val w = target.widthPx.coerceAtLeast(1e-4f)
	val u0MidY = target.u0LocPx[midIdx * 2 + 1]
	val l0MidY = target.l0LocPx[midIdx * 2 + 1]
	val span = (l0MidY - u0MidY).coerceAtLeast(1e-4f)
	val margin = max(0.35f * span, 0.03f * w)
	for (i in positions.indices step 2) {
		val (xLoc, yLoc) = target.toLocalPx(positions[i], positions[i + 1])
		if (abs(xLoc) > 0.20f * w) continue
		if (upper) {
			if (yLoc >= u0MidY + margin && yLoc <= l0MidY + 0.10f * span) return true
		} else {
			if (yLoc <= l0MidY - margin && yLoc >= u0MidY - 0.10f * span) return true
		}
	}
	return false
}

internal fun MouthRig.lipSkinMoveClosed(upper: Boolean, u: Float, v: Float, pose: MouthRig.Pose, chin: Float): Pair<Float, Float> {
	val field = closedSkinField ?: return 0f to 0f
	if (pose == MouthRig.Pose(open = 0f)) return 0f to 0f
	val ep = eval(pose)
	val shut = shutEval
	val (xRig, yRig) = fit.toCanvas(u, v)
	val (xLoc, yLoc) = target.toLocalPx(xRig, yRig)
	fun outsideDelta(x: Float, y: Float): Pair<Float, Float> {
		val a = faceBaseMoveLocal(x, y, ep, chin)
		val b = faceBaseMoveLocal(x, y, shut, chin)
		return (a.first - b.first) to (a.second - b.second)
	}
	val posed = closedSkinPoses.computeIfAbsent(ep.pose to chin) {
		field.pose(ep.u1LocPx, ep.l1LocPx, ::outsideDelta)
	}
	val (dxLoc, dyLoc) = posed.displacement(xLoc, yLoc, upper) ?: outsideDelta(xLoc, yLoc)
	val (dxRig, dyRig) = target.localDeltaToRig(dxLoc, dyLoc)
	return rigDeltaToMouth(dxRig, dyRig)
}

internal fun MouthRig.lippedFaceMoveLocal(xLoc: Float, yLoc: Float, ep: MouthRig.EvaluatedPose, chin: Float): Pair<Float, Float> {
	val field = skinField ?: return faceBaseMoveLocal(xLoc, yLoc, ep, chin).let { base ->
		val rim = perioralRimFollowLocal(xLoc, yLoc, ep)
		(base.first + rim.first) to (base.second + rim.second)
	}
	val posed = skinPoses.computeIfAbsent(ep.pose to chin) {
		field.pose(ep.u1LocPx, ep.l1LocPx) { x, y -> faceBaseMoveLocal(x, y, ep, chin) }
	}
	return posed.displacement(xLoc, yLoc) ?: faceBaseMoveLocal(xLoc, yLoc, ep, chin)
}

internal fun MouthRig.lipSkinMove(upper: Boolean, u: Float, v: Float, pose: MouthRig.Pose, chin: Float): Pair<Float, Float> {
	if (skinField == null) return legacyLipSkinMove(upper, u, v, pose, chin)
	val ep = eval(pose)
	val (xRig, yRig) = fit.toCanvas(u, v)
	val (xLoc, yLoc) = target.toLocalPx(xRig, yRig)
	val field = requireNotNull(skinField)
	val posed = skinPoses.computeIfAbsent(ep.pose to chin) {
		field.pose(ep.u1LocPx, ep.l1LocPx) { x, y -> faceBaseMoveLocal(x, y, ep, chin) }
	}
	val (dxLoc, dyLoc) = posed.displacement(xLoc, yLoc, upper) ?: faceBaseMoveLocal(xLoc, yLoc, ep, chin)
	val (dxRig, dyRig) = target.localDeltaToRig(dxLoc, dyLoc)
	return rigDeltaToMouth(dxRig, dyRig)
}

internal fun MouthRig.perioralRimFollowLocal(xLoc: Float, yLoc: Float, ep: MouthRig.EvaluatedPose): Pair<Float, Float> {
	val w = target.widthPx
	val uxMin = target.uxMono0.first(); val uxMax = target.uxMono0.last()
	val lxMin = target.lxMono0.first(); val lxMax = target.lxMono0.last()

	val uu = MouthRigMath.interp1D(xLoc.coerceIn(uxMin, uxMax), target.uxMono0, uDense)
	val lu = MouthRigMath.interp1D(xLoc.coerceIn(lxMin, lxMax), target.lxMono0, uDense)

	val fu = uu * (stations - 1); val iu = fu.toInt().coerceAtMost(stations - 2); val su = fu - iu; val omu = 1f - su
	val fl = lu * (stations - 1); val il = fl.toInt().coerceAtMost(stations - 2); val sl = fl - il; val oml = 1f - sl

	val uy0 = target.u0LocPx[iu * 2 + 1] * omu + target.u0LocPx[(iu + 1) * 2 + 1] * su
	val ly0 = target.l0LocPx[il * 2 + 1] * oml + target.l0LocPx[(il + 1) * 2 + 1] * sl

	val duX = (ep.u1LocPx[iu * 2] - target.u0LocPx[iu * 2]) * omu + (ep.u1LocPx[(iu + 1) * 2] - target.u0LocPx[(iu + 1) * 2]) * su
	val duY = (ep.u1LocPx[iu * 2 + 1] - target.u0LocPx[iu * 2 + 1]) * omu + (ep.u1LocPx[(iu + 1) * 2 + 1] - target.u0LocPx[(iu + 1) * 2 + 1]) * su
	val dlX = (ep.l1LocPx[il * 2] - target.l0LocPx[il * 2]) * oml + (ep.l1LocPx[(il + 1) * 2] - target.l0LocPx[(il + 1) * 2]) * sl
	val dlY = (ep.l1LocPx[il * 2 + 1] - target.l0LocPx[il * 2 + 1]) * oml + (ep.l1LocPx[(il + 1) * 2 + 1] - target.l0LocPx[(il + 1) * 2 + 1]) * sl

	val midY = 0.5f * (uy0 + ly0)
	val sUlRaw = ((yLoc - (midY - 0.12f * w)) / (0.24f * w)).coerceIn(0f, 1f)
	val sUl = sUlRaw * sUlRaw * (3f - 2f * sUlRaw)
	val dRimX = (1f - sUl) * duX + sUl * dlX
	val dRimY = (1f - sUl) * duY + sUl * dlY

	val dxOut = max(0f, max(uxMin - xLoc, xLoc - uxMax))
	val dyUp = max(0f, uy0 - yLoc)
	val dyDn = max(0f, yLoc - ly0)
	val tx = ((dxOut - 0.20f * w) / (0.68f * w)).coerceIn(0f, 1f)

	val vxN = xLoc / max(w, 1e-4f)
	val noseCol = exp(-((vxN / 0.26f) * (vxN / 0.26f)))
	val nearUp = (0.14f * noseCol + 0.22f * (1f - noseCol)) * w
	val spanUp = (0.13f * noseCol + 0.36f * (1f - noseCol)) * w
	val tyU = ((dyUp - nearUp) / spanUp.coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
	val tyD = ((dyDn - 0.20f * w) / (0.58f * w)).coerceIn(0f, 1f)
	val t = hypot(tx, max(tyU, tyD)).coerceIn(0f, 1f)
	val wP = 1f - t * t * (3f - 2f * t)
	return (wP * dRimX) to (wP * dRimY)
}

internal fun MouthRig.legacyLipSkinMove(upper: Boolean, u: Float, v: Float, pose: MouthRig.Pose, chin: Float): Pair<Float, Float> {
	val ep = eval(pose)
	val (xRig, yRig) = fit.toCanvas(u, v)
	val (xLoc, yLoc) = target.toLocalPx(xRig, yRig)
	val w = target.widthPx

	val cxMono = if (upper) target.uxMono0 else target.lxMono0
	val c0Loc = if (upper) target.u0LocPx else target.l0LocPx
	val c1Loc = if (upper) ep.u1LocPx else ep.l1LocPx
	val xMin = cxMono.first(); val xMax = cxMono.last()

	val uParam = MouthRigMath.interp1D(xLoc.coerceIn(xMin, xMax), cxMono, uDense)
	val f = uParam * (stations - 1); val idx = f.toInt().coerceAtMost(stations - 2); val s = f - idx; val oms = 1f - s

	val y0Loc = c0Loc[idx * 2 + 1] * oms + c0Loc[(idx + 1) * 2 + 1] * s
	val dxLeft = max(0f, xMin - xLoc)
	val dxRight = max(0f, xLoc - xMax)
	val dyOut = if (upper) max(0f, y0Loc - yLoc) else max(0f, yLoc - y0Loc)

	val vxN = xLoc / max(w, 1e-4f)
	val noseCol = exp(-((vxN / 0.26f) * (vxN / 0.26f)))
	val pb = if (upper) target.upperLipBoundsLocal else target.lowerLipBoundsLocal
	val farL: Float; val farR: Float; val farY: Float
	if (pb != null) {
		farL = max(0.22f * w, 0.88f * (xMin - pb.left))
		farR = max(0.22f * w, 0.88f * (pb.right - xMax))
		if (upper) {
			var c0MinY = Float.POSITIVE_INFINITY
			for (i in 0 until stations) c0MinY = min(c0MinY, c0Loc[i * 2 + 1])
			val farYBase = max(0.26f * w, 0.88f * (c0MinY - pb.top))
			farY = noseCol * min(0.27f * w, farYBase) + (1f - noseCol) * (0.42f * w)
		} else {
			var c0MaxY = Float.NEGATIVE_INFINITY
			for (i in 0 until stations) c0MaxY = max(c0MaxY, c0Loc[i * 2 + 1])
			farY = max(0.28f * w, 0.88f * (pb.bottom - c0MaxY))
		}
	} else {
		farL = 0.45f * w; farR = 0.45f * w; farY = 0.45f * w
	}

	val nearX = 0.14f * w
	val nearY = if (upper) (0.14f * noseCol + 0.22f * (1f - noseCol)) * w else 0.18f * w
	val tx = max(
		((dxLeft - nearX) / (farL - nearX).coerceAtLeast(1e-4f)).coerceIn(0f, 1f),
		((dxRight - nearX) / (farR - nearX).coerceAtLeast(1e-4f)).coerceIn(0f, 1f),
	)
	val ty = ((dyOut - nearY) / (farY - nearY).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
	val t = hypot(tx, ty).coerceIn(0f, 1f)
	val wLip = 1f - t * t * (3f - 2f * t)

	val dRimX = (c1Loc[idx * 2] - c0Loc[idx * 2]) * oms + (c1Loc[(idx + 1) * 2] - c0Loc[(idx + 1) * 2]) * s
	var dRimY = (c1Loc[idx * 2 + 1] - c0Loc[idx * 2 + 1]) * oms + (c1Loc[(idx + 1) * 2 + 1] - c0Loc[(idx + 1) * 2 + 1]) * s
	val closeU = ep.closing[idx] * oms + ep.closing[idx + 1] * s
	dRimY += (if (upper) 1f else -1f) * 0.008f * w * closeU
	if (pose.press < -1e-5f) {
		val rollBand = sin(PI.toFloat() * (dyOut / (0.22f * w)).coerceIn(0f, 1f))
		val rollPx = (if (upper) 1f else -1f) * (-pose.press) * 0.045f * w * rollBand * sin(PI.toFloat() * uParam)
		dRimY += rollPx * (1f - t)
	}

	val (faceX, faceY) = lippedFaceMoveLocal(xLoc, yLoc, ep, chin)
	val dxLoc = wLip * dRimX + (1f - wLip) * faceX
	val dyLoc = wLip * dRimY + (1f - wLip) * faceY
	val (dxRig, dyRig) = target.localDeltaToRig(dxLoc, dyLoc)
	return rigDeltaToMouth(dxRig, dyRig)
}
