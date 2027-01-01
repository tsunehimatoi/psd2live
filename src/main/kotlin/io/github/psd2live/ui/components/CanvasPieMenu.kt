/** Blender-style radial pie menu controller, hit-testing utilities, and canvas overlay. */
package io.github.psd2live.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Which Blender-style radial Pie Menu is currently active on the canvas. */
enum class CanvasPieMenuKind {
	/** `Ctrl+Tab`: Mode & Focus switcher (Deform / Element Focus / Mesh / Simulate / Skeleton / Paint). */
	MODE_FOCUS,
	/** `Shift+Z`: View & Overlay quick toggles (Mesh / Deformers / Skeleton / Reference / Focus / Reset View). */
	VIEW_OVERLAY,
}

/** One radial slice inside a [CanvasPieMenu]. */
data class PieMenuSlice(
	val id: String,
	val label: String,
	val active: Boolean = false,
	val enabled: Boolean = true,
	val onSelect: () -> Unit,
)

/** Threshold distinguishing a short tap (< 200ms, latches menu open) from a hold-flick-release. */
internal const val PIE_HOLD_THRESHOLD_MS = 200L

/** Default center deadzone radius in logical px where no slice is selected. */
internal const val PIE_DEADZONE_DP = 24f

/**
 * Pure radial slice hit-test: slice 0 is centered at top (-90 deg / 12 o'clock) and proceeds clockwise.
 * Returns `-1` when [pointer] is inside [deadzoneRadius] of [center] or [sliceCount] <= 0.
 * Outside the deadzone, any radial distance in that wedge matches so fast flicks never overshoot.
 */
internal fun hitTestPieSlice(
	center: Offset,
	pointer: Offset,
	sliceCount: Int,
	deadzoneRadius: Float = PIE_DEADZONE_DP,
): Int {
	if (sliceCount <= 0) return -1
	val dx = pointer.x - center.x
	val dy = pointer.y - center.y
	if (dx * dx + dy * dy < deadzoneRadius * deadzoneRadius) return -1
	val step = 360f / sliceCount
	// atan2 returns [-180, 180] with 0 at +X (3 o'clock) and -90 at -Y (12 o'clock).
	// Shift so slice 0 spans [-90 - step/2, -90 + step/2).
	val deg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat()
	val startOfSlice0 = -90f - step * 0.5f
	var shifted = (deg - startOfSlice0) % 360f
	if (shifted < 0f) shifted += 360f
	return floor(shifted / step).toInt().coerceIn(0, sliceCount - 1)
}

/** Active radial Pie Menu snapshot. */
internal data class ActivePieMenu(
	val kind: CanvasPieMenuKind,
	val center: Offset,
	val openedAtMs: Long,
	val pointer: Offset,
	val hoveredIndex: Int = -1,
	val latchedOpen: Boolean = false,
)

/**
 * Pure state machine supporting BOTH Blender-style Pie Menu gestures:
 * - **Hold-move-release**: hold trigger key, flick cursor toward a slice, release key to activate immediately.
 * - **Tap-and-click**: tap trigger key (< [holdThresholdMs]) without leaving center deadzone to latch menu open,
 *   then click a slice to activate or click deadzone / right-click / press Esc to dismiss.
 */
internal class PieMenuController(
	private val holdThresholdMs: Long = PIE_HOLD_THRESHOLD_MS,
) {
	var active by mutableStateOf<ActivePieMenu?>(null)
		private set

	var isTriggerKeyHeld: Boolean = false
		private set

	/**
	 * Opens the pie menu on trigger key down.
	 * Ignores OS key-repeat while held; pressing the same trigger again while latched open dismisses it.
	 */
	fun onTriggerKeyDown(
		kind: CanvasPieMenuKind,
		center: Offset,
		nowMs: Long = System.currentTimeMillis(),
	): Boolean {
		val current = active
		if (current != null && current.kind == kind) {
			if (isTriggerKeyHeld) return false
			if (current.latchedOpen) {
				dismiss()
				return true
			}
		}
		isTriggerKeyHeld = true
		active = ActivePieMenu(
			kind = kind,
			center = center,
			openedAtMs = nowMs,
			pointer = center,
			hoveredIndex = -1,
			latchedOpen = false,
		)
		return true
	}

	/** Updates the hovered radial slice as the cursor moves. */
	fun onPointerMove(
		pos: Offset,
		sliceCount: Int,
		deadzoneRadius: Float = PIE_DEADZONE_DP,
	) {
		val current = active ?: return
		val idx = hitTestPieSlice(current.center, pos, sliceCount, deadzoneRadius)
		if (current.pointer != pos || current.hoveredIndex != idx) {
			active = current.copy(pointer = pos, hoveredIndex = idx)
		}
	}

	/**
	 * Handles trigger key release.
	 * - If the cursor already moved into a slice (flick) OR the key was held >= [holdThresholdMs]:
	 *   closes the menu and returns the hovered slice index (or `null` if released inside deadzone).
	 * - Otherwise (short tap in deadzone): latches the menu open for click selection and returns `null`.
	 */
	fun onTriggerKeyUp(nowMs: Long = System.currentTimeMillis()): Int? {
		isTriggerKeyHeld = false
		val current = active ?: return null
		val heldMs = nowMs - current.openedAtMs
		if (current.hoveredIndex >= 0 || heldMs >= holdThresholdMs) {
			val chosen = current.hoveredIndex.takeIf { it >= 0 }
			active = null
			return chosen
		}
		active = current.copy(latchedOpen = true)
		return null
	}

	/**
	 * Handles primary mouse click while the menu is open.
	 * Closes the menu and returns the clicked slice index, or `null` if clicked inside the center deadzone.
	 */
	fun onPrimaryClick(
		pos: Offset,
		sliceCount: Int,
		deadzoneRadius: Float = PIE_DEADZONE_DP,
	): Int? {
		val current = active ?: return null
		val idx = hitTestPieSlice(current.center, pos, sliceCount, deadzoneRadius)
		dismiss()
		return idx.takeIf { it >= 0 }
	}

	fun dismiss() {
		active = null
		isTriggerKeyHeld = false
	}
}

/**
 * Clamps a requested pie menu center inside [viewportSize] with [marginPx] so slices never clip off-screen.
 */
internal fun clampPieCenter(center: Offset, viewportSize: IntSize, marginPx: Float): Offset {
	if (viewportSize.width <= 0 || viewportSize.height <= 0) return center
	val maxX = (viewportSize.width - marginPx).coerceAtLeast(marginPx)
	val maxY = (viewportSize.height - marginPx).coerceAtLeast(marginPx)
	return Offset(
		x = center.x.coerceIn(marginPx, maxX),
		y = center.y.coerceIn(marginPx, maxY),
	)
}

/**
 * Blender-style radial Pie Menu overlay rendered over the canvas viewport.
 * Uses only theme tokens ([LocalToolColors], [LocalToolTypography], [Motion]); zero spring animations,
 * zero hardcoded hex colors, zero decorative dots or bars.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun CanvasPieMenuOverlay(
	menu: ActivePieMenu,
	title: String,
	slices: List<PieMenuSlice>,
	viewportSize: IntSize,
	onPointerMove: (Offset, Float) -> Unit,
	onPrimaryClick: (Offset, Float) -> Unit,
	onDismiss: () -> Unit,
	modifier: Modifier = Modifier,
) {
	if (slices.isEmpty()) return
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val textMeasurer = rememberTextMeasurer()

	val innerRadiusPx = with(density) { 30.dp.toPx() }
	val outerRadiusPx = with(density) { 114.dp.toPx() }
	val deadzonePx = with(density) { PIE_DEADZONE_DP.dp.toPx() }
	val marginPx = outerRadiusPx + with(density) { 12.dp.toPx() }
	val clampedCenter = remember(menu.center, viewportSize, marginPx) {
		clampPieCenter(menu.center, viewportSize, marginPx)
	}

	// Crisp linear-out entrance fade (no spring).
	val appear = remember(menu.kind, menu.openedAtMs) { Animatable(0f) }
	LaunchedEffect(menu.kind, menu.openedAtMs) {
		appear.snapTo(0f)
		appear.animateTo(1f, tween(Motion.Quick, easing = LinearOutSlowInEasing))
	}

	// Smooth per-slice hover highlight alpha (Motion.Instant, no spring).
	val sliceHighlights = remember(slices.size) { List(slices.size) { Animatable(0f) } }
	LaunchedEffect(menu.hoveredIndex, slices.size) {
		sliceHighlights.forEachIndexed { index, anim ->
			val target = if (index == menu.hoveredIndex && slices[index].enabled) 1f else 0f
			if (anim.targetValue != target) {
				anim.animateTo(target, tween(Motion.Instant, easing = LinearOutSlowInEasing))
			}
		}
	}

	Box(
		modifier = modifier
			.fillMaxSize()
			.onPointerEvent(PointerEventType.Move) { event ->
				val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
				// Map pointer relative to clamped center so hit-test aligns with rendered slices.
				val adjusted = menu.center + (pos - clampedCenter)
				onPointerMove(adjusted, deadzonePx)
				event.changes.forEach { it.consume() }
			}
			.onPointerEvent(PointerEventType.Press) { event ->
				val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
				event.changes.forEach { it.consume() }
				when (event.button) {
					PointerButton.Primary -> {
						val adjusted = menu.center + (pos - clampedCenter)
						onPrimaryClick(adjusted, deadzonePx)
					}
					else -> onDismiss()
				}
			},
	) {
		Canvas(modifier = Modifier.fillMaxSize()) {
			val alpha = appear.value.coerceIn(0f, 1f)
			if (alpha <= 0.001f) return@Canvas

			val count = slices.size
			val stepDeg = 360f / count
			val startOfSlice0 = -90f - stepDeg * 0.5f
			val outerRect = Rect(
				left = clampedCenter.x - outerRadiusPx,
				top = clampedCenter.y - outerRadiusPx,
				right = clampedCenter.x + outerRadiusPx,
				bottom = clampedCenter.y + outerRadiusPx,
			)
			val innerRect = Rect(
				left = clampedCenter.x - innerRadiusPx,
				top = clampedCenter.y - innerRadiusPx,
				right = clampedCenter.x + innerRadiusPx,
				bottom = clampedCenter.y + innerRadiusPx,
			)

			// Subtle outer ring backdrop shadow/scrim for contrast over bright artwork.
			drawCircle(
				color = colors.scrim.copy(alpha = 0.22f * alpha),
				radius = outerRadiusPx + 3.dp.toPx(),
				center = clampedCenter,
			)

			for (i in 0 until count) {
				val slice = slices[i]
				val startAngle = startOfSlice0 + i * stepDeg
				val hoverT = sliceHighlights.getOrNull(i)?.value ?: 0f

				val baseFill = when {
					!slice.enabled -> colors.panelBackground.copy(alpha = 0.86f * alpha)
					slice.active -> colors.selection.copy(alpha = 0.94f * alpha)
					else -> colors.panelElevated.copy(alpha = 0.94f * alpha)
				}
				val fillColor = if (hoverT > 0.001f && slice.enabled) {
					androidx.compose.ui.graphics.lerp(baseFill, colors.accent.copy(alpha = 0.96f * alpha), hoverT)
				} else {
					baseFill
				}

				val wedgePath = Path().apply {
					arcTo(outerRect, startAngle, stepDeg, forceMoveTo = true)
					arcTo(innerRect, startAngle + stepDeg, -stepDeg, forceMoveTo = false)
					close()
				}
				drawPath(path = wedgePath, color = fillColor)

				// Active indicator arc along outer rim (no decorative dot).
				if (slice.active && hoverT < 0.5f) {
					drawArc(
						color = colors.accent.copy(alpha = 0.95f * alpha),
						startAngle = startAngle + 2f,
						sweepAngle = stepDeg - 4f,
						useCenter = false,
						topLeft = outerRect.topLeft,
						size = outerRect.size,
						style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Butt),
					)
				}

				// Slice radial divider and perimeter stroke.
				drawPath(
					path = wedgePath,
					color = if (hoverT > 0.5f) colors.accentHover.copy(alpha = alpha) else colors.border.copy(alpha = 0.9f * alpha),
					style = Stroke(width = 1.dp.toPx()),
				)

				// Slice label centered at polar midpoint of wedge.
				val midRad = ((startAngle + stepDeg * 0.5f) * PI / 180.0)
				val labelRadius = (innerRadiusPx + outerRadiusPx) * 0.52f
				val labelCenter = Offset(
					x = clampedCenter.x + (cos(midRad) * labelRadius).toFloat(),
					y = clampedCenter.y + (sin(midRad) * labelRadius).toFloat(),
				)
				val labelColor = when {
					!slice.enabled -> colors.textDisabled.copy(alpha = alpha)
					hoverT > 0.5f -> colors.accentText.copy(alpha = alpha)
					slice.active -> colors.selectionText.copy(alpha = alpha)
					else -> colors.textPrimary.copy(alpha = alpha)
				}
				val labelStyle = typography.header.copy(
					color = labelColor,
					fontWeight = if (hoverT > 0.5f || slice.active) FontWeight.SemiBold else FontWeight.Medium,
				)
				val layout = textMeasurer.measure(slice.label, style = labelStyle)
				drawText(
					textLayoutResult = layout,
					topLeft = Offset(
						x = labelCenter.x - layout.size.width * 0.5f,
						y = labelCenter.y - layout.size.height * 0.5f,
					),
				)
			}

			// Center deadzone hub.
			drawCircle(
				color = colors.panelBackground.copy(alpha = 0.96f * alpha),
				radius = innerRadiusPx,
				center = clampedCenter,
			)
			drawCircle(
				color = if (menu.hoveredIndex >= 0) colors.accent.copy(alpha = 0.9f * alpha) else colors.borderHover.copy(alpha = 0.9f * alpha),
				radius = innerRadiusPx,
				center = clampedCenter,
				style = Stroke(width = 1.25.dp.toPx()),
			)

			// Subtle directional pointer arc on the hub rim pointing toward the hovered slice.
			if (menu.hoveredIndex in 0 until count) {
				val dirStart = startOfSlice0 + menu.hoveredIndex * stepDeg + stepDeg * 0.2f
				drawArc(
					color = colors.accent.copy(alpha = alpha),
					startAngle = dirStart,
					sweepAngle = stepDeg * 0.6f,
					useCenter = false,
					topLeft = innerRect.topLeft,
					size = innerRect.size,
					style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
				)
			}

			// Short center title inside the hub.
			val titleLayout = textMeasurer.measure(
				text = title,
				style = typography.captionSmall.copy(color = colors.textMuted.copy(alpha = alpha)),
			)
			drawText(
				textLayoutResult = titleLayout,
				topLeft = Offset(
					x = clampedCenter.x - titleLayout.size.width * 0.5f,
					y = clampedCenter.y - titleLayout.size.height * 0.5f,
				),
			)
		}
	}
}
