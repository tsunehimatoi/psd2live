package io.github.psd2live.ui.imgui.kit

import imgui.ImGui

/**
 * Callbacks bridging a continuous UI interaction (slider drag, transform drag, brush stroke) to
 * the hot preview channel and the cold undo/history channel.
 *
 * Guarantees strictly **1** history commit node per completed gesture, even across 120Hz drags.
 */
interface GestureListener {
	fun onGestureStart(gestureId: String)
	fun onGesturePreview(gestureId: String) {}
	fun onGestureCommit(gestureId: String)
	fun onGestureCancel(gestureId: String) {}
}

/**
 * Pure state machine for [GestureGuard], testable without an ImGui context.
 */
class GestureGuardState(private val listener: GestureListener) {
	var activeGestureId: String? = null
		private set

	val isActive: Boolean
		get() = activeGestureId != null

	/** Starts a gesture if none is active, or transitions cleanly if switching IDs. */
	fun begin(gestureId: String) {
		if (activeGestureId == gestureId) return
		if (activeGestureId != null) {
			cancel()
		}
		activeGestureId = gestureId
		listener.onGestureStart(gestureId)
	}

	/** Records a live preview update while [gestureId] is active (hot path only, no history). */
	fun update(gestureId: String) {
		if (activeGestureId != gestureId) {
			begin(gestureId)
		}
		listener.onGesturePreview(gestureId)
	}

	/** Commits the active gesture once and clears state. */
	fun commit(gestureId: String) {
		if (activeGestureId != gestureId) return
		activeGestureId = null
		listener.onGestureCommit(gestureId)
	}

	/** Cancels any active gesture without creating a history node. */
	fun cancel() {
		val current = activeGestureId ?: return
		activeGestureId = null
		listener.onGestureCancel(current)
	}
}

/**
 * Atomic undo guard wrapping Dear ImGui items (`isItemActivated()` / `isItemDeactivatedAfterEdit()`)
 * and custom `ImDrawList` drags so a continuous interaction produces exactly one undo step.
 */
class GestureGuard(listener: GestureListener) {
	val state = GestureGuardState(listener)

	/**
	 * Call immediately after submitting an ImGui editable widget (`dragFloat`, `sliderFloat`,
	 * `inputText`, `colorEdit4`, etc.).
	 */
	fun wrapLastItem(gestureId: String, valueChangedThisFrame: Boolean) {
		if (ImGui.isItemActivated()) {
			state.begin(gestureId)
		}
		if (valueChangedThisFrame && ImGui.isItemActive()) {
			state.update(gestureId)
		}
		if (ImGui.isItemDeactivatedAfterEdit()) {
			state.commit(gestureId)
		} else if (state.activeGestureId == gestureId && !ImGui.isItemActive()) {
			// Deactivated without edit (e.g., Esc pressed or cancelled)
			state.cancel()
		}
	}

	/** Explicit begin for custom `ImDrawList` widgets (e.g. [ParameterSliderRow]). */
	fun beginCustom(gestureId: String) = state.begin(gestureId)

	/** Explicit preview update for custom `ImDrawList` widgets. */
	fun updateCustom(gestureId: String) = state.update(gestureId)

	/** Explicit commit for custom `ImDrawList` widgets. */
	fun commitCustom(gestureId: String) = state.commit(gestureId)

	/** Explicit cancel for custom `ImDrawList` widgets. */
	fun cancelCustom() = state.cancel()
}
