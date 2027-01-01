/** Right-side title bar action buttons (sidebar toggles, language, theme) and custom window controls. */
package io.github.psd2live.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.WindowState
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.SidebarSide
import io.github.psd2live.ui.state.WindowMode
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A control shrinks the moment it is pressed and settles as the pointer comes up. Ease-out, so the first frames
 * move immediately. Dragging off the control cancels it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.pressScale(): Modifier {
	var pressed by remember { mutableStateOf(false) }
	val scale by animateFloatAsState(
		if (pressed) 0.96f else 1f,
		tween(120, easing = LinearOutSlowInEasing),
		label = "press",
	)
	return this
		.onPointerEvent(PointerEventType.Press) { pressed = true }
		.onPointerEvent(PointerEventType.Release) { pressed = false }
		.onPointerEvent(PointerEventType.Exit) { pressed = false }
		.graphicsLayer {
			scaleX = scale
			scaleY = scale
		}
}

@Composable
internal fun TitleBarRightActions(
	sidebarToggles: List<SidebarToggle>,
	onToggleSidebar: (SidebarSide) -> Unit,
	currentLanguage: AppLanguage,
	languageMenuExpanded: Boolean,
	onToggleLanguageMenu: () -> Unit,
	onDismissLanguageMenu: () -> Unit,
	onSetLanguage: (AppLanguage) -> Unit,
	darkTheme: Boolean,
	onToggleTheme: () -> Unit,
	useNativeControls: Boolean,
	nativeRightInset: Dp,
	windowMode: WindowMode,
	windowState: WindowState,
	onClose: () -> Unit,
) {
	val colors = LocalToolColors.current
	Row(
		modifier = Modifier.fillMaxHeight(),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Row(Modifier.tutorialTarget(TutorialTargetId.LAYOUT_SIDEBAR_TOGGLES)) {
			SidebarSide.entries.forEach { side ->
				val toggle = sidebarToggles.firstOrNull { it.side == side }
				// A button leaving the bar keeps its last look while it slides out.
				val last = remember(side) { arrayOfNulls<SidebarToggle>(1) }
				if (toggle != null) last[0] = toggle
				AnimatedVisibility(
					visible = toggle != null,
					enter = fadeIn(tween(Motion.Fold)) + expandHorizontally(tween(Motion.Expand), expandFrom = Alignment.Start),
					exit = fadeOut(tween(Motion.Fade)) + shrinkHorizontally(tween(Motion.Expand), shrinkTowards = Alignment.Start),
				) {
					val shown = toggle ?: last[0] ?: return@AnimatedVisibility
					TitleBarLayoutToggle(
						tooltip = sidebarTooltip(shown),
						active = shown.active,
						side = shown.side,
						onClick = { onToggleSidebar(shown.side) },
						modifier = if (shown.hostsHierarchy) Modifier.tutorialTarget(TutorialTargetId.LAYOUT_HIERARCHY_TOGGLE) else Modifier,
					)
				}
			}
		}
		TitleBarLanguageButton(
			currentLanguage = currentLanguage,
			expanded = languageMenuExpanded,
			onToggle = onToggleLanguageMenu,
			onDismiss = onDismissLanguageMenu,
			onSetLanguage = onSetLanguage,
		)
		TitleBarThemeToggle(
			darkTheme = darkTheme,
			onClick = onToggleTheme,
		)

		Spacer(modifier = Modifier.width(4.dp))

		if (useNativeControls) {
			Spacer(Modifier.width(nativeRightInset))
			return@Row
		}

		// Minimize
		WindowControlButton(onClick = { windowState.isMinimized = true }) {
			GridIcon(Modifier.size(10.dp), colors.textPrimary) { line(1f, 9f, 17f, 9f) }
		}

		// Maximize / Restore; in full screen, restore leaves it.
		val isMaximized = windowMode != WindowMode.WINDOWED
		WindowControlButton(onClick = { AppSettings.toggleMaximized() }) {
			GridIcon(Modifier.size(10.dp), colors.textPrimary) {
				if (isMaximized) {
					// Restore: the front window hides the back one's lines.
					behind(rectPath(0.7f, 4.3f, 13f, 13f, 0.8f)) { box(4.3f, 0.7f, 13f, 13f, 0.8f) }
					box(0.7f, 4.3f, 13f, 13f, 0.8f)
				} else {
					box(0.7f, 0.7f, 16.6f, 16.6f, 0.8f)
				}
			}
		}

		// Close
		WindowControlButton(isClose = true, onClick = onClose) {
			GridIcon(Modifier.size(10.dp), colors.textPrimary) { cross(reach = 8f, width = 1.6f) }
		}
	}
}

private fun sidebarTooltip(toggle: SidebarToggle): String {
	val name = tr("layout.sidebar.${toggle.side.name.lowercase()}")
	val action = tr(if (toggle.active) "layout.sidebar.hide" else "layout.sidebar.show", name)
	return if (toggle.modules.isEmpty()) action
	else action + "\n" + toggle.modules.joinToString(tr("layout.sidebar.separator"))
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
private fun TitleBarIconButton(
	tooltip: String,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	showTooltip: Boolean = true,
	background: Color = Color.Transparent,
	content: @Composable BoxScope.(isHovered: Boolean) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var isHovered by remember { mutableStateOf(false) }

	TooltipArea(
		tooltip = {
			if (showTooltip) Surface(
				color = colors.panelElevated,
				shape = RoundedCornerShape(3.dp),
				border = BorderStroke(1.dp, colors.border),
				elevation = 4.dp,
			) {
				Text(
					text = tooltip,
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textPrimary,
					modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
				)
			}
		},
		delayMillis = Motion.TooltipDelay,
	) {
		Box(
			modifier = modifier
				.width(30.dp)
				.fillMaxHeight()
				.pressScale()
				.background(background)
				.handCursor()
				.onPointerEvent(PointerEventType.Enter) { isHovered = true }
				.onPointerEvent(PointerEventType.Exit) { isHovered = false }
				.clickable(onClick = onClick),
			contentAlignment = Alignment.Center,
		) {
			content(isHovered)
		}
	}
}

@Composable
private fun TitleBarLayoutToggle(
	tooltip: String,
	active: Boolean,
	side: SidebarSide,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	// The band grows in from the frame edge as the sidebar opens and shrinks as it closes.
	val open by animateFloatAsState(if (active) 1f else 0f, tween(Motion.Expand), label = "sidebarOpen")

	TitleBarIconButton(tooltip = tooltip, onClick = onClick, modifier = modifier) { isHovered ->
		val hover by animateFloatAsState(if (isHovered) 1f else 0f, tween(Motion.Fade), label = "sidebarHover")
		val frameTint = lerp(colors.textMuted, colors.textPrimary, maxOf(open, hover))
		GridIcon(Modifier.size(14.dp), frameTint) {
			val band = 2.6f + 2.9f * open
			val fill = lerp(
				lerp(colors.textMuted.copy(alpha = 0.35f), colors.textPrimary.copy(alpha = 0.45f), hover),
				colors.textPrimary.copy(alpha = 0.75f),
				open,
			)
			val frame = rectPath(1.2f, 1.2f, 15.6f, 15.6f, 2.2f)
			// Clip to the rounded frame so outer corners follow the outline,
			// while the inner divider stays a hard straight edge.
			scope.clipPath(frame) {
				when (side) {
					SidebarSide.TOP -> fillBox(1.2f, 1.2f, 15.6f, band, 0f, fill)
					SidebarSide.LEFT -> fillBox(1.2f, 1.2f, band, 15.6f, 0f, fill)
					SidebarSide.BOTTOM -> fillBox(1.2f, 16.8f - band, 15.6f, band, 0f, fill)
					SidebarSide.RIGHT -> fillBox(16.8f - band, 1.2f, band, 15.6f, 0f, fill)
				}
			}
			outline(frame)
		}
	}
}

/**
 * Language choice as a globe beside the theme toggle rather than a text menu: it stays recognizable
 * after a switch to a language one cannot read, and the options name themselves in their own language.
 */
@Composable
private fun TitleBarLanguageButton(
	currentLanguage: AppLanguage,
	expanded: Boolean,
	onToggle: () -> Unit,
	onDismiss: () -> Unit,
	onSetLanguage: (AppLanguage) -> Unit,
) {
	val colors = LocalToolColors.current
	TitleBarIconButton(
		tooltip = tr("menu.language"),
		onClick = onToggle,
		showTooltip = !expanded,
		background = if (expanded) colors.selection else Color.Transparent,
	) { isHovered ->
		IconLanguage(
			modifier = Modifier.size(14.dp),
			tint = if (expanded) colors.selectionText else colors.textPrimary.copy(alpha = if (isHovered) 1f else 0.85f),
		)
		AppSeamlessDropdownMenu(
			expanded = expanded,
			onDismissRequest = onDismiss,
			modifier = Modifier.widthIn(min = 140.dp, max = 200.dp),
			alignEnd = true,
		) {
			for (language in I18n.supportedLanguages) {
				AppMenuItem(
					text = tr(language.displayNameKey),
					isChecked = language == currentLanguage,
					onClick = {
						onDismiss()
						onSetLanguage(language)
					},
				)
			}
		}
	}
}

@Composable
private fun TitleBarThemeToggle(
	darkTheme: Boolean,
	onClick: () -> Unit,
) {
	val colors = LocalToolColors.current
	val tooltip = if (darkTheme) tr("theme.toggle.toLight") else tr("theme.toggle.toDark")

	TitleBarIconButton(tooltip = tooltip, onClick = onClick) { isHovered ->
		// The sidebar toggles' tint when open: a control in plain sight, not a hint that brightens on hover.
		GridIcon(Modifier.size(14.dp), colors.textPrimary.copy(alpha = if (isHovered) 1f else 0.85f)) {
			if (darkTheme) {
				// Sun: switch to the light theme.
				dot(9f, 9f, 3.8f, color.copy(alpha = 0.75f))
				ring(9f, 9f, 3.8f)
				for (i in 0 until 8) {
					val angle = i * PI / 4.0
					val cosA = cos(angle).toFloat()
					val sinA = sin(angle).toFloat()
					line(9f + cosA * 6.2f, 9f + sinA * 6.2f, 9f + cosA * 8.2f, 9f + sinA * 8.2f)
				}
			} else {
				// Moon: switch to the dark theme.
				val moon = circlePath(8.3f, 9f, 6.6f)
				val cut = circlePath(11.1f, 7.8f, 5.8f)
				shape(Path().apply { op(moon, cut, PathOperation.Difference) }, body = color.copy(alpha = 0.75f))
			}
		}
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun WindowControlButton(
	isClose: Boolean = false,
	onClick: () -> Unit,
	icon: @Composable () -> Unit,
) {
	val colors = LocalToolColors.current
	var isHovered by remember { mutableStateOf(false) }

	Box(
		modifier = Modifier
			.width(44.dp)
			.fillMaxHeight()
			.pressScale()
			.handCursor()
			.onPointerEvent(PointerEventType.Enter) { isHovered = true }
			.onPointerEvent(PointerEventType.Exit) { isHovered = false }
			.background(
				when {
					isHovered && isClose -> Color(0xFFE81123)
					isHovered -> colors.controlHover
					else -> Color.Transparent
				},
			)
			.clickable(onClick = onClick),
		contentAlignment = Alignment.Center,
	) {
		icon()
	}
}
