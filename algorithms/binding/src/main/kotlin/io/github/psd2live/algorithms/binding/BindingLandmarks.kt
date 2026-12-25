package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierSourceInputs
import io.github.psd2live.format.model.LandmarkRect
import io.github.psd2live.format.model.MetaRigLandmarks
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

    /** Reads [MetaRigLandmarks] through [ModifierEvaluationInput] so the read-cache tracks `"authoring"`. */
    fun of(input: ModifierEvaluationInput): MetaRigLandmarks? = input.authoring.landmarks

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
