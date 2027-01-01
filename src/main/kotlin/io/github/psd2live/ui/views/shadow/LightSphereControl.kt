/**
 * Interactive 2D light sphere control for adjusting shadow azimuth and elevation.
 */
package io.github.psd2live.ui.views.shadow

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.LiveSkiaFonts
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Font as SkiaFont
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.Shader as SkiaShader
import org.jetbrains.skia.TextLine

private val lightSphereHoleSeq = AtomicLong(0L)

private class LightSphereLiveState(initialAz: Float, initialEl: Float) {
    @Volatile var dragging: Boolean = false
    @Volatile var dragAz: Float = initialAz
    @Volatile var dragEl: Float = initialEl
}

private class LightSphereSkiaResources : AutoCloseable {
    val bgPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
    val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
    private var sphereShader: SkiaShader? = null
    private var lastHx = Float.NaN
    private var lastHy = Float.NaN
    private var lastGradRadius = Float.NaN
    private var lastColor0 = 0
    private var lastColor1 = 0
    private var lastColor2 = 0
    private val gradColors = IntArray(3)

    fun drawSphere(
        canvas: SkiaCanvas,
        width: Float,
        height: Float,
        density: Float,
        az: Float,
        el: Float,
        panelBgArgb: Int,
        panelElevArgb: Int,
        accentArgb: Int,
        accentGlowArgb: Int,
        accentRayArgb: Int,
        borderArgb: Int,
        borderFaintArgb: Int,
        fillBg: Boolean,
    ) {
        if (width <= 0f || height <= 0f) return
        if (fillBg) {
            bgPaint.color = panelBgArgb
            canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)
        }
        val minDim = minOf(width, height)
        val radius = minDim * 0.44f
        val cx = width * 0.5f
        val cy = height * 0.5f
        val azRad = az * (PI.toFloat() / 180f)
        val rNorm = ((90f - el) / 82f).coerceIn(0f, 1f)
        val hx = cx + sin(azRad) * radius * rNorm
        val hy = cy - cos(azRad) * radius * rNorm
        val gradRadius = (radius * 1.45f).coerceAtLeast(1f)

        if (sphereShader == null ||
            hx != lastHx || hy != lastHy || gradRadius != lastGradRadius ||
            accentGlowArgb != lastColor0 || panelElevArgb != lastColor1 || panelBgArgb != lastColor2
        ) {
            sphereShader?.close()
            gradColors[0] = accentGlowArgb
            gradColors[1] = panelElevArgb
            gradColors[2] = panelBgArgb
            sphereShader = SkiaShader.makeRadialGradient(hx, hy, gradRadius, io.github.psd2live.ui.components.skiaArgbGradient(gradColors))
            lastHx = hx
            lastHy = hy
            lastGradRadius = gradRadius
            lastColor0 = accentGlowArgb
            lastColor1 = panelElevArgb
            lastColor2 = panelBgArgb
        }

        fillPaint.shader = sphereShader
        canvas.drawCircle(cx, cy, radius, fillPaint)
        fillPaint.shader = null

        strokePaint.color = borderFaintArgb
        strokePaint.strokeWidth = 1f
        canvas.drawCircle(cx, cy, radius * 0.55f, strokePaint)

        strokePaint.color = borderArgb
        strokePaint.strokeWidth = 1.25f
        canvas.drawCircle(cx, cy, radius, strokePaint)

        strokePaint.color = accentRayArgb
        strokePaint.strokeWidth = 1.5f
        canvas.drawLine(cx, cy, hx, hy, strokePaint)

        fillPaint.color = accentArgb
        canvas.drawCircle(hx, hy, 5f * density, fillPaint)
        fillPaint.color = panelBgArgb
        canvas.drawCircle(hx, hy, 2f * density, fillPaint)
    }

    override fun close() {
        sphereShader?.close(); sphereShader = null
        bgPaint.close()
        fillPaint.close()
        strokePaint.close()
    }
}

private class LightSphereReadoutSkiaResources : AutoCloseable {
    val bgPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    val textPaint = SkiaPaint().apply { isAntiAlias = true }
    private var font: SkiaFont? = null
    private var fontSizePx = -1f
    private var ascent = 0f
    private var lineHeight = 0f
    private var azLine: TextLine? = null
    private var elLine: TextLine? = null
    private var lastAzInt = Int.MIN_VALUE
    private var lastElInt = Int.MIN_VALUE

    fun draw(
        canvas: SkiaCanvas,
        width: Float,
        height: Float,
        density: Float,
        fontScale: Float,
        fontSizeSp: Float,
        azInt: Int,
        elInt: Int,
        panelBgArgb: Int,
        textColorArgb: Int,
    ) {
        if (width <= 0f || height <= 0f) return
        bgPaint.color = panelBgArgb
        canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)

        val targetPx = fontSizeSp * density * fontScale
        val f = ensureFont(targetPx)
        if (azLine == null || azInt != lastAzInt) {
            azLine?.close()
            azLine = TextLine.make(tr("shadow.world.azimuth", azInt), f)
            lastAzInt = azInt
        }
        if (elLine == null || elInt != lastElInt) {
            elLine?.close()
            elLine = TextLine.make(tr("shadow.world.elevation", elInt), f)
            lastElInt = elInt
        }

        textPaint.color = textColorArgb
        val gap = 2f * density
        val totalH = lineHeight * 2f + gap
        val startY = ((height - totalH) * 0.5f).coerceAtLeast(0f) - ascent
        azLine?.let { canvas.drawTextLine(it, 0f, startY, textPaint) }
        elLine?.let { canvas.drawTextLine(it, 0f, startY + lineHeight + gap, textPaint) }
    }

    private fun ensureFont(sizePx: Float): SkiaFont {
        val existing = font
        if (existing != null && abs(sizePx - fontSizePx) < 0.05f) return existing
        existing?.close()
        azLine?.close(); azLine = null
        elLine?.close(); elLine = null
        lastAzInt = Int.MIN_VALUE
        lastElInt = Int.MIN_VALUE
        val created = SkiaFont(LiveSkiaFonts.uiTypeface, sizePx).apply {
            edging = FontEdging.SUBPIXEL_ANTI_ALIAS
            isSubpixel = true
        }
        val m = created.metrics
        ascent = m.ascent
        lineHeight = (m.descent - m.ascent).coerceAtLeast(sizePx)
        font = created
        fontSizePx = sizePx
        return created
    }

    override fun close() {
        azLine?.close(); azLine = null
        elLine?.close(); elLine = null
        font?.close(); font = null
        bgPaint.close()
        textPaint.close()
    }
}

/**
 * Interactive 2D light sphere control: drag the light dot to adjust azimuth (-180..180)
 * and elevation (0..90). The handle follows the pointer and commits once on release.
 */
@Composable
internal fun LightSphereControl(
    azimuth: Float,
    elevation: Float,
    onCommit: (azimuth: Float, elevation: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typo = LocalToolTypography.current
    val windowGpu = rememberWindowGpu()
    val composited = windowGpu != null && windowGpu.composited.value
    val holePrefix = remember { "~lightsphere@${lightSphereHoleSeq.incrementAndGet()}" }
    val live = remember { LightSphereLiveState(azimuth, elevation) }
    var fallbackVersion by remember { mutableIntStateOf(0) }
    val commit by rememberUpdatedState(onCommit)
    val currentAzimuth by rememberUpdatedState(azimuth)
    val currentElevation by rememberUpdatedState(elevation)

    fun activeAz(): Float = if (live.dragging) live.dragAz else currentAzimuth
    fun activeEl(): Float = if (live.dragging) live.dragEl else currentElevation

    fun requestRedraw() {
        if (composited) windowGpu.requestRedraw() else fallbackVersion++
    }

    fun updateFromPoint(point: Offset, sizePx: Float): Pair<Float, Float> {
        val radius = (sizePx * 0.44f).coerceAtLeast(1f)
        val cx = sizePx * 0.5f
        val cy = sizePx * 0.5f
        val dx = point.x - cx
        val dy = point.y - cy
        val dist = hypot(dx, dy).coerceAtMost(radius)
        val norm = (dist / radius).coerceIn(0f, 1f)
        // Center = high elevation (90°), rim = low grazing elevation (8°)
        val el = (90f - norm * 82f).coerceIn(5f, 90f)
        // Top (-y) = 0° azimuth; right (+x) = +90°; left (-x) = -90°
        val az = if (dist < 1f) {
            if (live.dragging) live.dragAz else currentAzimuth
        } else (atan2(dx, -dy) * (180f / PI.toFloat())).coerceIn(-180f, 180f)
        return az to el
    }

    val panelBgArgb = colors.panelBackground.toSkiaArgb()
    val panelElevArgb = colors.panelElevated.toSkiaArgb()
    val accentArgb = colors.accent.toSkiaArgb()
    val accentGlowArgb = colors.accent.copy(alpha = 0.42f).toSkiaArgb()
    val accentRayArgb = colors.accent.copy(alpha = 0.55f).toSkiaArgb()
    val borderArgb = colors.border.toSkiaArgb()
    val borderFaintArgb = colors.border.copy(alpha = 0.4f).toSkiaArgb()
    val textMutedArgb = colors.textMuted.toSkiaArgb()
    val captionFontSizeSp = typo.caption.fontSize.value

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val sphereResources = remember { LightSphereSkiaResources() }
        LiveCompositedHole(
            modifier = Modifier
                .size(72.dp)
                .handCursor()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val (az, el) = updateFromPoint(offset, size.width.toFloat())
                        live.dragAz = az
                        live.dragEl = el
                        requestRedraw()
                        commit(az, el)
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            val (az, el) = updateFromPoint(offset, size.width.toFloat())
                            live.dragAz = az
                            live.dragEl = el
                            live.dragging = true
                            requestRedraw()
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val (az, el) = updateFromPoint(change.position, size.width.toFloat())
                            live.dragAz = az
                            live.dragEl = el
                            requestRedraw()
                        },
                        onDragEnd = {
                            val az = live.dragAz
                            val el = live.dragEl
                            live.dragging = false
                            requestRedraw()
                            commit(az, el)
                        },
                        onDragCancel = {
                            live.dragging = false
                            requestRedraw()
                        },
                    )
                },
            gpu = windowGpu,
            viewId = "$holePrefix:sphere",
            enabled = composited,
            closeables = sphereResources,
            onFallbackDraw = {
                @Suppress("UNUSED_EXPRESSION")
                fallbackVersion
                drawIntoCanvas { canvas ->
                    sphereResources.drawSphere(
                        canvas = canvas.skiaCanvas,
                        width = size.width,
                        height = size.height,
                        density = density,
                        az = activeAz(),
                        el = activeEl(),
                        panelBgArgb = panelBgArgb,
                        panelElevArgb = panelElevArgb,
                        accentArgb = accentArgb,
                        accentGlowArgb = accentGlowArgb,
                        accentRayArgb = accentRayArgb,
                        borderArgb = borderArgb,
                        borderFaintArgb = borderFaintArgb,
                        fillBg = false,
                    )
                }
            },
            onSkiaDraw = { canvas, w, h, d, _ ->
                sphereResources.drawSphere(
                    canvas = canvas,
                    width = w,
                    height = h,
                    density = d,
                    az = activeAz(),
                    el = activeEl(),
                    panelBgArgb = panelBgArgb,
                    panelElevArgb = panelElevArgb,
                    accentArgb = accentArgb,
                    accentGlowArgb = accentGlowArgb,
                    accentRayArgb = accentRayArgb,
                    borderArgb = borderArgb,
                    borderFaintArgb = borderFaintArgb,
                    fillBg = true,
                )
            },
        )

        if (composited) {
            val readoutResources = remember { LightSphereReadoutSkiaResources() }
            LiveCompositedHole(
                modifier = Modifier.weight(1f).height(34.dp),
                gpu = windowGpu,
                viewId = "$holePrefix:readout",
                enabled = true,
                closeables = readoutResources,
                onFallbackDraw = {
                    drawIntoCanvas { canvas ->
                        readoutResources.draw(
                            canvas = canvas.skiaCanvas,
                            width = size.width,
                            height = size.height,
                            density = density,
                            fontScale = fontScale,
                            fontSizeSp = captionFontSizeSp,
                            azInt = activeAz().roundToInt(),
                            elInt = activeEl().roundToInt(),
                            panelBgArgb = panelBgArgb,
                            textColorArgb = textMutedArgb,
                        )
                    }
                },
                onSkiaDraw = { canvas, w, h, d, fs ->
                    readoutResources.draw(
                        canvas = canvas,
                        width = w,
                        height = h,
                        density = d,
                        fontScale = fs,
                        fontSizeSp = captionFontSizeSp,
                        azInt = activeAz().roundToInt(),
                        elInt = activeEl().roundToInt(),
                        panelBgArgb = panelBgArgb,
                        textColorArgb = textMutedArgb,
                    )
                },
            )
        } else {
            @Suppress("UNUSED_EXPRESSION")
            fallbackVersion
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = tr("shadow.world.azimuth", activeAz().roundToInt()),
                    style = typo.caption,
                    color = colors.textMuted,
                )
                Text(
                    text = tr("shadow.world.elevation", activeEl().roundToInt()),
                    style = typo.caption,
                    color = colors.textMuted,
                )
            }
        }
    }
}
