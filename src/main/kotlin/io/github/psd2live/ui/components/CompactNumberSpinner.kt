/** Compact numeric stepper and zero-churn composited-hole monospace value labels. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.LiveCompositedHole
import io.github.psd2live.ui.views.SkiaMonoValuePainter
import io.github.psd2live.ui.views.rememberWindowGpu
import io.github.psd2live.ui.views.toSkiaArgb
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.Rect as SkiaRect

internal val compactLiveHoleSeq = AtomicLong(0L)

/**
 * Non-snapshot live float holder for zero-Compose-churn slider/readout dragging.
 * In composited GPU mode, [update] writes plain volatile fields and requests a compositor redraw without
 * touching Compose snapshot state; in software/non-composited fallback mode, [fallbackVersion] increments
 * so Compose redraws the local draft smoothly until release.
 */
internal class LiveFloatDraft(initial: Float = 0f) {
	@Volatile var active: Boolean = false
	@Volatile var value: Float = initial
	var fallbackVersion by mutableIntStateOf(0)
		private set

	fun begin(initialValue: Float, composited: Boolean) {
		active = true
		value = initialValue
		if (!composited) fallbackVersion++
	}

	fun update(nextValue: Float, composited: Boolean) {
		value = nextValue
		if (!composited) fallbackVersion++
	}

	fun end(composited: Boolean): Float {
		val finalValue = value
		active = false
		if (!composited) fallbackVersion++
		return finalValue
	}

	fun currentOr(committed: Float): Float = if (active) value else committed
}

private class MonoLabelSkiaResources(
	fontSizeSp: Float,
	decimals: Int,
	suffix: String,
	alignEnd: Boolean,
) : AutoCloseable {
	val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	val painter = SkiaMonoValuePainter(fontSizeSp, decimals, suffix, alignEnd)

	override fun close() {
		painter.close()
		bgPaint.close()
	}
}

/** Monospace numeric readout that updates inside a [LiveCompositedHole] with zero Compose recomposition. */
@Composable
internal fun LiveMonoValueLabel(
	value: () -> Float,
	backgroundColor: Color,
	modifier: Modifier = Modifier,
	decimals: Int = 2,
	suffix: String = "",
	fontSizeSp: Float = 10f,
	color: Color = LocalToolColors.current.textPrimary,
	alignEnd: Boolean = true,
	xPadDp: Dp = 0.dp,
	fallbackVersion: Int = 0,
) {
	val windowGpu = rememberWindowGpu()
	val composited = windowGpu != null && windowGpu.composited.value
	val currentValue by rememberUpdatedState(value)
	val bgArgb = backgroundColor.toSkiaArgb()
	val fgArgb = color.toSkiaArgb()
	if (composited) {
		val holeViewId = remember { "~monolbl@${compactLiveHoleSeq.incrementAndGet()}" }
		val resources = remember(fontSizeSp, decimals, suffix, alignEnd) {
			MonoLabelSkiaResources(fontSizeSp, decimals, suffix, alignEnd)
		}
		LiveCompositedHole(
			modifier = modifier,
			gpu = windowGpu,
			viewId = holeViewId,
			enabled = true,
			closeables = resources,
			onFallbackDraw = {
				@Suppress("UNUSED_EXPRESSION")
				fallbackVersion
				drawIntoCanvas { canvas ->
					resources.painter.draw(
						canvas = canvas.skiaCanvas,
						value = currentValue(),
						colorArgb = fgArgb,
						xPadPx = xPadDp.value * density,
						widthPx = size.width,
						heightPx = size.height,
						density = density,
						fontScale = fontScale,
					)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				resources.bgPaint.color = bgArgb
				canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
				resources.painter.draw(
					canvas = canvas,
					value = currentValue(),
					colorArgb = fgArgb,
					xPadPx = xPadDp.value * d,
					widthPx = w,
					heightPx = h,
					density = d,
					fontScale = fs,
				)
			},
		)
	} else {
		@Suppress("UNUSED_EXPRESSION")
		fallbackVersion
		val v = currentValue()
		val core = if (!v.isFinite()) "—" else if (decimals == 0) v.roundToInt().toString() else "%.${decimals}f".format(v)
		val text = if (suffix.isEmpty()) core else core + suffix
		Text(
			text = text,
			color = color,
			style = LocalToolTypography.current.monoSmall.copy(fontSize = fontSizeSp.sp),
			textAlign = if (alignEnd) TextAlign.End else TextAlign.Start,
			maxLines = 1,
			modifier = modifier,
		)
	}
}

/** Practical Compact Number Stepper */
@Composable
fun CompactNumberSpinner(
	value: Double,
	onValueChange: (Double) -> Unit,
	modifier: Modifier = Modifier,
	min: Double = 0.0,
	max: Double = 100000.0,
	step: Double = 1.0,
	decimals: Int = 0,
	unit: String = "",
	enabled: Boolean = true,
	height: Dp = 24.dp,
	/**
	 * Brackets one editing session. Keystrokes inside a session collapse into a single history commit
	 * instead of one per keystroke; the caller pairs the two with a token of its own.
	 */
	onEditStart: () -> Unit = {},
	onEditEnd: () -> Unit = {},
	/** Optional live value provider painted via [LiveCompositedHole] while unfocused (zero Compose churn during paired slider drag). */
	liveValue: (() -> Double)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val windowGpu = if (liveValue != null) rememberWindowGpu() else null
	val useLiveHole = liveValue != null && windowGpu != null && windowGpu.composited.value
	val formatted = if (decimals == 0) value.toLong().toString() else "%.${decimals}f".format(value)

	val textFieldState = remember { TextFieldState(initialText = formatted) }
	var syncedText by remember { mutableStateOf(formatted) }
	var editing by remember { mutableStateOf(false) }
	var textFieldActive by remember { mutableStateOf(false) }
	val currentOnValueChange by rememberUpdatedState(onValueChange)
	val currentOnEditStart by rememberUpdatedState(onEditStart)
	val currentOnEditEnd by rememberUpdatedState(onEditEnd)
	val currentMin by rememberUpdatedState(min)
	val currentMax by rememberUpdatedState(max)

	LaunchedEffect(formatted) {
		val currentText = textFieldState.text.toString()
		val sameNumeric = editing && currentText.toDoubleOrNull()?.let { it.coerceIn(currentMin, currentMax) == value } == true
		if (!sameNumeric && currentText != formatted) {
			syncedText = formatted
			textFieldState.setTextAndPlaceCursorAtEnd(formatted)
		}
	}
	LaunchedEffect(textFieldState) {
		snapshotFlow { textFieldState.text.toString() }.collect { input ->
			if (input == syncedText) return@collect
			syncedText = input
			if (!editing) {
				editing = true
				currentOnEditStart()
			}
			input.toDoubleOrNull()?.let { num ->
				currentOnValueChange(num.coerceIn(currentMin, currentMax))
			}
		}
	}
	// The session has to end even when the user never leaves the field, because ending it is what writes
	// the history node. A pause this long is the end of the edit as far as history is concerned; typing
	// restarts it, so a pause mid-number can split one edit into two nodes. That is the deliberate trade:
	// the alternative is leaving an abandoned session open forever.
	LaunchedEffect(syncedText, editing) {
		if (!editing) return@LaunchedEffect
		delay(EDIT_SETTLE_MILLIS)
		editing = false
		currentOnEditEnd()
	}
	// Leaving the composition mid-edit — switching tabs, closing a panel — ends the session too.
	DisposableEffect(Unit) { onDispose { if (editing) currentOnEditEnd() } }

	Row(
		modifier = modifier
			.height(height)
			.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
			.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(Corners.Control)),
		verticalAlignment = Alignment.CenterVertically,
	) {
		if (useLiveHole && !textFieldActive) {
			val liveProvider by rememberUpdatedState(liveValue)
			val holeViewId = remember { "~spin@${compactLiveHoleSeq.incrementAndGet()}" }
			val resources = remember(decimals) { MonoLabelSkiaResources(11f, decimals, "", alignEnd = true) }
			val inputBgArgb = colors.inputBackground.toSkiaArgb()
			val textColorArgb = (if (enabled) colors.textPrimary else colors.textDisabled).toSkiaArgb()
			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxHeight()
					.padding(horizontal = 2.dp, vertical = 1.dp)
					.onFocusChanged { if (it.isFocused && enabled) textFieldActive = true }
					.focusable(enabled)
					.pointerHoverIcon(if (enabled) PointerIcon.Text else PointerIcon.Default)
					.pointerInput(enabled) {
						if (enabled) detectTapGestures(onPress = { textFieldActive = true })
					},
			) {
				LiveCompositedHole(
					modifier = Modifier.fillMaxSize(),
					gpu = windowGpu,
					viewId = holeViewId,
					enabled = true,
					closeables = resources,
					onFallbackDraw = {
						drawIntoCanvas { canvas ->
							resources.painter.draw(
								canvas = canvas.skiaCanvas,
								value = liveProvider.invoke().toFloat(),
								colorArgb = textColorArgb,
								xPadPx = 2f * density,
								widthPx = size.width,
								heightPx = size.height,
								density = density,
								fontScale = fontScale,
							)
						}
					},
					onSkiaDraw = { canvas, w, h, d, fs ->
						resources.bgPaint.color = inputBgArgb
						canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
						resources.painter.draw(
							canvas = canvas,
							value = liveProvider.invoke().toFloat(),
							colorArgb = textColorArgb,
							xPadPx = 2f * d,
							widthPx = w,
							heightPx = h,
							density = d,
							fontScale = fs,
						)
					},
				)
			}
		} else {
			val focusRequester = remember { FocusRequester() }
			if (useLiveHole) {
				LaunchedEffect(Unit) {
					focusRequester.requestFocus()
				}
			}
			BasicTextField(
				state = textFieldState,
				modifier = Modifier
					.weight(1f)
					.padding(horizontal = 4.dp)
					.then(if (useLiveHole) Modifier.focusRequester(focusRequester) else Modifier)
					.onFocusChanged { focus ->
						if (!focus.isFocused) {
							if (editing) {
								editing = false
								currentOnEditEnd()
							}
							if (useLiveHole) textFieldActive = false
						}
					},
				textStyle = typography.mono.copy(
					color = if (enabled) colors.textPrimary else colors.textDisabled,
					fontSize = 11.sp,
					textAlign = TextAlign.Right,
				),
				cursorBrush = SolidColor(colors.accent),
				lineLimits = TextFieldLineLimits.SingleLine,
				enabled = enabled,
			)
		}
		if (unit.isNotEmpty()) {
			Text(
				text = unit,
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.textMuted,
				modifier = Modifier.padding(end = 4.dp),
			)
		}
		// Compact step buttons
		Column(
			modifier = Modifier
				.fillMaxHeight()
				.width(14.dp)
				.border(BorderStroke(1.dp, colors.border)),
		) {
			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxWidth()
					.background(colors.controlBackground)
					.clickable(enabled = enabled) {
						// A click is a whole session on its own: it never takes focus, so nothing
						// would ever blur to end it, and the change has to be recorded here.
						val next = (value + step).coerceIn(min, max)
						onValueChange(next)
						onEditEnd()
					},
				contentAlignment = Alignment.Center,
			) {
				IconChevron(expanded = false, modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxWidth()
					.background(colors.controlBackground)
					.clickable(enabled = enabled) {
						val next = (value - step).coerceIn(min, max)
						onValueChange(next)
						onEditEnd()
					},
				contentAlignment = Alignment.Center,
			) {
				IconChevron(expanded = true, modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
		}
	}
}
