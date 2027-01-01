package io.github.psd2live.ui.views.tooloptions

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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

/** The same second-level placement, panel and motion for canvas and hierarchy menus. */
@Composable
internal fun MenuSecondLevel(
    id: String?,
    primaryWidth: Dp = 236.dp,
    focusable: Boolean = false,
    onDismissRequest: () -> Unit = {},
    content: @Composable () -> Unit,
) {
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
        Popup(
            popupPositionProvider = provider,
            onDismissRequest = onDismissRequest,
            properties = PopupProperties(focusable = focusable),
        ) {
            Box(Modifier.menuAppearance(transition, TransformOrigin(if (direction?.value == true) 1f else 0f, 0f), rise = false)
                .menuPanel().padding(4.dp).heightIn(max = 540.dp).verticalScroll(rememberScrollState())) {
                key(id) { content() }
            }
        }
    }
}
