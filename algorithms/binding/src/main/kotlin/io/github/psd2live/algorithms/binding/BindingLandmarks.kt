package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.fit.FaceLandmarks
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierSourceInputs
import io.github.psd2live.format.model.LandmarkRect
import io.github.psd2live.format.model.MetaRigLandmarks
import io.github.psd2live.format.model.RigIR
import kotlin.math.abs

/**
 * Read-only helpers for consuming live [MetaRigLandmarks] carried on `RigIR.authoring.landmarks`
 * inside binding algorithms, with deterministic fallback to captured context measurements when
 * `landmarks == null` or unmodified.
 */
internal object BindingLandmarks {
    private const val RECT_EPS = 1e-3f
    private const val BROW_POS_EPS = 1.5f
    private const val BROW_SCALE_EPS = 0.05f
    private const val EYE_HEIGHT_EPS = 1.5f
    private const val MOUTH_POS_EPS = 1.5f
    private const val MOUTH_SCALE_EPS = 0.05f
    private const val HEAD_POS_EPS = 1.5f
    private const val HEAD_SCALE_EPS = 0.05f
    private const val NECK_PIVOT_EPS = 1.5f

    /** Resolved jaw-drop fit parameters in aligned rig pixels. */
    data class JawFit(
        val originX: Float,
        val originY: Float,
        val axisX: Float,
        val axisY: Float,
        val width: Float,
        val opening: Float,
    )

    /** Reads [MetaRigLandmarks] through [ModifierEvaluationInput] so the read-cache tracks `"authoring"`. */
    fun of(input: ModifierEvaluationInput): MetaRigLandmarks? = input.authoring.landmarks

    /** Reads [MetaRigLandmarks] directly from a [RigIR] (for [ChangingModifierAlgorithmPlugin]s). */
    fun of(rig: RigIR): MetaRigLandmarks? = rig.authoring.landmarks

    /** Live face horizontal center, falling back to [captured] when absent. */
    fun resolveFaceCenterX(captured: Float, landmarks: MetaRigLandmarks?): Float =
        landmarks?.faceCenterX?.takeIf { it.isFinite() } ?: captured

    /** Live head-tilt alignment frame, falling back to [captured] when absent. */
    fun resolveAlignment(
        captured: EyeFittedInputs.Alignment?,
        landmarks: MetaRigLandmarks?,
    ): EyeFittedInputs.Alignment? {
        val head = landmarks?.headAlignment ?: return captured
        val values = floatArrayOf(head.originX, head.originY, head.cosAngle, head.sinAngle)
        if (!values.all(Float::isFinite)) return captured
        return EyeFittedInputs.Alignment(head.originX, head.originY, head.cosAngle, head.sinAngle)
    }

    /** Live iris width for highlight parallax, falling back to [captured] when absent. */
    fun resolveIrisWidth(captured: Float, side: String, landmarks: MetaRigLandmarks?): Float {
        val width = landmarks?.eyeBySide(side)?.irisBounds?.width ?: return captured
        return if (width.isFinite() && width > 0f) width else captured
    }

    /**
     * Adjusts a fitted [EyeFit] to reflect live [MetaRigLandmarks] (`EyeLandmark.whiteBounds` and
     * `EyeLandmark.irisBounds`) relative to the captured source layer bounds. Returns [fit] unchanged
     * when landmarks are absent or match the captured layer bounds.
     */
    fun resolveEyeFit(
        fit: EyeFit,
        side: Side,
        art: ModifierSourceInputs,
        alignment: EyeFittedInputs.Alignment?,
        landmarks: MetaRigLandmarks?,
    ): EyeFit {
        val eyeLm = landmarks?.eyeBySide(side.name) ?: return fit
        var result = fit
        val irisLm = eyeLm.irisBounds
        if (irisLm != null && irisLm.width.isFinite() && irisLm.height.isFinite() &&
            irisLm.width > 0f && irisLm.height > 0f
        ) {
            result = result.copy(iris = Bounds(irisLm.left, irisLm.top, irisLm.right, irisLm.bottom))
        }
        val whiteLm = eyeLm.whiteBounds ?: return result
        val whiteLayer = art.layers.firstOrNull { it.id in fit.openingLayers }
            ?: art.layers.firstOrNull { it.tag == "EYEWHITE" && it.role == null && it.side == side.name }
            ?: return result
        val base = whiteLayer.bounds
        val baseW = (base.right - base.left).coerceAtLeast(1e-3f)
        val baseH = (base.bottom - base.top).coerceAtLeast(1e-3f)
        val lmW = whiteLm.width
        val lmH = whiteLm.height
        if (!lmW.isFinite() || !lmH.isFinite() || lmW <= 0f || lmH <= 0f) return result
        val unchanged = abs(whiteLm.left - base.left) <= RECT_EPS &&
            abs(whiteLm.top - base.top) <= RECT_EPS &&
            abs(whiteLm.right - base.right) <= RECT_EPS &&
            abs(whiteLm.bottom - base.bottom) <= RECT_EPS
        if (unchanged) return result

        val align = { x: Float, y: Float -> alignment?.point(x, y) ?: (x to y) }
        val (baseCx, baseCy) = align((base.left + base.right) * 0.5f, (base.top + base.bottom) * 0.5f)
        val (lmCx, lmCy) = align(whiteLm.centerX, whiteLm.centerY)
        val sx = (lmW / baseW).coerceIn(0.1f, 10f)
        val sy = (lmH / baseH).coerceIn(0.1f, 10f)
        val vScale = sy / sx
        val oldMidX = result.originX + result.axisX * result.width * 0.5f
        val oldMidY = result.originY + result.axisY * result.width * 0.5f
        val newWidth = (result.width * sx).coerceAtLeast(1e-3f)
        val newMidX = oldMidX + (lmCx - baseCx)
        val newMidY = oldMidY + (lmCy - baseCy)
        val newOriginX = newMidX - result.axisX * newWidth * 0.5f
        val newOriginY = newMidY - result.axisY * newWidth * 0.5f
        return result.copy(
            originX = newOriginX,
            originY = newOriginY,
            width = newWidth,
            upper = result.upper.map { it * vScale },
            lower = result.lower.map { it * vScale },
            closed = result.closed?.map { it * vScale },
        )
    }

    /**
     * Adjusts a captured [BrowFit] to reflect live [MetaRigLandmarks] (`MeshLandmark` for [meshId],
     * `headAlignment`, and `faceCenterX`). Preserves exact parity when landmarks are absent or match
     * the captured raw mesh bounds.
     */
    fun resolveBrowFit(
        captured: BrowFit,
        meshId: String,
        rawRigPositions: FloatArray,
        landmarks: MetaRigLandmarks?,
    ): BrowFit {
        val lm = landmarks?.meshById(meshId) ?: return captured
        val rect = lm.restBounds
        if (!rect.left.isFinite() || !rect.top.isFinite() || !rect.right.isFinite() || !rect.bottom.isFinite()) {
            return captured
        }
        val alignedRect = alignedBounds(rect, landmarks)
        val lmWidth = (alignedRect.right - alignedRect.left).coerceAtLeast(1f)
        val lmMidX = (alignedRect.left + alignedRect.right) * 0.5f
        val lmMidY = (alignedRect.top + alignedRect.bottom) * 0.5f

        val rawRect = pointsBounds(rawRigPositions)
        val refWidth = rawRect?.let { (it.right - it.left).coerceAtLeast(1f) } ?: captured.length.coerceAtLeast(1f)
        val refMidX = rawRect?.let { (it.left + it.right) * 0.5f }
            ?: (captured.originX + captured.axisX * captured.length * 0.5f)
        val refMidY = rawRect?.let { (it.top + it.bottom) * 0.5f }
            ?: (captured.originY + captured.axisY * captured.length * 0.5f)

        val dx = lmMidX - refMidX
        val dy = lmMidY - refMidY
        val scale = (lmWidth / refWidth).coerceIn(0.1f, 10f)
        val faceCenterX = landmarks.faceCenterX
        val expectedAxisSign = if (faceCenterX.isFinite()) {
            if (lmMidX >= faceCenterX) 1f else -1f
        } else if (captured.axisX >= 0f) 1f else -1f
        val currentAxisSign = if (captured.axisX >= 0f) 1f else -1f
        val axisFlipped = expectedAxisSign != currentAxisSign

        if (!axisFlipped && abs(dx) <= BROW_POS_EPS && abs(dy) <= BROW_POS_EPS && abs(scale - 1f) <= BROW_SCALE_EPS) {
            return captured
        }

        val newLength = (captured.length * scale).coerceAtLeast(6f)
        val newAxisX = if (axisFlipped) -captured.axisX else captured.axisX
        val newAxisY = if (axisFlipped) -captured.axisY else captured.axisY
        val oldMidX = captured.originX + captured.axisX * captured.length * 0.5f
        val oldMidY = captured.originY + captured.axisY * captured.length * 0.5f
        val newMidX = oldMidX + dx
        val newMidY = oldMidY + dy
        val newOriginX = newMidX - newAxisX * newLength * 0.5f
        val newOriginY = newMidY - newAxisY * newLength * 0.5f
        val newCentre = if (axisFlipped) captured.centre.asReversed() else captured.centre
        return captured.copy(
            originX = newOriginX,
            originY = newOriginY,
            axisX = newAxisX,
            axisY = newAxisY,
            length = newLength,
            centre = newCentre,
        )
    }

    /**
     * Resolves brow lift travel using live [MetaRigLandmarks.eyeBySide] when present and modified
     * (or when [capturedEye] is absent), with deterministic fallback to [capturedEye] or [fit].
     */
    fun resolveBrowTravel(
        fit: BrowFit,
        capturedEye: BrowShapeInputs.Eye?,
        lift: Float,
        landmarks: MetaRigLandmarks?,
    ): Float {
        val eyeBox = landmarks?.eyeBySide(fit.side.name)?.let { it.whiteBounds ?: it.lashBounds }
        val landmarkHeight = eyeBox?.height?.takeIf { it.isFinite() && it > 1f }?.let { (it - 1f).coerceAtLeast(1f) }
        if (capturedEye != null) {
            val capturedHeight = capturedEye.opening * capturedEye.width
            val effectiveHeight = if (landmarkHeight != null && abs(landmarkHeight - capturedHeight) > EYE_HEIGHT_EPS) {
                landmarkHeight
            } else {
                capturedHeight
            }
            return effectiveHeight * lift
        }
        if (landmarkHeight != null) return landmarkHeight * lift
        return fit.length * 0.25f * lift / 0.45f
    }

    /** Resolves legacy brow height from live [MetaRigLandmarks.meshById], falling back to [capturedHeight]. */
    fun resolveBrowLegacyHeight(capturedHeight: Float, meshId: String, landmarks: MetaRigLandmarks?): Float {
        val lm = landmarks?.meshById(meshId) ?: return capturedHeight
        val aligned = alignedBounds(lm.restBounds, landmarks)
        val height = aligned.bottom - aligned.top
        return if (height.isFinite() && height > 0f && abs(height - capturedHeight) > RECT_EPS) height else capturedHeight
    }

    /** Resolves live mouth aperture bounds in aligned rig pixels, falling back to [captured] when absent/unchanged. */
    fun resolveMouthAperture(captured: Bounds, landmarks: MetaRigLandmarks?): Bounds {
        val mouthLm = landmarks?.mouth ?: return captured
        val rect = alignedBounds(mouthLm.apertureBounds, landmarks)
        if (!rect.isValidPositive()) return captured
        return if (sameBounds(captured, rect, MOUTH_POS_EPS)) captured else rect.toBounds()
    }

    /**
     * Adjusts a captured [MouthFit] to reflect live [MetaRigLandmarks.mouth] relative to [capturedAperture]
     * (or the fit's own aperture box when [capturedAperture] is null). Returns [fit] identically when
     * landmarks are absent or unchanged within tolerance.
     */
    fun resolveMouthFit(
        fit: MouthFit,
        capturedAperture: Bounds?,
        landmarks: MetaRigLandmarks?,
    ): MouthFit {
        val mouthLm = landmarks?.mouth ?: return fit
        val lmRect = alignedBounds(mouthLm.apertureBounds, landmarks)
        if (!lmRect.isValidPositive()) return fit

        val ref: Bounds = capturedAperture ?: run {
            val minU = fit.upper.minOrNull() ?: -0.25f
            val maxL = fit.lower.maxOrNull() ?: 0.25f
            val refMidX = fit.originX + fit.axisX * fit.width * 0.5f
            val refMidY = fit.originY + fit.axisY * fit.width * 0.5f + (minU + maxL) * 0.5f * fit.width
            val refW = fit.width.coerceAtLeast(1e-3f)
            val refH = ((maxL - minU) * fit.width).coerceAtLeast(1e-3f)
            Bounds(refMidX - refW * 0.5f, refMidY - refH * 0.5f, refMidX + refW * 0.5f, refMidY + refH * 0.5f)
        }
        val refW = ref.width.coerceAtLeast(1e-3f)
        val refH = ref.height.coerceAtLeast(1e-3f)
        val dx = lmRect.centerX - ref.centerX
        val dy = lmRect.centerY - ref.centerY
        val sx = (lmRect.width / refW).coerceIn(0.1f, 10f)
        val sy = (lmRect.height / refH).coerceIn(0.1f, 10f)
        val widthUnchanged = abs(lmRect.width - refW) <= MOUTH_POS_EPS || abs(sx - 1f) <= MOUTH_SCALE_EPS
        val heightUnchanged = abs(lmRect.height - refH) <= MOUTH_POS_EPS || abs(sy - 1f) <= MOUTH_SCALE_EPS
        if (abs(dx) <= MOUTH_POS_EPS && abs(dy) <= MOUTH_POS_EPS && widthUnchanged && heightUnchanged) {
            return fit
        }

        val oldMidX = fit.originX + fit.axisX * fit.width * 0.5f
        val oldMidY = fit.originY + fit.axisY * fit.width * 0.5f
        val newWidth = (fit.width * sx).coerceAtLeast(1e-3f)
        val newMidX = oldMidX + dx
        val newMidY = oldMidY + dy
        val newOriginX = newMidX - fit.axisX * newWidth * 0.5f
        val newOriginY = newMidY - fit.axisY * newWidth * 0.5f
        val vScale = sy / sx
        val nextLayered = fit.layered?.let { l ->
            val nextCx = l.centerX + dx
            val nextCy = l.centerY + dy
            fun scaleLocal(arr: FloatArray) = FloatArray(arr.size) { idx ->
                arr[idx] * if (idx % 2 == 0) sx else sy
            }
            fun scaleWorld(arr: FloatArray) = FloatArray(arr.size) { idx ->
                if (idx % 2 == 0) nextCx + (arr[idx] - l.centerX) * sx
                else nextCy + (arr[idx] - l.centerY) * sy
            }
            fun scaleBox(b: Bounds?) = b?.let { Bounds(it.left * sx, it.top * sy, it.right * sx, it.bottom * sy) }
            LayeredMouthFrame(
                hasLines = l.hasLines,
                centerX = nextCx,
                centerY = nextCy,
                exX = l.exX,
                exY = l.exY,
                frameWidth = (l.frameWidth * sx).coerceAtLeast(1e-3f),
                upperWorld65 = scaleWorld(l.upperWorld65),
                lowerWorld65 = scaleWorld(l.lowerWorld65),
                upperLocal65 = scaleLocal(l.upperLocal65),
                lowerLocal65 = scaleLocal(l.lowerLocal65),
                lineNorm = l.lineNorm,
                openColsX = FloatArray(l.openColsX.size) { l.openColsX[it] * sx },
                openTopY = FloatArray(l.openTopY.size) { l.openTopY[it] * sy },
                openBotY = FloatArray(l.openBotY.size) { l.openBotY[it] * sy },
                upperLipBoundsLocal = scaleBox(l.upperLipBoundsLocal),
                lowerLipBoundsLocal = scaleBox(l.lowerLipBoundsLocal),
                tongueBoundsLocal = scaleBox(l.tongueBoundsLocal),
                hUtVis0 = l.hUtVis0 * sy,
                utSideReserve = l.utSideReserve * sx,
                hLtVis0 = l.hLtVis0 * sy,
            )
        }
        return fit.copy(
            originX = newOriginX,
            originY = newOriginY,
            width = newWidth,
            upper = fit.upper.map { it * vScale },
            lower = fit.lower.map { it * vScale },
            layered = nextLayered,
        )
    }

    /** Resolves a captured [MouthSourceContext] against live [MetaRigLandmarks.mouth]. */
    fun resolveMouthSource(
        source: MouthSourceContext?,
        capturedAperture: Bounds?,
        landmarks: MetaRigLandmarks?,
    ): MouthSourceContext? {
        if (source == null || landmarks?.mouth == null) return source
        val resolvedFit = resolveMouthFit(source.fit, capturedAperture, landmarks)
        return if (resolvedFit === source.fit) source else source.copy(fit = resolvedFit)
    }

    /**
     * Resolves jaw-drop origin/width/opening against live [MetaRigLandmarks.mouth].
     * Note: [opening] is dimensionless (`MouthFit.opening` = aperture height / width).
     */
    fun resolveMouthJawFit(
        originX: Float,
        originY: Float,
        axisX: Float,
        axisY: Float,
        width: Float,
        opening: Float,
        capturedAperture: Bounds? = null,
        landmarks: MetaRigLandmarks?,
    ): JawFit {
        val captured = JawFit(originX, originY, axisX, axisY, width, opening)
        val mouthLm = landmarks?.mouth ?: return captured
        val lmRect = alignedBounds(mouthLm.apertureBounds, landmarks)
        if (!lmRect.isValidPositive()) return captured
        val capMidX = originX + axisX * width * 0.5f
        val capMidY = originY + axisY * width * 0.5f
        val refCx = capturedAperture?.centerX ?: capMidX
        val refCy = capturedAperture?.centerY ?: capMidY
        val refW = (capturedAperture?.width ?: width).coerceAtLeast(1e-3f)
        val refH = (capturedAperture?.height ?: (opening * width)).coerceAtLeast(1e-3f)
        val dx = lmRect.centerX - refCx
        val dy = lmRect.centerY - refCy
        val sx = (lmRect.width / refW).coerceIn(0.1f, 10f)
        val sy = (lmRect.height / refH).coerceIn(0.1f, 10f)
        val widthUnchanged = abs(lmRect.width - refW) <= MOUTH_POS_EPS || abs(sx - 1f) <= MOUTH_SCALE_EPS
        val heightUnchanged = abs(lmRect.height - refH) <= MOUTH_POS_EPS || abs(sy - 1f) <= MOUTH_SCALE_EPS
        if (abs(dx) <= MOUTH_POS_EPS && abs(dy) <= MOUTH_POS_EPS && widthUnchanged && heightUnchanged) {
            return captured
        }
        val newWidth = (width * sx).coerceAtLeast(1f)
        val newOpening = (opening * (sy / sx)).coerceAtLeast(0.05f)
        val newMidX = capMidX + dx
        val newMidY = capMidY + dy
        return JawFit(
            originX = newMidX - axisX * newWidth * 0.5f,
            originY = newMidY - axisY * newWidth * 0.5f,
            axisX = axisX,
            axisY = axisY,
            width = newWidth,
            opening = newOpening,
        )
    }

    /** Resolves live per-mesh bounds from [MetaRigLandmarks.meshById], falling back to [captured]. */
    fun resolveMeshBounds(
        captured: Bounds,
        meshId: String,
        landmarks: MetaRigLandmarks?,
        aligned: Boolean = true,
    ): Bounds {
        val lm = landmarks?.meshById(meshId) ?: return captured
        val rect = if (aligned) alignedBounds(lm.restBounds, landmarks) else lm.restBounds
        if (!rect.isValidPositive()) return captured
        return if (sameBounds(captured, rect, RECT_EPS)) captured else rect.toBounds()
    }

    /** Resolves live per-mesh centroid from [MetaRigLandmarks.meshById], falling back to ([capturedX], [capturedY]). */
    fun resolveMeshCentroid(
        capturedX: Float,
        capturedY: Float,
        meshId: String,
        landmarks: MetaRigLandmarks?,
        aligned: Boolean = true,
    ): Pair<Float, Float> {
        val lm = landmarks?.meshById(meshId) ?: return capturedX to capturedY
        if (!lm.centroidX.isFinite() || !lm.centroidY.isFinite()) return capturedX to capturedY
        val (x, y) = if (aligned) {
            landmarks.headAlignment?.takeIf { it.isFinite() }?.toAligned(lm.centroidX, lm.centroidY)
                ?: (lm.centroidX to lm.centroidY)
        } else {
            lm.centroidX to lm.centroidY
        }
        return if (abs(x - capturedX) <= RECT_EPS && abs(y - capturedY) <= RECT_EPS) {
            capturedX to capturedY
        } else x to y
    }

    /** Resolves live head bounds from [MetaRigLandmarks.headBounds], falling back to [captured]. */
    fun resolveHeadBounds(captured: Bounds, landmarks: MetaRigLandmarks?): Bounds {
        val head = landmarks?.headBounds ?: return captured
        if (!head.isValidPositive()) return captured
        return if (sameBounds(captured, head, HEAD_POS_EPS)) captured else head.toBounds()
    }

    /** Resolves live [MouthFittedInputs.Head] turn shell parameters from [MetaRigLandmarks]. */
    fun resolveHeadTurn(captured: MouthFittedInputs.Head, landmarks: MetaRigLandmarks?): MouthFittedInputs.Head {
        if (landmarks == null) return captured
        val liveCx = landmarks.faceCenterX.takeIf { it.isFinite() } ?: captured.centerX
        val dx = liveCx - captured.centerX
        if (abs(dx) <= HEAD_POS_EPS) return captured
        return captured.copy(centerX = liveCx)
    }

    /**
     * Resolves [DepthTurnInputs] motion shell radii and mouth fit against live [MetaRigLandmarks].
     * Preserves scaffold rest-pose frames and head rotation pivot (`head`/`face`/`container.pivot`)
     * so neutral `(0, 0)` rest geometry never drifts, while adapting shell turn radii, chin anchor,
     * and fitted mouth geometry when landmarks are explicitly modified.
     */
    fun resolveDepthTurnInputs(captured: DepthTurnInputs, landmarks: MetaRigLandmarks?): DepthTurnInputs {
        if (landmarks == null) return captured
        val liveHead = landmarks.headBounds?.takeIf { it.isValidPositive() }
        // Guard against the ~5% scaffold head-frame padding vs syncWithIr mesh-union bounds.
        val rawSx = liveHead?.let { (it.width / captured.head.width.coerceAtLeast(1e-3f)).coerceIn(0.25f, 4f) } ?: 1f
        val rawSy = liveHead?.let { (it.height / captured.head.height.coerceAtLeast(1e-3f)).coerceIn(0.25f, 4f) } ?: 1f
        val sx = if (abs(rawSx - 1f) > 0.15f) rawSx else 1f
        val sy = if (abs(rawSy - 1f) > 0.15f) rawSy else 1f
        val liveHeadCy = liveHead?.centerY
        val dy = if (liveHeadCy != null && abs(liveHeadCy - captured.head.centerY) > maxOf(HEAD_POS_EPS, captured.head.height * 0.08f)) {
            liveHeadCy - captured.head.centerY
        } else 0f
        val resolvedMouth = resolveMouthSource(captured.mouth, null, landmarks)
        if (dy == 0f && sx == 1f && sy == 1f && resolvedMouth === captured.mouth) {
            return captured
        }
        return captured.copy(
            centerY = captured.centerY + dy,
            radiusX = (captured.radiusX * sx).coerceAtLeast(1f),
            radiusY = (captured.radiusY * sy).coerceAtLeast(1f),
            chinY = captured.chinY + dy,
            mouth = resolvedMouth,
        )
    }

    /**
     * Resolves [LegacyFaceBinding.Measurements] motion parameters against live [MetaRigLandmarks].
     * Preserves scaffold rest-pose frames and head rotation pivot (`headFrame`/`faceFrame`/`alignedPivot`)
     * so neutral `(0, 0)` rest geometry never drifts, while adapting turn radii, vertical center,
     * and eye line when landmarks are explicitly modified.
     */
    fun resolveLegacyFaceMeasurements(
        captured: LegacyFaceBinding.Measurements,
        landmarks: MetaRigLandmarks?,
    ): LegacyFaceBinding.Measurements {
        if (landmarks == null) return captured
        val headIn = captured.head
        val liveHead = landmarks.headBounds?.takeIf { it.isValidPositive() }
        val rawSx = liveHead?.let { (it.width / headIn.headFrame.width.coerceAtLeast(1e-3f)).coerceIn(0.25f, 4f) } ?: 1f
        val rawSy = liveHead?.let { (it.height / headIn.headFrame.height.coerceAtLeast(1e-3f)).coerceIn(0.25f, 4f) } ?: 1f
        val sx = if (abs(rawSx - 1f) > 0.15f) rawSx else 1f
        val sy = if (abs(rawSy - 1f) > 0.15f) rawSy else 1f
        val liveHeadCy = liveHead?.centerY
        val dy = if (liveHeadCy != null && abs(liveHeadCy - headIn.headFrame.centerY) > maxOf(HEAD_POS_EPS, headIn.headFrame.height * 0.08f)) {
            liveHeadCy - headIn.headFrame.centerY
        } else 0f
        val liveEyeLineY = landmarks.eyes.takeIf { it.isNotEmpty() }?.mapNotNull { eye ->
            val rect = eye.whiteBounds?.takeIf { it.isValidPositive() } ?: return@mapNotNull null
            alignedBounds(rect, landmarks).centerY
        }?.takeIf { it.isNotEmpty() }?.average()?.toFloat()
        val eyeChanged = liveEyeLineY != null && abs(liveEyeLineY - captured.eyeLineY) > HEAD_POS_EPS * 2f
        if (dy == 0f && sx == 1f && sy == 1f && !eyeChanged) return captured

        return captured.copy(
            centerY = captured.centerY + dy,
            radiusX = (captured.radiusX * sx).coerceAtLeast(1f),
            radiusY = (captured.radiusY * sy).coerceAtLeast(1f),
            eyeLineY = if (eyeChanged) liveEyeLineY else captured.eyeLineY + dy,
        )
    }

    /** Resolves neck tilt pivot (canvas space) from live [MetaRigLandmarks], falling back to ([capturedX], [capturedY]). */
    fun resolveNeckPivot(capturedX: Float, capturedY: Float, landmarks: MetaRigLandmarks?): Pair<Float, Float> {
        if (landmarks == null) return capturedX to capturedY
        val mouthCy = landmarks.mouth?.apertureBounds?.takeIf { it.isValidPositive() }?.centerY
        val faceCx = landmarks.faceCenterX.takeIf { it.isFinite() }
        val headAlign = landmarks.headAlignment?.takeIf { it.isFinite() }
        val liveX = when {
            faceCx == null -> capturedX
            headAlign != null -> headAlign.toCanvas(faceCx, mouthCy ?: capturedY).first
            else -> faceCx
        }
        val liveY = mouthCy ?: capturedY
        val resolvedX = if (abs(liveX - capturedX) > NECK_PIVOT_EPS) liveX else capturedX
        val resolvedY = if (abs(liveY - capturedY) > NECK_PIVOT_EPS) liveY else capturedY
        return resolvedX to resolvedY
    }

    /** Resolves neck deformation bounds from live [MetaRigLandmarks.meshes], falling back to captured [capturedNeck]/[capturedTargetBounds]. */
    fun resolveNeckBounds(
        capturedNeck: Bounds?,
        capturedTargetBounds: Bounds,
        meshId: String,
        targets: Map<String, NeckInputs.Target>,
        landmarks: MetaRigLandmarks?,
    ): Bounds {
        val fallback = capturedNeck ?: capturedTargetBounds
        if (landmarks == null) return fallback
        val baseIds = targets.filterValues { !it.shadow }.keys
        val rects = baseIds.mapNotNull { id ->
            landmarks.meshById(id)?.restBounds?.takeIf { it.isValidPositive() }
        }.ifEmpty {
            listOfNotNull(landmarks.meshById(meshId)?.restBounds?.takeIf { it.isValidPositive() })
        }
        if (rects.isEmpty()) return fallback
        val union = unionRects(rects)
        return if (sameBounds(fallback, union, RECT_EPS)) fallback else union.toBounds()
    }

    /** Resolves live torso bounds from [MetaRigLandmarks.torsoBounds], falling back to [captured]. */
    fun resolveTorsoBounds(captured: Bounds, landmarks: MetaRigLandmarks?): Bounds {
        val torso = landmarks?.torsoBounds ?: return captured
        if (!torso.isValidPositive()) return captured
        return if (sameBounds(captured, torso, RECT_EPS)) captured else torso.toBounds()
    }

    /** Resolves live legs bounds from [MetaRigLandmarks.legsBounds], falling back to [captured]. */
    fun resolveLegsBounds(captured: Bounds, landmarks: MetaRigLandmarks?): Bounds {
        val legs = landmarks?.legsBounds ?: return captured
        if (!legs.isValidPositive()) return captured
        return if (sameBounds(captured, legs, RECT_EPS)) captured else legs.toBounds()
    }

    /** Resolves live standing floor Y from [MetaRigLandmarks.standingY], falling back to [captured]. */
    fun resolveStandingY(captured: Float, landmarks: MetaRigLandmarks?): Float {
        val standing = landmarks?.standingY?.takeIf { it.isFinite() } ?: return captured
        return if (abs(standing - captured) > RECT_EPS) standing else captured
    }

    private fun LandmarkRect.isValidPositive(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() && width > 0f && height > 0f

    private fun LandmarkRect.toBounds(): Bounds = Bounds(left, top, right, bottom)

    private fun io.github.psd2live.format.model.HeadAlignmentLandmark.isFinite(): Boolean =
        originX.isFinite() && originY.isFinite() && cosAngle.isFinite() && sinAngle.isFinite()

    private fun sameBounds(a: Bounds, b: LandmarkRect, eps: Float): Boolean =
        abs(a.left - b.left) <= eps &&
            abs(a.top - b.top) <= eps &&
            abs(a.right - b.right) <= eps &&
            abs(a.bottom - b.bottom) <= eps

    private fun sameBounds(a: Bounds, b: Bounds, eps: Float): Boolean =
        abs(a.left - b.left) <= eps &&
            abs(a.top - b.top) <= eps &&
            abs(a.right - b.right) <= eps &&
            abs(a.bottom - b.bottom) <= eps

    private fun unionRects(rects: List<LandmarkRect>): LandmarkRect = LandmarkRect(
        left = rects.minOf { it.left },
        top = rects.minOf { it.top },
        right = rects.maxOf { it.right },
        bottom = rects.maxOf { it.bottom },
    )

    private fun alignedBounds(rect: LandmarkRect, landmarks: MetaRigLandmarks): LandmarkRect {
        val head = landmarks.headAlignment ?: return rect
        if (!head.originX.isFinite() || !head.originY.isFinite() ||
            !head.cosAngle.isFinite() || !head.sinAngle.isFinite()
        ) return rect
        val corners = listOf(
            head.toAligned(rect.left, rect.top),
            head.toAligned(rect.right, rect.top),
            head.toAligned(rect.left, rect.bottom),
            head.toAligned(rect.right, rect.bottom),
        )
        return LandmarkRect(
            left = corners.minOf { it.first },
            top = corners.minOf { it.second },
            right = corners.maxOf { it.first },
            bottom = corners.maxOf { it.second },
        )
    }

    private fun pointsBounds(positions: FloatArray): LandmarkRect? {
        if (positions.size < 2) return null
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < positions.size) {
            val x = positions[i]
            val y = positions[i + 1]
            if (x.isFinite() && y.isFinite()) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            i += 2
        }
        return if (minX.isFinite() && minY.isFinite()) LandmarkRect(minX, minY, maxX, maxY) else null
    }
}
