/** Dock tree layout, tab strip, panel headers, drag gesture source, and rounded panel card chrome. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.AppMenuItem
import io.github.psd2live.ui.components.CanvasBackgroundMenuItems
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasBackground
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.CanvasViewContent
import io.github.psd2live.ui.state.CanvasWindowState
import io.github.psd2live.ui.state.EditorWorkspace
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.defaultViewOptions
import io.github.psd2live.ui.state.isCanvasModule
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.ui.views.tooloptions.ContextMenuPopup
import java.awt.Cursor
import java.awt.Window
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import org.jetbrains.skia.ClipMode
import org.jetbrains.skia.RRect

@Composable
internal fun DockTree(
    node: DockNode,
    session: DockSession,
    modifier: Modifier,
    window: Window?,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    content: (String) -> @Composable () -> Unit,
) {
    val colors = LocalToolColors.current
    val density = LocalDensity.current
    if (node.first != null && node.second != null) {
        // Plain Box instead of BoxWithConstraints: split nodes do not read constraints, and 4 nested levels of
        // SubcomposeLayout inside DockTree previously re-subcomposed every dock leaf on every 1px splitter drag.
        Box(modifier) {
            val splitter = Modifier.panelDivider(node.horizontal, node.id in session.junctionHighlights) { movement ->
                session.resizeDividers(mapOf(node.id to movement), window, with(density) { Spacing.Gap.toPx() }, density)
            }
            if (node.horizontal) Row(Modifier.fillMaxSize()) {
                DockTree(node.first, session, Modifier.weight(node.ratio).fillMaxHeight(), window, state, viewModel, content)
                Box(splitter.width(Spacing.Gap).fillMaxHeight().graphicsLayer { clip = true })
                DockTree(node.second, session, Modifier.weight(1f - node.ratio).fillMaxHeight(), window, state, viewModel, content)
            } else Column(Modifier.fillMaxSize()) {
                DockTree(node.first, session, Modifier.weight(node.ratio).fillMaxWidth(), window, state, viewModel, content)
                Box(splitter.height(Spacing.Gap).fillMaxWidth().graphicsLayer { clip = true })
                DockTree(node.second, session, Modifier.weight(1f - node.ratio).fillMaxWidth(), window, state, viewModel, content)
            }
        }
        return
    }
    DisposableEffect(node.id) { onDispose { session.bounds.remove(node.id) } }
    Box(
        modifier
            .then(
                when (node.selected) {
                    "layers" -> Modifier.tutorialTarget(TutorialTargetId.LAYERS_DOCK)
                    "settings" -> Modifier.tutorialTarget(TutorialTargetId.MODEL_SETTINGS)
                    "parameters" -> Modifier.tutorialTarget(TutorialTargetId.PARAMETERS_DOCK)
                    "inspector" -> Modifier.tutorialTarget(TutorialTargetId.INSPECTOR_DOCK)
                    "tools" -> Modifier.tutorialTarget(TutorialTargetId.TOOLS_DOCK)
                    "hierarchy" -> Modifier.tutorialTarget(TutorialTargetId.HIERARCHY_DOCK)
                    "skeleton" -> Modifier.tutorialTarget(TutorialTargetId.SKELETON_DOCK)
                    "animation" -> Modifier.tutorialTarget(TutorialTargetId.ANIMATION_DOCK)
                    "animationEditor" -> Modifier.tutorialTarget(TutorialTargetId.ANIMATION_EDITOR_DOCK)
                    "physics" -> Modifier.tutorialTarget(TutorialTargetId.PHYSICS_DOCK)
                    "simulation" -> Modifier.tutorialTarget(TutorialTargetId.SIMULATION_DOCK)
                    "materials" -> Modifier.tutorialTarget(TutorialTargetId.MATERIALS_DOCK)
                    else -> Modifier
                },
            )
            .onGloballyPositioned { coordinates ->
                session.bounds[node.id] = {
                    screenBounds(coordinates, window)?.let { r ->
                        val scale = window?.graphicsConfiguration?.defaultTransform?.scaleX?.toFloat() ?: 1f
                        val headerHeight = with(density) { 22.dp.toPx() } / scale
                        DockHitArea(
                            r,
                            Rect(r.left, r.top, r.right, r.top + headerHeight),
                            with(density) { 8.dp.toPx() } / scale,
                        )
                    }
                }
            },
    ) {
        val cornerMaskColor = if (state.canvasBackground.windowTransparent) Color.Transparent else colors.windowBackground
        Column(
            Modifier
                .fillMaxSize()
                .then(if (!isCanvasModule(node.selected)) Modifier.graphicsLayer { clip = true } else Modifier)
                .panelCardWithoutLayer(
                    cornerRadius = Corners.Panel,
                    panelBackground = colors.panelBackground,
                    maskBackground = cornerMaskColor,
                    borderColor = colors.divider,
                ),
        ) {
            val single = node.modules.size == 1
            if (single) {
                DockHeader(node.selected, session, Modifier.fillMaxWidth(), state, viewModel, standalone = true)
            } else {
                DockTabStrip(node, session, window, state, viewModel)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { content(node.selected)() }
        }
        val target = session.target
        if (target?.node == node.id && session.dragging != null) {
            // The half the new panel would take; a drop onto a tab strip is marked between its tabs instead.
            val highlight = when (target.side) {
                DockSide.LEFT -> Modifier.fillMaxHeight().fillMaxWidth(.5f).align(Alignment.CenterStart)
                DockSide.RIGHT -> Modifier.fillMaxHeight().fillMaxWidth(.5f).align(Alignment.CenterEnd)
                DockSide.TOP -> Modifier.fillMaxWidth().fillMaxHeight(.5f).align(Alignment.TopCenter)
                DockSide.BOTTOM -> Modifier.fillMaxWidth().fillMaxHeight(.5f).align(Alignment.BottomCenter)
                DockSide.CENTER -> if (node.modules.size == 1) Modifier.fillMaxWidth().height(22.dp).align(Alignment.TopCenter) else null
            }
            if (highlight != null) {
                Box(
                    highlight.padding(3.dp).clip(RoundedCornerShape(Corners.Control))
                        .background(colors.accent.copy(alpha = .14f))
                        .border(1.dp, colors.accent.copy(alpha = .85f), RoundedCornerShape(Corners.Control)),
                )
            }
        }
    }
}

/**
 * The tabs of a leaf holding several modules. Tabs drag within the strip to reorder and out of it to
 * dock elsewhere; a mark between tabs shows where a dragged tab would land. The strip's blank space and
 * the faint grip at its end drag the whole group, to split beside another panel or merge into its tabs,
 * and offer closing every tab. When the tabs overflow, a list button at the end reaches every tab.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DockTabStrip(
    node: DockNode,
    session: DockSession,
    window: Window?,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
) {
    val colors = LocalToolColors.current
    val scroll = rememberScrollState()
    // Each tab's left edge and width in the scrolled content, to keep the selected tab in view.
    val offsets = remember(node.id) { mutableStateMapOf<String, Pair<Int, Int>>() }
    var listMenu by remember(node.id) { mutableStateOf(false) }
    fun select(id: String) {
        session.root = session.root?.update(node.id) { it.copy(selected = id) }
    }
    LaunchedEffect(node.selected, offsets[node.selected], scroll.viewportSize) {
        val (left, width) = offsets[node.selected] ?: return@LaunchedEffect
        val viewport = scroll.viewportSize
        when {
            left < scroll.value -> scroll.animateScrollTo(left)
            left + width > scroll.value + viewport -> scroll.animateScrollTo(left + width - viewport)
        }
    }
    val drop = session.target?.takeIf { it.node == node.id && it.side == DockSide.CENTER && session.dragging != null }
    val shown = node.modules.filter { it != session.dragging || drop == null }
    val groupDragged = session.group == node.id
    // The blank space and the grip hover, press and drag as one.
    val blankInteraction = remember(node.id) { MutableInteractionSource() }
    val blankHovered by blankInteraction.collectIsHoveredAsState()
    var groupMenu by remember(node.id) { mutableStateOf(false) }
    val groupTitle = node.modules.joinToString(" · ") { id ->
        session.canvases.firstOrNull { it.id == id }?.let { canvasHeaderTitle(it, state.activeWorkspace) } ?: session.titleOf(id)
    }
    val groupSource = Modifier
        .hoverable(blankInteraction)
        .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(if (groupDragged) Cursor.MOVE_CURSOR else Cursor.DEFAULT_CURSOR)))
        .onPointerEvent(PointerEventType.Press) { event ->
            if (event.button == PointerButton.Secondary) {
                groupMenu = true
                event.changes.forEach { it.consume() }
            }
        }
        .dockDragSource(session, node.id, window, groupTitle) {
            session.begin(node.selected, groupTitle, null, colors, group = node.id)
        }
    // Same surface as a single module's header; the selected tab takes the content color
    // and covers the strip's baseline so it reads as part of its panel.
    Row(
        Modifier.fillMaxWidth().height(22.dp)
            .background(colors.panelElevated)
            .drawBehind {
                drawLine(
                    colors.divider,
                    Offset(0f, size.height - .5.dp.toPx()),
                    Offset(size.width, size.height - .5.dp.toPx()),
                    1.dp.toPx(),
                )
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The scrolled row is at least as wide as the strip, so the blank box after the tabs takes what they leave.
        Row(Modifier.weight(1f).fillMaxHeight().horizontalScroll(scroll)) {
            node.modules.forEachIndexed { index, id ->
                key(id) {
                    DisposableEffect(node.id, id) { onDispose { session.tabs.remove(node.id to id) } }
                    val selected = id == node.selected
                    val next = node.modules.getOrNull(index + 1)
                    val markBefore = drop != null && drop.before == id
                    val markAfter = drop != null && drop.before == null && id == shown.lastOrNull()
                    DockHeader(
                        id,
                        session,
                        Modifier
                            .onGloballyPositioned { coordinates ->
                                val nextOffset = coordinates.positionInParent().x.roundToInt() to coordinates.size.width
                                if (offsets[id] != nextOffset) offsets[id] = nextOffset
                                session.tabs[node.id to id] = { screenBounds(coordinates, window) }
                            }
                            .graphicsLayer { alpha = if (session.dragging == id || groupDragged) .4f else 1f }
                            .drawWithContent {
                                drawContent()
                                // A short divider parts two unselected tabs; the selected tab needs none.
                                if (!selected && next != null && next != node.selected) {
                                    val inset = size.height * .28f
                                    drawLine(
                                        colors.textMuted.copy(alpha = .28f),
                                        Offset(size.width - .5f, inset),
                                        Offset(size.width - .5f, size.height - inset),
                                        1.dp.toPx(),
                                    )
                                }
                                val stroke = 2.dp.toPx()
                                if (markBefore) drawRect(colors.accent, Offset(0f, 0f), Size(stroke, size.height))
                                if (markAfter) drawRect(colors.accent, Offset(size.width - stroke, 0f), Size(stroke, size.height))
                            },
                        state,
                        viewModel,
                        selected = selected,
                        standalone = false,
                        siblings = node.modules,
                        onSelect = { select(id) },
                    )
                }
            }
            Box(
                Modifier.weight(1f).fillMaxHeight().then(groupSource).background(
                    if (blankHovered || groupDragged) colors.controlHover.copy(alpha = .35f) else Color.Transparent,
                ),
            )
        }
        Box(
            Modifier.width(12.dp).fillMaxHeight().then(groupSource).drawBehind {
                // Two columns of three dots, faint until the strip's blank space is hovered.
                val dot = colors.textMuted.copy(alpha = if (blankHovered || groupDragged) .75f else .3f)
                val step = 3.dp.toPx()
                val radius = .75.dp.toPx()
                for (column in 0..1) for (row in -1..1) {
                    drawCircle(dot, radius, Offset(center.x + (column - .5f) * step, center.y + row * step))
                }
            },
        ) {
            ContextMenuPopup(expanded = groupMenu, onDismissRequest = { groupMenu = false }, width = 184.dp) {
                action(
                    tr("dock.closeAll"),
                    icon = { IconClose(Modifier.size(10.dp), it) },
                    onClick = {
                        groupMenu = false
                        node.modules.forEach { session.setModuleVisible(it, false) }
                    },
                )
            }
        }
        if (scroll.maxValue > 0) {
            Box {
                Box(
                    Modifier.size(22.dp)
                        .handCursor()
                        .clickable { listMenu = true },
                    contentAlignment = Alignment.Center,
                ) {
                    IconChevron(expanded = true, tint = colors.textMuted, modifier = Modifier.size(10.dp))
                }
                TabStripDropdown(expanded = listMenu, onDismissRequest = { listMenu = false }) {
                    node.modules.forEach { id ->
                        AppMenuItem(
                            text = session.canvases.firstOrNull { it.id == id }?.let { canvasHeaderTitle(it, state.activeWorkspace) }
                                ?: session.titleOf(id),
                            isChecked = id == node.selected,
                            onClick = {
                                listMenu = false
                                select(id)
                                session.canvases.firstOrNull { it.id == id }?.let { viewModel.focusCanvas(it.id) }
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DockHeader(
    id: String,
    session: DockSession,
    modifier: Modifier,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    selected: Boolean = true,
    floating: Boolean = false,
    standalone: Boolean = true,
    floatingWindow: Window? = null,
    siblings: List<String> = listOf(id),
    onSelect: () -> Unit = {},
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var menu by remember { mutableStateOf(false) }
    var viewMenu by remember { mutableStateOf(false) }
    var backgroundMenu by remember { mutableStateOf(false) }
    val workspace = state.activeWorkspace
    val canvas = session.canvases.firstOrNull { it.id == id }
    val title = canvas?.let { canvasHeaderTitle(it, workspace) }
        ?: if (id == "settings" && state.rigEdits.modifierStack != null) tr("modifier.title") else session.titleOf(id)
    val showCanvasTools = canvas != null && (standalone || floating || selected)
    // Closing (menu or middle-click) hides a panel, which the window menu brings back; it removes a
    // canvas, never the last.
    val canClose = canvas == null || workspace.canvases.size > 1
    val close = {
        if (canvas != null) viewModel.closeCanvas(canvas.id) else session.setModuleVisible(id, false)
    }
    val tab = !standalone && !floating
    Row(
        modifier.height(22.dp)
            .then(if (id == "history") Modifier.tutorialTarget(TutorialTargetId.HISTORY_TAB) else Modifier)
            .clip(if (standalone) RoundedCornerShape(0.dp) else RoundedCornerShape(topStart = Corners.Control, topEnd = Corners.Control))
            .hoverable(interaction)
            .background(
                when {
                    standalone -> if (hovered) colors.controlHover else colors.panelElevated
                    selected -> colors.panelBackground
                    hovered -> colors.controlHover.copy(alpha = .6f)
                    else -> Color.Transparent
                },
            )
            .drawBehind {
                if (!standalone && selected) {
                    drawLine(colors.accent, Offset(0f, 1.dp.toPx()), Offset(size.width, 1.dp.toPx()), 2.dp.toPx())
                } else if (standalone) {
                    drawLine(
                        colors.divider,
                        Offset(0f, size.height - .5.dp.toPx()),
                        Offset(size.width, size.height - .5.dp.toPx()),
                        .5.dp.toPx(),
                    )
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = if (selected || hovered) colors.textPrimary else colors.textMuted,
            style = typography.body.copy(
                fontSize = if (standalone || floating) 11.sp else 10.5.sp,
                fontWeight = if (standalone || selected) FontWeight.Medium else FontWeight.Normal,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = (if (tab) Modifier.widthIn(max = 120.dp) else Modifier.weight(1f))
                // The move cursor appears only once a drag passes the slop; until then the
                // cursor reflects what a click does (switch tab vs. nothing).
                .pointerHoverIcon(
                    PointerIcon(
                        Cursor.getPredefinedCursor(
                            when {
                                session.dragging == id -> Cursor.MOVE_CURSOR
                                tab && !selected -> Cursor.HAND_CURSOR
                                else -> Cursor.DEFAULT_CURSOR
                            },
                        ),
                    ),
                )
                .onPointerEvent(PointerEventType.Press) { event ->
                    when (event.button) {
                        PointerButton.Secondary -> { menu = true; event.changes.forEach { it.consume() } }
                        PointerButton.Tertiary -> { if (canClose) close(); event.changes.forEach { it.consume() } }
                        else -> {}
                    }
                }
                .dockDragSource(session, id, floatingWindow, title) { session.begin(id, title, floatingWindow, colors) }
                .clickable(indication = null, interactionSource = null) {
                    onSelect()
                    if (canvas != null) viewModel.focusCanvas(canvas.id)
                }
                .padding(horizontal = if (tab) 10.dp else 7.dp, vertical = 2.dp),
        )
        if (showCanvasTools) {
            // Edit / Preview is picked from the canvas's own mode menu, with the editing modes.
            Box(Modifier.tutorialTarget(TutorialTargetId.VIEW_OPTIONS_MENU)) {
                CanvasModeChip(
                    label = "${tr("tab.options.short")} \u25BE",
                    active = canvas.view != canvas.mode.defaultViewOptions(),
                    modifier = Modifier,
                    onClick = {
                        viewModel.focusCanvas(canvas.id)
                        viewMenu = true
                    },
                )
                TabStripDropdown(expanded = viewMenu, onDismissRequest = { viewMenu = false }) {
                    val editor = viewModel.canvasEditorFor(canvas.id)
                    val pins by AppSettings.canvasRailFlow.collectAsState()
                    CanvasViewMenuItems(
                        options = canvas.view,
                        onOptionsChange = { viewModel.setCanvasViewOptions(canvas.id, it, canvas.mode) },
                        onDismiss = { viewMenu = false },
                        content = CanvasViewContent.of(
                            state,
                            canvas.mode,
                            skeleton = canvas.mode == CanvasMode.EDIT && editor.committedSkeleton != null,
                        ),
                        pins = pins,
                        onPinsChange = { AppSettings.canvasRail = it },
                        skinWeights = editor.showSkeletonWeights,
                        onSkinWeightsChange = { editor.showSkeletonWeights = it },
                        onReset = {
                            viewMenu = false
                            viewModel.resetCanvasViewOptions(canvas.id, canvas.mode)
                        },
                    )
                }
            }
            Box {
                CanvasModeChip(
                    label = "${tr("canvas.background.short")} \u25BE",
                    active = state.canvasBackground != CanvasBackground(),
                    modifier = Modifier,
                    onClick = { backgroundMenu = true },
                )
                TabStripDropdown(expanded = backgroundMenu, onDismissRequest = { backgroundMenu = false }) {
                    CanvasBackgroundMenuItems(state.canvasBackground, viewModel::setCanvasBackground)
                }
            }
        }
        if (floating) {
            DockHeaderIcon({ session.returnToDock(id) }) {
                Text("↙", color = colors.textMuted, fontSize = 11.sp)
            }
        }
        ContextMenuPopup(expanded = menu, onDismissRequest = { menu = false }, width = 196.dp) {
            section(title)
            action(
                tr(if (floating) "dock.return" else "dock.detach"),
                onClick = {
                    menu = false
                    if (floating) session.returnToDock(id) else session.detach(id)
                },
            )
            if (canClose || siblings.size > 1) {
                divider()
                if (canClose) {
                    action(
                        label = tr(if (canvas != null) "window.closeCanvas" else "dock.close"),
                        icon = { IconClose(Modifier.size(10.dp), it) },
                        onClick = { menu = false; close() },
                    )
                }
                if (siblings.size > 1) {
                    // Other tabs of the group are hidden, not destroyed, so a canvas among them keeps its view.
                    action(
                        tr("dock.closeOthers"),
                        onClick = {
                            menu = false
                            siblings.filter { it != id }.forEach { session.setModuleVisible(it, false) }
                            onSelect()
                        },
                    )
                    action(
                        tr("dock.closeAll"),
                        onClick = {
                            menu = false
                            siblings.forEach { session.setModuleVisible(it, false) }
                        },
                    )
                }
            }
        }
    }
}

/**
 * Presses that travel past [DockDragSlop] drag a dock tab or group: [begin] starts the session's drag, which then
 * follows the pointer and drops on release.
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.dockDragSource(session: DockSession, vararg keys: Any?, begin: () -> Unit): Modifier =
    pointerInput(session, *keys) {
        val slop = DockDragSlop.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) return@awaitEachGesture
            // A press only becomes a drag once it travels well past the usual slop, so a
            // slightly shaky click still switches tabs instead of tearing one off.
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (!change.pressed) return@awaitEachGesture
                if ((change.position - down.position).getDistance() > slop) {
                    change.consume()
                    break
                }
            }
            begin()
            try {
                val released = drag(down.id) { it.consume(); session.track() }
                if (released) { session.track(); session.finish() } else session.cancel()
            } catch (e: CancellationException) {
                session.cancel()
                throw e
            }
        }
    }

/** A small square button at the end of a floating dock header. */
@Composable
private fun DockHeaderIcon(onClick: () -> Unit, content: @Composable () -> Unit) {
    val colors = LocalToolColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier.size(14.dp).clip(RoundedCornerShape(3.dp))
            .background(if (hovered) colors.controlHover else Color.Transparent)
            .hoverable(interaction)
            .handCursor()
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun CanvasModeChip(label: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    Text(
        text = label,
        color = if (active) colors.textPrimary else colors.textMuted,
        style = typography.body.copy(fontSize = 10.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
        maxLines = 1,
        modifier = modifier
            .handCursor()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
    )
}

internal fun canvasHeaderTitle(canvas: CanvasWindowState, workspace: EditorWorkspace): String {
    val index = workspace.canvases.indexOfFirst { it.id == canvas.id }
    val base = tr("dock.canvas")
    return if (workspace.canvases.size > 1 && index >= 0) "$base ${index + 1}" else base
}

private class PanelCornerSpandrels {
    val tl = Path()
    val tr = Path()
    val br = Path()
    val bl = Path()
    var cachedW = -1f
    var cachedH = -1f
    var cachedR = -1f

    fun ensure(w: Float, h: Float, r: Float) {
        if (w == cachedW && h == cachedH && r == cachedR) return
        cachedW = w
        cachedH = h
        cachedR = r
        val d = r * 2f

        tl.reset()
        tl.fillType = PathFillType.EvenOdd
        tl.addRect(Rect(0f, 0f, r, r))
        tl.moveTo(0f, r)
        tl.arcTo(Rect(0f, 0f, d, d), 180f, 90f, false)
        tl.lineTo(r, r)
        tl.close()

        tr.reset()
        tr.fillType = PathFillType.EvenOdd
        tr.addRect(Rect(w - r, 0f, w, r))
        tr.moveTo(w - r, 0f)
        tr.arcTo(Rect(w - d, 0f, w, d), 270f, 90f, false)
        tr.lineTo(w - r, r)
        tr.close()

        br.reset()
        br.fillType = PathFillType.EvenOdd
        br.addRect(Rect(w - r, h - r, w, h))
        br.moveTo(w, h - r)
        br.arcTo(Rect(w - d, h - d, w, h), 0f, 90f, false)
        br.lineTo(w - r, h - r)
        br.close()

        bl.reset()
        bl.fillType = PathFillType.EvenOdd
        bl.addRect(Rect(0f, h - r, r, h))
        bl.moveTo(r, h)
        bl.arcTo(Rect(0f, h - d, d, h), 90f, 90f, false)
        bl.lineTo(r, h - r)
        bl.close()
    }
}

/**
 * Rounded dock card without promoting a RenderNode ([Modifier.clip] leaves child [LiveCompositedHole] coordinates
 * stale when a sibling dock collapses) AND without `SkCanvas.clipPath` (`clipPath` on `samples = 0` rasterizes and
 * uploads a full-panel CPU software alpha clip mask on every frame). Uses hardware-scissor `clipRect`, four cached
 * tiny `r × r` corner spandrel masks when the window backdrop is opaque (or analytic `SkCanvas.clipRRect` when
 * transparent), and draws the 1dp rounded border in one pass.
 */
@Composable
private fun Modifier.panelCardWithoutLayer(
    cornerRadius: Dp,
    panelBackground: Color,
    maskBackground: Color,
    borderColor: Color,
): Modifier {
    val spandrels = remember { PanelCornerSpandrels() }
    return drawWithContent {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@drawWithContent
        val r = cornerRadius.toPx().coerceAtMost(minOf(w, h) * 0.5f)
        val stroke = 1.dp.toPx()
        val halfStroke = stroke * 0.5f
        if (maskBackground.alpha >= 0.999f) {
            clipRect(0f, 0f, w, h) {
                drawRect(panelBackground)
                this@drawWithContent.drawContent()
                if (r > 0.5f) {
                    spandrels.ensure(w, h, r)
                    drawPath(spandrels.tl, maskBackground)
                    drawPath(spandrels.tr, maskBackground)
                    drawPath(spandrels.br, maskBackground)
                    drawPath(spandrels.bl, maskBackground)
                }
                if (w > stroke && h > stroke) {
                    val borderRadius = (r - halfStroke).coerceAtLeast(0f)
                    drawRoundRect(
                        color = borderColor,
                        topLeft = Offset(halfStroke, halfStroke),
                        size = Size(w - stroke, h - stroke),
                        cornerRadius = CornerRadius(borderRadius, borderRadius),
                        style = Stroke(width = stroke),
                    )
                }
            }
        } else {
            val skCanvas = drawContext.canvas.skiaCanvas
            val saved = skCanvas.save()
            try {
                skCanvas.clipRRect(RRect.makeXYWH(0f, 0f, w, h, r), ClipMode.INTERSECT, true)
                drawRect(panelBackground)
                this@drawWithContent.drawContent()
            } finally {
                skCanvas.restoreToCount(saved)
            }
            if (w > stroke && h > stroke) {
                val borderRadius = (r - halfStroke).coerceAtLeast(0f)
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(halfStroke, halfStroke),
                    size = Size(w - stroke, h - stroke),
                    cornerRadius = CornerRadius(borderRadius, borderRadius),
                    style = Stroke(width = stroke),
                )
            }
        }
    }
}
