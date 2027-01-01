package io.github.psd2live.ui.views

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.isPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import io.github.psd2live.document.Bounds
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.Cursor

/** Maps source-image coordinates to the pixels of a guide preview's canvas and back. */
internal data class GuideViewport(
    val canvasSize: IntSize,
    val centerX: Float,
    val centerY: Float,
    val scale: Float,
) {
    fun toCanvas(x: Float, y: Float): Offset = Offset(
        canvasSize.width * 0.5f + (x - centerX) * scale,
        canvasSize.height * 0.5f + (y - centerY) * scale,
    )

    fun toImage(pos: Offset): Offset = Offset(
        centerX + (pos.x - canvasSize.width * 0.5f) / scale,
        centerY + (pos.y - canvasSize.height * 0.5f) / scale,
    )

    fun toCanvasRect(bounds: Bounds): Rect {
        val topLeft = toCanvas(bounds.left, bounds.top)
        return Rect(topLeft, Size(bounds.width * scale, bounds.height * scale))
    }
}

/**
 * How a guide preview fits what it frames: [inset] stays free along the edges of the canvas, framed bounds get
 * [margin] times their longer side around them, and framing goes no closer than [maxZoom] times the overview.
 */
internal data class GuideFraming(val inset: Dp, val margin: Float, val maxZoom: Float)

/**
 * The camera of a guide preview. The overview fits the whole artwork into the canvas, and the zoom counts from there.
 * What the camera was told to [frame] stays fitted while the canvas or the artwork changes its size; a view the user
 * moved through [guideCanvasInput] stays where they left it.
 */
@Stable
internal class GuideCamera(
    private var overview: Bounds,
    private var insetPx: Float,
    private val framing: GuideFraming,
    private val scope: CoroutineScope,
    framed: Bounds?,
) {
    private var canvasSize = IntSize.Zero
    private var framed = framed
    private var movedByHand = false

    /** The scale the camera framed at last. A view moved by hand keeps its own through a resize, and so this one too. */
    private var framedScale = 1f
    private var glide: Job? = null

    /** What the canvas shows, or null until it is laid out. Changes with every step of a drag: read it while drawing. */
    var viewport by mutableStateOf<GuideViewport?>(null)
        private set

    /** The zoom relative to where the camera framed last: below 1 is farther away, above 1 closer. */
    val zoomSinceFramed: Float get() = viewport?.let { it.scale / framedScale } ?: 1f

    /** Glides to [bounds], or to the overview without any. */
    fun frame(bounds: Bounds?) {
        glide?.cancel()
        framed = bounds
        movedByHand = false
        val from = viewport ?: return // The first layout fits it.
        val to = fitted(bounds)
        framedScale = to.scale
        if (from == to) return
        glide = scope.launch {
            animate(0f, 1f, animationSpec = tween(Motion.Fold, easing = FastOutSlowInEasing)) { t, _ ->
                viewport = to.copy(
                    centerX = lerp(from.centerX, to.centerX, t),
                    centerY = lerp(from.centerY, to.centerY, t),
                    scale = lerp(from.scale, to.scale, t),
                )
            }
        }
    }

    /** What is framed now takes up [bounds]: glides along with it, unless the user moved the view. */
    fun follow(bounds: Bounds?) {
        if (!movedByHand && bounds != framed) frame(bounds)
    }

    /** Zooms by [wheelDelta] notches, negative ones closer, about the image point under [anchor]. */
    fun zoomAbout(anchor: Offset, wheelDelta: Float) {
        val now = viewport ?: return
        val point = now.toImage(anchor)
        val whole = fitted(null).scale
        val scale = whole * CanvasNavigation.wheelZoom((now.scale / whole).toDouble(), wheelDelta).toFloat()
        moveTo(
            now.copy(
                centerX = point.x - (anchor.x - now.canvasSize.width * 0.5f) / scale,
                centerY = point.y - (anchor.y - now.canvasSize.height * 0.5f) / scale,
                scale = scale,
            ),
        )
    }

    /** Drags the image by [delta] canvas pixels. */
    fun panBy(delta: Offset) {
        val now = viewport ?: return
        moveTo(now.copy(centerX = now.centerX - delta.x / now.scale, centerY = now.centerY - delta.y / now.scale))
    }

    /** The canvas is now [size] large. */
    fun resize(size: IntSize) {
        if (size == canvasSize || size.width <= 0 || size.height <= 0) return
        canvasSize = size
        refit()
    }

    /** The overview now shows [overview] with [insetPx] free along the edges. */
    fun cover(overview: Bounds, insetPx: Float) {
        if (overview == this.overview && insetPx == this.insetPx) return
        this.overview = overview
        this.insetPx = insetPx
        if (viewport != null) refit()
    }

    private fun refit() {
        glide?.cancel()
        viewport = viewport?.takeIf { movedByHand }?.copy(canvasSize = canvasSize)
            ?: fitted(framed).also { framedScale = it.scale }
    }

    private fun moveTo(next: GuideViewport) {
        glide?.cancel()
        movedByHand = true
        viewport = next
    }

    private fun fitted(bounds: Bounds?): GuideViewport {
        val whole = scaleToFit(overview.width, overview.height)
        if (bounds == null) return GuideViewport(canvasSize, overview.centerX, overview.centerY, whole)
        val margin = 2f * framing.margin * maxOf(bounds.width, bounds.height, MIN_FRAMED_SIDE)
        val scale = scaleToFit(bounds.width + margin, bounds.height + margin)
        return GuideViewport(canvasSize, bounds.centerX, bounds.centerY, scale.coerceIn(whole, whole * framing.maxZoom))
    }

    private fun scaleToFit(width: Float, height: Float): Float = minOf(
        (canvasSize.width - 2f * insetPx).coerceAtLeast(1f) / width.coerceAtLeast(1f),
        (canvasSize.height - 2f * insetPx).coerceAtLeast(1f) / height.coerceAtLeast(1f),
    )

    private companion object {
        /** A layer smaller than this, in image pixels, gets the margin of one this size. */
        const val MIN_FRAMED_SIDE = 44f
    }
}

/**
 * The [GuideCamera] of a preview whose overview shows [overview], which may change as the artwork does. Its first
 * layout is already on [framed], or on the overview without any.
 */
@Composable
internal fun rememberGuideCamera(overview: Bounds, framing: GuideFraming, framed: Bounds? = null): GuideCamera {
    val scope = rememberCoroutineScope()
    val insetPx = with(LocalDensity.current) { framing.inset.toPx() }
    val camera = remember { GuideCamera(overview, insetPx, framing, scope, framed) }
    SideEffect { camera.cover(overview, insetPx) }
    return camera
}

/** How far the pointer may slip within a click; beyond it the press drags the view. */
private val ClickSlop = 4.dp

/** How far the zoom gesture moves for one notch of the wheel. */
private val ZoomDragNotch = 24.dp

private val MovePointer = PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR))

/** What the pointer does between the press of [button] and its release. */
private sealed class GuideDrag(val button: PointerButton?) {
    /** A left press at [at]: a click, unless the pointer leaves the place. */
    class Click(val at: Offset) : GuideDrag(PointerButton.Primary)
    class Pan(button: PointerButton?, var from: Offset) : GuideDrag(button)
    class Zoom(button: PointerButton?, val anchor: Offset, var lastY: Float) : GuideDrag(button)
}

/**
 * The mouse and keys of a guide preview's canvas, in [CanvasNavigation]'s language: the wheel zooms about the pointer,
 * the pan and zoom gestures and Space with the left button move the view. As the previews have nothing to drag, the left
 * button alone pans too; a press that stays in place is an [onClick].
 *
 * [onHover] gets the pointer while it only looks around and null when it drags or leaves, and [overTarget] tells whether
 * a click there would pick something. [onCommand] runs a canvas shortcut and tells whether it took it. [onMoved] follows
 * every move of the view by hand. The keys go to the canvas while it has the focus, which a press gives to [focus]; a bar
 * floating over it gives it back with [returnsFocusTo].
 *
 * Pass lambdas: Compose keeps a reference to a local function with what it captured at first.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.guideCanvasInput(
    camera: GuideCamera,
    keymap: Keymap,
    overTarget: Boolean,
    onHover: (Offset?) -> Unit,
    onClick: (Offset) -> Unit,
    onCommand: (ShortcutAction) -> Boolean,
    onMoved: () -> Unit = {},
    focus: FocusRequester = remember { FocusRequester() },
): Modifier {
    val pointer = remember { object { var drag: GuideDrag? = null } }
    var moving by remember { mutableStateOf(false) }
    var spaceHeld by remember { mutableStateOf(false) }
    // Without the focus the canvas misses the release of Space, and every press would go on moving the view.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) { if (!windowFocused) spaceHeld = false }

    fun begin(drag: GuideDrag) {
        pointer.drag = drag
        moving = drag !is GuideDrag.Click
        if (moving) onHover(null)
    }

    fun runCommand(action: ShortcutAction?): Boolean = action != null && onCommand(action)

    return this
        .focusRequester(focus)
        .onFocusChanged { if (!it.isFocused) spaceHeld = false }
        .onKeyEvent { event ->
            if (event.key == Key.Spacebar) {
                spaceHeld = event.type == KeyEventType.KeyDown
                return@onKeyEvent true
            }
            event.type == KeyEventType.KeyDown && runCommand(keymap.match(event, ShortcutScope.CANVAS))
        }
        .focusable()
        .onSizeChanged(camera::resize)
        .then(if (moving || spaceHeld) Modifier.pointerHoverIcon(MovePointer) else Modifier.handCursor(overTarget))
        .onPointerEvent(PointerEventType.Scroll) { event ->
            val change = event.changes.firstOrNull() ?: return@onPointerEvent
            if (change.isConsumed) return@onPointerEvent
            val notch = wheelBindingOf(change.scrollDelta, event.keyboardModifiers)
            if (!runCommand(keymap.mouseCommand(notch, ShortcutScope.CANVAS))) {
                val delta = if (change.scrollDelta.y != 0f) change.scrollDelta.y else change.scrollDelta.x
                if (delta == 0f) return@onPointerEvent
                camera.zoomAbout(change.position, delta)
                onMoved()
            }
            change.consume()
        }
        .onPointerEvent(PointerEventType.Press) { event ->
            val change = event.changes.firstOrNull() ?: return@onPointerEvent
            if (change.isConsumed) return@onPointerEvent
            focus.requestFocus()
            val running = pointer.drag?.button
            if (running != null && running != event.button && event.buttons.isPressed(running.index)) {
                change.consume() // Another button does not take a drag over.
                return@onPointerEvent
            }
            val pressed = buttonBindingOf(event.button, event.keyboardModifiers)
            val gesture = keymap.gesture(pressed)
            when {
                CanvasNavigation.pans(gesture, event.button, spaceHeld) -> begin(GuideDrag.Pan(event.button, change.position))
                gesture == ShortcutAction.ZOOM_DRAG -> begin(GuideDrag.Zoom(event.button, change.position, change.position.y))
                runCommand(keymap.mouseCommand(pressed, ShortcutScope.CANVAS)) -> Unit
                event.button == PointerButton.Primary -> begin(GuideDrag.Click(change.position))
                else -> return@onPointerEvent
            }
            change.consume()
        }
        .onPointerEvent(PointerEventType.Move) { event ->
            val change = event.changes.firstOrNull() ?: return@onPointerEvent
            val at = change.position
            (pointer.drag as? GuideDrag.Click)?.let { click ->
                if (change.pressed && slipped(click, change)) begin(GuideDrag.Pan(click.button, click.at))
            }
            when (val drag = pointer.drag) {
                is GuideDrag.Pan -> {
                    camera.panBy(at - drag.from)
                    drag.from = at
                }
                is GuideDrag.Zoom -> {
                    camera.zoomAbout(drag.anchor, (at.y - drag.lastY) / ZoomDragNotch.toPx())
                    drag.lastY = at.y
                }
                else -> {
                    onHover(at.takeUnless { change.pressed })
                    return@onPointerEvent
                }
            }
            onMoved()
            change.consume()
        }
        .onPointerEvent(PointerEventType.Release) { event ->
            val drag = pointer.drag ?: return@onPointerEvent
            if (event.button != null && event.button != drag.button) return@onPointerEvent
            pointer.drag = null
            moving = false
            val change = event.changes.firstOrNull() ?: return@onPointerEvent
            // A press that leaves the canvas in one jump is released far away without a move in between.
            if (drag is GuideDrag.Click && !slipped(drag, change)) onClick(change.position)
            change.consume()
        }
        .onPointerEvent(PointerEventType.Exit) { onHover(null) }
}

/** Hands the focus to [canvas] after a click on a control floating over it, so that the canvas's keys go on working. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.returnsFocusTo(canvas: FocusRequester): Modifier =
    onPointerEvent(PointerEventType.Release, PointerEventPass.Final) { canvas.requestFocus() }

/** Whether [change] is too far from the press of [click] to still be a click. */
private fun Density.slipped(click: GuideDrag.Click, change: PointerInputChange): Boolean =
    (change.position - click.at).getDistance() > ClickSlop.toPx()
