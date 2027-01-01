/** Target geometry construction, pose evaluation, and shared math helpers for MouthRig. */
package io.github.psd2live.algorithms.binding

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal fun MouthRig.buildTargetGeom(): MouthRig.TargetGeom {
	val lf = fit.layered
	if (lf != null) {
		val w = lf.frameWidth
		val u0LocPx = FloatArray(stations * 2) { lf.upperLocal65[it] * w }
		val l0LocPx = FloatArray(stations * 2) { lf.lowerLocal65[it] * w }
		val uxMono = FloatArray(stations)
		val lxMono = FloatArray(stations)
		val xiU0 = FloatArray(stations)
		val xiL0 = FloatArray(stations)
		val u0MU = FloatArray(stations)
		val u0MV = FloatArray(stations)
		val l0MU = FloatArray(stations)
		val l0MV = FloatArray(stations)
		for (i in 0 until stations) {
			val ux = u0LocPx[i * 2]
			val lx = l0LocPx[i * 2]
			uxMono[i] = if (i == 0) ux else max(uxMono[i - 1], ux)
			lxMono[i] = if (i == 0) lx else max(lxMono[i - 1], lx)
			xiU0[i] = ux / max(w, 1e-4f)
			xiL0[i] = lx / max(w, 1e-4f)
			val (umu, umv) = fit.toMouth(lf.upperWorld65[i * 2], lf.upperWorld65[i * 2 + 1])
			val (lmu, lmv) = fit.toMouth(lf.lowerWorld65[i * 2], lf.lowerWorld65[i * 2 + 1])
			u0MU[i] = umu; u0MV[i] = umv - fit.baseline(umu)
			l0MU[i] = lmu; l0MV[i] = lmv - fit.baseline(lmu)
		}
		val (tU0, nU0) = MouthThreeLayerModel.computeFrenet(lf.upperWorld65, stations)
		val (tL0, nL0) = MouthThreeLayerModel.computeFrenet(lf.lowerWorld65, stations)
		val ap0Mid = max(l0LocPx[midIdx * 2 + 1] - u0LocPx[midIdx * 2 + 1], 1e-4f)
		return MouthRig.TargetGeom(
			isLayeredArt = true,
			hasLines = lf.hasLines,
			centerX = lf.centerX,
			centerY = lf.centerY,
			exX = lf.exX,
			exY = lf.exY,
			widthPx = w,
			u0World = lf.upperWorld65,
			l0World = lf.lowerWorld65,
			u0LocalNorm = lf.upperLocal65,
			l0LocalNorm = lf.lowerLocal65,
			u0LocPx = u0LocPx,
			l0LocPx = l0LocPx,
			uxMono0 = uxMono,
			lxMono0 = lxMono,
			xiU0 = xiU0,
			xiL0 = xiL0,
			tU0 = tU0,
			nU0 = nU0,
			tL0 = tL0,
			nL0 = nL0,
			linePx = lf.lineNorm * w,
			h0Px = ap0Mid,
			ap0MidPx = ap0Mid,
			openColsXLoc = lf.openColsX,
			openTopYLoc = lf.openTopY,
			openBotYLoc = lf.openBotY,
			upperLipBoundsLocal = lf.upperLipBoundsLocal,
			lowerLipBoundsLocal = lf.lowerLipBoundsLocal,
			tongueBoundsLocal = lf.tongueBoundsLocal,
			hUtVis0 = lf.hUtVis0,
			utSideReserve = lf.utSideReserve,
			hLtVis0 = lf.hLtVis0,
			u0MouthU = u0MU,
			u0MouthV = u0MV,
			l0MouthU = l0MU,
			l0MouthV = l0MV,
		)
	}

	// Synthetic or whole-mouth fallback constructed directly from MouthFit + lineWidth.
	val leftPt = fit.toCanvas(0f, 0f)
	val rightPt = fit.toCanvas(1f, fit.cornerV)
	val w = hypot(rightPt.first - leftPt.first, rightPt.second - leftPt.second).coerceAtLeast(1e-4f)
	val exX = (rightPt.first - leftPt.first) / w
	val exY = (rightPt.second - leftPt.second) / w
	val eyX = -exY
	val eyY = exX
	val centerX = 0.5f * (leftPt.first + rightPt.first)
	val centerY = 0.5f * (leftPt.second + rightPt.second)
	val hasLines = line > 0f

	val u0World = FloatArray(stations * 2)
	val l0World = FloatArray(stations * 2)
	val u0LocalNorm = FloatArray(stations * 2)
	val l0LocalNorm = FloatArray(stations * 2)
	val u0LocPx = FloatArray(stations * 2)
	val l0LocPx = FloatArray(stations * 2)
	val uxMono = FloatArray(stations)
	val lxMono = FloatArray(stations)
	val xiU0 = FloatArray(stations)
	val xiL0 = FloatArray(stations)
	val u0MU = FloatArray(stations)
	val u0MV = FloatArray(stations)
	val l0MU = FloatArray(stations)
	val l0MV = FloatArray(stations)
	val openColsX = FloatArray(stations)
	val openTopY = FloatArray(stations)
	val openBotY = FloatArray(stations)

	for (i in 0 until stations) {
		val u = uDense[i]
		val baseV = fit.baseline(u)
		val uOuter = drawnUpper(u)
		val lOuter = drawnLower(u)
		val span = max(0f, lOuter - uOuter)
		val inset = if (hasLines) min(0.5f * line, 0.5f * span) else 0f
		val uv = uOuter + inset
		val lv = lOuter - inset
		val uw = fit.toCanvas(u, baseV + uv)
		val lw = fit.toCanvas(u, baseV + lv)
		u0World[i * 2] = uw.first; u0World[i * 2 + 1] = uw.second
		l0World[i * 2] = lw.first; l0World[i * 2 + 1] = lw.second

		val udx = uw.first - centerX; val udy = uw.second - centerY
		val ulx = udx * exX + udy * exY; val uly = udx * eyX + udy * eyY
		val ldx = lw.first - centerX; val ldy = lw.second - centerY
		val llx = ldx * exX + ldy * exY; val lly = ldx * eyX + ldy * eyY

		u0LocPx[i * 2] = ulx; u0LocPx[i * 2 + 1] = uly
		l0LocPx[i * 2] = llx; l0LocPx[i * 2 + 1] = lly
		u0LocalNorm[i * 2] = ulx / w; u0LocalNorm[i * 2 + 1] = uly / w
		l0LocalNorm[i * 2] = llx / w; l0LocalNorm[i * 2 + 1] = lly / w

		uxMono[i] = if (i == 0) ulx else max(uxMono[i - 1], ulx)
		lxMono[i] = if (i == 0) llx else max(lxMono[i - 1], llx)
		xiU0[i] = ulx / w
		xiL0[i] = llx / w
		u0MU[i] = u; u0MV[i] = uv
		l0MU[i] = u; l0MV[i] = lv
		openColsX[i] = 0.5f * (ulx + llx)
		openTopY[i] = uly
		openBotY[i] = lly
	}
	val (tU0, nU0) = MouthThreeLayerModel.computeFrenet(u0World, stations)
	val (tL0, nL0) = MouthThreeLayerModel.computeFrenet(l0World, stations)
	val ap0Mid = max(l0LocPx[midIdx * 2 + 1] - u0LocPx[midIdx * 2 + 1], 1e-4f)
	val linePx = line * fit.width
	return MouthRig.TargetGeom(
		isLayeredArt = false,
		hasLines = hasLines,
		centerX = centerX,
		centerY = centerY,
		exX = exX,
		exY = exY,
		widthPx = w,
		u0World = u0World,
		l0World = l0World,
		u0LocalNorm = u0LocalNorm,
		l0LocalNorm = l0LocalNorm,
		u0LocPx = u0LocPx,
		l0LocPx = l0LocPx,
		uxMono0 = uxMono,
		lxMono0 = lxMono,
		xiU0 = xiU0,
		xiL0 = xiL0,
		tU0 = tU0,
		nU0 = nU0,
		tL0 = tL0,
		nL0 = nL0,
		linePx = linePx,
		h0Px = ap0Mid,
		ap0MidPx = ap0Mid,
		openColsXLoc = openColsX,
		openTopYLoc = openTopY,
		openBotYLoc = openBotY,
		upperLipBoundsLocal = null,
		lowerLipBoundsLocal = null,
		tongueBoundsLocal = null,
		hUtVis0 = 0.20f * ap0Mid,
		utSideReserve = 0.12f * w,
		hLtVis0 = 0.10f * ap0Mid,
		u0MouthU = u0MU,
		u0MouthV = u0MV,
		l0MouthU = l0MU,
		l0MouthV = l0MV,
	)
}

internal fun MouthRig.computeMaxillaShutHoldPx(): Float {
	val shutCurve = model.transferToTargetLocal(
		model.evaluateNormalized(openY = 0f, form = 0f),
		target.u0LocalNorm, target.l0LocalNorm, target.hasLines,
		closedGap = gap * fit.width / target.widthPx,
		customCurveDelta = customCurveDelta,
		closedMidlineLocal = closedMidlineLocal,
	)
	val midCurve = model.transferToTargetLocal(
		model.evaluateNormalized(openY = 0.48f, form = 0f),
		target.u0LocalNorm, target.l0LocalNorm, target.hasLines,
		closedGap = gap * fit.width / target.widthPx,
		customCurveDelta = customCurveDelta,
		closedMidlineLocal = closedMidlineLocal,
	)
	val w = target.widthPx
	val u0MidY = target.u0LocPx[midIdx * 2 + 1]
	val duShut = shutCurve.upperLocal[midIdx * 2 + 1] * w - u0MidY
	val duAt048 = midCurve.upperLocal[midIdx * 2 + 1] * w - u0MidY
	return min(duAt048, max(0f, duShut - 0.48f * target.hUtVis0))
}

internal fun MouthRig.effectiveOpen(open: Float): Float {
	if (open <= 0f || open >= 1f || abs(options.early - 0.35f) < 1e-4f) return open
	val k = (options.early / 0.35f).coerceIn(0.3f, 2.2f)
	return if (open <= 0.25f) (open * k).coerceAtMost(0.85f)
	else {
		val start = (0.25f * k).coerceAtMost(0.85f)
		start + (1f - start) * ((open - 0.25f) / 0.75f)
	}
}

internal fun MouthRig.computePose(pose: MouthRig.Pose): MouthRig.EvaluatedPose {
	val openEff = effectiveOpen(pose.open)
	val extraOpen = max(0f, pose.open - 1f)
	val narrowAdd = if (options.narrow > 1e-5f) {
		-options.narrow * sin(PI.toFloat() * (pose.open / 0.7f).coerceIn(0f, 1f))
	} else 0f
	val widthEff = pose.width + narrowAdd
	val formEff = (pose.form * options.formStrength).coerceIn(-1.5f, 1.5f)
	val closedGapNorm = gap * fit.width / target.widthPx

	val srcPose = model.evaluateNormalized(
		openY = openEff,
		form = formEff,
		press = pose.press,
		mouthX = pose.mouthX,
		width = widthEff,
		funnel = pose.funnel,
		shrug = pose.shrug,
		jaw = pose.jaw,
		cornerLUp = pose.cornerLUp,
		cornerLDown = pose.cornerLDown,
		cornerRUp = pose.cornerRUp,
		cornerRDown = pose.cornerRDown,
		cornerLOut = pose.cornerLOut,
		cornerROut = pose.cornerROut,
		puckerL = pose.puckerL,
		puckerR = pose.puckerR,
	)
	val hasAsym = abs(pose.mouthX) > 1e-6f ||
		abs(pose.cornerLUp) > 1e-6f || abs(pose.cornerLDown) > 1e-6f ||
		abs(pose.cornerRUp) > 1e-6f || abs(pose.cornerRDown) > 1e-6f ||
		abs(pose.cornerLOut) > 1e-6f || abs(pose.cornerROut) > 1e-6f ||
		abs(pose.puckerL) > 1e-6f || abs(pose.puckerR) > 1e-6f

	val tr = model.transferToTargetLocal(
		srcPose, target.u0LocalNorm, target.l0LocalNorm, target.hasLines,
		extraOpen = extraOpen, closedGap = closedGapNorm, customCurveDelta = customCurveDelta,
		closedMidlineLocal = closedMidlineLocal,
	)
	val trSym = if (hasAsym) {
		val srcSym = model.evaluateNormalized(
			openY = openEff,
			form = formEff,
			press = pose.press,
			mouthX = 0f,
			width = widthEff,
			funnel = pose.funnel,
			shrug = pose.shrug,
			jaw = pose.jaw,
		)
		model.transferToTargetLocal(
			srcSym, target.u0LocalNorm, target.l0LocalNorm, target.hasLines,
			extraOpen = extraOpen, closedGap = closedGapNorm, customCurveDelta = customCurveDelta,
			closedMidlineLocal = closedMidlineLocal,
		)
	} else tr

	val w = target.widthPx
	val u1LocPx = FloatArray(stations * 2) { tr.upperLocal[it] * w }
	val l1LocPx = FloatArray(stations * 2) { tr.lowerLocal[it] * w }
	val usLocPx = if (hasAsym) FloatArray(stations * 2) { trSym.upperLocal[it] * w } else u1LocPx
	val lsLocPx = if (hasAsym) FloatArray(stations * 2) { trSym.lowerLocal[it] * w } else l1LocPx
	if ((!target.isLayeredArt || target.hasLines) && options.exactClose && openEff < 1f) {
		// A closed line mouth has one seam, whether its strokes are drawn or generated. Remove the base form's residual aperture,
		// while retaining the difference added by press, jaw and other opening controls.
		val closed = closedLineContours.computeIfAbsent(formEff) {
			model.transferToTargetLocal(model.evaluateNormalized(openY = 0f, form = it),
				target.u0LocalNorm, target.l0LocalNorm, target.hasLines,
				closedGap = 0f, customCurveDelta = customCurveDelta, closedMidlineLocal = closedMidlineLocal)
		}
		fun close(upper: FloatArray, lower: FloatArray) {
			for (i in upper.indices) {
				val correction = (closed.lowerLocal[i] - closed.upperLocal[i]) * .5f * w * (1f - openEff)
				upper[i] += correction
				lower[i] -= correction
				if (i % 2 == 1 && lower[i] < upper[i]) {
					val mid = (upper[i] + lower[i]) * .5f
					upper[i] = mid; lower[i] = mid
				}
			}
		}
		close(u1LocPx, l1LocPx)
		if (hasAsym) close(usLocPx, lsLocPx)
	}

	val u1World = FloatArray(stations * 2)
	val l1World = FloatArray(stations * 2)
	val u1MU = FloatArray(stations)
	val u1MV = FloatArray(stations)
	val l1MU = FloatArray(stations)
	val l1MV = FloatArray(stations)
	val closing = FloatArray(stations)
	for (i in 0 until stations) {
		val uw = target.localPxToRig(u1LocPx[i * 2], u1LocPx[i * 2 + 1])
		val lw = target.localPxToRig(l1LocPx[i * 2], l1LocPx[i * 2 + 1])
		u1World[i * 2] = uw.first; u1World[i * 2 + 1] = uw.second
		l1World[i * 2] = lw.first; l1World[i * 2 + 1] = lw.second
		val (umu, umv) = fit.toMouth(uw.first, uw.second)
		val (lmu, lmv) = fit.toMouth(lw.first, lw.second)
		u1MU[i] = umu; u1MV[i] = umv - fit.baseline(umu)
		l1MU[i] = lmu; l1MV[i] = lmv - fit.baseline(lmu)
		val ap1 = max(0f, l1LocPx[i * 2 + 1] - u1LocPx[i * 2 + 1])
		closing[i] = 1f - (ap1 / target.ap0MidPx).coerceIn(0f, 1f)
	}
	val (tU1, nU1) = MouthThreeLayerModel.computeFrenet(u1World, stations)
	val (tL1, nL1) = MouthThreeLayerModel.computeFrenet(l1World, stations)

	val ap1Mid = max(0f, l1LocPx[midIdx * 2 + 1] - u1LocPx[midIdx * 2 + 1])
	val openRatio = (ap1Mid / target.ap0MidPx).coerceIn(0f, 1.6f)

	val u0MidY = target.u0LocPx[midIdx * 2 + 1]
	val l0MidY = target.l0LocPx[midIdx * 2 + 1]
	val duSymMid = usLocPx[midIdx * 2 + 1] - u0MidY
	val dlSymMid = lsLocPx[midIdx * 2 + 1] - l0MidY
	val apSymMid = max(0f, lsLocPx[midIdx * 2 + 1] - usLocPx[midIdx * 2 + 1])
	val h0 = target.h0Px
	val openSym = (apSymMid / h0).coerceIn(0f, 1.6f)

	// 1. Symmetric maxillary & mandibular tooth placement:
	//    Stationary maxilla over open in 0..0.48 at form = 0, smooth settle to 0 at open = 1,
	//    bared-teeth reveal on PressLipOpen > 0, tuck in pucker/funnel, and zero gap above teeth.
	val onUt = MouthRigMath.smoothstep(0.48f, 1.0f, openEff.coerceIn(0f, 1f))
	var dyUtSymMid = maxillaShutHoldPx * (1f - onUt)
	val baredAmt = max(0f, max(pose.press, 0.7f * pose.shrug)) * (1f - openEff.coerceIn(0f, 1f))
	val baredVis = max(0f, max(pose.press, 0.7f * pose.shrug)) * 0.78f * apSymMid
	if (baredAmt > 1e-4f) {
		val targetBared = min(target.hUtVis0, baredVis)
		val dyBared = duSymMid - (target.hUtVis0 - targetBared)
		dyUtSymMid += (dyBared - dyUtSymMid) * baredAmt.coerceAtMost(1f)
	}
	val narrowSym = max(0.82f * max(0f, pose.funnel), max(0f, -widthEff))
	dyUtSymMid -= 0.12f * h0 * narrowSym
	if (formEff > 0f) {
		dyUtSymMid -= 0.04f * h0 * formEff * (1f - openEff.coerceIn(0f, 1f))
	} else if (formEff < 0f) {
		dyUtSymMid -= 0.05f * h0 * (-formEff) * (1f - 0.5f * openEff.coerceIn(0f, 1f))
	}
	dyUtSymMid = min(dyUtSymMid, duSymMid)

	val visGate = MouthRigMath.smoothstep(0.06f, 0.16f, openSym)
	val ltGate = MouthRigMath.smoothstep(0.12f, 0.45f, openSym) *
		(1f - 0.75f * max(0f, -formEff).coerceAtMost(1f)) *
		(1f - 0.70f * max(0f, pose.funnel).coerceAtMost(1f))
	val targetLtVis = min(target.hLtVis0, min(target.hLtVis0 * (0.20f + 0.80f * ltGate), 0.26f * apSymMid * visGate))
	val rawLt = dlSymMid + (target.hLtVis0 - targetLtVis)
	val dyLtSymMid = if (dlSymMid < -1e-5f) {
		rawLt.coerceIn(0.92f * dlSymMid, 0.45f * dlSymMid)
	} else rawLt

	// Top-bleed reserve guard active only when painted upper teeth have tight side margin (< 0.035 * W),
	// keeping symmetric upper teeth strictly rigid otherwise.
	val tightSideReserve = target.utSideReserve < 0.035f * w

	// 2. Shared Asymmetric / Wry Mouth Warp with orthogonal rigid tooth-row tilt
	var axU = 0f; var dxxU = 0f; var slopeULin = 0f
	var axL = 0f; var dxxL = 0f; var slopeLLin = 0f
	val dyUtCurve = FloatArray(stations)
	val dyLtCurve = FloatArray(stations)
	val dmAsymY = FloatArray(stations)

	if (hasAsym) {
		val u0X = FloatArray(stations) { target.u0LocPx[it * 2] }
		val l0X = FloatArray(stations) { target.l0LocPx[it * 2] }
		val duAsymX = FloatArray(stations) { u1LocPx[it * 2] - usLocPx[it * 2] }
		val duAsymY = FloatArray(stations) { u1LocPx[it * 2 + 1] - usLocPx[it * 2 + 1] }
		val dlAsymX = FloatArray(stations) { l1LocPx[it * 2] - lsLocPx[it * 2] }
		val dlAsymY = FloatArray(stations) { l1LocPx[it * 2 + 1] - lsLocPx[it * 2 + 1] }

		val linUx = MouthRigMath.fitLine(u0X, duAsymX); axU = linUx.first; dxxU = linUx.second
		slopeULin = MouthRigMath.fitLine(u0X, duAsymY).second
		val linLx = MouthRigMath.fitLine(l0X, dlAsymX); axL = linLx.first; dxxL = linLx.second
		slopeLLin = MouthRigMath.fitLine(l0X, dlAsymY).second

		val symUtVis = (target.hUtVis0 + dyUtSymMid - duSymMid).coerceAtLeast(0f)
		val symLtVis = (target.hLtVis0 - (dyLtSymMid - dlSymMid)).coerceAtLeast(0f)

		for (i in 0 until stations) {
			val ap1C = max(0f, l1LocPx[i * 2 + 1] - u1LocPx[i * 2 + 1])
			val apsC = max(0f, lsLocPx[i * 2 + 1] - usLocPx[i * 2 + 1])
			val locGate = MouthRigMath.smoothstep(0.05f * h0, 0.15f * h0, ap1C)
			val locBudgetUt = max(baredVis, 0.45f * ap1C * locGate)
			val pinchedTuckUt = if (ap1C < apsC) max(0f, symUtVis - locBudgetUt) else 0f
			val openedRevealUt = if (ap1C > apsC + 1f && openSym < 0.25f) {
				max(0f, min(0.32f * ap1C * locGate, 0.42f * target.hUtVis0) - symUtVis)
			} else 0f

			val duArch = (usLocPx[i * 2 + 1] - target.u0LocPx[i * 2 + 1]) - duSymMid
			val symArchU = if (tightSideReserve && duArch < 0f) 0.82f * duArch else 0f
			dyUtCurve[i] = dyUtSymMid + symArchU + duAsymY[i] - pinchedTuckUt + openedRevealUt

			val locBudgetLt = 0.22f * ap1C * MouthRigMath.smoothstep(0.10f * h0, 0.25f * h0, ap1C)
			val pinchedTuckLt = if (ap1C < apsC) max(0f, symLtVis - locBudgetLt) else 0f
			val dlArch = (lsLocPx[i * 2 + 1] - target.l0LocPx[i * 2 + 1]) - dlSymMid
			val symArchL = if (target.isLayeredArt) 0.22f * dlArch else 0f
			dyLtCurve[i] = dyLtSymMid + symArchL + dlAsymY[i] + pinchedTuckLt
			dmAsymY[i] = 0.5f * (duAsymY[i] + dlAsymY[i])
		}
	} else {
		for (i in 0 until stations) {
			val duArch = (usLocPx[i * 2 + 1] - target.u0LocPx[i * 2 + 1]) - duSymMid
			val symArchU = if (tightSideReserve && duArch < 0f) 0.82f * duArch else 0f
			dyUtCurve[i] = dyUtSymMid + symArchU

			val dlArch = (lsLocPx[i * 2 + 1] - target.l0LocPx[i * 2 + 1]) - dlSymMid
			val symArchL = if (target.isLayeredArt) 0.20f * dlArch else 0f
			dyLtCurve[i] = dyLtSymMid + symArchL
		}
	}

	val utCubic = if (hasAsym || tightSideReserve) MouthRigMath.fitCubicCoeffs(target.xiU0, dyUtCurve, 2e-3f) else floatArrayOf(dyUtSymMid, 0f, 0f, 0f)
	val ltCubic = if (hasAsym || target.isLayeredArt) MouthRigMath.fitCubicCoeffs(target.xiL0, dyLtCurve, 2e-3f) else floatArrayOf(dyLtSymMid, 0f, 0f, 0f)
	val tngCubic = if (hasAsym) MouthRigMath.fitCubicCoeffs(target.xiU0, dmAsymY, 3e-3f) else floatArrayOf(0f, 0f, 0f, 0f)

	val thetaUt = atan(slopeULin).coerceIn(-0.55f, 0.55f)
	val thetaLt = atan(slopeLLin).coerceIn(-0.55f, 0.55f)
	val kxUt = if (dxxU >= 0f) 0.72f * dxxU else 0.20f * dxxU
	val kxLt = if (dxxL >= 0f) 0.72f * dxxL else 0.20f * dxxL

	return MouthRig.EvaluatedPose(
		pose = pose,
		u1World = u1World,
		l1World = l1World,
		u1LocPx = u1LocPx,
		l1LocPx = l1LocPx,
		usLocPx = usLocPx,
		lsLocPx = lsLocPx,
		u1MouthU = u1MU,
		u1MouthV = u1MV,
		l1MouthU = l1MU,
		l1MouthV = l1MV,
		tU1 = tU1,
		nU1 = nU1,
		tL1 = tL1,
		nL1 = nL1,
		closing = closing,
		restContourWeight = openEff.coerceIn(0f, 1f),
		xScale = ((u1LocPx[(stations - 1) * 2] - u1LocPx[0]) /
			(target.u0LocPx[(stations - 1) * 2] - target.u0LocPx[0]).coerceAtLeast(1e-4f)).coerceIn(0.2f, 1.5f),
		shiftXPx = tr.shiftXNorm * w,
		openRatio = openRatio,
		openSym = openSym,
		duSymMid = duSymMid,
		dlSymMid = dlSymMid,
		hasAsym = hasAsym,
		dyUtSymMid = dyUtSymMid,
		dyLtSymMid = dyLtSymMid,
		utCubic = utCubic,
		ltCubic = ltCubic,
		tngAsymCubic = tngCubic,
		axU = axU,
		kxUt = kxUt,
		sinThetaUt = sin(thetaUt),
		cosThetaUt = cos(thetaUt),
		yUtPivot = u0MidY + 0.35f * target.hUtVis0,
		axL = axL,
		kxLt = kxLt,
		sinThetaLt = sin(thetaLt),
		cosThetaLt = cos(thetaLt),
		yLtPivot = l0MidY - 0.35f * target.hLtVis0,
		tongueDx = if (hasAsym) 0.5f * (axU + axL) else 0f,
		dxxMean = 0.5f * (dxxU + dxxL),
	)
}

internal object MouthRigMath {
	fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
		val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-6f)).coerceIn(0f, 1f)
		return t * t * (3f - 2f * t)
	}

	fun interp1D(x: Float, xs: FloatArray, ys: FloatArray): Float {
		if (xs.isEmpty()) return 0f
		if (x <= xs.first()) return ys.first()
		if (x >= xs.last()) return ys.last()
		var lo = 0
		var hi = xs.size - 1
		while (lo + 1 < hi) {
			val mid = (lo + hi) ushr 1
			if (xs[mid] <= x) lo = mid else hi = mid
		}
		val span = xs[hi] - xs[lo]
		val t = if (span > 1e-8f) ((x - xs[lo]) / span).coerceIn(0f, 1f) else 0f
		return ys[lo] + t * (ys[hi] - ys[lo])
	}

	fun fitLine(xs: FloatArray, ys: FloatArray): Pair<Float, Float> {
		val n = xs.size
		if (n == 0) return 0f to 0f
		var mx = 0.0; var my = 0.0
		for (i in 0 until n) { mx += xs[i]; my += ys[i] }
		mx /= n; my /= n
		var num = 0.0; var den = 0.0
		for (i in 0 until n) {
			val dx = xs[i] - mx
			num += dx * (ys[i] - my)
			den += dx * dx
		}
		val slope = if (den > 1e-12) (num / den).toFloat() else 0f
		val intercept = (my - slope * mx).toFloat()
		return intercept to slope
	}

	fun fitCubicCoeffs(xi: FloatArray, ys: FloatArray, ridge: Float): FloatArray {
		val a = Array(4) { DoubleArray(4) }
		val b = DoubleArray(4)
		for (i in xi.indices) {
			val x1 = xi[i].toDouble()
			val x2 = x1 * x1
			val x3 = x2 * x1
			val row = doubleArrayOf(1.0, x1, x2, x3)
			val y = ys[i].toDouble()
			for (r in 0..3) {
				b[r] += row[r] * y
				for (c in 0..3) a[r][c] += row[r] * row[c]
			}
		}
		a[1][1] += ridge.toDouble()
		a[2][2] += 2.0 * ridge
		a[3][3] += 4.0 * ridge

		for (p in 0..3) {
			var maxRow = p
			for (r in p + 1..3) if (abs(a[r][p]) > abs(a[maxRow][p])) maxRow = r
			if (maxRow != p) {
				val tmpA = a[p]; a[p] = a[maxRow]; a[maxRow] = tmpA
				val tmpB = b[p]; b[p] = b[maxRow]; b[maxRow] = tmpB
			}
			val piv = a[p][p]
			if (abs(piv) < 1e-14) continue
			for (r in p + 1..3) {
				val f = a[r][p] / piv
				b[r] -= f * b[p]
				for (c in p..3) a[r][c] -= f * a[p][c]
			}
		}
		val sol = DoubleArray(4)
		for (r in 3 downTo 0) {
			var sum = b[r]
			for (c in r + 1..3) sum -= a[r][c] * sol[c]
			sol[r] = if (abs(a[r][r]) > 1e-14) sum / a[r][r] else 0.0
		}
		return FloatArray(4) { sol[it].toFloat() }
	}

	fun evalCubic(c: FloatArray, xi: Float): Pair<Float, Float> {
		val xc = xi.coerceIn(-0.5f, 0.5f)
		val xc2 = xc * xc
		val valC = c[0] + c[1] * xc + c[2] * xc2 + c[3] * xc2 * xc
		val dC = c[1] + 2f * c[2] * xc + 3f * c[3] * xc2
		val extra = xi - xc
		return (valC + dC * extra) to dC
	}
}
