package io.github.psd2live.ui.views

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.PsdGuideBindings
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.document.Bounds
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.core.LayerTags
import io.github.psd2live.core.PreviewRenderer
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactCategorizedSelect
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.components.IconUndo
import io.github.psd2live.ui.state.GuideOtherLayersMode
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.toImageBitmapFast
import io.github.psd2live.ui.utils.toSkiaBitmap
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarDivider
import io.github.psd2live.ui.views.texture.FloatingBar
import io.github.psd2live.ui.views.texture.GlidingSegments
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.canvasChrome
import io.github.psd2live.ui.views.texture.glideItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import java.awt.Cursor
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class BindingFilterTab { TODO, AUTO, ALL }

/** Panel width below which a finding shows one thumbnail, so that its title stays readable. */
private val CompactFindingWidth = 360.dp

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

/** Draws [art] at its exact canvas coordinates inside the full-image camera [viewport]. */
private fun DrawScope.drawLayerArt(art: BindingLayerArt, viewport: GuideCameraViewport, alpha: Float = 1f) {
    withTransform({
        val origin = viewport.toCanvas(0f, 0f)
        translate(origin.x, origin.y)
        scale(viewport.scale, viewport.scale, pivot = Offset.Zero)
    }) {
        drawImage(image = art.image, dstOffset = art.origin, alpha = alpha, filterQuality = FilterQuality.High)
    }
}

private fun hitTestBindingLayer(
    position: Offset,
    viewport: GuideCameraViewport?,
    report: PsdGuideBindings.Result?,
): ClassifiedLayer? {
    val vp = viewport ?: return null
    val layers = report?.layers ?: return null
    val point = vp.toImage(position)
    return layers
        .filter { layer ->
            point.x >= layer.bounds.left && point.x <= layer.bounds.right &&
                point.y >= layer.bounds.top && point.y <= layer.bounds.bottom
        }
        .minByOrNull { it.bounds.width.coerceAtLeast(0f) * it.bounds.height.coerceAtLeast(0f) }
}

private fun partLabel(tag: SemanticTag): String =
    LayerTags.parts[tag]?.joinToString(" · ") { tagLabel(it) } ?: tr("psdGuide.binding.unclassified")

private fun sideLabel(side: Side): String = when (side) {
    Side.LEFT -> tagLabel(LayerTags.LEFT)
    Side.RIGHT -> tagLabel(LayerTags.RIGHT)
    Side.NONE -> tr("psdGuide.binding.noSide")
}

private fun effectiveClassification(
    report: PsdGuideBindings.Result,
    layer: ClassifiedLayer,
): LayerClassificationOverride = report.overrides[layer.source.id.raw] ?: PsdGuideBindings.classification(layer)

/**
 * Interactive PSD layer preview for the Binding step:
 * - Reuses the Split step's full-image smooth animated camera, pan/zoom gestures, and real mesh-contour highlighting.
 * - Keeps surrounding artwork visible while smoothly framing focused layers (auto-deselecting when panned/zoomed away).
 * - Preserves Dim Others / Isolate / Show All artwork rendering and direct click-to-pick / click-empty-to-clear.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun BindingGuidePreview(
    state: PsdGuideState,
    source: WorkspacePsdGuide.Candidate,
    keymap: Keymap = Keymap.DEFAULT,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val measurer = rememberTextMeasurer()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val focusInsetPx = with(LocalDensity.current) { 14.dp.toPx() }
    val focusRequester = remember { FocusRequester() }

    val baseModel = state.guide?.base?.model ?: source.model
    val previewImage = source.model.analysis.preview
    val bitmap = remember(previewImage) { previewImage.toImageBitmapFast() }
    val report = state.bindings
    val layers = report?.layers.orEmpty()
    val focusedLayers = remember(layers, state.bindingFocus) {
        layers.filter { it.source.id.raw in state.bindingFocus }
    }
    val meshesByLayerId = remember(baseModel, layers) {
        layers.associate { it.source.id.raw to buildGuideLayerMesh(baseModel, it.source.id.raw) }
    }
    val othersMode = if (focusedLayers.isEmpty()) GuideOtherLayersMode.SHOW else state.bindingOtherLayersMode
    val focusedArt by rememberLayerArt(
        source.model.analysis.source,
        if (othersMode == GuideOtherLayersMode.SHOW) emptyList() else focusedLayers,
    )

    val imageBounds = remember(bitmap.width, bitmap.height) {
        Bounds(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
    }
    val defaultCenterX = bitmap.width * 0.5f
    val defaultCenterY = bitmap.height * 0.5f

    var autoFocus by remember(source) { mutableStateOf(true) }
    val effectiveZoom = autoFocus && focusedLayers.isNotEmpty()

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var hoveredLayerId by remember { mutableStateOf<String?>(null) }

    val camCenterX = remember(source) { Animatable(defaultCenterX) }
    val camCenterY = remember(source) { Animatable(defaultCenterY) }
    val camZoom = remember(source) { Animatable(1f) }
    var cameraAnimJob by remember { mutableStateOf<Job?>(null) }
    var skipNextResetAnimation by remember { mutableStateOf(false) }
    var focusedTarget by remember { mutableStateOf<GuideCameraTarget?>(null) }
    var initializedSize by remember(source) { mutableStateOf(false) }

    var spaceHeld by remember { mutableStateOf(false) }
    var isPanning by remember { mutableStateOf(false) }
    val pointerNav = remember {
        object {
            var panFrom: Offset? = null
            var panButton: PointerButton? = null
            var zoomDragAnchor: Offset? = null
            var zoomDragLastY: Float = 0f
            var primaryDownAt: Offset? = null
            var primaryDragged: Boolean = false
        }
    }

    val baseScale = remember(canvasSize, imageBounds, bitmap.width, bitmap.height) {
        computeGuideBaseScale(canvasSize, imageBounds, bitmap.width, bitmap.height, insetPx = 0f)
    }

    fun currentViewport(): GuideCameraViewport? {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return null
        return GuideCameraViewport(
            canvasSize = canvasSize,
            centerX = camCenterX.value,
            centerY = camCenterY.value,
            scale = (baseScale * camZoom.value).coerceAtLeast(1e-4f),
        )
    }

    fun cancelCameraAnimation() {
        cameraAnimJob?.cancel()
        cameraAnimJob = null
    }

    fun animateCameraTo(target: GuideCameraTarget, snap: Boolean = false) {
        cancelCameraAnimation()
        cameraAnimJob = scope.launch {
            if (snap) {
                camCenterX.snapTo(target.centerX)
                camCenterY.snapTo(target.centerY)
                camZoom.snapTo(target.zoom)
            } else {
                val spec = tween<Float>(Motion.Fold, easing = FastOutSlowInEasing)
                coroutineScope {
                    launch { camCenterX.animateTo(target.centerX, spec) }
                    launch { camCenterY.animateTo(target.centerY, spec) }
                    launch { camZoom.animateTo(target.zoom, spec) }
                }
            }
        }
    }

    fun checkAutoDeselect() {
        if (!autoFocus || focusedLayers.isEmpty()) return
        val target = focusedTarget ?: return
        val vp = currentViewport() ?: return
        val union = focusedLayers.map { it.bounds }.reduce(Bounds::union)
        val unionRect = vp.toCanvasRect(union)
        val viewCenter = Offset(canvasSize.width * 0.5f, canvasSize.height * 0.5f)
        val dx = abs(unionRect.center.x - viewCenter.x)
        val dy = abs(unionRect.center.y - viewCenter.y)
        val maxDx = maxOf(canvasSize.width * 0.44f, unionRect.width * 0.70f)
        val maxDy = maxOf(canvasSize.height * 0.44f, unionRect.height * 0.70f)
        val zoomOutTooFar = camZoom.value < target.zoom * 0.55f
        val zoomInTooFar = camZoom.value > target.zoom * 2.6f
        val pannedAway = dx > maxDx || dy > maxDy
        if (zoomOutTooFar || zoomInTooFar || pannedAway) {
            skipNextResetAnimation = true
            state.bindingFocus = emptyList()
        }
    }

    fun zoomAbout(anchorScreen: Offset, wheelDelta: Float) {
        val vp = currentViewport() ?: return
        cancelCameraAnimation()
        val oldZoom = camZoom.value.toDouble()
        val nextZoom = CanvasNavigation.wheelZoom(oldZoom, wheelDelta).toFloat()
        if (nextZoom == camZoom.value) return
        val anchorImage = vp.toImage(anchorScreen)
        val nextScale = (baseScale * nextZoom).coerceAtLeast(1e-4f)
        val nextCenterX = anchorImage.x - (anchorScreen.x - canvasSize.width * 0.5f) / nextScale
        val nextCenterY = anchorImage.y - (anchorScreen.y - canvasSize.height * 0.5f) / nextScale
        scope.launch {
            camZoom.snapTo(nextZoom)
            camCenterX.snapTo(nextCenterX)
            camCenterY.snapTo(nextCenterY)
            checkAutoDeselect()
        }
    }

    fun panBy(deltaScreen: Offset) {
        val vp = currentViewport() ?: return
        cancelCameraAnimation()
        val nextCenterX = camCenterX.value - deltaScreen.x / vp.scale
        val nextCenterY = camCenterY.value - deltaScreen.y / vp.scale
        scope.launch {
            camCenterX.snapTo(nextCenterX)
            camCenterY.snapTo(nextCenterY)
            checkAutoDeselect()
        }
    }

    fun runBindingNavCommand(action: ShortcutAction?): Boolean {
        val center = Offset(canvasSize.width * 0.5f, canvasSize.height * 0.5f)
        return when (action) {
            ShortcutAction.ZOOM_IN -> { zoomAbout(center, -1f); true }
            ShortcutAction.ZOOM_OUT -> { zoomAbout(center, 1f); true }
            ShortcutAction.CANCEL -> {
                if (state.bindingFocus.isNotEmpty()) {
                    state.bindingFocus = emptyList()
                    true
                } else false
            }
            ShortcutAction.FRAME_VIEW -> {
                if (focusedLayers.isNotEmpty()) {
                    autoFocus = true
                    val union = focusedLayers.map { it.bounds }.reduce(Bounds::union)
                    animateCameraTo(computeGuideFocusTarget(canvasSize, baseScale, union, focusInsetPx))
                } else {
                    animateCameraTo(GuideCameraTarget(defaultCenterX, defaultCenterY, 1f))
                }
                true
            }
            ShortcutAction.RESET_CAMERA, ShortcutAction.ZOOM_RESET -> {
                if (state.bindingFocus.isNotEmpty()) {
                    state.bindingFocus = emptyList()
                } else {
                    animateCameraTo(GuideCameraTarget(defaultCenterX, defaultCenterY, 1f))
                }
                true
            }
            else -> false
        }
    }

    LaunchedEffect(state.bindingFocus, effectiveZoom, canvasSize, baseScale) {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val firstLayout = !initializedSize
        initializedSize = true
        if (effectiveZoom && focusedLayers.isNotEmpty()) {
            skipNextResetAnimation = false
            val union = focusedLayers.map { it.bounds }.reduce(Bounds::union)
            val target = computeGuideFocusTarget(canvasSize, baseScale, union, focusInsetPx)
            focusedTarget = target
            animateCameraTo(target, snap = firstLayout)
        } else {
            focusedTarget = null
            if (skipNextResetAnimation) {
                skipNextResetAnimation = false
            } else {
                animateCameraTo(GuideCameraTarget(defaultCenterX, defaultCenterY, 1f), snap = firstLayout)
            }
        }
    }

    val currentReport by rememberUpdatedState(report)
    val currentBusy by rememberUpdatedState(state.busy)
    val currentKeymap by rememberUpdatedState(keymap)
    val currentSpace by rememberUpdatedState(spaceHeld)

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

    val palette = splitPartPalette(colors)
    val grabbingCursor = remember { PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)) }

    GuideCanvasFrame(Modifier.fillMaxSize()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .onKeyEvent { event ->
                    if (event.key == Key.Spacebar) {
                        spaceHeld = event.type == KeyEventType.KeyDown
                        return@onKeyEvent true
                    }
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    runBindingNavCommand(currentKeymap.match(event, ShortcutScope.CANVAS))
                }
                .focusable()
                .onSizeChanged { canvasSize = it }
                .then(
                    if (isPanning || spaceHeld) Modifier.pointerHoverIcon(grabbingCursor)
                    else Modifier.handCursor(hoveredLayerId != null && !state.busy),
                )
                .onPointerEvent(PointerEventType.Scroll) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    val notch = wheelBindingOf(change.scrollDelta, event.keyboardModifiers)
                    if (runBindingNavCommand(currentKeymap.mouseCommand(notch, ShortcutScope.CANVAS))) {
                        change.consume()
                        return@onPointerEvent
                    }
                    val delta = if (change.scrollDelta.y != 0f) change.scrollDelta.y else change.scrollDelta.x
                    if (delta == 0f) return@onPointerEvent
                    zoomAbout(change.position, delta)
                    change.consume()
                }
                .onPointerEvent(PointerEventType.Press) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    focusRequester.requestFocus()
                    val pressed = buttonBindingOf(event.button, event.keyboardModifiers)
                    val gesture = currentKeymap.gesture(pressed)
                    if (CanvasNavigation.pans(gesture, event.button, currentSpace)) {
                        pointerNav.panFrom = change.position
                        pointerNav.panButton = event.button
                        isPanning = true
                        if (hoveredLayerId != null) hoveredLayerId = null
                        change.consume()
                    } else if (gesture == ShortcutAction.ZOOM_DRAG) {
                        pointerNav.zoomDragAnchor = change.position
                        pointerNav.zoomDragLastY = change.position.y
                        pointerNav.panButton = event.button
                        if (hoveredLayerId != null) hoveredLayerId = null
                        change.consume()
                    } else if (runBindingNavCommand(currentKeymap.mouseCommand(pressed, ShortcutScope.CANVAS))) {
                        change.consume()
                    } else if (event.button == PointerButton.Primary && !currentBusy) {
                        pointerNav.primaryDownAt = change.position
                        pointerNav.primaryDragged = false
                        change.consume()
                    }
                }
                .onPointerEvent(PointerEventType.Move) { event ->
                    val change = event.changes.firstOrNull() ?: return@onPointerEvent
                    val zoomAnchor = pointerNav.zoomDragAnchor
                    if (zoomAnchor != null) {
                        zoomAbout(zoomAnchor, (change.position.y - pointerNav.zoomDragLastY) / (24f * density))
                        pointerNav.zoomDragLastY = change.position.y
                        change.consume()
                        return@onPointerEvent
                    }
                    val from = pointerNav.panFrom
                    if (from != null) {
                        panBy(change.position - from)
                        pointerNav.panFrom = change.position
                        change.consume()
                        return@onPointerEvent
                    }
                    val down = pointerNav.primaryDownAt
                    if (down != null && (change.position - down).getDistance() > 4f * density) {
                        pointerNav.primaryDragged = true
                    }
                    if (change.pressed) {
                        if (hoveredLayerId != null) hoveredLayerId = null
                        return@onPointerEvent
                    }
                    val nextHover = if (!currentBusy) {
                        hitTestBindingLayer(change.position, currentViewport(), currentReport)?.source?.id?.raw
                    } else null
                    if (nextHover != hoveredLayerId) hoveredLayerId = nextHover
                }
                .onPointerEvent(PointerEventType.Release) { event ->
                    val change = event.changes.firstOrNull()
                    if (pointerNav.panButton != null && (event.button == null || event.button == pointerNav.panButton)) {
                        pointerNav.panFrom = null
                        pointerNav.zoomDragAnchor = null
                        pointerNav.panButton = null
                        if (isPanning) isPanning = false
                        change?.consume()
                        return@onPointerEvent
                    }
                    val down = pointerNav.primaryDownAt
                    if (down != null && event.button == PointerButton.Primary) {
                        val dragged = pointerNav.primaryDragged
                        pointerNav.primaryDownAt = null
                        pointerNav.primaryDragged = false
                        if (!dragged && !currentBusy && change != null) {
                            val hit = hitTestBindingLayer(change.position, currentViewport(), currentReport)
                            state.bindingFocus = listOfNotNull(hit?.source?.id?.raw)
                        }
                        change?.consume()
                    }
                }
                .onPointerEvent(PointerEventType.Exit) {
                    if (hoveredLayerId != null) hoveredLayerId = null
                    if (pointerNav.panFrom == null && pointerNav.zoomDragAnchor == null) {
                        pointerNav.primaryDownAt = null
                        pointerNav.primaryDragged = false
                    }
                },
        ) {
            if (size.width <= 0f || size.height <= 0f) return@Canvas

            drawGuideChecker(light = colors.checkerLight, dark = colors.checkerDark)
            val vp = GuideCameraViewport(
                canvasSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                centerX = camCenterX.value,
                centerY = camCenterY.value,
                scale = (baseScale * camZoom.value).coerceAtLeast(1e-4f),
            )
            val imgTopLeft = vp.toCanvas(0f, 0f)
            val imgDstSize = IntSize(
                (bitmap.width * vp.scale).roundToInt().coerceAtLeast(1),
                (bitmap.height * vp.scale).roundToInt().coerceAtLeast(1),
            )

            clipRect {
                if (othersMode != GuideOtherLayersMode.HIDE) {
                    drawImage(
                        image = bitmap,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(bitmap.width, bitmap.height),
                        dstOffset = IntOffset(imgTopLeft.x.roundToInt(), imgTopLeft.y.roundToInt()),
                        dstSize = imgDstSize,
                        alpha = if (othersMode == GuideOtherLayersMode.DIM) GUIDE_DIMMED_ALPHA else 1f,
                        filterQuality = FilterQuality.High,
                    )
                }
                focusedArt?.takeIf { it.layers == focusedLayers }?.let { drawLayerArt(it, vp) }

                val hovered = if (state.busy) null else hoveredLayerId
                    ?.takeIf { id -> focusedLayers.none { it.source.id.raw == id } }
                    ?.let { id -> layers.firstOrNull { it.source.id.raw == id } }
                if (hovered != null) {
                    hoveredArt?.takeIf { it.layers == listOf(hovered) }?.let { drawLayerArt(it, vp, GUIDE_HOVERED_ALPHA) }
                    val hoverRect = vp.toCanvasRect(hovered.bounds)
                    drawGuideMeshHighlight(
                        mesh = meshesByLayerId[hovered.source.id.raw],
                        fallbackRect = hoverRect,
                        viewport = vp,
                        fillColor = if (othersMode == GuideOtherLayersMode.SHOW) colors.accent.copy(alpha = 0.14f) else Color.Transparent,
                        contourColor = colors.accent.copy(alpha = 0.78f),
                        contourWidth = 1.25.dp.toPx(),
                    )
                }

                val padH = 6.dp.toPx()
                val padV = 3.dp.toPx()
                val gap = 6.dp.toPx()
                val edge = 6.dp.toPx()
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

                    val measured = measurer.measure(
                        text = layer.source.name,
                        style = typography.captionSmall.copy(color = colors.textPrimary, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        constraints = Constraints(maxWidth = maxLabelWidth),
                    )
                    val pillSize = Size(measured.size.width + 2f * padH, measured.size.height + 2f * padV)
                    val pillRect = placeGuideLabel(regionRect, allFocusRects, placedPills, pillSize, size, edge, gap)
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

        AnimatedVisibility(
            visible = focusedLayers.isNotEmpty(),
            modifier = Modifier.align(Alignment.TopStart).padding(Spacing.Margin),
            enter = fadeIn(tween(Motion.Fade, easing = LinearOutSlowInEasing)),
            exit = fadeOut(tween(Motion.Instant, easing = FastOutLinearInEasing)),
        ) {
            FloatingBar(Modifier.canvasChrome()) {
                BarChip(
                    label = tr(if (effectiveZoom) "psdGuide.binding.zoomAll" else "psdGuide.binding.zoomFocus"),
                    selected = effectiveZoom,
                    onClick = { autoFocus = !autoFocus },
                    enabled = focusedLayers.isNotEmpty(),
                    icon = { tint -> IconSearch(Modifier.size(12.dp), tint = tint) },
                )
                BarDivider()
                GuideOtherLayersChips(state.bindingOtherLayersMode) { state.bindingOtherLayersMode = it }
            }
        }

        GuideStatusCapsule(
            text = statusText,
            modifier = Modifier.align(Alignment.BottomStart).padding(Spacing.Margin).canvasChrome(),
        )
    }
}

/**
 * Right-hand inspector sidebar for the Binding step: segmented filter tabs (Review / Auto-fixed /
 * All Layers), search box, scrollable DCC layer list, and pinned classification editor.
 */
@Composable
internal fun BindingGuideControls(state: PsdGuideState) {
    val report = state.bindings ?: return
    val colors = LocalToolColors.current
    val layersById = remember(report) { report.layers.associateBy { it.source.id.raw } }

    val availableTabs = remember(report.automatic.isNotEmpty()) {
        buildList {
            add(BindingFilterTab.TODO)
            if (report.automatic.isNotEmpty()) add(BindingFilterTab.AUTO)
            add(BindingFilterTab.ALL)
        }
    }
    var selectedTab by remember(state.source) {
        mutableStateOf(
            when {
                report.findings.isNotEmpty() -> BindingFilterTab.TODO
                report.automatic.isNotEmpty() -> BindingFilterTab.AUTO
                else -> BindingFilterTab.ALL
            },
        )
    }
    val effectiveTab = if (selectedTab in availableTabs) selectedTab else availableTabs.first()
    LaunchedEffect(availableTabs, selectedTab) {
        if (selectedTab !in availableTabs) selectedTab = availableTabs.first()
    }

    var query by remember(state.source) { mutableStateOf("") }
    var missingPromptTag by remember(state.source) { mutableStateOf<SemanticTag?>(null) }

    val activeMissingPrompt = missingPromptTag?.takeIf { tag ->
        effectiveTab == BindingFilterTab.ALL &&
            report.findings.any { it.kind == PsdGuideBindings.Kind.MISSING && it.tag == tag }
    }
    LaunchedEffect(report, effectiveTab) {
        if (missingPromptTag != null && (effectiveTab != BindingFilterTab.ALL ||
                report.findings.none { it.kind == PsdGuideBindings.Kind.MISSING && it.tag == missingPromptTag })
        ) {
            missingPromptTag = null
        }
    }

    val activeCount = when (effectiveTab) {
        BindingFilterTab.TODO -> report.findings.size
        BindingFilterTab.AUTO -> report.automatic.size
        BindingFilterTab.ALL -> report.layers.size
    }
    val showSearch = effectiveTab == BindingFilterTab.ALL || activeCount > 8 || query.isNotBlank()
    val trimmedQuery = query.trim()

    val filteredFindings = remember(report.findings, layersById, trimmedQuery) {
        if (trimmedQuery.isEmpty()) report.findings
        else report.findings.filter { finding ->
            val kindLabel = tr("psdGuide.binding.kind.${finding.kind.name.lowercase()}")
            val tagText = partLabel(finding.tag)
            kindLabel.contains(trimmedQuery, ignoreCase = true) ||
                tagText.contains(trimmedQuery, ignoreCase = true) ||
                finding.layers.any { id ->
                    val layer = layersById[id] ?: return@any false
                    layer.source.name.contains(trimmedQuery, ignoreCase = true) ||
                        layer.source.groupPath.contains(trimmedQuery, ignoreCase = true)
                }
        }
    }
    val autoEntries = remember(report.automatic, layersById, trimmedQuery) {
        val entries = report.automatic.entries.mapNotNull { (id, value) ->
            val layer = layersById[id] ?: return@mapNotNull null
            Triple(id, value, layer)
        }
        if (trimmedQuery.isEmpty()) entries
        else entries.filter { (_, value, layer) ->
            layer.source.name.contains(trimmedQuery, ignoreCase = true) ||
                layer.source.groupPath.contains(trimmedQuery, ignoreCase = true) ||
                partLabel(value.tag).contains(trimmedQuery, ignoreCase = true) ||
                sideLabel(value.side).contains(trimmedQuery, ignoreCase = true)
        }
    }
    val filteredLayers = remember(report, trimmedQuery) {
        if (trimmedQuery.isEmpty()) report.layers
        else report.layers.filter { layer ->
            val value = effectiveClassification(report, layer)
            layer.source.name.contains(trimmedQuery, ignoreCase = true) ||
                layer.source.groupPath.contains(trimmedQuery, ignoreCase = true) ||
                partLabel(value.tag).contains(trimmedQuery, ignoreCase = true) ||
                sideLabel(value.side).contains(trimmedQuery, ignoreCase = true)
        }
    }

    val navigableFocuses = remember(effectiveTab, filteredFindings, autoEntries, filteredLayers) {
        when (effectiveTab) {
            BindingFilterTab.TODO -> filteredFindings.mapNotNull { it.layers.takeIf { ids -> ids.isNotEmpty() } }
            BindingFilterTab.AUTO -> autoEntries.map { listOf(it.first) }
            BindingFilterTab.ALL -> filteredLayers.map { listOf(it.source.id.raw) }
        }
    }
    val currentNavIndex = navigableFocuses.indexOfFirst { it == state.bindingFocus }

    val focusedLayers = remember(state.bindingFocus, layersById) {
        state.bindingFocus.mapNotNull(layersById::get).distinctBy { it.source.id.raw }
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val boundedHeight = constraints.hasBoundedHeight
        val rootModifier = if (boundedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth()
        val findingThumbnails = if (maxWidth < CompactFindingWidth) 1 else 3
        val inspectorMaxHeight = if (boundedHeight) maxOf(128.dp, maxHeight * 0.44f) else Dp.Unspecified

        Column(
            modifier = rootModifier,
            verticalArrangement = Arrangement.spacedBy(Spacing.Gap),
        ) {
            val listModifier = if (boundedHeight) {
                Modifier.weight(1f).fillMaxWidth()
            } else {
                Modifier.fillMaxWidth().heightIn(max = 220.dp)
            }
            GuideNote(tr("psdGuide.step.binding.desc"))

            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    GlidingSegments(
                        choices = availableTabs,
                        selected = effectiveTab,
                        onSelect = { tab ->
                            selectedTab = tab
                            if (tab != BindingFilterTab.ALL) missingPromptTag = null
                        },
                        label = { tab ->
                            when (tab) {
                                BindingFilterTab.TODO -> tr("psdGuide.binding.tab.todo", report.findings.size)
                                BindingFilterTab.AUTO -> tr("psdGuide.binding.tab.auto", report.automatic.size)
                                BindingFilterTab.ALL -> tr("psdGuide.binding.tab.all", report.layers.size)
                            }
                        },
                        enabled = !state.busy,
                        modifier = Modifier.handCursor(!state.busy),
                    )
                }
                Divider(color = colors.divider, thickness = 0.5.dp)
            }

            if (showSearch) {
                CompactTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = tr("psdGuide.binding.search"),
                    enabled = !state.busy,
                    leadingIcon = { IconSearch(Modifier.size(12.dp), tint = colors.textMuted) },
                    trailingIcon = if (query.isEmpty()) null else {
                        {
                            CompactIconButton(
                                onClick = { query = "" },
                                enabled = !state.busy,
                                tooltip = tr("parameters.clearSearch"),
                                size = 16.dp,
                            ) {
                                IconClose(Modifier.size(8.dp), tint = colors.textMuted)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    height = 24.dp,
                )
            }

            var lastMissingPrompt by remember { mutableStateOf<SemanticTag?>(null) }
            if (activeMissingPrompt != null) lastMissingPrompt = activeMissingPrompt
            AnimatedVisibility(
                visible = activeMissingPrompt != null,
                enter = expandVertically(tween(Motion.Fold, easing = FastOutSlowInEasing)) +
                    fadeIn(tween(Motion.Fade, easing = LinearOutSlowInEasing)),
                exit = shrinkVertically(tween(Motion.Instant, easing = FastOutLinearInEasing)) +
                    fadeOut(tween(Motion.Instant, easing = FastOutLinearInEasing)),
            ) {
                lastMissingPrompt?.let { tag ->
                    GuideInfoBanner(
                        text = tr("psdGuide.binding.missingHint", partLabel(tag)),
                        tone = GuideBannerTone.WARNING,
                    )
                }
            }

            if (effectiveTab == BindingFilterTab.TODO && report.findings.isEmpty()) {
                GuideInfoBanner(tr("psdGuide.binding.clean"), GuideBannerTone.SUCCESS)
                if (boundedHeight) Spacer(Modifier.weight(1f))
            } else {
                BindingListRegion(
                    modifier = listModifier,
                    tab = effectiveTab,
                    state = state,
                    report = report,
                    layersById = layersById,
                    filteredFindings = filteredFindings,
                    autoEntries = autoEntries,
                    filteredLayers = filteredLayers,
                    findingThumbnails = findingThumbnails,
                    onSelectMissing = { tag ->
                        missingPromptTag = tag
                        query = ""
                        selectedTab = BindingFilterTab.ALL
                    },
                    onFocusLayers = { ids ->
                        missingPromptTag = null
                        state.toggleBindingFocus(ids)
                    },
                )
            }

            Divider(color = colors.divider, thickness = 0.5.dp)

            BindingSelectionInspector(
                focusedLayers = focusedLayers,
                report = report,
                state = state,
                maxHeight = inspectorMaxHeight,
                canStepPrev = currentNavIndex > 0,
                canStepNext = currentNavIndex in 0 until navigableFocuses.lastIndex,
                onStepPrev = {
                    if (currentNavIndex > 0) state.bindingFocus = navigableFocuses[currentNavIndex - 1]
                },
                onStepNext = {
                    if (currentNavIndex in 0 until navigableFocuses.lastIndex) {
                        state.bindingFocus = navigableFocuses[currentNavIndex + 1]
                    }
                },
            )
        }
    }
}

@Composable
private fun BindingListRegion(
    modifier: Modifier,
    tab: BindingFilterTab,
    state: PsdGuideState,
    report: PsdGuideBindings.Result,
    layersById: Map<String, ClassifiedLayer>,
    filteredFindings: List<PsdGuideBindings.Finding>,
    autoEntries: List<Triple<String, LayerClassificationOverride, ClassifiedLayer>>,
    filteredLayers: List<ClassifiedLayer>,
    findingThumbnails: Int,
    onSelectMissing: (SemanticTag) -> Unit,
    onFocusLayers: (List<String>) -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val enabled = !state.busy

    key(tab) {
        val listState = rememberLazyListState()
        val focusKey = state.bindingFocus
        LaunchedEffect(focusKey, tab, filteredFindings, autoEntries, filteredLayers) {
            if (focusKey.isEmpty()) return@LaunchedEffect
            val targetIndex = when (tab) {
                BindingFilterTab.TODO -> filteredFindings.indexOfFirst {
                    it.layers == focusKey || focusKey.any(it.layers::contains)
                }
                BindingFilterTab.AUTO -> autoEntries.indexOfFirst { (id, _, _) -> id in focusKey }
                BindingFilterTab.ALL -> filteredLayers.indexOfFirst { it.source.id.raw in focusKey }
            }
            if (targetIndex >= 0) {
                val visible = listState.layoutInfo.visibleItemsInfo
                val start = listState.layoutInfo.viewportStartOffset
                val end = listState.layoutInfo.viewportEndOffset
                val alreadyVisible = visible.any { it.index == targetIndex && it.offset >= start && it.offset + it.size <= end }
                if (!alreadyVisible) listState.scrollToItem(targetIndex)
            }
        }

        val listShape = RoundedCornerShape(Corners.Control)
        Box(
            modifier = modifier
                .clip(listShape)
                .background(colors.panelBackground, listShape)
                .border(1.dp, colors.divider, listShape)
                .padding(4.dp),
        ) {
            MenuGlide(Modifier.fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 2.dp, end = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                when (tab) {
                    BindingFilterTab.TODO -> {
                        if (filteredFindings.isEmpty()) {
                            item("empty-todo") {
                                GuideNote(
                                    text = "0 / ${report.findings.size}",
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            }
                        } else {
                            itemsIndexed(
                                items = filteredFindings,
                                key = { idx, f -> "${f.kind}:${f.tag}:${f.layers.joinToString(",")}:$idx" },
                            ) { _, finding ->
                                val isMissing = finding.kind == PsdGuideBindings.Kind.MISSING || finding.layers.isEmpty()
                                val selected = !isMissing && state.bindingFocus == finding.layers
                                val badgeColor = when (finding.kind) {
                                    PsdGuideBindings.Kind.MISSING -> colors.error
                                    PsdGuideBindings.Kind.SIDE,
                                    PsdGuideBindings.Kind.CONFLICT,
                                    PsdGuideBindings.Kind.DUPLICATE,
                                    -> colors.warning
                                    PsdGuideBindings.Kind.UNKNOWN -> colors.textMuted
                                }
                                val badgeBg = when (finding.kind) {
                                    PsdGuideBindings.Kind.MISSING -> colors.errorContainer
                                    PsdGuideBindings.Kind.SIDE,
                                    PsdGuideBindings.Kind.CONFLICT,
                                    PsdGuideBindings.Kind.DUPLICATE,
                                    -> colors.warning.copy(alpha = 0.14f)
                                    PsdGuideBindings.Kind.UNKNOWN -> colors.controlBackground
                                }
                                val title = if (isMissing) {
                                    partLabel(finding.tag)
                                } else {
                                    finding.layers.mapNotNull { layersById[it]?.source?.name }.joinToString(" / ")
                                }
                                val trailing = if (!isMissing && finding.tag != SemanticTag.UNKNOWN) {
                                    partLabel(finding.tag)
                                } else null

                                BindingListRow(
                                    selected = selected,
                                    enabled = enabled,
                                    onClick = {
                                        if (isMissing) onSelectMissing(finding.tag)
                                        else onFocusLayers(finding.layers)
                                    },
                                ) {
                                    BindingFindingThumbnails(finding.layers.mapNotNull(layersById::get), selected, findingThumbnails)
                                    GuideBadge(
                                        text = tr("psdGuide.binding.kind.${finding.kind.name.lowercase()}"),
                                        color = badgeColor,
                                        background = badgeBg,
                                    )
                                    Text(
                                        text = title,
                                        style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (selected) colors.selectionText else colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (trailing != null) {
                                        Text(
                                            text = trailing,
                                            style = typography.captionSmall,
                                            color = if (selected) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 92.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    BindingFilterTab.AUTO -> {
                        if (autoEntries.isEmpty()) {
                            item("empty-auto") {
                                GuideNote(
                                    text = "0 / ${report.automatic.size}",
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            }
                        } else {
                            items(autoEntries, key = { (id, _, _) -> id }) { (id, value, layer) ->
                                val selected = state.bindingFocus == listOf(id)
                                BindingListRow(
                                    selected = selected,
                                    enabled = enabled,
                                    onClick = { state.toggleBindingFocus(listOf(id)) },
                                ) {
                                    GuideLayerThumbnail(layer.source.textureLayer.raster, selected)
                                    Text(
                                        text = layer.source.name,
                                        style = typography.body.copy(
                                            fontSize = 11.5.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        color = if (selected) colors.selectionText else colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    GuideBadge(
                                        text = sideLabel(value.side),
                                        color = colors.highlight,
                                        background = colors.highlightContainer,
                                    )
                                    CompactIconButton(
                                        onClick = { state.classify(id, PsdGuideBindings.classification(layer)) },
                                        enabled = enabled,
                                        tooltip = tr("psdGuide.binding.undo"),
                                        size = 22.dp,
                                    ) {
                                        IconUndo(
                                            modifier = Modifier.size(12.dp),
                                            tint = if (enabled) colors.textPrimary else colors.textDisabled,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    BindingFilterTab.ALL -> {
                        if (filteredLayers.isEmpty()) {
                            item("empty-all") {
                                GuideNote(
                                    text = "0 / ${report.layers.size}",
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            }
                        } else {
                            items(filteredLayers, key = { it.source.id.raw }) { layer ->
                                val id = layer.source.id.raw
                                val value = effectiveClassification(report, layer)
                                val selected = id in state.bindingFocus
                                BindingListRow(
                                    selected = selected,
                                    enabled = enabled,
                                    onClick = { state.toggleBindingFocus(listOf(id)) },
                                ) {
                                    GuideLayerThumbnail(layer.source.textureLayer.raster, selected)
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(1.dp),
                                    ) {
                                        Text(
                                            text = layer.source.name,
                                            style = typography.body.copy(
                                                fontSize = 11.5.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = if (selected) colors.selectionText else colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (layer.source.groupPath.isNotBlank()) {
                                            Text(
                                                text = layer.source.groupPath,
                                                style = typography.captionSmall,
                                                color = if (selected) colors.selectionText.copy(alpha = 0.8f) else colors.textMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = partLabel(value.tag),
                                            style = typography.captionSmall,
                                            color = when {
                                                selected -> colors.selectionText
                                                value.tag == SemanticTag.UNKNOWN -> colors.textMuted
                                                else -> colors.textPrimary
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 96.dp),
                                        )
                                        if (value.side != Side.NONE) {
                                            val autoFixed = id in report.automatic
                                            GuideBadge(
                                                text = sideLabel(value.side),
                                                color = if (autoFixed) colors.highlight else colors.accent,
                                                background = if (autoFixed) colors.highlightContainer else colors.accent.copy(alpha = 0.16f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
            if (listState.canScrollForward || listState.canScrollBackward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
                )
            }
        }
    }
}

/** Up to [limit] thumbnails of a finding's layers: duplicates share a name, so their artwork is what tells them apart. */
@Composable
private fun BindingFindingThumbnails(layers: List<ClassifiedLayer>, selected: Boolean, limit: Int) {
    if (layers.isEmpty()) return
    val colors = LocalToolColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        layers.take(limit).forEach { layer ->
            GuideLayerThumbnail(layer.source.textureLayer.raster, selected)
        }
        if (layers.size > limit) {
            Text(
                text = "+${layers.size - limit}",
                style = LocalToolTypography.current.captionSmall,
                color = if (selected) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BindingListRow(
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = LocalToolColors.current
    val shape = RoundedCornerShape(Corners.Control)
    val rowBg by animateColorAsState(
        targetValue = if (selected) colors.selection else Color.Transparent,
        animationSpec = tween(Motion.Instant),
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) colors.accent.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(Motion.Instant),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 28.dp)
            .glideItem(enabled && !selected)
            .clip(shape)
            .background(rowBg, shape)
            .border(1.dp, borderColor, shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .handCursor(enabled)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

@Composable
private fun BindingSelectionInspector(
    focusedLayers: List<ClassifiedLayer>,
    report: PsdGuideBindings.Result,
    state: PsdGuideState,
    maxHeight: Dp,
    canStepPrev: Boolean,
    canStepNext: Boolean,
    onStepPrev: () -> Unit,
    onStepNext: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    if (focusedLayers.isEmpty()) {
        GuideSectionCard {
            GuideNote(tr("psdGuide.binding.emptySelection"))
        }
        return
    }

    val cardShape = RoundedCornerShape(Corners.Panel)
    val scrollModifier = when {
        maxHeight != Dp.Unspecified -> Modifier
            .heightIn(max = maxHeight)
            .verticalScroll(rememberScrollState())
        focusedLayers.size > 2 -> Modifier
            .heightIn(max = 260.dp)
            .verticalScroll(rememberScrollState())
        else -> Modifier
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(colors.panelBackground, cardShape)
            .border(1.dp, colors.divider, cardShape)
            .padding(10.dp)
            .then(scrollModifier),
        verticalArrangement = Arrangement.spacedBy(Spacing.Gap),
    ) {
        val seenFindings = hashSetOf<PsdGuideBindings.Finding>()
        focusedLayers.forEachIndexed { index, layer ->
            val id = layer.source.id.raw
            val value = effectiveClassification(report, layer)
            val findingForLayer = report.findings.firstOrNull { id in it.layers }?.takeIf { seenFindings.add(it) }
            if (index > 0) {
                Divider(
                    color = colors.divider.copy(alpha = 0.6f),
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(vertical = 2.dp),
                )
            }
            key(id) {
                val fullPath = listOf(layer.source.groupPath, layer.source.name)
                    .filter { it.isNotBlank() }
                    .joinToString(" / ")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                ) {
                    GuideLayerThumbnail(layer.source.textureLayer.raster, selected = false, size = 36.dp)
                    Text(
                        text = fullPath,
                        style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (id in report.manual) {
                        CompactIconButton(
                            onClick = { state.classify(id, PsdGuideBindings.classification(layer)) },
                            enabled = !state.busy,
                            tooltip = tr("psdGuide.binding.resetLayer"),
                            size = 22.dp,
                        ) {
                            IconReset(
                                modifier = Modifier.size(12.dp),
                                tint = if (!state.busy) colors.textPrimary else colors.textDisabled,
                            )
                        }
                    }
                    if (index == 0 && (canStepPrev || canStepNext)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            CompactIconButton(
                                onClick = onStepPrev,
                                enabled = !state.busy && canStepPrev,
                                tooltip = tr("psdGuide.binding.prevItem"),
                                size = 22.dp,
                            ) {
                                IconChevron(
                                    expanded = false,
                                    tint = if (!state.busy && canStepPrev) colors.textPrimary else colors.textDisabled,
                                    modifier = Modifier.size(10.dp).rotate(-90f),
                                )
                            }
                            CompactIconButton(
                                onClick = onStepNext,
                                enabled = !state.busy && canStepNext,
                                tooltip = tr("psdGuide.binding.nextItem"),
                                size = 22.dp,
                            ) {
                                IconChevron(
                                    expanded = false,
                                    tint = if (!state.busy && canStepNext) colors.textPrimary else colors.textDisabled,
                                    modifier = Modifier.size(10.dp).rotate(90f),
                                )
                            }
                        }
                    }
                }

                if (findingForLayer != null) {
                    val reason = tr("psdGuide.binding.${findingForLayer.kind.name.lowercase()}", partLabel(findingForLayer.tag))
                    val reasonColor = when (findingForLayer.kind) {
                        PsdGuideBindings.Kind.SIDE,
                        PsdGuideBindings.Kind.CONFLICT,
                        PsdGuideBindings.Kind.DUPLICATE,
                        -> colors.warning
                        PsdGuideBindings.Kind.MISSING -> colors.error
                        PsdGuideBindings.Kind.UNKNOWN -> colors.textMuted
                    }
                    Text(
                        text = reason,
                        style = typography.caption,
                        color = reasonColor,
                    )
                }

                InspectorFormRow(tr("psdGuide.binding.part"), labelWidth = 72.dp) {
                    CompactCategorizedSelect(
                        columns = semanticTagMenuColumns(),
                        selected = value.tag,
                        label = ::partLabel,
                        onSelect = { tag ->
                            state.classify(id, value.copy(tag = tag, role = value.role?.takeIf { it.fits(tag) }))
                        },
                        enabled = !state.busy,
                        columnWidth = 134.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                InspectorFormRow(tr("psdGuide.binding.sideLabel"), labelWidth = 72.dp) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Corners.Control))
                            .background(colors.inputBackground)
                            .border(1.dp, colors.divider, RoundedCornerShape(Corners.Control))
                            .padding(2.dp)
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        GlidingSegments(
                            choices = Side.entries,
                            selected = value.side,
                            onSelect = { side -> state.classify(id, value.copy(side = side)) },
                            label = ::sideLabel,
                            enabled = !state.busy,
                            modifier = Modifier.handCursor(!state.busy),
                        )
                    }
                }
            }
        }
    }
}
