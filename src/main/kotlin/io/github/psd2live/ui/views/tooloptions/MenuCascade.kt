/** Unified cascading context menu DSL, popup shells, and row-aligned second-level submenu positioning. */
package io.github.psd2live.ui.views.tooloptions

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.ui.views.PressMenu
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.texture.FloatingMenuAction
import io.github.psd2live.ui.views.texture.FloatingMenuActionStrip
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.texture.FloatingMenuSubmenuRow
import io.github.psd2live.ui.views.texture.LocalMenuGlideHost
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideRow
import io.github.psd2live.ui.views.texture.menuAppearance
import io.github.psd2live.ui.views.texture.menuPanel
import kotlin.math.roundToInt

internal val LocalMenuOpensLeft = compositionLocalOf { false }
private val LocalMenuDirection = compositionLocalOf<MutableState<Boolean>?> { null }

/** Tracks the primary menu's top Y and the active submenu row's top Y so second-level menus align to the hovered item. */
internal class MenuCascadeAnchorState {
    var rootTopInRoot: Float = 0f
    var activeRowTopInRoot by mutableFloatStateOf(Float.NaN)

    fun anchorOffsetY(panelTopPadPx: Int): Int {
        if (activeRowTopInRoot.isNaN()) return 0
        return (activeRowTopInRoot - rootTopInRoot).roundToInt() - panelTopPadPx
    }
}

internal val LocalMenuCascadeAnchor = compositionLocalOf<MenuCascadeAnchorState?> { null }

/** A submenu gets its own popup so opening it never moves the primary menu away from the pointer. */
@Composable
internal fun MenuCascade(content: @Composable () -> Unit) {
    val left = remember { mutableStateOf(false) }
    val anchor = remember { MenuCascadeAnchorState() }
    CompositionLocalProvider(
        LocalMenuDirection provides left,
        LocalMenuOpensLeft provides left.value,
        LocalMenuCascadeAnchor provides anchor,
    ) {
        Row(
            modifier = Modifier.onGloballyPositioned { anchor.rootTopInRoot = it.positionInRoot().y },
            verticalAlignment = Alignment.Top,
        ) { content() }
    }
}

internal fun submenuPosition(
    anchor: IntRect,
    window: IntSize,
    size: IntSize,
    primaryWidth: Int,
    gap: Int,
    margin: Int,
    anchorOffsetY: Int = 0,
): Pair<IntOffset, Boolean> {
    val right = anchor.left + gap
    val left = anchor.left - primaryWidth - gap - size.width
    val opensLeft = right + size.width > window.width - margin &&
        (left >= margin || anchor.left - primaryWidth > window.width - anchor.left)
    val x = (if (opensLeft) left else right).coerceIn(margin, maxOf(margin, window.width - size.width - margin))
    val y = (anchor.top + anchorOffsetY).coerceIn(margin, maxOf(margin, window.height - size.height - margin))
    return IntOffset(x, y) to opensLeft
}

/**
 * The same second-level placement, panel and motion for canvas and hierarchy menus.
 * Strictly non-focusable so hovering cascading rows never steals focus from the primary menu.
 */
@Composable
internal fun MenuSecondLevel(id: String?, primaryWidth: Dp = 236.dp, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val direction = LocalMenuDirection.current
    val cascadeAnchor = LocalMenuCascadeAnchor.current
    val transition = remember { MutableTransitionState(false) }
    transition.targetState = id != null
    if (!transition.currentState && !transition.targetState) return
    val panelTopPadPx = with(density) { 4.dp.roundToPx() }
    val anchorOffsetY = cascadeAnchor?.anchorOffsetY(panelTopPadPx) ?: 0
    val provider = remember(density, direction, primaryWidth, anchorOffsetY) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
                val (position, left) = with(density) {
                    submenuPosition(
                        anchor = anchorBounds,
                        window = windowSize,
                        size = popupContentSize,
                        primaryWidth = primaryWidth.roundToPx(),
                        gap = 4.dp.roundToPx(),
                        margin = 8.dp.roundToPx(),
                        anchorOffsetY = anchorOffsetY,
                    )
                }
                direction?.value = left
                return position
            }
        }
    }
    Box {
        Popup(popupPositionProvider = provider, properties = PopupProperties(focusable = false)) {
            Box(Modifier.menuAppearance(transition, TransformOrigin(if (direction?.value == true) 1f else 0f, 0f), rise = false)
                .menuPanel().padding(4.dp).heightIn(max = 540.dp).verticalScroll(rememberScrollState())) {
                key(id) { content() }
            }
        }
    }
}

/** Declarative entry in a unified [CascadingContextMenu]. */
internal sealed interface ContextMenuItem {
    data class Section(val text: String) : ContextMenuItem
    data object Divider : ContextMenuItem
    data class Row(
        val highlight: Boolean = true,
        val danger: Boolean = false,
        val content: @Composable () -> Unit,
    ) : ContextMenuItem

    data class Submenu(
        val id: String,
        val label: String,
        val trailing: String? = null,
        val enabled: Boolean = true,
        val danger: Boolean = false,
        val icon: (@Composable (Color) -> Unit)? = null,
        val submenuWidth: Dp = 236.dp,
        val items: List<ContextMenuItem>,
    ) : ContextMenuItem
}

/** DSL builder for [ContextMenuItem] lists so all hierarchy context menus share one declarative structure. */
internal class ContextMenuBuilder {
    private val entries = ArrayList<ContextMenuItem>()

    fun section(text: String) {
        entries += ContextMenuItem.Section(text)
    }

    fun divider() {
        entries += ContextMenuItem.Divider
    }

    fun row(highlight: Boolean = true, danger: Boolean = false, content: @Composable () -> Unit) {
        entries += ContextMenuItem.Row(highlight = highlight, danger = danger, content = content)
    }

    /** Standard action row backed by [FloatingMenuRow] inside the unified [MenuGlide] shell. */
    fun action(
        label: String,
        onClick: () -> Unit,
        selected: Boolean = false,
        enabled: Boolean = true,
        hint: String? = null,
        description: String? = null,
        trailing: String? = null,
        bar: Boolean = true,
        danger: Boolean = false,
        warning: Boolean = false,
        icon: (@Composable (Color) -> Unit)? = null,
        control: (@Composable () -> Unit)? = null,
    ) {
        entries += ContextMenuItem.Row(highlight = enabled, danger = danger) {
            FloatingMenuRow(
                label = label,
                onClick = onClick,
                selected = selected,
                enabled = enabled,
                hint = hint,
                description = description,
                trailing = trailing,
                bar = bar,
                danger = danger,
                warning = warning,
                icon = icon,
                control = control,
            )
        }
    }

    fun submenu(
        id: String,
        label: String,
        trailing: String? = null,
        enabled: Boolean = true,
        danger: Boolean = false,
        icon: (@Composable (Color) -> Unit)? = null,
        submenuWidth: Dp = 236.dp,
        block: ContextMenuBuilder.() -> Unit,
    ) {
        val built = ContextMenuBuilder().apply(block).build()
        if (built.isNotEmpty()) {
            entries += ContextMenuItem.Submenu(
                id = id,
                label = label,
                trailing = trailing,
                enabled = enabled,
                danger = danger,
                icon = icon,
                submenuWidth = submenuWidth,
                items = built,
            )
        }
    }

    fun add(item: ContextMenuItem) {
        entries += item
    }

    /** Normalizes the list by stripping leading, trailing, and consecutive duplicate dividers. */
    fun build(): List<ContextMenuItem> {
        val result = ArrayList<ContextMenuItem>(entries.size)
        for (item in entries) {
            if (item is ContextMenuItem.Divider) {
                if (result.isEmpty() || result.last() is ContextMenuItem.Divider) continue
            }
            result += item
        }
        while (result.isNotEmpty() && result.last() is ContextMenuItem.Divider) {
            result.removeAt(result.lastIndex)
        }
        return result
    }
}

internal fun contextMenuItems(block: ContextMenuBuilder.() -> Unit): List<ContextMenuItem> =
    ContextMenuBuilder().apply(block).build()

/**
 * Standard right-click popup built on [PressMenu] + [CascadingContextMenu].
 * Lazily constructs items only while [expanded] and suppresses opening when empty.
 */
@Composable
internal fun ContextMenuPopup(
    expanded: Boolean,
    press: Offset = Offset.Zero,
    onDismissRequest: () -> Unit,
    topActions: List<FloatingMenuAction> = emptyList(),
    width: Dp = 220.dp,
    content: ContextMenuBuilder.() -> Unit,
) {
    if (!expanded) return
    val items = contextMenuItems(content)
    if (topActions.isEmpty() && items.isEmpty()) return
    PressMenu(expanded = true, press = press, onDismissRequest = onDismissRequest) {
        CascadingContextMenu(items = items, topActions = topActions, width = width)
    }
}

/**
 * Button-anchored dropdown popup sharing the exact same [ContextMenuBuilder] DSL, [MenuGlide] motion,
 * divider normalization, and frosted chrome as [ContextMenuPopup].
 */
@Composable
internal fun DropdownMenuPopup(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    width: Dp = 220.dp,
    maxHeight: Dp = 360.dp,
    alignment: Alignment = Alignment.TopStart,
    rise: Boolean = false,
    content: ContextMenuBuilder.() -> Unit,
) {
    if (!expanded) return
    val items = contextMenuItems(content)
    if (items.isEmpty()) return
    FloatingMenu(
        expanded = true,
        onDismiss = onDismissRequest,
        width = width,
        alignment = alignment,
        rise = rise,
    ) {
        Column(Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
            CascadingContextMenu(items = items, width = width)
        }
    }
}

/** Minimum number of fixed canonical quick actions required to display a top icon strip. */
internal const val MIN_TOP_ACTION_STRIP_ITEMS = 4

/**
 * Unified cascading context menu shell shared across the entire app.
 *
 * - Runs the optional Windows-11-style top [topActions] strip (only when at least [MIN_TOP_ACTION_STRIP_ITEMS]
 *   canonical short-label actions are present) and vertical [items] inside ONE [MenuGlide], so the single
 *   gliding highlight and staggered arrival motion flow seamlessly from the top icon tiles into the rows below.
 * - Aligns every [ContextMenuItem.Submenu]'s [MenuSecondLevel] popup flush with its hovered row and keeps
 *   second-level popups strictly non-focusable so hovering never steals focus or freezes the menu.
 */
@Composable
internal fun CascadingContextMenu(
    items: List<ContextMenuItem>,
    topActions: List<FloatingMenuAction> = emptyList(),
    width: Dp = 248.dp,
) {
    val effectiveTopActions = if (topActions.size >= MIN_TOP_ACTION_STRIP_ITEMS) topActions else emptyList()
    var openSubmenuId by remember { mutableStateOf<String?>(null) }
    val activeSubmenu = items.filterIsInstance<ContextMenuItem.Submenu>().firstOrNull { it.id == openSubmenuId }

    MenuCascade {
        MenuGlide(Modifier.width(width)) {
            Column(Modifier.width(width), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                if (effectiveTopActions.isNotEmpty()) {
                    FloatingMenuActionStrip(effectiveTopActions, onHover = { openSubmenuId = null })
                    FloatingMenuDivider()
                }
                RenderContextMenuItems(
                    items = items,
                    openSubmenuId = openSubmenuId,
                    onHoverSubmenu = { next -> if (next != openSubmenuId) openSubmenuId = next },
                )
            }
        }
        MenuSecondLevel(activeSubmenu?.id, primaryWidth = width) {
            val sub = activeSubmenu ?: return@MenuSecondLevel
            MenuGlide(Modifier.width(sub.submenuWidth)) {
                Column(Modifier.width(sub.submenuWidth), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    RenderContextMenuItems(
                        items = sub.items,
                        openSubmenuId = null,
                        onHoverSubmenu = {},
                    )
                }
            }
        }
    }
}

@Composable
private fun RenderContextMenuItems(
    items: List<ContextMenuItem>,
    openSubmenuId: String?,
    onHoverSubmenu: (String?) -> Unit,
) {
    for (item in items) {
        when (item) {
            is ContextMenuItem.Section -> {
                Box(Modifier.glideRow(enabled = false) { onHoverSubmenu(null) }) {
                    CompositionLocalProvider(LocalMenuGlideHost provides null) {
                        FloatingMenuSection(item.text)
                    }
                }
            }
            is ContextMenuItem.Divider -> {
                Box(Modifier.glideRow(enabled = false) {}) {
                    CompositionLocalProvider(LocalMenuGlideHost provides null) {
                        FloatingMenuDivider()
                    }
                }
            }
            is ContextMenuItem.Row -> {
                Box(Modifier.glideRow(enabled = item.highlight, danger = item.danger) { onHoverSubmenu(null) }) {
                    CompositionLocalProvider(LocalMenuGlideHost provides null) {
                        item.content()
                    }
                }
            }
            is ContextMenuItem.Submenu -> {
                Box(
                    Modifier.glideRow(enabled = item.enabled, danger = item.danger) {
                        onHoverSubmenu(if (item.enabled) item.id else null)
                    },
                ) {
                    CompositionLocalProvider(LocalMenuGlideHost provides null) {
                        FloatingMenuSubmenuRow(
                            label = item.label,
                            open = openSubmenuId == item.id,
                            onOpen = { if (item.enabled) onHoverSubmenu(item.id) },
                            trailing = item.trailing,
                            danger = item.danger,
                            icon = item.icon,
                        )
                    }
                }
            }
        }
    }
}
