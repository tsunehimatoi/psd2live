/** Coordinates swing authoring sessions, live gizmo preview frames, and swing mutations. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingPreset
import io.github.psd2live.application.WorkspaceExecution
import io.github.psd2live.application.WorkspaceSwingPort
import io.github.psd2live.application.WorkspaceSwingPreview
import io.github.psd2live.core.SwingCatalog
import io.github.psd2live.core.SwingGizmo
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.util.runBestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Swing authoring & live gizmo preview controller extracted from [PSD2LiveViewModel]. */
internal class SwingController(private val vm: PSD2LiveViewModel) {

	var swingSession by mutableStateOf<PSD2LiveViewModel.SwingSession?>(null)
		private set
	private var swingPlayer: Job? = null
	private var swingDraftJob: Job? = null
	var swingPreviewValues by mutableStateOf(emptyMap<ParameterId, Float>())
		private set

	fun beginSwing(targets: List<String>) {
		val state = vm._state.value
		if (state.previewModel == null) return
		if (targets.isEmpty() || state.workspaceEditBusy) return
		endSwing()
		vm.setCanvasMode(state.activeCanvas.id, CanvasMode.EDIT)
		if (vm.canvasEditor.placement != null) vm.canvasEditor.cancelPlacement()
		runSwingControl(
			"begin",
			buildJsonObject {
				put("targets", JsonArray(targets.map { JsonPrimitive(it) }))
				put("preset", SwingPreset.HAIR.name)
			},
		)
	}

	fun endSwing() {
		val session = swingSession
		swingDraftJob?.cancel()
		swingPlayer?.cancel()
		swingPlayer = null
		if (session != null) {
			vm.scope.launch {
				val state = vm.currentWorkspaceState() ?: return@launch
				runBestEffort("SwingController.cancelPreview") {
					vm.workspaceBackend?.controlSwingPreview(
						buildJsonObject {
							put("state", state)
							put("mode", "cancel")
							put("session_id", session.sessionId)
						},
						MutationAuthor.USER,
					)
				}
			}
			clearSwingProjection(session)
		}
		swingSession = null
	}

	fun updateSwing(draft: RigSwingEdit) {
		val session = swingSession ?: return
		session.draft = draft
		session.error = null
		session.motion = session.motion.coerceIn(0, draft.motions.size - 1)
		runSwingControl("update", buildJsonObject { put("draft", draft.toJson()) })
	}

	fun refreshSwingGizmo() {
		val session = swingSession ?: return
		val (puppet, prepared) = session.preview ?: return
		session.gizmo = SwingGizmo.of(puppet, prepared, values = vm.canvasPose(vm._state.value), motion = session.motion)
	}

	fun updateSwingSettings(settings: RigSwingEdit) {
		val draft = swingSession?.draft ?: return
		updateSwing(settings.copy(id = draft.id, name = draft.name, targets = draft.targets))
	}

	fun setSwingKinds(kinds: List<SwingKind>) {
		if (swingSession == null || kinds.isEmpty()) return
		runSwingControl("kinds", buildJsonObject { put("kinds", JsonArray(kinds.map { JsonPrimitive(it.name) })) })
	}

	fun setSwingSegments(motion: Int, segments: Int) {
		if (swingSession == null) return
		runSwingControl("segments", buildJsonObject { put("motion", motion); put("segments", segments) })
	}

	fun selectSwingMotion(motion: Int) {
		if (swingSession == null) return
		runSwingControl("select", buildJsonObject { put("motion", motion) })
	}

	fun setSwingPreset(preset: SwingPreset) {
		if (swingSession == null) return
		runSwingControl("preset", buildJsonObject { put("preset", preset.name) })
	}

	fun setSwingPhysicsEnabled(enabled: Boolean) {
		if (swingSession == null) return
		runSwingControl("physics", buildJsonObject { put("enabled", enabled) })
	}

	private fun runSwingControl(mode: String, fields: JsonObject = JsonObject(emptyMap())) {
		val port = vm.workspaceBackend as? WorkspaceSwingPort ?: return
		val session = swingSession
		val expected = if (mode == "begin") vm.workspaceBackend?.snapshot() else session?.expectation
		if (expected == null) return
		swingDraftJob?.cancel()
		val committing = mode == "commit"
		if (committing) {
			session?.busy = true
			vm.mutateState { it.copy(canvasEditBusy = true) }
		}
		swingDraftJob = vm.scope.launch {
			try {
				withContext(Dispatchers.Default + WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
					if (committing && session != null) {
						port.controlSwingPreview(
							buildJsonObject {
								put("state", expected.state)
								put("mode", "update")
								put("session_id", session.sessionId)
								put("draft", session.draft.toJson())
							},
							MutationAuthor.USER,
						)
					}
					port.controlSwingPreview(
						JsonObject(
							fields + buildJsonObject {
								put("state", expected.state)
								put("mode", mode)
								session?.let { put("session_id", it.sessionId) }
							},
						),
						MutationAuthor.USER,
					)
				}
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				swingSession?.error = failure.message ?: tr("swing.failed")
				if (swingSession == null) vm.mutateState { it.copy(statusText = failure.message ?: tr("swing.failed")) }
			} finally {
				if (committing) {
					session?.busy = false
					vm.mutateState { it.copy(canvasEditBusy = false) }
				}
			}
		}
	}

	private fun clearSwingProjection(session: PSD2LiveViewModel.SwingSession) {
		if (vm.canvasEditor.preview === session.preview?.first) vm.canvasEditor.preview = null
		swingPreviewValues = emptyMap()
	}

	fun applySwingPreview(preview: WorkspaceSwingPreview) {
		val current = vm._state.value
		if (preview.report.getValue("workspace_id").jsonPrimitive.content != current.activeWorkspace.id) return
		val id = preview.report.getValue("session_id").jsonPrimitive.content
		if (preview.report.getValue("status").jsonPrimitive.content != "active" || preview.report.getValue("stale").jsonPrimitive.boolean) {
			val session = swingSession?.takeIf { it.sessionId == id } ?: return
			clearSwingProjection(session)
			swingSession = null
			swingPlayer?.cancel()
			swingPlayer = null
			return
		}
		val session = swingSession?.takeIf { it.sessionId == id }
			?: PSD2LiveViewModel.SwingSession(preview.existingId, preview.draft, vm.workspaceBackend?.snapshot(), id).also { swingSession = it }
		session.draft = preview.draft
		session.motion = preview.motion
		session.playing = preview.playing
		session.error = null
		session.preview = preview.model.rig.puppet to preview.prepared
		vm.canvasEditor.preview = preview.model.rig.puppet
		swingPreviewValues = preview.values
		refreshSwingGizmo()
		if (preview.playing && swingPlayer?.isActive != true) {
			swingPlayer = vm.scope.launch {
				while (isActive && swingSession?.sessionId == id) {
					delay(16)
					val frame = vm.workspaceBackend?.swingPreviewFrame(id) ?: break
					applySwingPreview(frame)
				}
			}
		} else if (!preview.playing) {
			swingPlayer?.cancel()
			swingPlayer = null
		}
	}

	fun playSwing(play: Boolean) {
		if (swingSession == null) return
		runSwingControl("play", buildJsonObject { put("enabled", play) })
	}

	fun commitSwing() {
		if (swingSession == null) return
		runSwingControl("commit")
	}

	fun deleteSwing(bake: Boolean) {
		val session = swingSession ?: return
		val id = session.existingId ?: return
		if (bake && SwingCatalog.owner(vm._state.value.rigEdits, id) != null) {
			val expected = vm.modifierEditState() ?: return
			endSwing()
			vm.editModifier("modifier_apply", buildJsonObject { put("id", id) }, expected)
			return
		}
		runSwingMutation(session) { workspace, state -> workspace.deleteSwing(id, bake, state, MutationAuthor.USER) }
	}

	private fun runSwingMutation(
		session: PSD2LiveViewModel.SwingSession,
		mutation: suspend (WorkspaceSwingPort, String) -> WorkspaceMutationResult,
	) {
		if (vm._state.value.workspaceEditBusy || session.busy) return
		swingDraftJob?.cancel()
		swingPlayer?.cancel()
		swingPlayer = null
		clearSwingProjection(session)
		session.busy = true
		vm.mutateState { it.copy(canvasEditBusy = true) }
		vm.scope.launch {
			try {
				val workspace = requireNotNull(vm.workspaceBackend) { "Project workspace unavailable" }
				val expected = requireNotNull(session.expectation) { "Project workspace unavailable" }
				withContext(Dispatchers.Default + WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
					mutation(workspace, expected.state)
				}
				if (swingSession === session) swingSession = null
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				if (swingSession === session) vm.workspaceBackend?.swingPreviewFrame(session.sessionId)?.let(::applySwingPreview)
				session.error = failure.message ?: tr("swing.failed")
			} finally {
				session.busy = false
				vm.mutateState { it.copy(canvasEditBusy = false) }
			}
		}
	}
}
