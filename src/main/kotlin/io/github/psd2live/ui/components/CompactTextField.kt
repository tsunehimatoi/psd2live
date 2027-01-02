/** Compact single-line text field backed by Compose 1.13 TextFieldState with session-based undo grouping. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlinx.coroutines.delay

/** Quiet period that ends an abandoned field session; see CompactNumberSpinner. */
internal const val EDIT_SETTLE_MILLIS = 800L

/** Bounds [CompactTextField]'s queue of pending caller echoes while focused. */
private const val MAX_UNECHOED_EDITS = 64

/** Practical Compact Text Field */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CompactTextField(
	value: String,
	onValueChange: (String) -> Unit,
	modifier: Modifier = Modifier,
	placeholder: String = "",
	enabled: Boolean = true,
	isMono: Boolean = false,
	onCommit: (() -> Unit)? = null,
	leadingIcon: (@Composable () -> Unit)? = null,
	trailingIcon: (@Composable () -> Unit)? = null,
	height: Dp = 24.dp,
	/** Brackets one editing session; see the note on [CompactNumberSpinner]'s identically named pair. */
	onEditStart: () -> Unit = {},
	onEditEnd: () -> Unit = {},
	/** When true, focusing the field selects the whole value so typing replaces it. */
	selectAllOnFocus: Boolean = false,
	/** When false, pauses while typing do not end the edit session (inline number editors). */
	endEditOnSettle: Boolean = true,
	/** Always called when the field loses focus, even if the value never changed. */
	onFocusLost: (() -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	var editing by remember { mutableStateOf(false) }
	val textFieldState = remember { TextFieldState(initialText = value) }
	// Texts sent through onValueChange that [value] has not echoed back yet. Matching incoming echoes
	// against this queue keeps fast typing / CJK IME preedit from being clobbered by stale async state
	// while still honoring genuine external mutations (undo/redo, selection switch, programmatic reset).
	val unechoed = remember { ArrayDeque<String>() }
	var syncedText by remember { mutableStateOf(value) }
	// The node reports unfocused as soon as it is attached. That is not a blur.
	var gainedFocus by remember { mutableStateOf(false) }
	val editorRegions = LocalInlineEditorRegions.current
	val currentOnValueChange by rememberUpdatedState(onValueChange)
	val currentOnEditStart by rememberUpdatedState(onEditStart)
	val currentOnEditEnd by rememberUpdatedState(onEditEnd)
	val currentOnCommit by rememberUpdatedState(onCommit)
	val currentOnFocusLost by rememberUpdatedState(onFocusLost)

	LaunchedEffect(value) {
		val echo = if (gainedFocus) unechoed.indexOf(value) else -1
		if (echo >= 0) {
			repeat(echo + 1) { unechoed.removeFirst() }
			return@LaunchedEffect
		}
		unechoed.clear()
		if (textFieldState.text.toString() != value) {
			syncedText = value
			textFieldState.setTextAndPlaceCursorAtEnd(value)
		} else {
			syncedText = value
		}
	}
	LaunchedEffect(textFieldState) {
		snapshotFlow { textFieldState.text.toString() }.collect { currentText ->
			if (currentText == syncedText) return@collect
			syncedText = currentText
			if (!editing) {
				editing = true
				currentOnEditStart()
			}
			if (unechoed.size >= MAX_UNECHOED_EDITS) unechoed.removeFirst()
			unechoed.addLast(currentText)
			currentOnValueChange(currentText)
		}
	}
	LaunchedEffect(syncedText, editing, endEditOnSettle) {
		if (!endEditOnSettle || !editing) return@LaunchedEffect
		delay(EDIT_SETTLE_MILLIS)
		editing = false
		currentOnEditEnd()
	}
	DisposableEffect(Unit) { onDispose { if (editing) currentOnEditEnd() } }

	val textStyle = if (isMono) typography.mono else typography.body

	BasicTextField(
		state = textFieldState,
		modifier = modifier
			.height(height)
			.then(
				if (editorRegions == null) Modifier else Modifier.onPointerEvent(
					PointerEventType.Press,
					pass = PointerEventPass.Initial,
				) {
					editorRegions.pressedInside = true
				},
			)
			.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
			.border(BorderStroke(1.dp, if (isHovered && enabled) colors.borderHover else colors.border), RoundedCornerShape(Corners.Control))
			.padding(horizontal = 6.dp)
			.onFocusChanged { focus ->
				if (focus.isFocused) {
					gainedFocus = true
					if (selectAllOnFocus) {
						textFieldState.edit { selectAll() }
					}
				} else if (gainedFocus) {
					gainedFocus = false
					unechoed.clear()
					if (editing) {
						editing = false
						currentOnEditEnd()
					}
					currentOnFocusLost?.invoke()
				}
			},
		enabled = enabled,
		textStyle = textStyle.copy(color = if (enabled) colors.textPrimary else colors.textDisabled, fontSize = 11.5.sp),
		cursorBrush = SolidColor(colors.accent),
		lineLimits = TextFieldLineLimits.SingleLine,
		keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
		// Enter is a confirm: it ends the session, which is what records the edit.
		onKeyboardAction = {
			if (editing) {
				editing = false
				currentOnEditEnd()
			}
			currentOnCommit?.invoke()
		},
		interactionSource = interactionSource,
		decorator = TextFieldDecorator { innerTextField ->
			Row(
				verticalAlignment = Alignment.CenterVertically,
				modifier = Modifier.fillMaxSize(),
			) {
				if (leadingIcon != null) {
					leadingIcon()
					Spacer(Modifier.width(4.dp))
				}
				Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
					if (textFieldState.text.isEmpty() && placeholder.isNotEmpty()) {
						Text(
							text = placeholder,
							style = textStyle.copy(fontSize = 11.5.sp),
							color = colors.textMuted,
							maxLines = 1,
						)
					}
					innerTextField()
				}
				if (trailingIcon != null) {
					Spacer(Modifier.width(4.dp))
					trailingIcon()
				}
			}
		},
	)
}
