/** Popup editor and interactive Skia Bezier canvas for configuring mouth lip curve presets and control points. */
package io.github.psd2live.ui.components

import io.github.psd2live.document.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.core.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PaintStrokeCap as SkiaPaintStrokeCap
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder
import org.jetbrains.skia.Rect as SkiaRect

private val mouthCurveHoleSeq = AtomicLong(0L)

private class MouthCurveLiveState(initialCurve: MouthCurve) {
    @Volatile var dragging: Boolean = false
    @Volatile var curve: MouthCurve = initialCurve
}

private class MouthCurveSkiaResources : AutoCloseable {
    val bgPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
    val linePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
    val curvePaint = SkiaPaint().apply {
        isAntiAlias = true
        mode = SkiaPaintMode.STROKE
        strokeCap = SkiaPaintStrokeCap.ROUND
    }
    val pathBuilder = SkiaPathBuilder()
    val px = FloatArray(7)
    val py = FloatArray(7)

    override fun close() {
        pathBuilder.close()
        bgPaint.close()
        fillPaint.close()
        linePaint.close()
        curvePaint.close()
    }
}

@Composable
fun MouthSettingsPopupButton(
    state: PSD2LiveState,
    enabled: Boolean,
    onApply: (String, MouthCurve) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val sampledColor = remember(state.analysis, state.alphaThreshold) {
        state.analysis?.layers?.firstOrNull {
            it.source !is MouthLipLayer && it.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && it.opaquePixels > 0
        }?.let { MouthLipLayers.perimeterColor(it.source.raster, state.alphaThreshold) } ?: 0x482C32
    }
    val rgb = state.mouthColor ?: sampledColor
    Box(Modifier.fillMaxWidth()) {
        CompactButton(
            text = tr("mouth.settings") + " · " + tr("mouth.shape.${state.mouthShape}"),
            onClick = { expanded = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth(), height = 22.dp,
        )
        if (expanded) Popup(
            alignment = Alignment.TopEnd,
            offset = IntOffset(0, with(density) { 26.dp.roundToPx() }),
            onDismissRequest = { expanded = false },
            properties = PopupProperties(focusable = true),
        ) {
            MouthSettingsEditor(
                initialShape = state.mouthShape,
                initialCurve = state.mouthCurve,
                previewColor = rgb,
                previewThickness = state.mouthThickness,
                onApply = { shape, curve ->
                    onApply(shape, curve)
                    expanded = false
                },
                onDismiss = { expanded = false }
            )
        }
    }
}

@Composable
internal fun MouthSettingsEditor(
    initialShape: String,
    initialCurve: MouthCurve,
    previewColor: Int,
    previewThickness: Float,
    onApply: (String, MouthCurve) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val windowGpu = rememberWindowGpu()
    val composited = windowGpu != null && windowGpu.composited.value
    var shape by remember { mutableStateOf(initialShape) }
    var curve by remember { mutableStateOf(if (initialShape == "custom") initialCurve else MouthCurve.preset(initialShape)) }
    val live = remember { MouthCurveLiveState(curve) }
    var fallbackVersion by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf(3) }
    fun changeCurve(next: MouthCurve) {
        curve = next
        live.curve = next
        shape = "custom"
        if (composited) windowGpu.requestRedraw() else fallbackVersion++
    }
    fun activeCurve(): MouthCurve = if (live.dragging) live.curve else curve

    Surface(
        color = colors.panelElevated,
        border = BorderStroke(1.dp, colors.border),
        shape = RoundedCornerShape(6.dp),
        elevation = 6.dp
    ) {
        Column(
            Modifier.width(380.dp).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("mouth.settings"), style = typography.title, color = colors.textPrimary, modifier = Modifier.weight(1f))
                CompactIconButton(onClick = onDismiss, size = 20.dp) { IconClose(Modifier.size(10.dp), tint = colors.textMuted) }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("mouth.preset"), fontSize = 11.sp, color = colors.textPrimary)
                CompactDropdown(
                    items = MouthCurve.presets + "custom",
                    selectedItem = shape,
                    onItemSelected = {
                        shape = it
                        if (it != "custom") {
                            val preset = MouthCurve.preset(it)
                            curve = preset
                            live.curve = preset
                            if (composited) windowGpu.requestRedraw() else fallbackVersion++
                            onApply(shape, preset)
                        }
                    },
                    itemLabel = { tr("mouth.shape.$it") },
                    modifier = Modifier.weight(1f),
                    height = 22.dp
                )
            }
            BezierMouthCanvas(
                curve = curve,
                live = live,
                selected = selected,
                rgb = previewColor,
                thickness = previewThickness,
                composited = composited,
                fallbackVersion = fallbackVersion,
                onSelect = { selected = it },
                onLiveRedraw = { if (composited) windowGpu.requestRedraw() else fallbackVersion++ },
                onCommit = ::changeCurve,
            )
            Text(tr("mouth.curve.hint"), fontSize = 10.sp, color = colors.textMuted)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CompactDropdown(
                    items = (0..6).toList(),
                    selectedItem = selected,
                    onItemSelected = { selected = it },
                    itemLabel = { tr(if (it % 3 == 0) "mouth.anchor" else "mouth.control") + " ${it + 1}" },
                    modifier = Modifier.weight(1f),
                    height = 22.dp
                )
                Text("X", color = colors.textMuted, fontSize = 10.sp)
                @Suppress("UNUSED_EXPRESSION")
                fallbackVersion
                CompactNumberSpinner(
                    value = (activeCurve().points[selected].x * 100).toDouble(),
                    onValueChange = { changeCurve(curve.move(selected, it.toFloat() / 100, curve.points[selected].y)) },
                    min = 0.0, max = 100.0, step = 1.0, decimals = 1, unit = "%",
                    enabled = selected != 0 && selected != 6, modifier = Modifier.width(65.dp), height = 22.dp,
                    liveValue = { (activeCurve().points[selected].x * 100).toDouble() },
                )
                Text("Y", color = colors.textMuted, fontSize = 10.sp)
                CompactNumberSpinner(
                    value = (activeCurve().points[selected].y * 100).toDouble(),
                    onValueChange = { changeCurve(curve.move(selected, curve.points[selected].x, it.toFloat() / 100)) },
                    min = -50.0, max = 50.0, step = 1.0, decimals = 1, unit = "%",
                    modifier = Modifier.width(65.dp), height = 22.dp,
                    liveValue = { (activeCurve().points[selected].y * 100).toDouble() },
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                CompactButton(text = tr("mouth.cancel"), onClick = onDismiss, height = 24.dp)
                Spacer(Modifier.width(8.dp))
                CompactButton(
                    text = tr("mouth.apply"),
                    onClick = { onApply(shape, curve) },
                    isPrimary = true,
                    height = 24.dp
                )
            }
        }
    }
}

@Composable
private fun BezierMouthCanvas(
    curve: MouthCurve,
    live: MouthCurveLiveState,
    selected: Int,
    rgb: Int,
    thickness: Float,
    composited: Boolean,
    fallbackVersion: Int,
    onSelect: (Int) -> Unit,
    onLiveRedraw: () -> Unit,
    onCommit: (MouthCurve) -> Unit,
) {
    val colors = LocalToolColors.current
    val windowGpu = rememberWindowGpu()
    val holeViewId = remember { "~mouthcurve@${mouthCurveHoleSeq.incrementAndGet()}" }
    val resources = remember { MouthCurveSkiaResources() }
    val currentCurve by rememberUpdatedState(curve)
    val currentSelected by rememberUpdatedState(selected)
    val currentSelect by rememberUpdatedState(onSelect)
    val currentRedraw by rememberUpdatedState(onLiveRedraw)
    val currentCommit by rememberUpdatedState(onCommit)
    val description = tr("mouth.curve.hint")
    val inputBgArgb = colors.inputBackground.toSkiaArgb()
    val dividerArgb = colors.divider.toSkiaArgb()
    val disabledArgb = colors.textDisabled.toSkiaArgb()
    val accentArgb = colors.accent.toSkiaArgb()
    val accentHaloArgb = colors.accent.copy(alpha = 0.25f).toSkiaArgb()
    val lipArgb = 0xFF000000.toInt() or (rgb and 0xFFFFFF)
    val backingArgb = 0xFFFFE8DA.toInt()

    fun point(p: MouthCurvePoint, w: Float, h: Float) = Offset(20f + p.x * (w - 40f), h * 0.5f + p.y * h * 0.8f)

    fun drawMouthSkia(canvas: SkiaCanvas, w: Float, h: Float, d: Float, fillBg: Boolean) {
        if (w <= 0f || h <= 0f) return
        if (fillBg) {
            resources.bgPaint.color = inputBgArgb
            canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
        }
        resources.linePaint.color = dividerArgb
        resources.linePaint.strokeWidth = 1f
        for (i in 1..3) {
            val gx = w * i / 4f
            canvas.drawLine(gx, 8f, gx, h - 8f, resources.linePaint)
        }
        canvas.drawLine(10f, h * 0.5f, w - 10f, h * 0.5f, resources.linePaint)

        val shownCurve = if (live.dragging) live.curve else currentCurve
        val pts = shownCurve.points
        val count = minOf(pts.size, 7)
        for (i in 0 until count) {
            resources.px[i] = 20f + pts[i].x * (w - 40f)
            resources.py[i] = h * 0.5f + pts[i].y * h * 0.8f
        }
        resources.linePaint.color = disabledArgb
        resources.linePaint.strokeWidth = 1f
        for (i in 0 until count - 1) {
            canvas.drawLine(resources.px[i], resources.py[i], resources.px[i + 1], resources.py[i + 1], resources.linePaint)
        }
        if (count >= 7) {
            val pb = resources.pathBuilder
            pb.reset()
            pb.moveTo(resources.px[0], resources.py[0])
            pb.cubicTo(resources.px[1], resources.py[1], resources.px[2], resources.py[2], resources.px[3], resources.py[3])
            pb.cubicTo(resources.px[4], resources.py[4], resources.px[5], resources.py[5], resources.px[6], resources.py[6])
            val p = pb.detach()
            try {
                // Pale backing keeps dark sampled colors visible in the application's dark theme.
                resources.curvePaint.color = backingArgb
                resources.curvePaint.strokeWidth = thickness * 2f + 3f
                canvas.drawPath(p, resources.curvePaint)
                resources.curvePaint.color = lipArgb
                resources.curvePaint.strokeWidth = thickness * 2f
                canvas.drawPath(p, resources.curvePaint)
            } finally {
                p.close()
            }
        }
        val sel = currentSelected
        val haloR = 10f * d
        val handleR = 4f * d
        for (i in 0 until count) {
            val x = resources.px[i]
            val y = resources.py[i]
            if (i == sel) {
                resources.fillPaint.color = accentHaloArgb
                canvas.drawCircle(x, y, haloR, resources.fillPaint)
            }
            resources.fillPaint.color = accentArgb
            if (i % 3 == 0) {
                canvas.drawRect(SkiaRect.makeXYWH(x - handleR, y - handleR, handleR * 2f, handleR * 2f), resources.fillPaint)
            } else {
                canvas.drawCircle(x, y, handleR, resources.fillPaint)
            }
        }
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(170.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(colors.inputBackground, RoundedCornerShape(3.dp))
            .border(1.dp, colors.border, RoundedCornerShape(3.dp))
    ) {
        LiveCompositedHole(
            modifier = Modifier
                .fillMaxSize()
                .semantics { contentDescription = description }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startCurve = currentCurve
                        val active = startCurve.points.indices.minByOrNull {
                            (point(startCurve.points[it], size.width.toFloat(), size.height.toFloat()) - down.position).getDistance()
                        }?.takeIf {
                            (point(startCurve.points[it], size.width.toFloat(), size.height.toFloat()) - down.position).getDistance() < 22.dp.toPx()
                        }
                        if (active != null) {
                            down.consume()
                            currentSelect(active)
                            live.curve = startCurve
                            live.dragging = true
                            var moved = false
                            try {
                                drag(down.id) { change ->
                                    change.consume()
                                    val next = live.curve.move(
                                        active,
                                        (change.position.x - 20f) / (size.width - 40f),
                                        (change.position.y - size.height * 0.5f) / (size.height * 0.8f),
                                    )
                                    live.curve = next
                                    moved = true
                                    currentRedraw()
                                }
                            } finally {
                                val finalCurve = live.curve
                                live.dragging = false
                                if (moved) currentCommit(finalCurve) else currentRedraw()
                            }
                        }
                    }
                },
            gpu = windowGpu,
            viewId = holeViewId,
            enabled = composited,
            order = 10,
            closeables = resources,
            onFallbackDraw = {
                @Suppress("UNUSED_EXPRESSION")
                fallbackVersion
                drawIntoCanvas { canvas ->
                    drawMouthSkia(canvas.skiaCanvas, size.width, size.height, density, fillBg = false)
                }
            },
            onSkiaDraw = { canvas, w, h, d, _ ->
                drawMouthSkia(canvas, w, h, d, fillBg = true)
            },
        )
    }
}
