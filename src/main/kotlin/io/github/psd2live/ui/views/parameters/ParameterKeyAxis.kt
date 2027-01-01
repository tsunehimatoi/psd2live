/** Interactive Skia-backed key-stop axis rail with snapping, dragging, and inline numeric editing. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.rig.model.EPS_SPAN
import io.github.psd2live.util.runQuietly
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import io.github.psd2live.ui.theme.handCursor
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Font as SkiaFont
import org.jetbrains.skia.FontEdging
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PathBuilder as SkiaPathBuilder
import org.jetbrains.skia.RRect as SkiaRRect
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.TextLine

/** Trim binary float noise so axis labels stay readable. */
internal fun formatAxisValue(value: Float): String {
    if (!value.isFinite()) return "—"
    val rounded = (value * 1000f).roundToInt() / 1000f
    if (rounded == rounded.toInt().toFloat()) return rounded.toInt().toString()
    return "%.3f".format(rounded).trimEnd('0').trimEnd('.')
}

/** Multiples of [step] inside [min]..[max]; used as the snap lattice for key placement. */
internal fun parameterStepLattice(min: Float, max: Float, step: Float): List<Float> {
    if (!min.isFinite() || !max.isFinite() || !step.isFinite() || step <= 0f || min >= max) return emptyList()
    val first = kotlin.math.ceil(min / step.toDouble() - 1e-6).toInt()
    val last = kotlin.math.floor(max / step.toDouble() + 1e-6).toInt()
    if (first > last) return emptyList()
    return (first..last).map { (it.toDouble() * step.toDouble()).toFloat() }.filter { it in min..max }
}

/** Snap [value] onto the current step lattice, staying inside the parameter range. */
internal fun snapParameterValue(value: Float, min: Float, max: Float, step: Float?): Float {
    val clamped = value.coerceIn(min, max)
    if (step == null || step <= 0f) return clamped
    val lattice = parameterStepLattice(min, max, step)
    return lattice.minByOrNull { abs(it - clamped) } ?: clamped
}

/** Evenly space [count] stops from [min] to [max], inclusive when count >= 2. */
internal fun evenlyDistributedKeys(min: Float, max: Float, count: Int): List<Float> {
    if (!min.isFinite() || !max.isFinite() || min >= max || count <= 0) return emptyList()
    if (count == 1) return listOf(((min + max) / 2f).coerceIn(min, max))
    return (0 until count).map { index -> min + (max - min) * index / (count - 1) }
}

/** Keep dragged stops separated without silently moving or merging their neighbours. */
internal fun parameterKeyDestination(keys: List<Float>, from: Float, requested: Float, min: Float, max: Float): Float {
    if (!requested.isFinite() || from !in keys || min >= max) return from
    val gap = EPS_SPAN * 1.01f
    val low = maxOf(min, keys.filter { it < from }.maxOrNull()?.plus(gap) ?: min)
    val high = minOf(max, keys.filter { it > from }.minOrNull()?.minus(gap) ?: max)
    return if (low <= high) requested.coerceIn(low, high) else from
}

private val parameterKeyAxisHoleSeq = AtomicLong(0L)

private class ParameterKeyAxisLiveState {
    @Volatile var hoverX: Float = Float.NaN
    @Volatile var isDragging: Boolean = false
    @Volatile var dragKey: Float = Float.NaN
    @Volatile var dragValue: Float = Float.NaN
    @Volatile var removing: Boolean = false
}

private class ParameterKeyAxisSkiaResources : AutoCloseable {
    val bgPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
    val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
    val pathBuilder = SkiaPathBuilder()

    override fun close() {
        pathBuilder.close()
        bgPaint.close()
        fillPaint.close()
        strokePaint.close()
    }
}

private class ParameterKeyAxisLabelsSkiaResources : AutoCloseable {
    val bgPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    val textPaint = SkiaPaint().apply { isAntiAlias = true }
    private var font: SkiaFont? = null
    private var fontSizePx = -1f
    private var baselineOffset = 0f

    fun drawLabels(
        canvas: SkiaCanvas,
        width: Float,
        height: Float,
        density: Float,
        fontScale: Float,
        insetPx: Float,
        min: Float,
        max: Float,
        keys: List<Float>,
        selected: Float?,
        live: ParameterKeyAxisLiveState,
        panelBgArgb: Int,
        accentArgb: Int,
        mutedArgb: Int,
    ) {
        if (width <= 0f || height <= 0f) return
        bgPaint.color = panelBgArgb
        canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)

        val f = ensureFont(10f * density * fontScale)
        val span = (max - min).takeIf { it > 0f } ?: 1f
        val inner = (width - insetPx * 2f).coerceAtLeast(1f)
        fun xOf(v: Float) = insetPx + ((v - min) / span).coerceIn(0f, 1f) * inner

        val dragActive = live.isDragging
        val dragK = live.dragKey
        val dragV = live.dragValue
        val selectedX = if (dragActive) xOf(dragV) else selected?.let { xOf(it) }
        val gap = 28f * density
        val baselineY = height * 0.5f + baselineOffset
        var lastLabel = Float.NEGATIVE_INFINITY

        // Non-active labels first, active/dragged label on top
        for (pass in 0..1) {
            for (i in keys.indices) {
                val key = keys[i]
                val isDragged = dragActive && dragK == key
                val active = selected == key || isDragged
                if ((pass == 0 && active) || (pass == 1 && !active)) continue
                val shown = if (isDragged) dragV else key
                val x = xOf(shown)
                if (!active && selectedX != null && abs(x - selectedX) < gap) continue
                if (!active && x - lastLabel < gap) continue
                if (!active) lastLabel = x
                textPaint.color = if (active) accentArgb else mutedArgb
                val line = TextLine.make(formatAxisValue(shown), f)
                try {
                    val drawX = (x - line.width * 0.5f).coerceIn(0f, (width - line.width).coerceAtLeast(0f))
                    canvas.drawTextLine(line, drawX, baselineY, textPaint)
                } finally {
                    line.close()
                }
            }
        }
    }

    private fun ensureFont(sizePx: Float): SkiaFont {
        val existing = font
        if (existing != null && abs(sizePx - fontSizePx) < 0.05f) return existing
        existing?.close()
        val created = SkiaFont(LiveSkiaFonts.monospaceTypeface, sizePx).apply {
            edging = FontEdging.SUBPIXEL_ANTI_ALIAS
            isSubpixel = true
        }
        val m = created.metrics
        baselineOffset = -(m.ascent + m.descent) * 0.5f
        font = created
        fontSizePx = sizePx
        return created
    }

    override fun close() {
        font?.close(); font = null
        bgPaint.close()
        textPaint.close()
    }
}

/** Stop rail. Range handles sit on the axis; the selected stop's number follows it and edits in place. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterKeyAxis(
    keys: List<Float>,
    min: Float,
    max: Float,
    default: Float,
    selected: Float?,
    enabled: Boolean,
    snapStep: Float?,
    onSelect: (Float) -> Unit,
    onAdd: (Float) -> Unit,
    onMove: (Float, Float) -> Unit,
    onDelete: (Float) -> Unit,
    onRange: (Float, Float, Float) -> Unit,
    rangeEditable: Boolean = true,
) {
    val colors = LocalToolColors.current
    val density = LocalDensity.current
    val windowGpu = rememberWindowGpu()
    val composited = windowGpu != null && windowGpu.composited.value
    val holePrefix = remember { "~keyaxis@${parameterKeyAxisHoleSeq.incrementAndGet()}" }
    val focus = remember { FocusRequester() }
    val select by rememberUpdatedState(onSelect)
    val add by rememberUpdatedState(onAdd)
    val move by rememberUpdatedState(onMove)
    val remove by rememberUpdatedState(onDelete)
    val range by rememberUpdatedState(onRange)
    val live = remember { ParameterKeyAxisLiveState() }
    var isDraggingAxis by remember { mutableStateOf(false) }
    var fallbackVersion by remember { mutableIntStateOf(0) }
    var widthPx by remember { mutableStateOf(0) }
    var editingKey by remember { mutableStateOf<Float?>(null) }
    var editingEnd by remember { mutableStateOf<String?>(null) }
    val description = tr("parameters.axisHelp")
    val inset = 16.dp
    val lattice = remember(min, max, snapStep) {
        if (snapStep != null && snapStep > 0f) parameterStepLattice(min, max, snapStep).toFloatArray() else FloatArray(0)
    }

    fun requestAxisRedraw() {
        if (composited) windowGpu.requestRedraw() else fallbackVersion++
    }

    fun xOf(value: Float, width: Float): Float {
        val span = (max - min).takeIf { it > 0f } ?: 1f
        val inner = (width - with(density) { inset.toPx() } * 2).coerceAtLeast(1f)
        return with(density) { inset.toPx() } + ((value - min) / span).coerceIn(0f, 1f) * inner
    }
    fun editEnd(which: String) {
        editingKey = null
        editingEnd = which
    }
    fun editKey(key: Float) {
        editingEnd = null
        onSelect(key)
        editingKey = key
    }

    val panelBgArgb = colors.panelBackground.toSkiaArgb()
    val inputBgArgb = colors.inputBackground.toSkiaArgb()
    val borderArgb = colors.border.toSkiaArgb()
    val accentArgb = colors.accent.toSkiaArgb()
    val accentHoverLineArgb = colors.accent.copy(alpha = 0.55f).toSkiaArgb()
    val textMutedArgb = colors.textMuted.toSkiaArgb()
    val latticeArgb = colors.textMuted.copy(alpha = 0.35f).toSkiaArgb()
    val errorArgb = colors.error.toSkiaArgb()
    val panelElevatedArgb = colors.panelElevated.toSkiaArgb()
    val keysNow by rememberUpdatedState(keys)
    val selectedNow by rememberUpdatedState(selected)
    val enabledNow by rememberUpdatedState(enabled)

    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { widthPx = it.size.width },
    ) {
        Box(Modifier.fillMaxWidth().height(16.dp)) {
            if (widthPx > 0) {
                val width = widthPx.toFloat()
                AxisEndNumber(min, tr("parameters.minimum"), enabled && rangeEditable, editingEnd == "min", {
                    editEnd("min")
                }, {
                    editingEnd = null
                    val next = it
                    if (next.isFinite() && next < max) {
                        val neutral = default.coerceIn(next, max)
                        range(next, neutral, max)
                    }
                }, Modifier.align(Alignment.CenterStart))
                if (rangeEditable) AxisEndNumber(default, tr("parameters.default"), enabled && rangeEditable, editingEnd == "default", {
                    editEnd("default")
                }, {
                    editingEnd = null
                    if (it.isFinite() && it in min..max) range(min, it, max)
                }, Modifier.offset { IntOffset(xOf(default, width).roundToInt() - with(density) { 22.dp.roundToPx() }, 0) }.width(44.dp))
                AxisEndNumber(max, tr("parameters.maximum"), enabled && rangeEditable, editingEnd == "max", {
                    editEnd("max")
                }, {
                    editingEnd = null
                    val next = it
                    if (next.isFinite() && min < next) {
                        val neutral = default.coerceIn(min, next)
                        range(min, neutral, next)
                    }
                }, Modifier.align(Alignment.CenterEnd))
            }
        }

        val trackResources = remember { ParameterKeyAxisSkiaResources() }

        fun drawTrackSkia(canvas: SkiaCanvas, width: Float, height: Float, d: Float, fillBg: Boolean) {
            if (width <= 0f || height <= 0f) return
            if (fillBg) {
                trackResources.bgPaint.color = panelBgArgb
                canvas.drawRect(SkiaRect.makeWH(width, height), trackResources.bgPaint)
            }
            val pad = 16f * d
            val inner = (width - 2f * pad).coerceAtLeast(1f)
            val span = (max - min).takeIf { it > 0f } ?: 1f
            fun xPx(value: Float) = pad + ((value - min) / span).coerceIn(0f, 1f) * inner
            val top = 8f * d
            val bottom = 20f * d
            val cr = 2f * d
            val trackRect = SkiaRRect.makeXYWH(pad, top, inner, bottom - top, cr)

            trackResources.fillPaint.color = inputBgArgb
            canvas.drawRRect(trackRect, trackResources.fillPaint)
            trackResources.strokePaint.color = borderArgb
            trackResources.strokePaint.strokeWidth = 1f * d
            canvas.drawRRect(trackRect, trackResources.strokePaint)

            val curKeys = keysNow
            val pointer = live.hoverX
            if (pointer.isFinite() && !live.isDragging && enabledNow) {
                val hitTol = 8f * d
                var nearAny = false
                for (i in curKeys.indices) {
                    if (abs(xPx(curKeys[i]) - pointer) <= hitTol) { nearAny = true; break }
                }
                if (!nearAny) {
                    val x = pointer.coerceIn(pad, pad + inner)
                    trackResources.strokePaint.color = accentHoverLineArgb
                    trackResources.strokePaint.strokeWidth = 1f * d
                    canvas.drawLine(x, top, x, bottom, trackResources.strokePaint)
                }
            }

            if (lattice.isNotEmpty()) {
                trackResources.strokePaint.color = latticeArgb
                trackResources.strokePaint.strokeWidth = 1f * d
                for (i in lattice.indices) {
                    val x = xPx(lattice[i])
                    canvas.drawLine(x, top, x, bottom, trackResources.strokePaint)
                }
            }

            val neutralX = xPx(default)
            val pb = trackResources.pathBuilder
            pb.reset()
            pb.moveTo(neutralX, top - 5f * d)
            pb.lineTo(neutralX - 3.5f * d, top - 1f * d)
            pb.lineTo(neutralX + 3.5f * d, top - 1f * d)
            pb.closePath()
            trackResources.fillPaint.color = textMutedArgb
            val notchPath = pb.detach()
            try {
                canvas.drawPath(notchPath, trackResources.fillPaint)
            } finally {
                notchPath.close()
            }

            val sel = selectedNow
            val dragActive = live.isDragging
            val dragK = live.dragKey
            val dragV = live.dragValue
            val dragRem = live.removing
            val halfW = 4.5f * d
            val shoulderY = bottom + 6f * d
            val footY = bottom + 16f * d
            for (i in curKeys.indices) {
                val key = curKeys[i]
                val isDragged = dragActive && dragK == key
                val value = if (isDragged) dragV else key
                val x = xPx(value)
                val active = sel == key
                val tintArgb = if (dragRem && isDragged) errorArgb else if (active) accentArgb else textMutedArgb

                if (active) {
                    trackResources.strokePaint.color = tintArgb
                    trackResources.strokePaint.strokeWidth = 1.5f * d
                    canvas.drawLine(x, top, x, bottom, trackResources.strokePaint)
                }
                pb.reset()
                pb.moveTo(x, bottom)
                pb.lineTo(x - halfW, shoulderY)
                pb.lineTo(x - halfW, footY)
                pb.lineTo(x + halfW, footY)
                pb.lineTo(x + halfW, shoulderY)
                pb.closePath()
                val stopPath = pb.detach()
                try {
                    trackResources.fillPaint.color = if (active) tintArgb else panelElevatedArgb
                    canvas.drawPath(stopPath, trackResources.fillPaint)
                    trackResources.strokePaint.color = tintArgb
                    trackResources.strokePaint.strokeWidth = if (active) 1.5f * d else 1f * d
                    canvas.drawPath(stopPath, trackResources.strokePaint)
                } finally {
                    stopPath.close()
                }
            }
        }

        LiveCompositedHole(
            modifier = Modifier.fillMaxWidth().height(46.dp)
                .handCursor()
                .onPointerEvent(PointerEventType.Move) { event ->
                    if (!live.isDragging) {
                        val nextX = event.changes.firstOrNull()?.position?.x ?: Float.NaN
                        if (nextX != live.hoverX) {
                            live.hoverX = nextX
                            requestAxisRedraw()
                        }
                    }
                }
                .onPointerEvent(PointerEventType.Exit) {
                    if (live.hoverX.isFinite()) {
                        live.hoverX = Float.NaN
                        requestAxisRedraw()
                    }
                }
                .onPointerEvent(PointerEventType.Press) { event ->
                    if (!enabled || event.button != PointerButton.Secondary) return@onPointerEvent
                    val x = event.changes.firstOrNull()?.position?.x ?: return@onPointerEvent
                    val pad = with(density) { inset.toPx() }
                    val width = size.width.toFloat()
                    fun xPx(value: Float) = pad + (value - min) / (max - min).coerceAtLeast(1e-6f) * (width - 2 * pad)
                    val hit = keys.minByOrNull { abs(xPx(it) - x) }?.takeIf { abs(xPx(it) - x) <= with(density) { 8.dp.toPx() } }
                    if (hit != null) {
                        select(hit)
                        remove(hit)
                        event.changes.forEach { it.consume() }
                    }
                }
                .semantics { contentDescription = description }
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    if (!enabled || event.type != KeyEventType.KeyDown || selected == null) false
                    else when (event.key) {
                        Key.Delete, Key.Backspace -> { if (keys.isNotEmpty()) remove(selected); true }
                        Key.DirectionLeft, Key.DirectionRight -> {
                            val step = snapStep ?: ((max - min) / if (event.isShiftPressed) 100f else 1000f)
                            val requested = selected + if (event.key == Key.DirectionLeft) -step else step
                            val value = parameterKeyDestination(keys, selected, snapParameterValue(requested, min, max, snapStep), min, max)
                            if (value != selected) move(selected, value)
                            true
                        }
                        else -> false
                    }
                }
                .focusable(enabled)
                .pointerInput(keys, min, max, enabled, snapStep) {
                    if (!enabled || min >= max) return@pointerInput
                    val pad = inset.toPx()
                    fun xPx(value: Float) = pad + (value - min) / (max - min) * (size.width - 2 * pad)
                    fun valueOf(x: Float) = snapParameterValue(
                        min + ((x - pad) / (size.width - 2 * pad).coerceAtLeast(1f)).coerceIn(0f, 1f) * (max - min),
                        min, max, snapStep,
                    )
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) return@awaitEachGesture
                        // Taking focus commits any open number editor via onFocusLost.
                        focus.requestFocus()
                        val hit = keys.minByOrNull { abs(xPx(it) - down.position.x) }?.takeIf { abs(xPx(it) - down.position.x) <= 8.dp.toPx() }
                        var last = down.position
                        var moved = false
                        if (hit != null) select(hit)
                        down.consume()
                        try {
                            val released = drag(down.id) { change ->
                                last = change.position
                                moved = moved || (last - down.position).getDistance() > 3.dp.toPx()
                                if (hit != null && moved) {
                                    val dest = parameterKeyDestination(keys, hit, valueOf(last.x), min, max)
                                    val rem = keys.isNotEmpty() && (last.y > size.height + 8.dp.toPx() || last.y < -16.dp.toPx())
                                    if (!live.isDragging) {
                                        live.isDragging = true
                                        live.dragKey = hit
                                        live.dragValue = dest
                                        live.removing = rem
                                        isDraggingAxis = true
                                        requestAxisRedraw()
                                    } else if (live.dragValue != dest || live.removing != rem) {
                                        live.dragValue = dest
                                        live.removing = rem
                                        requestAxisRedraw()
                                    }
                                }
                                change.consume()
                            }
                            if (released) {
                                if (hit == null && !moved) add(valueOf(last.x))
                                else if (hit != null && moved) {
                                    val destination = if (live.isDragging && live.dragKey == hit) live.dragValue else hit
                                    if (live.removing) remove(hit) else if (destination != hit) move(hit, destination)
                                }
                            }
                        } finally {
                            live.isDragging = false
                            live.dragKey = Float.NaN
                            live.dragValue = Float.NaN
                            live.removing = false
                            if (isDraggingAxis) isDraggingAxis = false
                            requestAxisRedraw()
                        }
                    }
                },
            gpu = windowGpu,
            viewId = "$holePrefix:track",
            enabled = composited,
            closeables = trackResources,
            onFallbackDraw = {
                @Suppress("UNUSED_EXPRESSION")
                fallbackVersion
                val drawDensity = this.density
                drawIntoCanvas { canvas ->
                    drawTrackSkia(canvas.skiaCanvas, size.width, size.height, drawDensity, fillBg = false)
                }
            },
            onSkiaDraw = { canvas, w, h, d, _ ->
                drawTrackSkia(canvas, w, h, d, fillBg = true)
            },
        )
        Box(Modifier.fillMaxWidth().height(18.dp)) {
            if (isDraggingAxis && composited) {
                val labelsResources = remember { ParameterKeyAxisLabelsSkiaResources() }
                LiveCompositedHole(
                    modifier = Modifier.fillMaxSize(),
                    gpu = windowGpu,
                    viewId = "$holePrefix:labels",
                    enabled = true,
                    closeables = labelsResources,
                    onFallbackDraw = {
                        val drawDensity = this.density
                        drawIntoCanvas { canvas ->
                            labelsResources.drawLabels(
                                canvas = canvas.skiaCanvas,
                                width = size.width,
                                height = size.height,
                                density = drawDensity,
                                fontScale = fontScale,
                                insetPx = 16f * drawDensity,
                                min = min,
                                max = max,
                                keys = keysNow,
                                selected = selectedNow,
                                live = live,
                                panelBgArgb = panelBgArgb,
                                accentArgb = accentArgb,
                                mutedArgb = textMutedArgb,
                            )
                        }
                    },
                    onSkiaDraw = { canvas, w, h, d, fs ->
                        labelsResources.drawLabels(
                            canvas = canvas,
                            width = w,
                            height = h,
                            density = d,
                            fontScale = fs,
                            insetPx = 16f * d,
                            min = min,
                            max = max,
                            keys = keysNow,
                            selected = selectedNow,
                            live = live,
                            panelBgArgb = panelBgArgb,
                            accentArgb = accentArgb,
                            mutedArgb = textMutedArgb,
                        )
                    },
                )
            } else if (widthPx > 0) {
                @Suppress("UNUSED_EXPRESSION")
                fallbackVersion
                val width = widthPx.toFloat()
                var lastLabel = Float.NEGATIVE_INFINITY
                val gap = with(density) { 28.dp.toPx() }
                val draggingKey = if (live.isDragging) live.dragKey else Float.NaN
                val draggingVal = if (live.isDragging) live.dragValue else Float.NaN
                for (key in keys.sortedBy { if (it == selected || draggingKey == it) 1 else 0 }) {
                    val isDragged = live.isDragging && draggingKey == key
                    val shown = if (isDragged) draggingVal else key
                    val active = selected == key || isDragged
                    val x = xOf(shown, width)
                    val selectedX = (if (live.isDragging) draggingVal else selected)?.let { xOf(it, width) }
                    if (!active && selectedX != null && abs(x - selectedX) < gap) continue
                    if (!active && x - lastLabel < gap) continue
                    if (!active) lastLabel = x
                    AxisEndNumber(
                        shown,
                        formatAxisValue(shown),
                        enabled && !isDraggingAxis,
                        editingKey == key,
                        { editKey(key) },
                        {
                            editingKey = null
                            val snapped = snapParameterValue(it, min, max, snapStep)
                            if (snapped.isFinite() && snapped in min..max && keys.filter { existing -> existing != key }.none { existing -> abs(existing - snapped) < EPS_SPAN }) {
                                if (snapped != key) move(key, snapped)
                            }
                        },
                        Modifier.offset { IntOffset(xOf(shown, width).roundToInt() - with(density) { 22.dp.roundToPx() }, 0) }.width(44.dp),
                        accent = active,
                    )
                }
            }
        }
    }
}

@Composable
private fun AxisEndNumber(
    value: Float,
    description: String,
    enabled: Boolean,
    editing: Boolean,
    onEdit: () -> Unit,
    onCommit: (Float) -> Unit,
    modifier: Modifier,
    accent: Boolean = false,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val fieldFocus = remember { FocusRequester() }
    var draft by remember(value, editing) { mutableStateOf(formatAxisValue(value)) }
    var committed by remember(editing) { mutableStateOf(false) }
    LaunchedEffect(editing) { if (editing) runQuietly { fieldFocus.requestFocus() } }
    fun commit() {
        if (!editing || committed) return
        committed = true
        onCommit(draft.toFloatOrNull() ?: value)
    }
    if (editing) {
        CompactTextField(
            draft,
            { draft = it },
            modifier = modifier
                .width(44.dp)
                .focusRequester(fieldFocus)
                .semantics { contentDescription = description },
            enabled = enabled,
            isMono = true,
            height = 18.dp,
            onCommit = { commit() },
            selectAllOnFocus = true,
            endEditOnSettle = false,
            onFocusLost = { commit() },
        )
    } else {
        Text(
            formatAxisValue(value),
            modifier = modifier
                .width(44.dp)
                .semantics { contentDescription = description }
                .clickable(enabled = enabled, onClickLabel = description, onClick = onEdit),
            style = typography.mono.copy(fontSize = 10.sp, textAlign = TextAlign.Center, color = if (accent) colors.accent else colors.textMuted),
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}
