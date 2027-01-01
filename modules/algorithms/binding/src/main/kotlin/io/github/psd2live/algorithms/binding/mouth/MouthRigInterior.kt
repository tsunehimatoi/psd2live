/** Lip stroke, opening, teeth, tongue, deep fill, and closed-mouth part motions for MouthRig. */
package io.github.psd2live.algorithms.binding

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** How much of a smile's opening the upper teeth fill at most, from its top. */
private const val SMILE_TEETH_SHOW = 0.5f
private const val TONGUE_SHARE = 0.35f

internal fun MouthRig.strokeRaw(upper: Boolean, xRig: Float, yRig: Float, ep: MouthRig.EvaluatedPose): Pair<Float, Float> {
	val c0 = if (upper) target.u0World else target.l0World
	val c1 = if (upper) ep.u1World else ep.l1World
	val t0 = if (upper) target.tU0 else target.tL0
	val t1 = if (upper) ep.tU1 else ep.tL1

	var bestSeg = 0
	var bestT = 0f
	var bestDist2 = Float.POSITIVE_INFINITY
	for (i in 0 until stations - 1) {
		val ax = c0[i * 2]; val ay = c0[i * 2 + 1]
		val bx = c0[(i + 1) * 2]; val by = c0[(i + 1) * 2 + 1]
		val vx = bx - ax; val vy = by - ay
		val segLen2 = vx * vx + vy * vy
		val tSeg = if (segLen2 > 1e-10f) (((xRig - ax) * vx + (yRig - ay) * vy) / segLen2).coerceIn(0f, 1f) else 0f
		val px = ax + tSeg * vx; val py = ay + tSeg * vy
		val dx = xRig - px; val dy = yRig - py
		val d2 = dx * dx + dy * dy
		if (d2 < bestDist2) {
			bestDist2 = d2
			bestSeg = i
			bestT = tSeg
		}
	}

	val i0 = bestSeg; val i1 = bestSeg + 1; val s = bestT; val oms = 1f - s
	val uAt = (i0 + s) / (stations - 1).toFloat()
	val c0x = c0[i0 * 2] * oms + c0[i1 * 2] * s
	val c0y = c0[i0 * 2 + 1] * oms + c0[i1 * 2 + 1] * s
	val at = posedStation(uAt, c0x, c0y, ep) * (stations - 1)
	val j0 = at.toInt().coerceIn(0, stations - 2); val j1 = j0 + 1
	val r = at - j0; val omr = 1f - r
	val c1x = c1[j0 * 2] * omr + c1[j1 * 2] * r
	val c1y = c1[j0 * 2 + 1] * omr + c1[j1 * 2 + 1] * r

	var t0x = t0[i0 * 2] * oms + t0[i1 * 2] * s
	var t0y = t0[i0 * 2 + 1] * oms + t0[i1 * 2 + 1] * s
	val l0Len = hypot(t0x, t0y).coerceAtLeast(1e-8f)
	t0x /= l0Len; t0y /= l0Len
	val n0x = -t0y; val n0y = t0x

	var t1x = t1[j0 * 2] * omr + t1[j1 * 2] * r
	var t1y = t1[j0 * 2 + 1] * omr + t1[j1 * 2 + 1] * r
	val l1Len = hypot(t1x, t1y).coerceAtLeast(1e-8f)
	t1x /= l1Len; t1y /= l1Len
	val n1x = -t1y; val n1y = t1x

	val closeVal = 1f - ep.restContourWeight
	val relX = xRig - c0x; val relY = yRig - c0y
	val tau = relX * t0x + relY * t0y
	val nu = relX * n0x + relY * n0y

	var nuScale = 1f - 0.22f * max(0f, -ep.pose.press) * closeVal
	if (!upper && target.isLayeredArt) {
		nuScale *= (1f - 0.30f * closeVal)
	}
	val keepPx = max(1.6f * target.linePx, 0.045f * target.widthPx)
	val nuClamped = nu.coerceIn(-keepPx, keepPx)
	val nuEff = nuClamped * nuScale + (nu - nuClamped) * (1f - closeVal)

	val posedX = c1x + tau * t1x + nuEff * n1x
	val posedY = c1y + tau * t1y + nuEff * n1y
	return (posedX - xRig) to (posedY - yRig)
}

internal fun MouthRig.strokeMove(upper: Boolean, u: Float, v: Float, pose: MouthRig.Pose): Pair<Float, Float> {
	val ep = eval(pose)
	val (xRig, yRig) = fit.toCanvas(u, v)
	val (dx, dy) = strokeRaw(upper, xRig, yRig, ep)
	// Anchor the material at its own lip station. A corner frame anchored at the
	// endpoint would retain the source arc's height as if it were stroke thickness.
	return rigDeltaToMouth(dx, dy)
}

internal fun MouthRig.openingMove(u: Float, v: Float, pose: MouthRig.Pose): Pair<Float, Float> {
	if (!target.isLayeredArt && target.hasLines) {
		val uc = u.coerceIn(0f, 1f)
		val r = v - fit.baseline(u)
		val lined = min(line, (drawnLower(uc) - drawnUpper(uc)).coerceAtLeast(0f) / 2f)
		val (_, ux, uy) = nearestEdge(::drawnUpper, u, r)
		val (_, lx, ly) = nearestEdge(::drawnLower, u, r)
		val toUpper = hypot(ux, uy); val toLower = hypot(lx, ly)
		val upper = strokeMove(true, u, v, pose)
		if (r <= drawnUpper(uc) || toUpper <= lined) return upper
		val lower = strokeMove(false, u, v, pose)
		if (r >= drawnLower(uc) || toLower <= lined) return lower
		val a = (toUpper - lined).let { it * it }
		val b = (toLower - lined).let { it * it }
		val t = (a / (a + b).coerceAtLeast(1e-10f)).coerceIn(0f, 1f)
		return (upper.first + (lower.first - upper.first) * t) to (upper.second + (lower.second - upper.second) * t)
	}

	val ep = eval(pose)
	val (xRig, yRig) = fit.toCanvas(u, v)
	val (xLoc, yLoc) = target.toLocalPx(xRig, yRig)
	val ox = target.openColsXLoc
	val xFirst = ox.first(); val xLast = ox.last()
	val xClamped = xLoc.coerceIn(xFirst, xLast)
	val extraX = xLoc - xClamped
	val top0 = MouthRigMath.interp1D(xClamped, ox, target.openTopYLoc)
	val bot0 = MouthRigMath.interp1D(xClamped, ox, target.openBotYLoc)
	// A narrow corner still spans the complete opening. A pixel-sized floor
	// would pull its bottom boundary away from the corresponding lower lip.
	val span0 = max(bot0 - top0, 1e-7f * target.widthPx)
	val frac = (yLoc - top0) / span0
	val fracCl = frac.coerceIn(0f, 1f)

	// Lip stations are sampled by arc length, not by horizontal position. Each
	// rim therefore has its own station at this column of the opening artwork.
	val (xRefRig, yRefRig) = if (xClamped == xLoc) xRig to yRig else target.localPxToRig(xClamped, yLoc)
	fun edge(xs: FloatArray, posed: FloatArray): Pair<Float, Float> {
		val sourceAt = MouthRigMath.interp1D(xClamped.coerceIn(xs.first(), xs.last()), xs, uDense)
		val at = posedStation(sourceAt, xRefRig, yRefRig, ep) * (stations - 1)
		val i = at.toInt().coerceIn(0, stations - 2)
		val t = at - i
		return (posed[i * 2] * (1f - t) + posed[(i + 1) * 2] * t) to
			(posed[i * 2 + 1] * (1f - t) + posed[(i + 1) * 2 + 1] * t)
	}
	val (ux, uy) = edge(target.uxMono0, ep.u1LocPx)
	val (lx, ly) = edge(target.lxMono0, ep.l1LocPx)

	val newXLoc = (1f - fracCl) * ux + fracCl * lx + extraX * ep.xScale * ep.restContourWeight
	val outScale = ((ly - uy) / span0).coerceIn(0f, 1.5f)
	val newYLoc = when {
		yLoc < top0 -> uy + (yLoc - top0) * outScale
		yLoc > bot0 -> ly + (yLoc - bot0) * outScale
		else -> (1f - fracCl) * uy + fracCl * ly
	}
	val (dxRig, dyRig) = target.localDeltaToRig(newXLoc - xLoc, newYLoc - yLoc)
	return rigDeltaToMouth(dxRig, dyRig)
}

internal fun MouthRig.teethAt(u: Float, v: Float, pose: MouthRig.Pose, upper: Boolean, depth: Float = 0f): Pair<Float, Float> {
	val ep = eval(pose)
	val (xRig, yRig) = fit.toCanvas(u, v)
	val (xLoc, yLoc) = target.toLocalPx(xRig, yRig)
	val w = target.widthPx
	val xi = xLoc / max(w, 1e-4f)

	var dyBase = MouthRigMath.evalCubic(if (upper) ep.utCubic else ep.ltCubic, xi).first
	val formEff = (pose.form * options.formStrength).coerceIn(-1.5f, 1.5f)
	val smile = max(0f, formEff).coerceAtMost(1.5f)

	if (upper && depth > 0f && smile > 0f) {
		val (top, bottom) = edges(pose, 0.5f)
		val capMouth = top - drawnUpper(0.5f) + SMILE_TEETH_SHOW * (bottom - top).coerceAtLeast(0f) - depth
		val capPx = capMouth * fit.width
		if (capPx < dyBase) {
			dyBase += (capPx - dyBase) * smile.coerceAtMost(1f)
		}
	}

	val widenScale = if (options.teethWiden != 0f && smile > 0f) options.teethWiden * smile else 0f
	val dxLoc: Float
	val dyLoc: Float
	if (ep.hasAsym) {
		if (upper) {
			val relY = yLoc - ep.yUtPivot
			dxLoc = ep.axU + (ep.kxUt + widenScale) * xLoc - ep.sinThetaUt * relY
			dyLoc = dyBase + (ep.cosThetaUt - 1f) * relY
		} else {
			val relY = yLoc - ep.yLtPivot
			dxLoc = ep.axL + (ep.kxLt + widenScale) * xLoc - ep.sinThetaLt * relY
			dyLoc = dyBase + (ep.cosThetaLt - 1f) * relY
		}
	} else {
		dxLoc = widenScale * xLoc
		dyLoc = dyBase
	}
	val (dxRig, dyRig) = target.localDeltaToRig(dxLoc, dyLoc)
	return rigDeltaToMouth(dxRig, dyRig)
}

internal fun MouthRig.tongueMove(u: Float, v: Float, pose: MouthRig.Pose, protruding: Boolean): Pair<Float, Float> {
	val ep = eval(pose)
	val (xRig, yRig) = fit.toCanvas(u, v)
	val (xLoc, yLoc) = target.toLocalPx(xRig, yRig)
	val w = target.widthPx

	if (pose.tongueOut <= 0.02f) {
		val dxLoc: Float
		val dyLoc: Float
		if (!ep.hasAsym) {
			dxLoc = ep.tongueDx
			dyLoc = TONGUE_SHARE * ep.dlSymMid
		} else {
			val xi = xLoc / max(w, 1e-4f)
			val (dyAsym, dAsymDxi) = MouthRigMath.evalCubic(ep.tngAsymCubic, xi)
			val slope = dAsymDxi / max(w, 1e-4f)
			val theta = atan(slope).coerceIn(-0.50f, 0.50f)
			dxLoc = ep.tongueDx + 0.25f * ep.dxxMean * xLoc - 0.70f * sin(theta) * yLoc
			dyLoc = TONGUE_SHARE * ep.dlSymMid + dyAsym + (cos(theta) - 1f) * yLoc
		}
		val (dxRig, dyRig) = target.localDeltaToRig(dxLoc, dyLoc)
		return rigDeltaToMouth(dxRig, dyRig)
	}

	// Anatomical TongueOut: anchor root inside open mouth, extend tip downward, taper tip width inside corners.
	val tb = target.tongueBoundsLocal ?: Bounds(-0.28f * w, target.u0LocPx[midIdx * 2 + 1], 0.28f * w, target.l0LocPx[midIdx * 2 + 1])
	val dlMid = ep.l1LocPx[midIdx * 2 + 1] - target.l0LocPx[midIdx * 2 + 1]
	val u1MidY = ep.u1LocPx[midIdx * 2 + 1]
	val l1MidY = ep.l1LocPx[midIdx * 2 + 1]
	var yTopNew = tb.top + 0.45f * dlMid
	if (protruding) {
		yTopNew = max(yTopNew, u1MidY + 0.35f * target.linePx)
	}
	var yBotNew = l1MidY + (-0.02f + 0.62f * pose.tongueOut) * target.h0Px
	yBotNew = max(yBotNew, yTopNew + 0.35f * tb.height.coerceAtLeast(1f))

	val s = (yLoc - tb.top) / tb.height.coerceAtLeast(1f)
	val sCl = s.coerceIn(0f, 1f)
	var yNew = yTopNew + s * (yBotNew - yTopNew)

	var uMinX = Float.POSITIVE_INFINITY
	var uMaxX = Float.NEGATIVE_INFINITY
	for (i in 0 until stations) {
		val ux = ep.u1LocPx[i * 2]
		if (ux < uMinX) uMinX = ux
		if (ux > uMaxX) uMaxX = ux
	}
	val openSpan = max(uMaxX - uMinX, 1f)
	val targetTngW = 0.78f * openSpan
	val baseTngW = tb.width.coerceAtLeast(1f)
	val sxTip = min(1f, targetTngW / baseTngW)
	val sxRow = 1f - (1f - sxTip) * (0.25f + 0.75f * sCl) * min(1f, pose.tongueOut * 1.3f)
	val txMid = tb.centerX
	val openMidX = 0.5f * (ep.u1LocPx[midIdx * 2] + ep.l1LocPx[midIdx * 2])
	val xCenter = (1f - sCl) * (txMid + ep.tongueDx) + sCl * openMidX
	val xNew = xCenter + (xLoc - txMid) * sxRow

	if (protruding) {
		// Guarantee unclipped protruding tongue never pokes above the posed upper lip contour.
		val uAtX = ((xNew - uMinX) / openSpan).coerceIn(0f, 1f)
		val f = uAtX * (stations - 1); val idx = f.toInt().coerceAtMost(stations - 2); val frac = f - idx
		val uYAtX = ep.u1LocPx[idx * 2 + 1] * (1f - frac) + ep.u1LocPx[(idx + 1) * 2 + 1] * frac
		yNew = max(yNew, uYAtX + 0.35f * target.linePx)
	}

	val (dxRig, dyRig) = target.localDeltaToRig(xNew - xLoc, yNew - yLoc)
	return rigDeltaToMouth(dxRig, dyRig)
}

internal fun MouthRig.deepMove(pose: MouthRig.Pose): Pair<Float, Float> {
	val ep = eval(pose)
	if (abs(ep.shiftXPx) <= 1e-6f) return 0f to 0f
	val (dxRig, dyRig) = target.localDeltaToRig(0.75f * ep.shiftXPx, 0f)
	return rigDeltaToMouth(dxRig, dyRig)
}

internal fun MouthRig.closedMove(u: Float, v: Float, pose: MouthRig.Pose): Pair<Float, Float> {
	val ep = eval(pose.copy(open = 0f))
	val ref = shutEval
	val uc = u.coerceIn(0f, 1f)
	val f = uc * (stations - 1)
	val idx = f.toInt().coerceAtMost(stations - 2)
	val s = f - idx; val oms = 1f - s

	val refMidU = 0.5f * ((ref.u1MouthU[idx] + ref.l1MouthU[idx]) * oms + (ref.u1MouthU[idx + 1] + ref.l1MouthU[idx + 1]) * s)
	val refMidV = 0.5f * ((ref.u1MouthV[idx] + ref.l1MouthV[idx]) * oms + (ref.u1MouthV[idx + 1] + ref.l1MouthV[idx + 1]) * s)
	val curMidU = 0.5f * ((ep.u1MouthU[idx] + ep.l1MouthU[idx]) * oms + (ep.u1MouthU[idx + 1] + ep.l1MouthU[idx + 1]) * s)
	val curMidV = 0.5f * ((ep.u1MouthV[idx] + ep.l1MouthV[idx]) * oms + (ep.u1MouthV[idx + 1] + ep.l1MouthV[idx + 1]) * s)

	val widthRatio = ((ep.u1MouthU.last() - ep.u1MouthU.first()) / (ref.u1MouthU.last() - ref.u1MouthU.first()).coerceAtLeast(0.2f))
	val un = curMidU + (u - refMidU) * widthRatio
	val vn = v + (fit.baseline(un) - fit.baseline(u)) + (curMidV - refMidV)
	return (un - u) to (vn - v)
}
