package io.github.psd2live.ui.views.texture

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import kotlinx.coroutines.launch
import kotlin.math.exp
import kotlin.math.ln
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

/** A caption over a group of [FloatingMenu] rows. */
@Composable
internal fun FloatingMenuSection(text: String) {
	Text(text.uppercase(), color = LocalToolColors.current.textMuted.copy(alpha = 0.8f), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold,
		letterSpacing = 0.4.sp, modifier = Modifier.padding(start = 8.dp, top = 5.dp, bottom = 2.dp))
}

/** A rule between groups of [FloatingMenu] rows. */
@Composable
internal fun FloatingMenuDivider() {
	Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp).height(0.5.dp).background(LocalToolColors.current.border.copy(alpha = 0.5f)))
}

/** One quick-action tile in a Windows-11-style horizontal icon strip at the top of a context menu. */
internal data class FloatingMenuAction(
	val label: String,
	val tooltip: String = label,
	val enabled: Boolean = true,
	val active: Boolean = false,
	val danger: Boolean = false,
	val icon: @Composable (Color) -> Unit,
	val onClick: () -> Unit,
)

/**
 * Windows-11-style horizontal quick-action bar across the top of a context menu (e.g. Cut / Copy / Paste / Hide / Delete),
 * participating natively in the surrounding [MenuGlide] highlight and arrival animation when present.
 */
@Composable
internal fun FloatingMenuActionStrip(
	actions: List<FloatingMenuAction>,
	modifier: Modifier = Modifier,
	onHover: (() -> Unit)? = null,
) {
	if (actions.isEmpty()) return
	val colors = LocalToolColors.current
	val glide = LocalMenuGlide.current
	Row(
		modifier = modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp).menuArrival(0),
		verticalAlignment = Alignment.CenterVertically,
	) {
		actions.forEachIndexed { index, action ->
			if (index > 0) {
				Box(Modifier.width(0.5.dp).height(24.dp).background(colors.border.copy(alpha = 0.45f)))
			}
			val interactionSource = remember { MutableInteractionSource() }
			val hovered by interactionSource.collectIsHoveredAsState()
			LaunchedEffect(hovered) { if (hovered) onHover?.invoke() }
			val bg by animateColorAsState(
				when {
					!action.enabled -> Color.Transparent
					!glide && action.danger && hovered -> colors.error.copy(alpha = 0.14f)
					!glide && action.active && hovered -> colors.accent.copy(alpha = 0.20f)
					action.active && !hovered -> colors.accent.copy(alpha = 0.12f)
					!glide && hovered -> colors.controlHover.copy(alpha = 0.75f)
					else -> Color.Transparent
				},
				tween(Motion.Instant),
			)
			val iconTint = when {
				!action.enabled -> colors.textDisabled
				action.danger -> colors.error
				action.active -> colors.accent
				else -> colors.textPrimary
			}
			val labelTint = when {
				!action.enabled -> colors.textDisabled
				action.danger -> colors.error
				action.active -> colors.accent
				hovered -> colors.textPrimary
				else -> colors.textMuted
			}
			Box(Modifier.weight(1f).padding(horizontal = 1.dp)) {
				BarTooltip(action.tooltip) {
					Column(
						modifier = Modifier
							.fillMaxWidth()
							.height(42.dp)
							.glideItem(
								enabled = action.enabled,
								onEnter = { onHover?.invoke() },
								spanWidth = false,
								danger = action.danger,
							)
							.clip(RoundedCornerShape(Corners.Control))
							.background(bg)
							.hoverable(interactionSource)
							.handCursor(action.enabled)
							.clickable(
								interactionSource = interactionSource,
								indication = null,
								enabled = action.enabled,
								onClick = action.onClick,
							)
							.semantics { contentDescription = action.tooltip }
							.padding(horizontal = 2.dp, vertical = 4.dp),
						horizontalAlignment = Alignment.CenterHorizontally,
						verticalArrangement = Arrangement.Center,
					) {
						Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { action.icon(iconTint) }
						Spacer(Modifier.height(2.dp))
						Text(
							text = action.label,
							color = labelTint,
							fontSize = 9.5.sp,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis,
						)
					}
				}
			}
		}
	}
}

/** A pin row of a [FloatingMenu]: [label], the [value] it pins at, and a push pin. */
@Composable
internal fun FloatingMenuPin(label: String, value: String, pinned: Boolean, onToggle: () -> Unit, enabled: Boolean = true) {
	val colors = LocalToolColors.current
	val tint by animateColorAsState(if (pinned) colors.accent else colors.textMuted.copy(alpha = 0.8f), tween(Motion.Fade))
	FloatingMenuRow(label, onToggle, selected = pinned, enabled = enabled, trailing = value, bar = false, control = {
		io.github.psd2live.ui.components.IconPin(pinned, Modifier.size(12.dp), tint)
	})
}

/** A row of a [FloatingMenu] with optional icon, label, hint, trailing note, or control. */
@Composable
internal fun FloatingMenuRow(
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
	val colors = LocalToolColors.current
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	val tint = when {
		!enabled -> colors.textDisabled
		danger -> colors.error
		warning -> colors.warning
		else -> colors.textPrimary
	}
	val glide = LocalMenuGlide.current
	val background by animateColorAsState(if (hovered && enabled && !glide) {
		if (danger) colors.error.copy(alpha = 0.14f) else colors.controlHover.copy(alpha = 0.75f)
	} else Color.Transparent, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 3200f))
	val edge by animateFloatAsState(if (selected && bar) 1f else 0f, spring(dampingRatio = 0.78f, stiffness = 2800f))
	Row(
		Modifier
			.glideRow(enabled, danger)
			.fillMaxWidth()
			.defaultMinSize(minHeight = 28.dp)
			.clip(RoundedCornerShape(5.dp))
			.background(background)
			.hoverable(interactionSource)
			.clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick)
			.semantics { contentDescription = label }
			.padding(horizontal = 6.dp, vertical = 3.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		MenuItemSideTip(description, hovered && enabled)
		Box(Modifier.width(2.dp).height(14.dp * edge).clip(CircleShape).background(colors.accent.copy(alpha = edge)))
		Spacer(Modifier.width(5.dp))
		if (icon != null) {
			Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { icon(tint) }
			Spacer(Modifier.width(7.dp))
		} else Spacer(Modifier.width(2.dp))
		Column(Modifier.weight(1f)) {
			Text(label, color = tint, fontSize = 11.5.sp,
				fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
			if (hint != null) Text(hint, color = colors.textMuted.copy(alpha = 0.8f), fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
		}
		if (trailing != null) Text(
			trailing,
			color = when {
				danger -> colors.error.copy(alpha = 0.85f)
				warning -> colors.warning.copy(alpha = 0.85f)
				else -> colors.textMuted.copy(alpha = 0.7f)
			},
			fontSize = 9.5.sp,
			maxLines = 1,
			modifier = Modifier.padding(start = 6.dp),
		)
		if (control != null) Box(Modifier.padding(start = 8.dp, end = 2.dp)) { control() }
	}
}

/** An on/off row of a [FloatingMenu]: a sliding track at the end shows [checked]. */
@Composable
internal fun FloatingMenuSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true,
                                hint: String? = null) {
	val colors = LocalToolColors.current
	val thumb by animateDpAsState(if (checked) 10.dp else 2.dp, tween(Motion.Fade))
	val track by animateColorAsState(when {
		!enabled -> colors.border.copy(alpha = 0.4f)
		checked -> colors.accent
		else -> colors.border
	}, tween(Motion.Fade))
	FloatingMenuRow(label, { onCheckedChange(!checked) }, selected = checked, enabled = enabled, hint = hint, bar = false, control = {
		Box(Modifier.size(20.dp, 12.dp).clip(RoundedCornerShape(6.dp)).background(track)) {
			Box(Modifier.offset(x = thumb, y = 2.dp).size(8.dp).clip(CircleShape).background(Color.White.copy(alpha = if (enabled) 1f else 0.6f)))
		}
	})
}

/** A value row of a [FloatingMenu], on one line: the label, a slider and the value as [display] shows it. */
@Composable
internal fun FloatingMenuSlider(
	label: String,
	value: Float,
	onValueChange: (Float) -> Unit,
	valueRange: ClosedFloatingPointRange<Float>,
	display: String,
	logarithmic: Boolean = false,
	enabled: Boolean = true,
	onValueChangeStarted: () -> Unit = {},
	onValueChangeFinished: () -> Unit = {},
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(Modifier.fillMaxWidth().height(24.dp).padding(start = 9.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
		FloatingMenuValueLabel(label, enabled)
		val clamped = value.coerceIn(valueRange.start, valueRange.endInclusive)
		val slider = Modifier.weight(1f).padding(horizontal = 4.dp)
		if (logarithmic && valueRange.start > 0f) {
			val start = ln(valueRange.start)
			val end = ln(valueRange.endInclusive)
			CompactSlider(ln(clamped), { onValueChange(exp(it).coerceIn(valueRange.start, valueRange.endInclusive)) },
				valueRange = start..end, modifier = slider, height = 12.dp, enabled = enabled,
				onValueChangeStarted = onValueChangeStarted, onValueChangeFinished = onValueChangeFinished)
		} else {
			CompactSlider(clamped, onValueChange, valueRange = valueRange, modifier = slider, height = 12.dp, enabled = enabled,
				onValueChangeStarted = onValueChangeStarted, onValueChangeFinished = onValueChangeFinished)
		}
		Text(display, color = if (enabled) colors.textPrimary else colors.textMuted, style = typography.monoSmall.copy(fontSize = 9.5.sp),
			maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.width(40.dp))
	}
}

@Composable
private fun FloatingMenuValueLabel(label: String, enabled: Boolean) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Text(label, color = if (enabled) colors.textMuted else colors.textMuted.copy(alpha = 0.5f),
		style = typography.captionSmall, maxLines = 1,
		overflow = TextOverflow.Ellipsis, modifier = Modifier.width(54.dp))
}

/** A value row of a [FloatingMenu] choosing one of a few colours. */
@Composable
internal fun FloatingMenuSwatches(label: String, swatches: List<Pair<String, Color>>, selected: Int, onSelect: (Int) -> Unit) {
	val colors = LocalToolColors.current
	Row(Modifier.fillMaxWidth().height(24.dp).padding(start = 9.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
		FloatingMenuValueLabel(label, enabled = true)
		Row(Modifier.weight(1f).padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
			swatches.forEachIndexed { index, (name, color) ->
				BarTooltip(name) {
					Box(
						Modifier
							.size(20.dp)
							.glideItem(enabled = true)
							.clip(CircleShape)
							.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onSelect(index) }
							.semantics { contentDescription = name },
						contentAlignment = Alignment.Center,
					) {
						Box(
							Modifier
								.size(12.dp)
								.clip(CircleShape)
								.background(color)
								.then(if (index == selected) Modifier.border(1.5.dp, colors.textPrimary, CircleShape) else Modifier),
						)
					}
				}
			}
		}
	}
}

/** A row of a [FloatingMenu] that opens a second level, aligned vertically to this row. */
@Composable
internal fun FloatingMenuSubmenuRow(
	label: String,
	open: Boolean,
	onOpen: () -> Unit,
	trailing: String? = null,
	danger: Boolean = false,
	icon: (@Composable (Color) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val cascadeAnchor = io.github.psd2live.ui.views.tooloptions.LocalMenuCascadeAnchor.current
	var rowTopInRoot by remember { mutableFloatStateOf(Float.NaN) }
	val interactionSource = remember { MutableInteractionSource() }
	val hovered by interactionSource.collectIsHoveredAsState()
	val triggerOpen: () -> Unit = {
		if (!rowTopInRoot.isNaN()) cascadeAnchor?.activeRowTopInRoot = rowTopInRoot
		onOpen()
	}
	LaunchedEffect(hovered) { if (hovered) triggerOpen() }
	LaunchedEffect(open, rowTopInRoot) {
		if (open && !rowTopInRoot.isNaN()) cascadeAnchor?.activeRowTopInRoot = rowTopInRoot
	}
	val tint = when {
		danger -> colors.error
		open || hovered -> colors.textPrimary
		else -> colors.textMuted
	}
	val glide = LocalMenuGlide.current
	val background by animateColorAsState(when {
		open && danger -> colors.error.copy(alpha = 0.14f)
		open -> colors.controlHover.copy(alpha = 0.75f)
		hovered && !glide && danger -> colors.error.copy(alpha = 0.14f)
		hovered && !glide -> colors.controlHover.copy(alpha = 0.75f)
		else -> Color.Transparent
	}, tween(Motion.Instant))
	Row(
		Modifier
			.fillMaxWidth()
			.height(26.dp)
			.onGloballyPositioned { coords ->
				rowTopInRoot = coords.positionInRoot().y
				if (open) cascadeAnchor?.activeRowTopInRoot = rowTopInRoot
			}
			.clip(RoundedCornerShape(5.dp))
			.background(background)
			.hoverable(interactionSource)
			.clickable(interactionSource = interactionSource, indication = null, onClick = triggerOpen)
			.semantics { contentDescription = label }
			.padding(horizontal = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Spacer(Modifier.width(7.dp))
		if (icon != null) {
			Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { icon(tint) }
			Spacer(Modifier.width(7.dp))
		}
		Text(label, color = tint, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
		if (trailing != null) Text(trailing, color = if (danger) colors.error.copy(alpha = 0.85f) else colors.textMuted.copy(alpha = 0.8f), fontSize = 10.sp, maxLines = 1,
			modifier = Modifier.padding(horizontal = 4.dp))
		GridIcon(Modifier.size(10.dp).rotate(if (io.github.psd2live.ui.views.tooloptions.LocalMenuOpensLeft.current) 90f else -90f), tint) { outline(path { m(3.6f, 6.8f); l(9f, 11.8f); l(14.4f, 6.8f) }, 1.6f) }
	}
}

/** One choice of a group in a [FloatingMenu]: a radio mark at the end, filled while [selected]. */
@Composable
internal fun FloatingMenuRadio(label: String, selected: Boolean, onSelect: () -> Unit, enabled: Boolean = true, hint: String? = null,
                               description: String? = null, icon: (@Composable (Color) -> Unit)? = null) {
	FloatingMenuRow(label, onSelect, selected = selected, enabled = enabled, hint = hint, description = description, bar = false, icon = icon,
		control = { RadioMark(selected, enabled) })
}

/** A radio mark: a ring, with an accent dot while [selected]. */
@Composable
internal fun RadioMark(selected: Boolean, enabled: Boolean = true) {
	val colors = LocalToolColors.current
	val mark by animateFloatAsState(if (selected) 1f else 0f, tween(Motion.Fade, easing = FastOutSlowInEasing))
	val rim = if (selected) colors.accent else colors.textMuted.copy(alpha = 0.8f)
	GridIcon(Modifier.size(12.dp).alpha(if (enabled) 1f else 0.5f), rim) {
		ring(9f, 9f, 7.4f)
		if (mark > 0f) dot(9f, 9f, 4.2f * mark, colors.accent)
	}
}
