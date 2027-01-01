/**
 * Floating popup menu container, side tooltip popover, appearance/arrival modifiers, and gliding hover highlight.
 */
package io.github.psd2live.ui.views.texture

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * A menu dropping from a bar control, in the mode menu's style: frosted, scaling in from its anchor's corner.
 * Put it in the anchor's Box; [alignment] TopStart drops it under the anchor's left edge, TopEnd under its right.
 * [rise] opens it above the anchor instead, for controls at the bottom of a canvas (align the Box BottomStart).
 * When [width] is unspecified, the menu is at least as wide as its anchor control and expands to fit its content.
 */
@Composable
internal fun FloatingMenu(
	expanded: Boolean,
	onDismiss: () -> Unit,
	width: Dp = Dp.Unspecified,
	alignment: Alignment = Alignment.TopStart,
	rise: Boolean = false,
	content: @Composable ColumnScope.() -> Unit,
) {
	val visibility = remember { MutableTransitionState(false) }
	visibility.targetState = expanded
	if (!visibility.currentState && !visibility.targetState) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	var anchorWidthPx by remember { mutableStateOf(0) }
	val gapPx = with(density) { 4.dp.roundToPx() }
	val marginPx = with(density) { 4.dp.roundToPx() }
	val alignEnd = alignment == Alignment.TopEnd || alignment == Alignment.BottomEnd
	val positionProvider = remember(gapPx, marginPx, alignEnd, rise) {
		object : androidx.compose.ui.window.PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: androidx.compose.ui.unit.IntRect,
				windowSize: androidx.compose.ui.unit.IntSize,
				layoutDirection: androidx.compose.ui.unit.LayoutDirection,
				popupContentSize: androidx.compose.ui.unit.IntSize,
			): IntOffset {
				if (anchorWidthPx != anchorBounds.width) anchorWidthPx = anchorBounds.width
				val rawX = if (alignEnd) anchorBounds.right - popupContentSize.width else anchorBounds.left
				val x = rawX.coerceIn(marginPx, maxOf(marginPx, windowSize.width - popupContentSize.width - marginPx))
				val aboveY = anchorBounds.top - gapPx - popupContentSize.height
				val belowY = anchorBounds.bottom + gapPx
				val rawY = if (rise) {
					if (aboveY >= marginPx || aboveY >= windowSize.height - belowY - popupContentSize.height) aboveY else belowY
				} else {
					if (belowY + popupContentSize.height <= windowSize.height - marginPx || belowY + popupContentSize.height <= windowSize.height) belowY else aboveY
				}
				val y = rawY.coerceIn(marginPx, maxOf(marginPx, windowSize.height - popupContentSize.height - marginPx))
				return IntOffset(x, y)
			}
		}
	}
	val anchorMinWidth = with(density) { anchorWidthPx.toDp() }
	val minOuterWidth = if (width != Dp.Unspecified) maxOf(width, anchorMinWidth) else anchorMinWidth
	val minInnerWidth = (minOuterWidth - 8.dp).coerceAtLeast(0.dp)
	val body: @Composable () -> Unit = {
		CompositionLocalProvider(LocalDensity provides density, LocalToolColors provides colors, LocalToolTypography provides typography) {
			Box(
				Modifier
					.menuAppearance(visibility, TransformOrigin(if (alignEnd) 0.88f else 0.12f, if (rise) 1f else 0f), rise)
					.then(if (width != Dp.Unspecified) Modifier.width(minOuterWidth) else Modifier.defaultMinSize(minWidth = anchorMinWidth))
					.heightIn(max = 360.dp)
					.menuPanel()
					.padding(4.dp)
					.verticalScroll(rememberScrollState()),
			) {
				MenuGlide {
					Column(
						Modifier.width(IntrinsicSize.Max).defaultMinSize(minWidth = minInnerWidth),
						verticalArrangement = Arrangement.spacedBy(1.dp),
						content = content,
					)
				}
			}
		}
	}
	Popup(
		popupPositionProvider = positionProvider,
		onDismissRequest = onDismiss,
		properties = PopupProperties(focusable = true),
		content = body,
	)
}

/**
 * A small side popover shown to the right (or left, when near the window's right edge) of a hovered dropdown row to
 * explain an abbreviated option without covering sibling rows in the open list.
 */
@Composable
internal fun MenuItemSideTip(description: String?, visible: Boolean) {
	if (!visible || description.isNullOrBlank()) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val gapPx = with(density) { 10.dp.roundToPx() }
	val marginPx = with(density) { 8.dp.roundToPx() }
	val provider = remember(gapPx, marginPx) {
		object : androidx.compose.ui.window.PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: androidx.compose.ui.unit.IntRect,
				windowSize: androidx.compose.ui.unit.IntSize,
				layoutDirection: androidx.compose.ui.unit.LayoutDirection,
				popupContentSize: androidx.compose.ui.unit.IntSize,
			): IntOffset {
				val right = anchorBounds.right + gapPx
				val left = anchorBounds.left - gapPx - popupContentSize.width
				val opensLeft = right + popupContentSize.width > windowSize.width - marginPx &&
					(left >= marginPx || anchorBounds.left > windowSize.width - anchorBounds.right)
				val x = (if (opensLeft) left else right)
					.coerceIn(marginPx, maxOf(marginPx, windowSize.width - popupContentSize.width - marginPx))
				val y = anchorBounds.top
					.coerceIn(marginPx, maxOf(marginPx, windowSize.height - popupContentSize.height - marginPx))
				return IntOffset(x, y)
			}
		}
	}
	Popup(
		popupPositionProvider = provider,
		properties = PopupProperties(focusable = false),
	) {
		CompositionLocalProvider(
			LocalDensity provides density,
			LocalToolColors provides colors,
			LocalToolTypography provides typography,
		) {
			Box(
				Modifier
					.widthIn(max = 220.dp)
					.menuPanel()
					.padding(horizontal = 8.dp, vertical = 5.dp),
			) {
				Text(
					text = description,
					style = typography.captionSmall.copy(fontSize = 10.5.sp, lineHeight = 14.5.sp),
					color = colors.textPrimary,
				)
			}
		}
	}
}

/**
 * How every menu comes and goes: fading in while it grows from [origin] and settles toward its anchor, leaving
 * quicker than it came. [rise] for a menu that opens upward from its anchor.
 */
@Composable
internal fun Modifier.menuAppearance(visibility: MutableTransitionState<Boolean>, origin: TransformOrigin, @Suppress("UNUSED_PARAMETER") rise: Boolean): Modifier {
	val transition = rememberTransition(visibility, "menu")
	val alpha by transition.animateFloat({
		if (false isTransitioningTo true) spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 2400f)
		else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f)
	}, "alpha") { if (it) 1f else 0f }
	val scale by transition.animateFloat({
		if (false isTransitioningTo true) spring(dampingRatio = 0.68f, stiffness = 2400f)
		else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f)
	}, "scale") { if (it) 1f else 0.94f }
	return if (alpha >= 0.999f && kotlin.math.abs(scale - 1f) <= 0.001f) {
		this
	} else {
		graphicsLayer {
			this.alpha = alpha; scaleX = scale; scaleY = scale
			transformOrigin = origin
		}
	}
}

/** The elevated panel every menu sits on. */
@Composable
internal fun Modifier.menuPanel(): Modifier {
	val colors = LocalToolColors.current
	val shape = RoundedCornerShape(Corners.Panel)
	return this
		.clip(shape)
		.background(colors.panelElevated, shape)
		.border(hairlineDp(), colors.border, shape)
}

/** A menu row arriving with a crisp fade-in, without sliding movement. */
@Composable
internal fun Modifier.menuArrival(index: Int): Modifier {
	val arrival = remember { androidx.compose.animation.core.Animatable(0f) }
	LaunchedEffect(Unit) {
		if (index > 0) kotlinx.coroutines.delay((index * 8L).coerceAtMost(40L))
		arrival.animateTo(1f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 2400f))
	}
	val a = arrival.value
	return if (a >= 0.999f) this else graphicsLayer { alpha = a }
}

/** True inside a menu column whose one highlight glides to the hovered row. */
internal val LocalMenuGlide = androidx.compose.runtime.staticCompositionLocalOf { false }

/** The rows of one menu column and the one highlight that glides between them. */
internal class MenuGlideHost {
	var coordinates: androidx.compose.ui.layout.LayoutCoordinates? = null
	var target by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
	var danger by mutableStateOf(false)
	private var rows = 0
	fun nextRow(): Int = rows++
}

internal val LocalMenuGlideHost = androidx.compose.runtime.staticCompositionLocalOf<MenuGlideHost?> { null }

/** Gives [content] the mode menu's gliding highlight and staggered row arrival. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun MenuGlide(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	val host = remember { MenuGlideHost() }
	val target = host.target
	val glow by animateFloatAsState(if (target != null) 1f else 0f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f))
	val highlightColor by animateColorAsState(if (host.danger) colors.error.copy(alpha = 0.14f) else colors.controlHover.copy(alpha = 0.75f), spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f))
	val left = remember { androidx.compose.animation.core.Animatable(0f) }
	val top = remember { androidx.compose.animation.core.Animatable(0f) }
	val width = remember { androidx.compose.animation.core.Animatable(0f) }
	val height = remember { androidx.compose.animation.core.Animatable(0f) }
	LaunchedEffect(target) {
		val rect = target ?: return@LaunchedEffect
		val edges = listOf(left to rect.left, top to rect.top, width to rect.width, height to rect.height)
		if (glow < 0.05f) edges.forEach { (edge, value) -> edge.snapTo(value) }
		else kotlinx.coroutines.coroutineScope {
			edges.forEach { (edge, value) -> launch { edge.animateTo(value, spring(dampingRatio = 0.76f, stiffness = 2800f)) } }
		}
	}
	Box(modifier.onGloballyPositioned { host.coordinates = it }.onPointerEvent(PointerEventType.Exit) { host.target = null }) {
		Box(
			Modifier
				.offset { IntOffset(left.value.roundToInt(), top.value.roundToInt()) }
				.size(with(density) { width.value.toDp() }, with(density) { height.value.toDp() })
				.alpha(glow)
				.clip(RoundedCornerShape(5.dp))
				.background(highlightColor),
		)
		CompositionLocalProvider(LocalMenuGlide provides true, LocalMenuGlideHost provides host) { content() }
	}
}

/** A row of a [MenuGlide] column that arrives in turn and takes the gliding highlight when hovered. */
@Composable
internal fun Modifier.glideRow(enabled: Boolean, danger: Boolean = false, onEnter: () -> Unit = {}): Modifier {
	val host = LocalMenuGlideHost.current ?: return this
	val index = remember { host.nextRow() }
	return glideItem(enabled, onEnter, spanWidth = true, danger = danger).menuArrival(index)
}

/** An item of a [MenuGlide] that takes the gliding highlight when [enabled] and hovered. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.glideItem(enabled: Boolean, onEnter: () -> Unit = {}, spanWidth: Boolean = false, danger: Boolean = false): Modifier {
	val host = LocalMenuGlideHost.current ?: return this
	val holder = remember { arrayOfNulls<androidx.compose.ui.geometry.Rect>(1) }
	androidx.compose.runtime.SideEffect { if (!enabled && host.target == holder[0]) host.target = null }
	androidx.compose.runtime.DisposableEffect(host) {
		onDispose { if (holder[0] != null && host.target == holder[0]) host.target = null }
	}
	return this
		.onGloballyPositioned { c ->
			host.coordinates?.takeIf { it.isAttached }?.let { panel ->
				val box = panel.localBoundingBoxOf(c, clipBounds = false)
				val bounds = if (spanWidth) box.copy(left = 0f, right = panel.size.width.toFloat()) else box
				if (holder[0] != null && host.target == holder[0]) host.target = bounds
				holder[0] = bounds
			}
		}
		.onPointerEvent(PointerEventType.Enter) { host.target = if (enabled) holder[0] else null; host.danger = enabled && danger; onEnter() }
}
