/** Controller for keyboard shortcut recording, keymap presets, and workspace tab management. */
package io.github.psd2live.ui.state

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import io.github.psd2live.i18n.tr
import java.util.UUID

/** Keyboard shortcut recording and workspace tab management controller extracted from [PSD2LiveViewModel]. */
internal class KeymapAndWorkspaceController(private val vm: PSD2LiveViewModel) {

	fun beginKeyCapture(action: ShortcutAction, index: Int) {
		vm.mutateState { it.copy(keyCapture = KeyCapture(action, index)) }
	}

	fun cancelKeyCapture() {
		vm.mutateState { it.copy(keyCapture = null) }
	}

	fun captureKeyEvent(event: KeyEvent) {
		if (vm._state.value.keyCapture == null) return
		if (event.key == Key.Escape) {
			cancelKeyCapture()
			return
		}
		if (isModifierKey(event.key)) return
		captureBinding(keyBindingOf(event))
	}

	fun captureBinding(binding: KeyBinding) {
		val capture = vm._state.value.keyCapture ?: return
		val check = vm._state.value.keymap.validateCapture(capture.action, capture.index, binding)
		if (check != CaptureCheck.Ok) {
			vm.mutateState { it.copy(keyCapture = capture.copy(feedback = check)) }
			return
		}
		val updated = vm._state.value.keymap.bindingsFor(capture.action).toMutableList()
		if (capture.index < updated.size) updated[capture.index] = binding else updated.add(binding)
		applyBindings(capture.action, updated)
		cancelKeyCapture()
	}

	fun removeKeyBinding(action: ShortcutAction, index: Int) {
		val updated = vm._state.value.keymap.bindingsFor(action).toMutableList()
		if (index !in updated.indices) return
		updated.removeAt(index)
		applyBindings(action, updated)
		if (vm._state.value.keyCapture?.action == action) cancelKeyCapture()
	}

	fun resetKeyBinding(action: ShortcutAction) {
		AppSettings.removeKeymapOverride(action)
		vm.mutateState { it.copy(keymap = loadPersistedKeymap()) }
	}

	fun applyKeymapPreset(preset: KeymapPreset) {
		if (vm._state.value.keymapPreset == preset) return
		AppSettings.clearKeymap()
		AppSettings.keymapPreset = preset
		vm.mutateState {
			it.copy(keymapPreset = preset, keymap = Keymap.of(preset), keyCapture = null)
		}
	}

	fun resetKeymap() {
		AppSettings.clearKeymap()
		vm.mutateState {
			it.copy(keymapPreset = KeymapPreset.PHOTOSHOP, keymap = Keymap.DEFAULT, keyCapture = null)
		}
	}

	private fun applyBindings(action: ShortcutAction, bindings: List<KeyBinding>) {
		val preset = vm._state.value.keymapPreset
		if (bindings == Keymap.of(preset).bindingsFor(action)) AppSettings.removeKeymapOverride(action)
		else AppSettings.putKeymapOverride(action, bindings)
		vm.mutateState { it.copy(keymap = loadPersistedKeymap()) }
	}

	fun setActiveWorkspace(id: String) {
		vm.leaveStartPage()
		if (vm._state.value.workspaceEditBusy) return
		val before = vm._state.value
		if (before.activeWorkspaceId == id || before.workspaces.none { it.id == id }) return
		val cameras = vm.takePendingCameras(before, before.activeWorkspace.id)
		var changed = false
		vm.mutateState { current ->
			val target = current.workspaces.firstOrNull { it.id == id } ?: return@mutateState current
			if (current.activeWorkspaceId == id) current
			else {
				changed = true
				if (target.canvases.none { it.mode == CanvasMode.PREVIEW && it.id !in target.hiddenModules }) {
					vm.pointerActive = false
					vm.stopProcessMotion()
				}
				with(vm) { current.withPendingCameras(current.activeWorkspace.id, cameras) }.copy(activeWorkspaceId = id)
			}
		}
		if (changed && vm._state.value.previewLive) vm.ensureSdkSessionLoaded()
	}

	fun addWorkspace(preset: WorkspacePreset = WorkspacePreset.EDIT): String {
		val current = vm._state.value
		val title = preset.title()
		val taken = current.workspaces.map { it.displayName() }.toSet()
		val name = if (title !in taken) "" else
			generateSequence(2) { it + 1 }.map { "$title $it" }.first { it !in taken }
		val workspace = presetEditorWorkspace(UUID.randomUUID().toString(), preset, name)
		vm.mutateState { it.copy(workspaces = it.workspaces + workspace) }
		setActiveWorkspace(workspace.id)
		return workspace.id
	}

	fun openWorkspacePreset(preset: WorkspacePreset) {
		val existing = vm._state.value.workspaces.firstOrNull { it.preset == preset }
		if (existing != null) setActiveWorkspace(existing.id) else addWorkspace(preset)
	}

	fun duplicateWorkspace(id: String = vm._state.value.activeWorkspace.id): String {
		vm.leaveStartPage()
		val source = vm._state.value.workspaces.firstOrNull { it.id == id } ?: return addWorkspace()
		val workspace = source.copy(
			id = UUID.randomUUID().toString(),
			name = tr("workspace.copy", source.displayName()),
			placeModules = emptyList(),
		)
		vm.mutateState { it.copy(workspaces = it.workspaces + workspace, activeWorkspaceId = workspace.id) }
		vm.persistAuthoredPose()
		return workspace.id
	}

	fun closeWorkspace(id: String) = closeWorkspaces(listOf(id))

	fun closeOtherWorkspaces(id: String) =
		closeWorkspaces(vm._state.value.workspaces.map { it.id }.filter { it != id })

	fun closeWorkspacesToRight(id: String) {
		val ids = vm._state.value.workspaces.map { it.id }
		val index = ids.indexOf(id)
		if (index >= 0) closeWorkspaces(ids.drop(index + 1))
	}

	fun closeWorkspaces(ids: Collection<String>) {
		val current = vm._state.value
		val closing = current.workspaces.filter { it.id in ids }
		if (closing.isEmpty()) return
		if (closing.size >= current.workspaces.size) {
			vm.mutateState { it.copy(statusText = tr("status.workspaceLast")) }
			return
		}
		val closingIds = closing.map { it.id }.toSet()
		synchronized(vm.canvasEditors) { vm.canvasEditors.filterKeys { it.first in closingIds } }.forEach { (key, editor) ->
			editor.commitSkeletonDraft()
			synchronized(vm.canvasEditors) { vm.canvasEditors.remove(key) }?.resetPaintSession()
		}
		val remaining = current.workspaces.filterNot { it.id in closingIds }
		val next = if (current.activeWorkspaceId !in closingIds) remaining.first { it.id == current.activeWorkspaceId } else {
			val index = current.workspaces.indexOfFirst { it.id == current.activeWorkspaceId }
			current.workspaces.take(index).lastOrNull { it.id !in closingIds }
				?: current.workspaces.drop(index + 1).firstOrNull { it.id !in closingIds }
				?: remaining.first()
		}
		vm.mutateState {
			it.copy(
				workspaces = remaining,
				activeWorkspaceId = next.id,
				statusText = if (closing.size == 1) tr("status.workspaceClosed", closing.single().displayName())
				else tr("status.workspacesClosed", closing.size),
			)
		}
		if (vm._state.value.previewLive) vm.ensureSdkSessionLoaded()
		else {
			vm.pointerActive = false
			vm.stopProcessMotion()
		}
	}

	fun moveWorkspace(id: String, toIndex: Int) {
		vm.mutateState { current ->
			val from = current.workspaces.indexOfFirst { it.id == id }
			val to = toIndex.coerceIn(0, current.workspaces.lastIndex)
			if (from < 0 || from == to) current
			else {
				val reordered = current.workspaces.toMutableList()
				reordered.add(to, reordered.removeAt(from))
				current.copy(workspaces = reordered)
			}
		}
	}

	fun renameWorkspace(id: String, name: String) {
		val trimmed = name.trim()
		vm.mutateState { current ->
			val target = current.workspaces.firstOrNull { it.id == id } ?: return@mutateState current
			if (target.name == trimmed) current
			else current.updateWorkspace(id) { it.copy(name = trimmed) }
		}
	}

	fun cycleWorkspace(delta: Int) {
		val workspaces = vm._state.value.workspaces
		if (workspaces.size < 2) return
		val index = workspaces.indexOfFirst { it.id == vm._state.value.activeWorkspaceId }.coerceAtLeast(0)
		val next = ((index + delta) % workspaces.size + workspaces.size) % workspaces.size
		setActiveWorkspace(workspaces[next].id)
	}

	fun activateWorkspaceByIndex(index: Int) {
		vm._state.value.workspaces.getOrNull(index)?.let { setActiveWorkspace(it.id) }
	}

	fun focusCanvas(canvasId: String) {
		vm.mutateState { current ->
			val workspace = current.activeWorkspace
			if (workspace.activeCanvasId == canvasId || workspace.canvases.none { it.id == canvasId }) current
			else current.updateActiveWorkspace { it.copy(activeCanvasId = canvasId) }
		}
	}
}
