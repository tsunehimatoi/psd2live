/**
 * Interactive PSD layer preview canvas for the Binding step: camera pan/zoom, click-to-pick
 * hit testing, off-thread layer isolation bitmaps, and clamped name pill overlays.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.PsdGuideBindings
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.PreviewRenderer
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.Side
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.state.GuideOtherLayersMode
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.utils.toImageBitmapFast
import io.github.psd2live.ui.utils.toSkiaBitmap
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.FloatingBar
import io.github.psd2live.ui.views.texture.canvasChrome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import kotlin.math.roundToInt

private val BindingFraming = GuideFraming(inset = 0.dp, margin = 0.35f, maxZoom = CanvasNavigation.MAX_ZOOM.toFloat())

/** [layers] without the rest of the artwork; [bitmap]'s top-left pixel lies at [origin] on the PSD canvas. */
private class BindingLayerArt(val layers: List<ClassifiedLayer>, val origin: IntOffset, val bitmap: Bitmap) {
    val image: ImageBitmap = bitmap.asComposeImageBitmap()
}

/**
 * [layers] of [source] flattened off the UI thread into one image, however many they are; null until that is done and
 * when there is nothing to show. The garbage collector does not see how much native memory a bitmap holds, so each is
 * released as soon as it is replaced. Read the state while drawing: a value kept from an earlier read may be released.
 */
@Composable
private fun rememberLayerArt(source: SourceArt, layers: List<ClassifiedLayer>): State<BindingLayerArt?> =
    produceState<BindingLayerArt?>(null, source, layers) {
        if (layers.isEmpty()) return@produceState
        val art = withContext(Dispatchers.Default) {
            PreviewRenderer.flatten(source, layers.map { it.source }, ::ensureActive)?.let {
                BindingLayerArt(layers, IntOffset(it.left, it.top), it.image.toSkiaBitmap())
            }
        } ?: return@produceState
        value = art
        awaitDispose {
            if (value === art) value = null
            art.bitmap.close()
        }
    }

/**
 * Draws [image], whose top-left pixel lies at [origin] on the PSD canvas, where [viewport] shows those pixels: the
 * artwork and a layer of it drawn over it match exactly.
 */
private fun DrawScope.drawArtwork(image: ImageBitmap, origin: IntOffset, viewport: GuideViewport, alpha: Float = 1f) {
    withTransform({
        val corner = viewport.toCanvas(0f, 0f)
        translate(corner.x, corner.y)
        scale(viewport.scale, viewport.scale, pivot = Offset.Zero)
    }) {
        drawImage(image = image, dstOffset = origin, alpha = alpha, filterQuality = FilterQuality.High)
    }
}

private fun hitTestLayer(
    position: Offset,
    viewport: GuideViewport?,
    psd: Bounds,
    report: PsdGuideBindings.Result?,
): ClassifiedLayer? {
    val point = viewport?.toImage(position) ?: return null
    // A layer may hang over the edge of the PSD, where nothing of it shows.
    if (point.x !in psd.left..psd.right || point.y !in psd.top..psd.bottom) return null
    val layers = report?.layers ?: return null
    return layers
        .filter { layer ->
            point.x >= layer.bounds.left && point.x <= layer.bounds.right &&
                point.y >= layer.bounds.top && point.y <= layer.bounds.bottom
        }
        .minByOrNull { it.bounds.width.coerceAtLeast(0f) * it.bounds.height.coerceAtLeast(0f) }
}

/**
 * Interactive PSD layer preview for the Binding step: zooms and pans with the [GuideCamera] every
 * step shares, and supports direct click-to-pick on canvas bounds (a click beside every layer
 * clears the focus), focused layers drawn over their dimmed or hidden surroundings, focus bounding
 * boxes with clamped name pills, and status bar.
 */
@Composable
internal fun BindingGuidePreview(state: PsdGuideState, source: WorkspacePsdGuide.Candidate, keymap: Keymap) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val measurer = rememberTextMeasurer()
    val previewImage = source.model.analysis.preview
    val bitmap = remember(previewImage) { previewImage.toImageBitmapFast() }
    val baseModel = state.guide?.base?.model ?: source.model
    val report = state.bindings
    val layers = report?.layers.orEmpty()
    val focusedLayers = remember(layers, state.bindingFocus) {
        layers.filter { it.source.id.raw in state.bindingFocus }
    }
    val meshesByLayerId = remember(baseModel, layers) {
        layers.associate { it.source.id.raw to buildGuideLayerMesh(baseModel, it.source.id.raw) }
    }
    val palette = splitPartPalette(colors)
    val othersMode = if (focusedLayers.isEmpty()) GuideOtherLayersMode.SHOW else state.bindingOtherLayersMode
    val focusedArt by rememberLayerArt(
        source.model.analysis.source,
        if (othersMode == GuideOtherLayersMode.SHOW) emptyList() else focusedLayers,
    )
    val focusedBounds = focusedLayers.map { it.bounds }.reduceOrNull(Bounds::union)
    val psd = Bounds(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
    val camera = rememberGuideCamera(psd, BindingFraming)
    val canvasFocus = remember { FocusRequester() }
    var zoomToFocus by remember(source) { mutableStateOf(false) }
    var hoveredLayerId by remember { mutableStateOf<String?>(null) }

    /** Frames the focused layers, and the next ones as the focus moves on; without any, everything. */
    fun frameFocus() {
        zoomToFocus = focusedBounds != null
        camera.frame(focusedBounds)
    }

    fun showAll() {
        zoomToFocus = false
        camera.frame(null)
    }

    fun runNavCommand(action: ShortcutAction): Boolean = when (action) {
        ShortcutAction.CANCEL -> {
            if (state.bindingFocus.isNotEmpty()) {
                state.bindingFocus = emptyList()
                true
            } else false
        }
        ShortcutAction.FRAME_VIEW -> { frameFocus(); true }
        ShortcutAction.RESET_CAMERA -> { showAll(); true }
        else -> false
    }

    // Picking layers moves the camera only while it follows them; any other view stays as the user left it.
    LaunchedEffect(state.bindingFocus) { if (zoomToFocus) frameFocus() }

    val hoveredLayer = remember(hoveredLayerId, layers) {
        hoveredLayerId?.let { id -> layers.firstOrNull { it.source.id.raw == id } }
    }
    val hoveredArt by rememberLayerArt(
        source.model.analysis.source,
        if (othersMode == GuideOtherLayersMode.SHOW) emptyList() else listOfNotNull(hoveredLayer?.takeIf { it !in focusedLayers }),
    )
    val statusText = remember(hoveredLayer, focusedLayers, report) {
        fun describe(list: List<ClassifiedLayer>): String {
            val primary = list.first()
            val value = effectiveClassification(report!!, primary)
            val part = partLabel(value.tag)
            val summary = if (value.side != Side.NONE) "$part · ${sideLabel(value.side)}" else part
            val names = list.joinToString(" / ") { it.source.name }
            return "$names · $summary"
        }
        when {
            report == null -> tr("psdGuide.binding.canvasHint")
            hoveredLayer != null -> describe(listOf(hoveredLayer))
            focusedLayers.isNotEmpty() -> describe(focusedLayers)
            else -> tr("psdGuide.binding.canvasHint")
        }
    }

    GuideCanvasFrame(Modifier.fillMaxSize()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .guideCanvasInput(
                    camera = camera,
                    keymap = keymap,
                    overTarget = hoveredLayerId != null && !state.busy,
                    onHover = { at ->
                        hoveredLayerId = at?.takeUnless { state.busy }
                            ?.let { hitTestLayer(it, camera.viewport, psd, report) }?.source?.id?.raw
                    },
                    onClick = { at ->
                        if (!state.busy) {
                            state.bindingFocus = listOfNotNull(hitTestLayer(at, camera.viewport, psd, report)?.source?.id?.raw)
                        }
                    },
                    onCommand = { runNavCommand(it) },
                    focus = canvasFocus,
                ),
        ) {
            drawGuideChecker(light = colors.checkerLight, dark = colors.checkerDark)
            val vp = camera.viewport ?: return@Canvas

            clipRect {
                if (othersMode != GuideOtherLayersMode.HIDE) {
                    drawArtwork(bitmap, IntOffset.Zero, vp, if (othersMode == GuideOtherLayersMode.DIM) GUIDE_DIMMED_ALPHA else 1f)
                }
                focusedArt?.takeIf { it.layers == focusedLayers }?.let { drawArtwork(it.image, it.origin, vp) }

                val hovered = if (state.busy) null else hoveredLayerId
                    ?.takeIf { id -> focusedLayers.none { it.source.id.raw == id } }
                    ?.let { id -> layers.firstOrNull { it.source.id.raw == id } }
                if (hovered != null) {
                    hoveredArt?.takeIf { it.layers == listOf(hovered) }?.let { drawArtwork(it.image, it.origin, vp, GUIDE_HOVERED_ALPHA) }
                    drawGuideMeshHighlight(
                        mesh = meshesByLayerId[hovered.source.id.raw],
                        fallbackRect = vp.toCanvasRect(hovered.bounds),
                        viewport = vp,
                        fillColor = if (othersMode == GuideOtherLayersMode.SHOW) colors.accent.copy(alpha = 0.14f) else Color.Transparent,
                        contourColor = colors.accent.copy(alpha = 0.78f),
                        contourWidth = 1.25.dp.toPx(),
                    )
                }

                val padH = 6.dp.toPx()
                val padV = 3.dp.toPx()
                val gap = 6.dp.toPx()
                val edgeMargin = 6.dp.toPx()
                val corner = CornerRadius(Corners.Control.toPx())
                val maxLabelWidth = (size.width * 0.50f).roundToInt().coerceAtLeast(1)
                val allFocusRects = focusedLayers.map { vp.toCanvasRect(it.bounds) }
                val placedPills = mutableListOf<Rect>()

                focusedLayers.forEachIndexed { idx, layer ->
                    val regionRect = allFocusRects[idx]
                    val highlightColor = if (focusedLayers.size > 1) palette[idx % palette.size] else colors.accent
                    // Trace the real mesh silhouette (with translucent mesh tint only when surrounding layers stay full-alpha).
                    drawGuideMeshHighlight(
                        mesh = meshesByLayerId[layer.source.id.raw],
                        fallbackRect = regionRect,
                        viewport = vp,
                        fillColor = if (othersMode == GuideOtherLayersMode.SHOW) highlightColor.copy(alpha = 0.24f) else Color.Transparent,
                        contourColor = highlightColor,
                        contourWidth = 1.5.dp.toPx(),
                    )
                    // Clamped to the edge, the name of a layer out of view would point at something else.
                    if (!regionRect.overlaps(Rect(Offset.Zero, size))) return@forEachIndexed

                    val measured = measurer.measure(
                        text = layer.source.name,
                        style = typography.captionSmall.copy(color = colors.textPrimary, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        constraints = Constraints(maxWidth = maxLabelWidth),
                    )
                    val pillSize = Size(measured.size.width + 2f * padH, measured.size.height + 2f * padV)
                    val pillRect = placeGuideLabel(regionRect, allFocusRects, placedPills, pillSize, size, edgeMargin, gap)
                    placedPills += pillRect

                    val anchor = closestPointOnRect(pillRect, regionRect.center)
                    val targetEdge = closestPointOnRect(regionRect, anchor)
                    if ((anchor - targetEdge).getDistance() > 2.dp.toPx()) {
                        drawLine(
                            color = highlightColor.copy(alpha = 0.72f),
                            start = anchor,
                            end = targetEdge,
                            strokeWidth = 1.dp.toPx(),
                        )
                    }

                    val pillOrigin = pillRect.topLeft
                    drawRoundRect(
                        color = colors.panelElevated.copy(alpha = 0.94f),
                        topLeft = pillOrigin,
                        size = pillSize,
                        cornerRadius = corner,
                    )
                    drawRoundRect(
                        color = highlightColor.copy(alpha = 0.65f),
                        topLeft = pillOrigin,
                        size = pillSize,
                        cornerRadius = corner,
                        style = Stroke(0.75.dp.toPx()),
                    )
                    drawText(measured, topLeft = pillOrigin + Offset(padH, padV))
                }
            }
        }

        FloatingBar(Modifier.align(Alignment.TopStart).padding(Spacing.Margin).returnsFocusTo(canvasFocus)) {
            GuideBarChips {
                // Always there and always first: no chip moves under the pointer while the view changes.
                BarChip(label = tr("psdGuide.binding.zoomAll"), selected = false, onClick = { showAll() })
                if (focusedLayers.isNotEmpty()) {
                    BarChip(
                        label = tr("psdGuide.binding.zoomFocus"),
                        selected = zoomToFocus,
                        onClick = { frameFocus() },
                        icon = { tint -> IconSearch(Modifier.size(12.dp), tint = tint) },
                    )
                    GuideBarDivider()
                    GuideOtherLayersChips(state.bindingOtherLayersMode) { state.bindingOtherLayersMode = it }
                }
            }
        }

        GuideStatusCapsule(
            text = statusText,
            modifier = Modifier.align(Alignment.BottomStart).padding(Spacing.Margin).canvasChrome(),
        )
    }
}
