package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import imgui.flag.ImGuiKey
import io.github.psd2live.ui.imgui.platform.HostPlatform
import io.github.psd2live.ui.state.KeyBinding
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutKind
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.parseKeyBinding

/** Current focus ownership used to guard scoped shortcuts (`CANVAS` / `TIMELINE`). */
enum class ShortcutFocusContext {
	APP_ONLY,
	CANVAS,
	TIMELINE,
}

/**
 * Pure chord snapshot for ImGui shortcut evaluation, decoupled from live ImGui static state so unit
 * tests can verify exact modifier matching, `wantTextInput` blocking, and scope precedence.
 */
data class ImKeyChordInput(
	val keyToken: String,
	val ctrl: Boolean = false,
	val shift: Boolean = false,
	val alt: Boolean = false,
) {
	fun toKeyBinding(): KeyBinding? {
		val prefix = buildString {
			if (ctrl) append("Ctrl+")
			if (shift) append("Shift+")
			if (alt) append("Alt+")
		}
		return parseKeyBinding("$prefix$keyToken")
	}
}

/**
 * Adapter bridging `ShortcutRegistry` (`Keymap`, `ShortcutScope`, `ShortcutAction`) to Dear ImGui.
 *
 * Enforces the design rules:
 * - Global `APP` bindings fire first unless `io.wantTextInput` is active and the chord has no primary modifier
 *   (or text input owns non-shortcut typing).
 * - `CANVAS` and `TIMELINE` bindings are strictly inhibited whenever `io.wantTextInput` is `true`
 *   or focus does not belong to that scope.
 */
object ShortcutRegistryAdapter {

	/** Canonical key token table matching `KeyBinding.kt`'s `NAME_TO_KEY`. */
	val IMGUI_KEY_TOKENS: List<Pair<Int, String>> = listOf(
		ImGuiKey.A to "A", ImGuiKey.B to "B", ImGuiKey.C to "C", ImGuiKey.D to "D",
		ImGuiKey.E to "E", ImGuiKey.F to "F", ImGuiKey.G to "G", ImGuiKey.H to "H",
		ImGuiKey.I to "I", ImGuiKey.J to "J", ImGuiKey.K to "K", ImGuiKey.L to "L",
		ImGuiKey.M to "M", ImGuiKey.N to "N", ImGuiKey.O to "O", ImGuiKey.P to "P",
		ImGuiKey.Q to "Q", ImGuiKey.R to "R", ImGuiKey.S to "S", ImGuiKey.T to "T",
		ImGuiKey.U to "U", ImGuiKey.V to "V", ImGuiKey.W to "W", ImGuiKey.X to "X",
		ImGuiKey.Y to "Y", ImGuiKey.Z to "Z",
		ImGuiKey._0 to "0", ImGuiKey._1 to "1", ImGuiKey._2 to "2", ImGuiKey._3 to "3",
		ImGuiKey._4 to "4", ImGuiKey._5 to "5", ImGuiKey._6 to "6", ImGuiKey._7 to "7",
		ImGuiKey._8 to "8", ImGuiKey._9 to "9",
		ImGuiKey.F1 to "F1", ImGuiKey.F2 to "F2", ImGuiKey.F3 to "F3", ImGuiKey.F4 to "F4",
		ImGuiKey.F5 to "F5", ImGuiKey.F6 to "F6", ImGuiKey.F7 to "F7", ImGuiKey.F8 to "F8",
		ImGuiKey.F9 to "F9", ImGuiKey.F10 to "F10", ImGuiKey.F11 to "F11", ImGuiKey.F12 to "F12",
		ImGuiKey.Tab to "Tab",
		ImGuiKey.Enter to "Enter",
		ImGuiKey.KeypadEnter to "NumPadEnter",
		ImGuiKey.Escape to "Esc",
		ImGuiKey.Delete to "Del",
		ImGuiKey.Backspace to "Backspace",
		ImGuiKey.Space to "Space",
		ImGuiKey.Home to "Home",
		ImGuiKey.End to "End",
		ImGuiKey.PageUp to "PageUp",
		ImGuiKey.PageDown to "PageDown",
		ImGuiKey.Insert to "Insert",
		ImGuiKey.LeftBracket to "[",
		ImGuiKey.RightBracket to "]",
		ImGuiKey.Minus to "-",
		ImGuiKey.Equal to "=",
		ImGuiKey.Comma to ",",
		ImGuiKey.Period to ".",
		ImGuiKey.Slash to "/",
		ImGuiKey.Backslash to "\\",
		ImGuiKey.Semicolon to ";",
		ImGuiKey.Apostrophe to "'",
		ImGuiKey.GraveAccent to "`",
		ImGuiKey.LeftArrow to "Left",
		ImGuiKey.RightArrow to "Right",
		ImGuiKey.UpArrow to "Up",
		ImGuiKey.DownArrow to "Down",
		ImGuiKey.Keypad0 to "NumPad0", ImGuiKey.Keypad1 to "NumPad1", ImGuiKey.Keypad2 to "NumPad2",
		ImGuiKey.Keypad3 to "NumPad3", ImGuiKey.Keypad4 to "NumPad4", ImGuiKey.Keypad5 to "NumPad5",
		ImGuiKey.Keypad6 to "NumPad6", ImGuiKey.Keypad7 to "NumPad7", ImGuiKey.Keypad8 to "NumPad8",
		ImGuiKey.Keypad9 to "NumPad9",
		ImGuiKey.KeypadAdd to "NumPadAdd",
		ImGuiKey.KeypadSubtract to "NumPadSubtract",
		ImGuiKey.KeypadMultiply to "NumPadMultiply",
		ImGuiKey.KeypadDivide to "NumPadDivide",
		ImGuiKey.KeypadDecimal to "NumPadDot",
	)

	/**
	 * Pure matcher verifying `wantTextInput` and scope focus before resolving an action in [keymap].
	 */
	fun resolvePressedAction(
		keymap: Keymap,
		input: ImKeyChordInput,
		wantTextInput: Boolean,
		focusContext: ShortcutFocusContext,
	): ShortcutAction? {
		val binding = input.toKeyBinding() ?: return null
		// When typing into a text box, suppress bare / text-editing shortcuts; only allow Ctrl/Cmd+ chords
		// (except text clipboard keys Ctrl+A/C/V/X/Z/Y which belong to the InputText widget itself).
		if (wantTextInput) {
			if (!binding.ctrl) return null
			val textEditKey = input.keyToken in setOf("A", "C", "V", "X", "Z", "Y") && !binding.shift && !binding.alt
			if (textEditKey) return null
		}

		// 1. APP scope runs first
		keymap.match(binding, ShortcutScope.APP)?.let { return it }

		// 2. Scoped shortcuts run only when text input does not own keyboard and scope has focus
		if (wantTextInput) return null
		return when (focusContext) {
			ShortcutFocusContext.CANVAS -> keymap.match(binding, ShortcutScope.CANVAS)
			ShortcutFocusContext.TIMELINE -> keymap.match(binding, ShortcutScope.TIMELINE)
			ShortcutFocusContext.APP_ONLY -> null
		}
	}

	/** Polls ImGui pressed keys this frame and returns all triggered command actions in priority order. */
	fun pollPressedActions(
		keymap: Keymap,
		focusContext: ShortcutFocusContext,
	): List<ShortcutAction> {
		val io = ImGui.getIO()
		val wantText = io.wantTextInput
		val primaryCtrl = if (HostPlatform.current == HostPlatform.MACOS) {
			io.keyCtrl || io.keySuper
		} else {
			io.keyCtrl
		}
		val shift = io.keyShift
		val alt = io.keyAlt

		val triggered = ArrayList<ShortcutAction>(2)
		for ((imKey, token) in IMGUI_KEY_TOKENS) {
			if (!ImGui.isKeyPressed(imKey, false)) continue
			val action = resolvePressedAction(
				keymap = keymap,
				input = ImKeyChordInput(token, primaryCtrl, shift, alt),
				wantTextInput = wantText,
				focusContext = focusContext,
			) ?: continue
			if (action.kind == ShortcutKind.COMMAND) {
				triggered += action
			}
		}
		return triggered
	}

	/** Returns true while a `HOLD`-kind shortcut action (such as `TEMPORARY_SELECT`) is held down. */
	fun isActionHeld(
		keymap: Keymap,
		action: ShortcutAction,
		focusContext: ShortcutFocusContext,
	): Boolean {
		if (ImGui.getIO().wantTextInput) return false
		if (action.scope == ShortcutScope.CANVAS && focusContext != ShortcutFocusContext.CANVAS) return false
		if (action.scope == ShortcutScope.TIMELINE && focusContext != ShortcutFocusContext.TIMELINE) return false
		val io = ImGui.getIO()
		val primaryCtrl = if (HostPlatform.current == HostPlatform.MACOS) io.keyCtrl || io.keySuper else io.keyCtrl
		for (binding in keymap.bindingsFor(action)) {
			if (binding.mouse != null) continue
			if (binding.ctrl != primaryCtrl || binding.shift != io.keyShift || binding.alt != io.keyAlt) continue
			val token = binding.format().substringAfterLast('+')
			val imKey = IMGUI_KEY_TOKENS.firstOrNull { it.second == token }?.first ?: continue
			if (ImGui.isKeyDown(imKey)) return true
		}
		return false
	}
}
