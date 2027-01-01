/** Shared visual chrome, cards, badges, thumbnails, checker drawing, and progress spinner for PSD guide views. */
package io.github.psd2live.ui.views

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.PaintStrokeCap as SkiaPaintStrokeCap
import org.jetbrains.skia.Rect as SkiaRect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.IconCheck
import io.github.psd2live.ui.state.GuideOtherLayersMode
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class GuideBannerTone { INFO, SUCCESS, WARNING, ERROR }

/** Restrained 1-level DCC card for grouping related controls inside a guide module. */
@Composable
internal fun GuideSectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalToolColors.current
    val shape = RoundedCornerShape(Corners.Panel)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.panelElevated, shape)
            .border(1.dp, colors.divider, shape)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(Spacing.Gap),
        content = content,
    )
}

/** Muted helper caption inside guide panels. */
@Composable
internal fun GuideNote(text: String, modifier: Modifier = Modifier) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    Text(
        text = text,
        style = typography.caption.copy(lineHeight = 15.sp),
        color = colors.textMuted,
        modifier = modifier,
    )
}

/** Compact rounded pill badge using DCC control corners. */
@Composable
internal fun GuideBadge(
    text: String,
    color: Color,
    background: Color,
    modifier: Modifier = Modifier,
) {
    val typography = LocalToolTypography.current
    val shape = RoundedCornerShape(Corners.Control)
    Box(
        modifier = modifier
            .clip(shape)
            .background(background, shape)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = typography.captionSmall.copy(fontWeight = FontWeight.Medium),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Alpha of the whole artwork behind the focused layers in [GuideOtherLayersMode.DIM]. */
internal const val GUIDE_DIMMED_ALPHA = 0.22f

/** Alpha of a hovered layer drawn over dimmed or hidden surroundings. */
internal const val GUIDE_HOVERED_ALPHA = 0.65f

private object GuideBarDividerId

/** A rule between two groups of [GuideBarChips]. */
@Composable
internal fun GuideBarDivider() = Box(Modifier.layoutId(GuideBarDividerId)) { BarDivider() }

/**
 * The chips of a [FloatingBar][io.github.psd2live.ui.views.texture.FloatingBar] in a row that wraps where the canvas is
 * too narrow for it. A [GuideBarDivider] that would open or close a row is left out.
 */
@Composable
internal fun GuideBarChips(content: @Composable () -> Unit) = Layout(content) { measurables, constraints ->
    val gap = 3.dp.roundToPx()
    val items = measurables.map { it.measure(Constraints(maxWidth = constraints.maxWidth)) }
    val rows = panelToolbarRows(
        items = items.indices.toList(),
        widths = IntArray(items.size) { items[it].width },
        separator = { measurables[it].layoutId === GuideBarDividerId },
        gap = gap,
        maxWidth = constraints.maxWidth,
    )
    val rowHeight = items.maxOfOrNull { it.height } ?: 0
    val width = rows.maxOfOrNull { row -> row.sumOf { items[it].width } + gap * (row.size - 1) } ?: 0
    layout(width, (rows.size * (rowHeight + gap) - gap).coerceAtLeast(0)) {
        rows.forEachIndexed { index, row ->
            var x = 0
            for (item in row.map(items::get)) {
                item.placeRelative(x, index * (rowHeight + gap) + (rowHeight - item.height) / 2)
                x += item.width + gap
            }
        }
    }
}

/** Chips of a canvas bar that choose how the layers around the focused ones are shown. */
@Composable
internal fun GuideOtherLayersChips(mode: GuideOtherLayersMode, onSelect: (GuideOtherLayersMode) -> Unit) {
    GuideOtherLayersMode.entries.forEach { option ->
        BarChip(
            label = tr("psdGuide.mesh.others.${option.name.lowercase()}"),
            selected = mode == option,
            onClick = { onSelect(option) },
        )
    }
}

/** A layer's artwork cropped to its opaque pixels on a small checkerboard, or [fallbackBitmap] without a [raster]. */
@Composable
internal fun GuideLayerThumbnail(
    raster: LayerRaster?,
    selected: Boolean,
    modifier: Modifier = Modifier,
    fallbackBitmap: ImageBitmap? = null,
    hovered: Boolean = false,
    size: Dp = 24.dp,
) {
    val colors = LocalToolColors.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    val rendered by produceState(
        initialValue = raster?.let { MaterialThumbnails.cached(it, px) } ?: fallbackBitmap,
        raster,
        fallbackBitmap,
        px,
    ) {
        value = when {
            raster != null && raster.width > 0 && raster.height > 0 ->
                MaterialThumbnails.cached(raster, px) ?: withContext(Dispatchers.Default) {
                    MaterialThumbnails.make(raster, px)
                }
            else -> fallbackBitmap
        }
    }
    val shape = RoundedCornerShape(Corners.Control)
    val borderColor = when {
        selected -> colors.selectionText.copy(alpha = 0.78f)
        hovered -> colors.accent.copy(alpha = 0.90f)
        else -> colors.border.copy(alpha = 0.65f)
    }
    val borderWidth = if (selected || hovered) 1.dp else 0.5.dp
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .border(borderWidth, borderColor, shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawGuideChecker(
                light = colors.checkerLight,
                dark = colors.checkerDark,
                cell = 4.dp.toPx(),
            )
        }
        rendered?.let { bmp ->
            Image(
                bitmap = bmp,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(1.5.dp),
            )
        }
    }
}

/** Restrained DCC notice box with status indicator and optional compact action button. */
@Composable
internal fun GuideInfoBanner(
    text: String,
    tone: GuideBannerTone = GuideBannerTone.INFO,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val toneAccent = when (tone) {
        GuideBannerTone.INFO -> colors.accent
        GuideBannerTone.SUCCESS -> colors.highlight
        GuideBannerTone.WARNING -> colors.warning
        GuideBannerTone.ERROR -> colors.error
    }
    val shape = RoundedCornerShape(Corners.Control)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(toneAccent.copy(alpha = 0.08f), shape)
            .border(1.dp, toneAccent.copy(alpha = 0.30f), shape)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (tone == GuideBannerTone.SUCCESS) {
            IconCheck(modifier = Modifier.size(11.dp), tint = toneAccent)
        }
        Text(
            text = text,
            style = typography.caption.copy(lineHeight = 15.sp),
            color = colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            CompactButton(
                text = actionLabel,
                onClick = onAction,
                enabled = enabled,
                height = 22.dp,
            )
        }
    }
}

/** Draws a clipped transparency checkerboard across [area] starting at [origin]. */
internal fun DrawScope.drawGuideChecker(
    origin: Offset = Offset.Zero,
    area: Size = size,
    light: Color,
    dark: Color,
    cell: Float = 8.dp.toPx(),
) {
    if (area.width <= 0f || area.height <= 0f) return
    val step = cell.coerceAtLeast(1f)
    drawRect(light, origin, area)
    var y = 0f
    var row = 0
    while (y < area.height) {
        var x = if (row % 2 == 0) 0f else step
        while (x < area.width) {
            drawRect(
                color = dark,
                topLeft = Offset(origin.x + x, origin.y + y),
                size = Size(minOf(step, area.width - x), minOf(step, area.height - y)),
            )
            x += step * 2f
        }
        y += step
        row++
    }
}

/** Edge-to-edge canvas surface shared across PSD import previews. */
@Composable
internal fun GuideCanvasFrame(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = LocalToolColors.current
    Box(
        modifier = modifier.background(colors.inputBackground),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/** Compact elevated status pill layered over a preview canvas. */
@Composable
internal fun GuideStatusCapsule(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val shape = RoundedCornerShape(Corners.Control)
    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.panelElevated.copy(alpha = 0.92f), shape)
            .border(1.dp, colors.border, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = typography.captionSmall,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val guideSpinnerHoleSeq = AtomicLong(0L)

private class GuideSpinnerSkiaResources : AutoCloseable {
    val bgPaint = SkiaPaint().apply { isAntiAlias = false; mode = SkiaPaintMode.FILL }
    val trackPaint = SkiaPaint().apply { isAntiAlias = true; mode = SkiaPaintMode.STROKE }
    val arcPaint = SkiaPaint().apply {
        isAntiAlias = true
        mode = SkiaPaintMode.STROKE
        strokeCap = SkiaPaintStrokeCap.ROUND
    }

    override fun close() {
        bgPaint.close()
        trackPaint.close()
        arcPaint.close()
    }
}

/** Shared indeterminate progress arc using [Motion.Pulse], composited without Compose animation invalidation when GPU compositing is active. */
@Composable
internal fun GuideSpinner(
    modifier: Modifier = Modifier,
    color: Color = LocalToolColors.current.accent,
    trackColor: Color = LocalToolColors.current.border.copy(alpha = 0.45f),
    strokeWidth: Dp = 2.dp,
    backgroundColor: Color = LocalToolColors.current.panelElevated,
) {
    val windowGpu = rememberWindowGpu()
    val composited = windowGpu != null && windowGpu.composited.value
    if (composited) {
        val holeViewId = remember { "~guidespinner@${guideSpinnerHoleSeq.incrementAndGet()}" }
        val resources = remember { GuideSpinnerSkiaResources() }
        val periodNanos = Motion.Pulse.toLong().coerceAtLeast(1L) * 1_000_000L
        val bgArgb = backgroundColor.toSkiaArgb()
        val trackArgb = trackColor.toSkiaArgb()
        val arcArgb = color.toSkiaArgb()
        LaunchedEffect(windowGpu) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                while (true) {
                    windowGpu.awaitFrame()
                    windowGpu.requestRedraw()
                }
            }
        }
        LiveCompositedHole(
            modifier = modifier,
            gpu = windowGpu,
            viewId = holeViewId,
            enabled = true,
            closeables = resources,
            onFallbackDraw = {
                val angle = ((System.nanoTime() % periodNanos).toFloat() / periodNanos.toFloat()) * 360f
                val stroke = strokeWidth.toPx()
                val diameter = (minOf(size.width, size.height) - stroke).coerceAtLeast(1f)
                val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
                val arcSize = Size(diameter, diameter)
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = stroke),
                )
                drawArc(
                    color = color,
                    startAngle = angle - 90f,
                    sweepAngle = 240f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            },
            onSkiaDraw = { canvas, w, h, d, _ ->
                if (w <= 0f || h <= 0f) return@LiveCompositedHole
                resources.bgPaint.color = bgArgb
                canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
                val stroke = strokeWidth.value * d
                val diameter = (minOf(w, h) - stroke).coerceAtLeast(1f)
                val left = (w - diameter) * 0.5f
                val top = (h - diameter) * 0.5f
                val oval = SkiaRect.makeXYWH(left, top, diameter, diameter)
                resources.trackPaint.color = trackArgb
                resources.trackPaint.strokeWidth = stroke
                canvas.drawArc(oval.left, oval.top, oval.right, oval.bottom, 0f, 360f, false, resources.trackPaint)
                val angle = ((System.nanoTime() % periodNanos).toFloat() / periodNanos.toFloat()) * 360f
                resources.arcPaint.color = arcArgb
                resources.arcPaint.strokeWidth = stroke
                canvas.drawArc(oval.left, oval.top, oval.right, oval.bottom, angle - 90f, 240f, false, resources.arcPaint)
            },
        )
        return
    }
    val angle by rememberInfiniteTransition("guide-spinner").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(Motion.Pulse, easing = LinearEasing), RepeatMode.Restart),
        label = "guide-spinner-angle",
    )
    Canvas(modifier) {
        val stroke = strokeWidth.toPx()
        val diameter = (minOf(size.width, size.height) - stroke).coerceAtLeast(1f)
        val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
        val arcSize = Size(diameter, diameter)
        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = color,
            startAngle = angle - 90f,
            sweepAngle = 240f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}
