/** Dock session state, divider resizing math, and junction drag overlay for dockable workspaces. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import io.github.psd2live.render.FrameInputBatcher
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.state.CanvasWindowState
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.util.runQuietly
import java.awt.Color as AwtColor
import java.awt.Cursor
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Window
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JWindow
import javax.swing.SwingConstants
import kotlin.math.abs
import kotlin.math.roundToInt

/** How far a pressed tab or header must travel before it starts dragging. */
internal val DockDragSlop = 16.dp

internal data class DockHitArea(val body: Rect, val header: Rect, val edge: Float)

/** Where a dragged module would land: a split on [side] of leaf [node], or a tab before [before] (last when null). */
internal data class DockDrop(val node: String, val side: DockSide, val before: String? = null)

internal class DockSession(initial: DockNode) {
    var root by mutableStateOf<DockNode?>(initial)
    var hiddenModules: Set<String> = emptySet()
    /** Closes or reopens a panel of this dock: the workspace's, or the page's. */
    var setModuleVisible: (String, Boolean) -> Unit = { _, _ -> }
    /** The canvases docked here; a page has none. */
    var canvases: List<CanvasWindowState> = emptyList()
    /** A panel's name on its header and tab. */
    var titleOf: (String) -> String = ::moduleTitle
    val visibleRoot: DockNode?
        get() = hiddenModules.fold(root) { layout, module -> layout?.remove(module) }
    /** The width a panel is not dragged below, for a panel whose controls would no longer show. */
    var minWidthOf: (String) -> Dp? = { null }
    val floating = mutableStateMapOf<String, WindowState>()
    val bounds = mutableMapOf<String, () -> DockHitArea?>()
    /** Screen bounds of each tab, by leaf and module, for placing a drop between tabs. */
    val tabs = mutableMapOf<Pair<String, String>, () -> Rect?>()
    var workspaceBounds: (() -> Rect?)? = null
    private val returnTargets = mutableMapOf<String, String>()
    val floatingWindows = mutableMapOf<String, Window>()
    var junctionHighlights by mutableStateOf<Set<String>>(emptySet())
    var dragging by mutableStateOf<String?>(null)
    /** The leaf whose whole tab group is being dragged, its selected tab standing in as [dragging]. */
    var group by mutableStateOf<String?>(null)
    var target by mutableStateOf<DockDrop?>(null)
    private var dragPreview: JWindow? = null
    private var dragWindow: Window? = null
    private var grabOffset = Point()

    fun begin(
        module: String,
        title: String,
        window: Window?,
        colors: ToolColors,
        group: String? = null,
    ) {
        cancel()
        dragging = module
        this.group = group
        val point = MouseInfo.getPointerInfo()?.location ?: return
        dragWindow = window
        if (window != null) {
            grabOffset = Point(point.x - window.x, point.y - window.y)
        } else {
            // A non-focusable preview follows the pointer without moving/remounting the panel
            // during the gesture, preserving pointer capture and editor state.
            val area = (group ?: root?.containing(module)?.id)?.let { bounds[it]?.invoke()?.body }
            val text = colors.textPrimary
            val panel = colors.panelBackground
            val accent = colors.accent
            dragPreview = JWindow().apply {
                focusableWindowState = false
                isAlwaysOnTop = true
                val label = JLabel(title).apply {
                    foreground = AwtColor(text.red, text.green, text.blue)
                    background = AwtColor(panel.red, panel.green, panel.blue)
                    isOpaque = true
                    verticalAlignment = SwingConstants.TOP
                    border = BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(
                            AwtColor(accent.red, accent.green, accent.blue),
                        ),
                        BorderFactory.createEmptyBorder(5, 8, 5, 8),
                    )
                }
                contentPane.add(label)
                setSize(
                    area?.width?.toInt()?.coerceIn(160, 520) ?: 260,
                    area?.height?.toInt()?.coerceIn(80, 420) ?: 160,
                )
                setLocation(point.x + 16, point.y + 16)
                runQuietly { opacity = .72f }
                isVisible = true
            }
        }
        track()
    }

    fun cancel() {
        dragPreview?.dispose()
        dragPreview = null
        dragWindow = null
        dragging = null
        group = null
        target = null
    }

    fun track() {
        val point = MouseInfo.getPointerInfo()?.location ?: return
        val p = Offset(point.x.toFloat(), point.y.toFloat())
        target = null
        val module = dragging ?: return
        dragPreview?.setLocation(point.x + 16, point.y + 16)
        dragWindow?.setLocation(point.x - grabOffset.x, point.y - grabOffset.y)
        target = dropAt(module, p)
        // Over a tab strip the insertion mark shows where the tab goes; the ghost would only cover it.
        val ghost = target?.side != DockSide.CENTER || target?.node == "empty"
        dragPreview?.let { if (it.isVisible != ghost) it.isVisible = ghost }
    }

    private fun dropAt(module: String, p: Offset): DockDrop? {
        // A floating window covering a dock is not a dock target.
        if (floatingWindows.any { (id, window) ->
                id != module && window.isShowing && window.bounds.contains(p.x.toInt(), p.y.toInt())
            }
        ) return null
        if (visibleRoot == null && workspaceBounds?.invoke()?.contains(p) == true) return DockDrop("empty", DockSide.CENTER)
        for ((id, read) in bounds) {
            val area = read() ?: continue
            val node = visibleRoot?.find(id) ?: continue
            if (!area.body.contains(p)) continue
            val moving = group
            if (if (moving != null) id == moving else node.modules == listOf(module)) return null
            // The tab strip takes the module (or the group) as tabs, between the tabs either side of the pointer.
            if (area.header.contains(p)) {
                val others = node.modules - module
                val before = others.firstOrNull { tabs[id to it]?.invoke()?.let { r -> p.x < r.center.x } == true }
                val unchanged = moving == null && module in node.modules &&
                    node.modules.getOrNull(node.modules.indexOf(module) + 1) == before
                return if (unchanged) null else DockDrop(id, DockSide.CENTER, before)
            }
            // A band along each edge splits the panel; the band grows with the panel so it is easy to
            // hit, and the middle of the content never takes a drop.
            val r = area.body
            val bandX = (r.width * .22f).coerceIn(area.edge, area.edge * 8)
            val bandY = (r.height * .22f).coerceIn(area.edge, area.edge * 8)
            val reach = buildMap {
                if (r.width >= 320f) {
                    put(DockSide.LEFT, (p.x - r.left) / bandX)
                    put(DockSide.RIGHT, (r.right - p.x) / bandX)
                }
                if (r.height >= 200f) {
                    put(DockSide.TOP, (p.y - area.header.bottom) / bandY)
                    put(DockSide.BOTTOM, (r.bottom - p.y) / bandY)
                }
            }
            val side = reach.filterValues { it < 1f }.minByOrNull { it.value }?.key ?: return null
            return DockDrop(id, side)
        }
        return null
    }

    fun detach(module: String) {
        val point = MouseInfo.getPointerInfo()?.location
        root?.containing(module)?.let { returnTargets[module] = it.id }
        root = root?.remove(module)
        floating[module] = WindowState(
            width = 520.dp,
            height = 620.dp,
            position = if (point == null) WindowPosition.PlatformDefault
            else WindowPosition(point.x.dp - 60.dp, point.y.dp - 15.dp),
        )
    }

    fun finish() {
        val module = dragging ?: return
        val destination = target
        val moving = group
        if (moving != null) {
            // A group only moves between docks; let go anywhere else and it stays put.
            val layout = root
            if (destination != null && layout != null && destination.node != "empty") {
                root = dockGroup(layout, moving, destination.node, destination.side, destination.before)
            }
        } else if (destination != null) {
            root = dockModule(root, module, destination.node, destination.side, destination.before)
            SkiaGpu.disposeWindow(floatingWindows.remove(module))
            floating.remove(module)
        } else if (module !in floating) {
            val point = MouseInfo.getPointerInfo()?.location
            val inside = point != null && workspaceBounds?.invoke()?.contains(Offset(point.x.toFloat(), point.y.toFloat())) == true
            // An invalid location inside the workspace cancels; only outside detaches.
            if (!inside) detach(module)
        }
        cancel()
    }

    fun returnToDock(module: String) {
        val previous = returnTargets.remove(module)?.takeIf { root?.find(it) != null }
        root = dockModule(root, module, previous, if (previous != null) DockSide.CENTER else DockSide.RIGHT)
        SkiaGpu.disposeWindow(floatingWindows.remove(module))
        floating.remove(module)
    }
}

internal fun DockSession.resizeDividers(
    movements: Map<String, Float>,
    window: Window?,
    gap: Float,
    density: Density,
) {
    val visible = visibleRoot ?: return
    val bounds = workspaceBounds?.invoke() ?: return
    val scale = window?.graphicsConfiguration?.defaultTransform
    val width = bounds.width * (scale?.scaleX?.toFloat() ?: 1f)
    val height = bounds.height * (scale?.scaleY?.toFloat() ?: 1f)
    root = resizedDividers(root, visible, movements, width, height, gap) { module ->
        minWidthOf(module)?.let { with(density) { it.toPx() } }
    }
}

/** The parameters panel's minimum for the folders of the open model. */
@Composable
internal fun rememberParametersMinWidth(state: PSD2LiveState): Dp {
    val puppet = state.previewModel?.rig?.puppet
    return remember(puppet) { parametersPanelMinWidth(parameterFolderDepth(puppet)) }
}

/**
 * [root] after its dividers [movements] (by node, in pixels) in a [width] by [height] workspace showing [visible].
 * Untouched dividers keep their absolute coordinates instead of scaling with their parents. A pane beside a moved
 * divider keeps eight gaps, or the [minWidth] of a panel in it; one already smaller can only grow. Dividers moved
 * together, as the handle where they meet does, stay in line: they all go as far as the tightest of them can.
 */
internal fun resizedDividers(
    root: DockNode?,
    visible: DockNode,
    movements: Map<String, Float>,
    width: Float,
    height: Float,
    gap: Float,
    minWidth: (String) -> Float?,
): DockNode? {
    val positions = mutableMapOf<String, Float>()
    val together = mutableListOf<Pair<DockNode, Rect>>()
    val movement = movements.toMutableMap()
    fun capture(node: DockNode, rect: Rect) {
        val a = node.first ?: return
        val b = node.second ?: return
        val start = if (node.horizontal) rect.left else rect.top
        val extent = ((if (node.horizontal) rect.width else rect.height) - gap).coerceAtLeast(1f)
        val position = start + extent * node.ratio
        positions[node.id] = position
        if (node.id in movements) together += node to rect
        if (node.horizontal) {
            capture(a, Rect(rect.left, rect.top, position, rect.bottom))
            capture(b, Rect(position + gap, rect.top, rect.right, rect.bottom))
        } else {
            capture(a, Rect(rect.left, rect.top, rect.right, position))
            capture(b, Rect(rect.left, position + gap, rect.right, rect.bottom))
        }
    }
    val workspace = Rect(0f, 0f, width, height)
    capture(visible, workspace)
    /** Where the divider of [node] goes in [rect]. */
    fun destination(node: DockNode, rect: Rect): Float {
        val a = node.first!!
        val b = node.second!!
        val start = if (node.horizontal) rect.left else rect.top
        val extent = ((if (node.horizontal) rect.width else rect.height) - gap).coerceAtLeast(1f)
        fun moved(child: DockNode) = positions.getValue(child.id) + (movement[child.id] ?: 0f)
        fun minimum(leaf: DockNode) = maxOf(gap * 8f, if (node.horizontal) leaf.modules.maxOfOrNull { minWidth(it) ?: 0f } ?: 0f else 0f)
        // How far the divider can go toward each side: every pane touching it keeps its minimum.
        fun lowest(child: DockNode, edge: Float): Float = when {
            child.first == null || child.second == null -> edge + minimum(child)
            child.horizontal == node.horizontal -> lowest(child.second, moved(child) + gap)
            else -> maxOf(lowest(child.first, edge), lowest(child.second, edge))
        }
        fun highest(child: DockNode, edge: Float): Float = when {
            child.first == null || child.second == null -> edge - gap - minimum(child)
            child.horizontal == node.horizontal -> highest(child.first, moved(child))
            else -> minOf(highest(child.first, edge), highest(child.second, edge))
        }
        val current = positions.getValue(node.id)
        val by = movement[node.id] ?: return current
        return (current + by).coerceIn(minOf(lowest(a, start), current), maxOf(highest(b, start + extent + gap), current))
    }
    for (parallel in together.groupBy { it.first.horizontal }.values) if (parallel.size > 1) {
        val by = parallel.map { (node, rect) -> destination(node, rect) - positions.getValue(node.id) }.minBy { abs(it) }
        parallel.forEach { (node, _) -> movement[node.id] = by }
    }
    var updated = root
    fun apply(node: DockNode, rect: Rect) {
        val a = node.first ?: return
        val b = node.second ?: return
        val start = if (node.horizontal) rect.left else rect.top
        val extent = ((if (node.horizontal) rect.width else rect.height) - gap).coerceAtLeast(1f)
        val ratio = ((destination(node, rect) - start) / extent).coerceIn(.001f, .999f)
        val position = start + ratio * extent
        updated = updated?.update(node.id) { it.copy(ratio = ratio) }
        if (node.horizontal) {
            apply(a, Rect(rect.left, rect.top, position, rect.bottom))
            apply(b, Rect(position + gap, rect.top, rect.right, rect.bottom))
        } else {
            apply(a, Rect(rect.left, rect.top, rect.right, position))
            apply(b, Rect(rect.left, position + gap, rect.right, rect.bottom))
        }
    }
    apply(visible, workspace)
    return updated
}

/** Geometry uses the same gap and weight allocation as DockTree, in workspace pixels. */
private data class DockDivider(val id: String, val vertical: Boolean, val rect: Rect, val extent: Float)
private data class DockJunction(val center: Offset, val dividers: List<DockDivider>)

private fun dockJunctions(root: DockNode, width: Float, height: Float, gap: Float): List<DockJunction> {
    val dividers = mutableListOf<DockDivider>()
    fun collect(node: DockNode, rect: Rect) {
        val first = node.first ?: return
        val second = node.second ?: return
        if (node.horizontal) {
            val x = rect.left + ((rect.width - gap).coerceAtLeast(0f) * node.ratio).roundToInt()
            dividers += DockDivider(node.id, true, Rect(x, rect.top, x + gap, rect.bottom), (rect.width - gap).coerceAtLeast(1f))
            collect(first, Rect(rect.left, rect.top, x, rect.bottom))
            collect(second, Rect(x + gap, rect.top, rect.right, rect.bottom))
        } else {
            val y = rect.top + ((rect.height - gap).coerceAtLeast(0f) * node.ratio).roundToInt()
            dividers += DockDivider(node.id, false, Rect(rect.left, y, rect.right, y + gap), (rect.height - gap).coerceAtLeast(1f))
            collect(first, Rect(rect.left, rect.top, rect.right, y))
            collect(second, Rect(rect.left, y + gap, rect.right, rect.bottom))
        }
    }
    collect(root, Rect(0f, 0f, width, height))
    val result = mutableListOf<DockJunction>()
    for (v in dividers.filter { it.vertical }) for (h in dividers.filter { !it.vertical }) {
        val x = v.rect.center.x
        val y = h.rect.center.y
        val tolerance = gap / 2 + 1f
        if (x < h.rect.left - tolerance || x > h.rect.right + tolerance ||
            y < v.rect.top - tolerance || y > v.rect.bottom + tolerance
        ) continue
        val index = result.indexOfFirst { abs(it.center.x - x) <= 1f && abs(it.center.y - y) <= 1f }
        if (index < 0) result += DockJunction(Offset(x, y), listOf(v, h))
        else result[index] = result[index].copy(dividers = (result[index].dividers + v + h).distinctBy { it.id })
    }
    return result
}

@Composable
internal fun DockJunctionOverlay(root: DockNode, session: DockSession, window: Window?) {
    val density = LocalDensity.current
    val colors = LocalToolColors.current
    var overlaySize by remember { mutableStateOf(IntSize.Zero) }
    Box(Modifier.fillMaxSize().onSizeChanged { if (overlaySize != it) overlaySize = it }) {
        if (overlaySize.width <= 0 || overlaySize.height <= 0) return@Box
        val gap = with(density) { Spacing.Gap.roundToPx().toFloat() }
        val handle = 12.dp
        val halfHandle = with(density) { handle.toPx() / 2 }
        val junctions = dockJunctions(root, overlaySize.width.toFloat(), overlaySize.height.toFloat(), gap)
        junctions.forEach { junction ->
            val ids = junction.dividers.map { it.id }.toSet()
            val junctionKey = ids.sorted().joinToString()
            key(junctionKey) {
                val currentJunction by rememberUpdatedState(junction)
                val batchKey = remember(session, junctionKey) { Any() }
                val interaction = remember { MutableInteractionSource() }
                val hovered by interaction.collectIsHoveredAsState()
                var dragging by remember { mutableStateOf(false) }
                LaunchedEffect(hovered, dragging) {
                    if (hovered || dragging) session.junctionHighlights = ids
                    else if (session.junctionHighlights == ids) session.junctionHighlights = emptySet()
                }
                DisposableEffect(batchKey) {
                    onDispose {
                        FrameInputBatcher.cancelKey(batchKey)
                        if (session.junctionHighlights == ids) session.junctionHighlights = emptySet()
                    }
                }
                Box(
                    Modifier.offset {
                        IntOffset((junction.center.x - halfHandle).roundToInt(), (junction.center.y - halfHandle).roundToInt())
                    }.size(handle)
                        .graphicsLayer { clip = true }
                        .hoverable(interaction)
                        .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)))
                        .drawBehind {
                            if (hovered || dragging) {
                                drawCircle(colors.accent.copy(alpha = .16f))
                                val c = center
                                drawLine(colors.accent, Offset(0f, c.y), Offset(size.width, c.y), 1.dp.toPx())
                                drawLine(colors.accent, Offset(c.x, 0f), Offset(c.x, size.height), 1.dp.toPx())
                            }
                        }
                        // Keep gesture identity stable as both splitters move underneath the pointer.
                        .pointerInput(ids) {
                            var start: Point? = null
                            var axes = emptyList<DockDivider>()
                            var scaleX = 1f
                            var scaleY = 1f
                            detectDragGestures(
                                onDragStart = {
                                    start = MouseInfo.getPointerInfo()?.location
                                    axes = currentJunction.dividers
                                    scaleX = window?.graphicsConfiguration?.defaultTransform?.scaleX?.toFloat() ?: 1f
                                    scaleY = window?.graphicsConfiguration?.defaultTransform?.scaleY?.toFloat() ?: 1f
                                    dragging = true
                                },
                                onDragEnd = {
                                    FrameInputBatcher.flushKey(batchKey)
                                    dragging = false
                                },
                                onDragCancel = {
                                    FrameInputBatcher.flushKey(batchKey)
                                    dragging = false
                                },
                            ) { change, _ ->
                                change.consume()
                                val origin = start
                                val pointer = MouseInfo.getPointerInfo()?.location
                                if (origin != null && pointer != null && (pointer.x != origin.x || pointer.y != origin.y)) {
                                    val deltas = axes.associate { divider ->
                                        divider.id to if (divider.vertical) (pointer.x - origin.x) * scaleX else (pointer.y - origin.y) * scaleY
                                    }
                                    start = pointer
                                    FrameInputBatcher.accumulateMapDelta(batchKey, deltas) { batched ->
                                        session.resizeDividers(batched, window, gap, density)
                                    }
                                }
                            }
                        },
                )
            }
        }
    }
}

internal fun screenBounds(coordinates: LayoutCoordinates, window: Window?): Rect? {
    if (window == null || !window.isShowing || !coordinates.isAttached) return null
    val r = coordinates.boundsInWindow()
    val transform = window.graphicsConfiguration.defaultTransform
    val origin = window.locationOnScreen
    return Rect(
        origin.x + r.left / transform.scaleX.toFloat(),
        origin.y + r.top / transform.scaleY.toFloat(),
        origin.x + r.right / transform.scaleX.toFloat(),
        origin.y + r.bottom / transform.scaleY.toFloat(),
    )
}
