package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JColorChooser
import javax.swing.SwingUtilities
import io.github.psd2live.ui.theme.handCursor
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PaintStrokeCap as SkiaPaintStrokeCap
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.Shader as SkiaShader

/** A painter's palette, its wells holding the theme's colours: pick a colour. */
@Composable
fun IconPalette(
    modifier: Modifier = Modifier.size(16.dp),
    tint: Color = LocalToolColors.current.textPrimary,
) {
    val colors = LocalToolColors.current
    val wells = listOf(colors.error, colors.warning, colors.success, colors.accent)
    GridIcon(modifier, tint) {
        shape(path {
            m(9f, 2f)
            c(15f, 2f, 16.8f, 7.2f, 16f, 11.6f)
            c(15.2f, 15.8f, 10.8f, 16.6f, 9f, 15f)
            c(8.1f, 14.2f, 6.4f, 14.2f, 5.6f, 15f)
            c(3f, 16.6f, 1.2f, 13.4f, 2f, 9f)
            c(2.8f, 3.8f, 5.6f, 2f, 9f, 2f)
            z()
        })
        listOf(5.8f to 6.2f, 9.4f to 5f, 12.8f to 6.6f, 13.4f to 10.4f).zip(wells).forEach { (at, well) ->
            dot(at.first, at.second, 1.5f, tone(well))
        }
    }
}

/**
 * Clickable color swatch button that pops up an interactive color picker.
 */
@Composable
fun ColorPickerSwatch(
    color: Int,
    enabled: Boolean,
    onColorChanged: (Int) -> Unit,
    sampledColor: Int? = null,
    modifier: Modifier = Modifier,
    onEditStart: () -> Unit = {},
    onEditEnd: () -> Unit = {},
    commitOnRelease: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val colors = LocalToolColors.current

    Box(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .border(1.dp, colors.border, RoundedCornerShape(4.dp))
                .background(colors.inputBackground)
                .clickable(enabled = enabled) { expanded = true }
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .handCursor()
        ) {
            Box(
                Modifier
                    .size(16.dp)
                    .background(Color(0xFF000000L or color.toLong()), RoundedCornerShape(3.dp))
                    .border(1.dp, colors.border, RoundedCornerShape(3.dp))
            )
            IconPalette(
                modifier = Modifier.size(12.dp),
                tint = if (enabled) colors.textPrimary else colors.textDisabled
            )
        }

        if (expanded) {
            var editing by remember { mutableStateOf(false) }
            val start by rememberUpdatedState(onEditStart)
            val end by rememberUpdatedState(onEditEnd)
            val changed by rememberUpdatedState(onColorChanged)
            DisposableEffect(Unit) { onDispose { if (editing) end() } }
            Popup(
                alignment = Alignment.TopEnd,
                offset = IntOffset(0, with(density) { 26.dp.roundToPx() }),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                ColorPickerPopupContent(
                    initialColor = color,
                    sampledColor = sampledColor,
                    onColorChanged = { value ->
                        if (!editing) { editing = true; start() }
                        changed(value)
                    },
                    onDismiss = { expanded = false },
                    commitOnRelease = commitOnRelease,
                )
            }
        }
    }
}

/** The colour as the string an artist would type: `#RRGGBB`. */
internal fun Color.toHex(): String {
    val argb = toArgb()
    return "#%02X%02X%02X".format((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF)
}

/**
 * A paint colour chip that opens the colour picker below it.
 *
 * @param Color color                The colour shown, always drawn opaque.
 * @param Function onColorChanged    Receives the picked colour, with the alpha channel restored.
 * @param Dp popupOffset             Distance from the chip's top edge to the popup, which is what
 *                                   clears the chip whatever size the caller gave it.
 * @param String? paintTitle         When set, the chip opens Photoshop's picker under this title, for paint colours.
 */
@Composable
fun PaintColorChip(
    color: Color,
    onColorChanged: (Color) -> Unit,
    modifier: Modifier = Modifier,
    popupOffset: Dp = 30.dp,
    shape: Shape = RoundedCornerShape(4.dp),
    border: BorderStroke = BorderStroke(1.dp, LocalToolColors.current.border),
    paintTitle: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val density = LocalDensity.current

    // Modifier must sit on the root so parent BoxScope.align / size actually take effect.
    Box(
        modifier
            .clip(shape)
            .background(color)
            .border(border, shape)
            .clickable { expanded = true }
            .handCursor()
    ) {
        if (expanded) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, with(density) { popupOffset.roundToPx() }),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                if (paintTitle != null) PsColorPickerPopupContent(
                    initial = color,
                    onColorChanged = onColorChanged,
                    onDismiss = { expanded = false },
                    title = paintTitle,
                ) else ColorPickerPopupContent(
                    initialColor = color.toArgb() and 0xFFFFFF,
                    sampledColor = null,
                    onColorChanged = { rgb -> onColorChanged(Color(0xFF000000L or rgb.toLong())) },
                    onDismiss = { expanded = false },
                )
            }
        }
    }
}

/**
 * Photoshop-style foreground / background swatch: overlapping squares (FG top-left in front,
 * BG bottom-right behind) with a tiny swap control in the upper-right corner and, given [onReset],
 * the default-colours control in the lower-left one. Each square opens Photoshop's picker.
 *
 * @param Dp squareSize   Edge length of each colour square; overall footprint grows slightly for the swap hit target.
 */
@Composable
fun PaintFgBgSwatch(
    foreground: Color,
    background: Color,
    onForegroundChanged: (Color) -> Unit,
    onBackgroundChanged: (Color) -> Unit,
    onSwap: () -> Unit,
    modifier: Modifier = Modifier,
    squareSize: Dp = 18.dp,
    onReset: (() -> Unit)? = null,
) {
    val colors = LocalToolColors.current
    val swapHit = (squareSize * 0.48f).coerceIn(9.dp, 12.dp)
    // Modest stagger so both faces show without bloating the toolbar row height.
    val stagger = squareSize * 0.36f
    val footprint = squareSize + stagger
    val shape = RoundedCornerShape(1.dp)
    val thin = BorderStroke(0.5.dp, colors.border)
    val thinAccent = BorderStroke(0.5.dp, colors.accent)

    Box(modifier = modifier.size(footprint)) {
        PaintColorChip(
            color = background,
            onColorChanged = onBackgroundChanged,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(squareSize),
            popupOffset = squareSize + 4.dp,
            shape = shape,
            border = thin,
            paintTitle = tr("editor.paint.editBackground"),
        )
        PaintColorChip(
            color = foreground,
            onColorChanged = onForegroundChanged,
            modifier = Modifier
                .align(Alignment.TopStart)
                .size(squareSize),
            popupOffset = squareSize + 4.dp,
            shape = shape,
            border = thinAccent,
            paintTitle = tr("editor.paint.editForeground"),
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(swapHit)
                .clip(RoundedCornerShape(2.dp))
                .clickable(onClick = onSwap)
                .handCursor(),
            contentAlignment = Alignment.Center,
        ) {
            IconPaintColorSwap(
                modifier = Modifier.size(swapHit * 0.7f),
                tint = colors.textMuted,
            )
        }
        if (onReset != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .size(swapHit)
                    .clip(RoundedCornerShape(2.dp))
                    .clickable(onClick = onReset)
                    .handCursor(),
                contentAlignment = Alignment.Center,
            ) {
                IconPaintDefaultColors(Modifier.size(swapHit * 0.75f))
            }
        }
    }
}

/** Photoshop's default-colours control: a small black square over a small white one. */
@Composable
fun IconPaintDefaultColors(modifier: Modifier = Modifier.size(10.dp)) {
    GridIcon(modifier, LocalToolColors.current.textMuted) {
        fillBox(7.4f, 7.4f, 9.6f, 9.6f, 0.8f, tone(Color.White))
        box(7.4f, 7.4f, 9.6f, 9.6f, 0.8f, ICON_FINE)
        fillBox(1f, 1f, 9.6f, 9.6f, 0.8f, tone(Color.Black))
        box(1f, 1f, 9.6f, 9.6f, 0.8f, ICON_FINE)
    }
}

/** Two curved arrows trading places: swap foreground and background, like Photoshop's swatch control. */
@Composable
fun IconPaintColorSwap(
    modifier: Modifier = Modifier.size(10.dp),
    tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
    outline(path { m(14f, 5f); q(9f, 0.4f, 4f, 5f) }, 1.6f)
    chevron(4f, 5f, -5f, 4.6f, 3.4f, 1.6f)
    outline(path { m(4f, 13f); q(9f, 17.6f, 14f, 13f) }, 1.6f)
    chevron(14f, 13f, 5f, -4.6f, 3.4f, 1.6f)
}

private val colorPickerHoleSeq = AtomicLong(0L)

private val COLOR_PICKER_HUE_COLORS = intArrayOf(
    0xFFFF0000.toInt(),
    0xFFFFFF00.toInt(),
    0xFF00FF00.toInt(),
    0xFF00FFFF.toInt(),
    0xFF0000FF.toInt(),
    0xFFFF00FF.toInt(),
    0xFFFF0000.toInt(),
)

private class ColorPickerLiveState(initialHue: Float, initialSat: Float, initialBri: Float, initialRgb: Int) {
    @Volatile var hue: Float = initialHue
    @Volatile var sat: Float = initialSat
    @Volatile var bri: Float = initialBri
    @Volatile var rgb: Int = initialRgb and 0xFFFFFF
}

internal fun skiaArgbGradient(argbs: IntArray): org.jetbrains.skia.Gradient =
    org.jetbrains.skia.Gradient(
        org.jetbrains.skia.Gradient.Colors(
            colors = Array(argbs.size) { org.jetbrains.skia.Color4f(argbs[it]) },
            tileMode = org.jetbrains.skia.FilterTileMode.CLAMP,
        ),
    )

private class ColorPickerSvSkiaResources : AutoCloseable {
    val fillPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.FILL }
    val strokePaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
    private var hueShader: SkiaShader? = null
    private var valShader: SkiaShader? = null
    private var cachedHueArgb: Int = 0
    private var cachedW: Float = -1f
    private var cachedH: Float = -1f
    private val huePair = IntArray(2)
    private val valPair = intArrayOf(0x00000000, 0xFF000000.toInt())

    fun draw(canvas: SkiaCanvas, width: Float, height: Float, density: Float, hue: Float, sat: Float, bri: Float) {
        if (width <= 0f || height <= 0f) return
        val pureHueArgb = java.awt.Color.HSBtoRGB(hue, 1f, 1f) or 0xFF000000.toInt()
        if (hueShader == null || width != cachedW || pureHueArgb != cachedHueArgb) {
            hueShader?.close()
            huePair[0] = 0xFFFFFFFF.toInt()
            huePair[1] = pureHueArgb
            hueShader = SkiaShader.makeLinearGradient(0f, 0f, width, 0f, skiaArgbGradient(huePair))
            cachedHueArgb = pureHueArgb
            cachedW = width
        }
        if (valShader == null || height != cachedH) {
            valShader?.close()
            valShader = SkiaShader.makeLinearGradient(0f, 0f, 0f, height, skiaArgbGradient(valPair))
            cachedH = height
        }
        val rect = SkiaRect.makeWH(width, height)
        fillPaint.shader = hueShader
        canvas.drawRect(rect, fillPaint)
        fillPaint.shader = valShader
        canvas.drawRect(rect, fillPaint)
        fillPaint.shader = null

        val cx = sat * width
        val cy = (1f - bri) * height
        strokePaint.color = 0xFF000000.toInt()
        strokePaint.strokeWidth = 2f * density
        canvas.drawCircle(cx, cy, 6f * density, strokePaint)
        strokePaint.color = 0xFFFFFFFF.toInt()
        strokePaint.strokeWidth = 1.5f * density
        canvas.drawCircle(cx, cy, 4.5f * density, strokePaint)
    }

    override fun close() {
        hueShader?.close(); hueShader = null
        valShader?.close(); valShader = null
        fillPaint.close()
        strokePaint.close()
    }
}

private class ColorPickerHueSkiaResources : AutoCloseable {
    val fillPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    val strokePaint = SkiaPaint().apply {
        isAntiAlias = true
        mode = SkiaPaintMode.STROKE
        strokeCap = SkiaPaintStrokeCap.ROUND
    }
    private var hueShader: SkiaShader? = null
    private var cachedW: Float = -1f

    fun draw(canvas: SkiaCanvas, width: Float, height: Float, density: Float, hue: Float) {
        if (width <= 0f || height <= 0f) return
        if (hueShader == null || width != cachedW) {
            hueShader?.close()
            hueShader = SkiaShader.makeLinearGradient(0f, 0f, width, 0f, skiaArgbGradient(COLOR_PICKER_HUE_COLORS))
            cachedW = width
        }
        fillPaint.shader = hueShader
        canvas.drawRect(SkiaRect.makeWH(width, height), fillPaint)
        fillPaint.shader = null

        val hx = hue * width
        strokePaint.color = 0xFFFFFFFF.toInt()
        strokePaint.strokeWidth = 3f * density
        canvas.drawLine(hx, 0f, hx, height, strokePaint)
        strokePaint.color = 0xFF000000.toInt()
        strokePaint.strokeWidth = 1f * density
        canvas.drawLine(hx, 0f, hx, height, strokePaint)
    }

    override fun close() {
        hueShader?.close(); hueShader = null
        fillPaint.close()
        strokePaint.close()
    }
}

private class ColorPickerSwatchSkiaResources : AutoCloseable {
    val fillPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    override fun close() { fillPaint.close() }
}

/**
 * Interactive popup content with 2D Saturation-Value box, 1D Hue bar, Hex text field,
 * quick presets, and system color chooser dialog.
 */
@Composable
fun ColorPickerPopupContent(
    initialColor: Int,
    sampledColor: Int?,
    onColorChanged: (Int) -> Unit,
    onDismiss: () -> Unit,
    commitOnRelease: Boolean = false,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val windowGpu = rememberWindowGpu()
    val composited = windowGpu != null && windowGpu.composited.value
    val holePrefix = remember { "~colorpicker@${colorPickerHoleSeq.incrementAndGet()}" }
    val onColorChangedNow by rememberUpdatedState(onColorChanged)

    val initialHsb = remember(initialColor) {
        val arr = FloatArray(3)
        java.awt.Color.RGBtoHSB((initialColor shr 16) and 0xFF, (initialColor shr 8) and 0xFF, initialColor and 0xFF, arr)
        arr
    }
    val live = remember { ColorPickerLiveState(initialHsb[0], initialHsb[1], initialHsb[2], initialColor) }
    var currentColor by remember { mutableStateOf(initialColor and 0xFFFFFF) }
    var hexText by remember { mutableStateOf("%06X".format(initialColor and 0xFFFFFF)) }
    var fallbackVersion by remember { mutableIntStateOf(0) }

    fun updateHsbLive(h: Float, s: Float, b: Float) {
        live.hue = h.coerceIn(0f, 1f)
        live.sat = s.coerceIn(0f, 1f)
        live.bri = b.coerceIn(0f, 1f)
        val rgb = java.awt.Color.HSBtoRGB(live.hue, live.sat, live.bri) and 0xFFFFFF
        live.rgb = rgb
        if (composited) {
            windowGpu?.requestRedraw()
        } else {
            fallbackVersion++
        }
        if (!commitOnRelease) {
            currentColor = rgb
            hexText = "%06X".format(rgb)
            onColorChangedNow(rgb)
        }
    }

    fun finishDrag() {
        val rgb = live.rgb
        currentColor = rgb
        hexText = "%06X".format(rgb)
        if (commitOnRelease) {
            onColorChangedNow(rgb)
        }
        windowGpu?.requestRedraw()
    }

    fun updateRgb(rgb: Int) {
        val cleanRgb = rgb and 0xFFFFFF
        val arr = FloatArray(3)
        java.awt.Color.RGBtoHSB((cleanRgb shr 16) and 0xFF, (cleanRgb shr 8) and 0xFF, cleanRgb and 0xFF, arr)
        live.hue = arr[0]
        live.sat = arr[1]
        live.bri = arr[2]
        live.rgb = cleanRgb
        currentColor = cleanRgb
        hexText = "%06X".format(cleanRgb)
        if (composited) windowGpu?.requestRedraw() else fallbackVersion++
        onColorChangedNow(cleanRgb)
    }

    val presets = remember {
        listOf(
            0x482C32, // Soft plum (default)
            0x2D1E22, // Deep chocolate
            0x663339, // Dark berry
            0x8A454E, // Dusty rose
            0xA85858, // Warm coral
            0xC06878, // Cherry pink
            0x222222, // Charcoal
            0x000000, // Black
        )
    }

    Surface(
        color = colors.panelElevated,
        border = BorderStroke(1.dp, colors.border),
        shape = RoundedCornerShape(6.dp),
        elevation = 8.dp,
    ) {
        Column(
            modifier = Modifier.width(240.dp).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = tr("mouth.colorPicker"),
                    style = typography.title.copy(fontSize = 12.sp),
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                CompactIconButton(onClick = onDismiss, size = 18.dp) {
                    IconClose(Modifier.size(9.dp), tint = colors.textMuted)
                }
            }

            // 2D Saturation-Value box
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(130.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .border(1.dp, colors.border, RoundedCornerShape(4.dp))
            ) {
                val svResources = remember { ColorPickerSvSkiaResources() }
                LiveCompositedHole(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val update = { pos: Offset ->
                                    val s = (pos.x / size.width.toFloat()).coerceIn(0f, 1f)
                                    val v = (1f - pos.y / size.height.toFloat()).coerceIn(0f, 1f)
                                    updateHsbLive(live.hue, s, v)
                                }
                                down.consume()
                                update(down.position)
                                try {
                                    drag(down.id) { change ->
                                        change.consume()
                                        update(change.position)
                                    }
                                } finally {
                                    finishDrag()
                                }
                            }
                        },
                    gpu = windowGpu,
                    viewId = "$holePrefix:sv",
                    enabled = composited,
                    order = 10,
                    closeables = svResources,
                    onFallbackDraw = {
                        @Suppress("UNUSED_EXPRESSION")
                        fallbackVersion
                        drawIntoCanvas { canvas ->
                            svResources.draw(canvas.nativeCanvas, size.width, size.height, density, live.hue, live.sat, live.bri)
                        }
                    },
                    onSkiaDraw = { canvas, w, h, d, _ ->
                        svResources.draw(canvas, w, h, d, live.hue, live.sat, live.bri)
                    },
                )
            }

            // 1D Hue bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(14.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .border(1.dp, colors.border, RoundedCornerShape(3.dp))
            ) {
                val hueResources = remember { ColorPickerHueSkiaResources() }
                LiveCompositedHole(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val update = { pos: Offset ->
                                    val h = (pos.x / size.width.toFloat()).coerceIn(0f, 1f)
                                    updateHsbLive(h, live.sat, live.bri)
                                }
                                down.consume()
                                update(down.position)
                                try {
                                    drag(down.id) { change ->
                                        change.consume()
                                        update(change.position)
                                    }
                                } finally {
                                    finishDrag()
                                }
                            }
                        },
                    gpu = windowGpu,
                    viewId = "$holePrefix:hue",
                    enabled = composited,
                    order = 10,
                    closeables = hueResources,
                    onFallbackDraw = {
                        @Suppress("UNUSED_EXPRESSION")
                        fallbackVersion
                        drawIntoCanvas { canvas ->
                            hueResources.draw(canvas.nativeCanvas, size.width, size.height, density, live.hue)
                        }
                    },
                    onSkiaDraw = { canvas, w, h, d, _ ->
                        hueResources.draw(canvas, w, h, d, live.hue)
                    },
                )
            }

            // Swatch, Hex input, and System chooser
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val swatchResources = remember { ColorPickerSwatchSkiaResources() }
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .border(1.dp, colors.border, RoundedCornerShape(3.dp))
                ) {
                    LiveCompositedHole(
                        modifier = Modifier.fillMaxSize(),
                        gpu = windowGpu,
                        viewId = "$holePrefix:swatch",
                        enabled = composited,
                        order = 10,
                        closeables = swatchResources,
                        onFallbackDraw = {
                            @Suppress("UNUSED_EXPRESSION")
                            fallbackVersion
                            drawIntoCanvas { canvas ->
                                swatchResources.fillPaint.color = 0xFF000000.toInt() or live.rgb
                                canvas.nativeCanvas.drawRect(SkiaRect.makeWH(size.width, size.height), swatchResources.fillPaint)
                            }
                        },
                        onSkiaDraw = { canvas, w, h, _, _ ->
                            swatchResources.fillPaint.color = 0xFF000000.toInt() or live.rgb
                            canvas.drawRect(SkiaRect.makeWH(w, h), swatchResources.fillPaint)
                        },
                    )
                }
                CompactTextField(
                    value = hexText,
                    onValueChange = { newHex ->
                        hexText = newHex
                        val cleaned = newHex.trim().removePrefix("#")
                        if (cleaned.length == 6) {
                            cleaned.toIntOrNull(16)?.let { updateRgb(it) }
                        }
                    },
                    isMono = true,
                    placeholder = "#RRGGBB",
                    modifier = Modifier.weight(1f),
                    height = 22.dp
                )
                CompactButton(
                    text = tr("mouth.color.system"),
                    onClick = {
                        SwingUtilities.invokeLater {
                            val chosen = JColorChooser.showDialog(
                                null,
                                tr("mouth.colorPicker"),
                                java.awt.Color(currentColor)
                            )
                            if (chosen != null) {
                                updateRgb(chosen.rgb and 0xFFFFFF)
                            }
                        }
                    },
                    height = 22.dp
                )
            }

            // Presets
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = tr("mouth.color.presets"),
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = colors.textMuted
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (sampledColor != null) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(20.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0xFF000000L or sampledColor.toLong()))
                                .border(
                                    if (currentColor == sampledColor) 1.5.dp else 1.dp,
                                    if (currentColor == sampledColor) colors.accent else colors.border,
                                    RoundedCornerShape(3.dp)
                                )
                                .clickable { updateRgb(sampledColor) }
                                .handCursor()
                        ) {
                            Text("A", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color.White.copy(alpha = 0.85f))
                        }
                    }
                    for (preset in presets) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0xFF000000L or preset.toLong()))
                                .border(
                                    if (currentColor == preset) 1.5.dp else 1.dp,
                                    if (currentColor == preset) colors.accent else colors.border,
                                    RoundedCornerShape(3.dp)
                                )
                                .clickable { updateRgb(preset) }
                                .handCursor()
                        )
                    }
                }
            }
        }
    }
}
