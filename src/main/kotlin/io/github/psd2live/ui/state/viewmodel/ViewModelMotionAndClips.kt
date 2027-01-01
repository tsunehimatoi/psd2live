/** Motion preset, clip authoring, playback coordination, and skeleton commit helpers for [PSD2LiveViewModel]. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.core.MotionClips
import io.github.psd2live.document.settings.MotionPresetSettings
import io.github.psd2live.core.MotionPresets
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.psd2live.ui.state.PSD2LiveViewModel.AnimationAuthoringModal

/**
 * The clip the editor has open, if it still exists (an undo can remove it). A generated motion opens as
 * its override once edited, else as its tracks as its settings make them (see [MotionEditorState.presetClipId]).
 */
internal fun PSD2LiveViewModel.editingMotionClipImpl(state: PSD2LiveState) : MotionClip? {
	val id = motionEditor.clipId ?: return null
	MotionEditorState.presetOf(id)?.let { return presetMotionClip(state, it) }
	return MotionCatalog.entries(state.rigEdits).firstOrNull { it.id == id }
}

internal class PresetClip(
	val name: String,
	val skeleton: io.github.psd2live.document.SkeletonSpec?,
	val settings: MotionPresetSettings,
	val clip: MotionClip,
)

/** [name] as the editor and the playback see it; null once deleted or when the rig cannot play it. */
internal fun PSD2LiveViewModel.presetMotionClip(state: PSD2LiveState, name: String) : MotionClip? {
	val settings = (state.rigEdits.motionPresets[name] ?: MotionPresetSettings())
		.copy(natural = state.previewModel?.config?.let(MotionPresetSettings::natural) == true)
	if (settings.deleted || !state.motionPresetGroupOn(name)) return null
	MotionClips.overrideOf(state.rigEdits.motionClips, name)?.let { return it }
	val skeleton = state.rigEdits.skeleton
	// The idle expands its poses onto the bones; the editor reads it every frame while it plays.
	presetClipCache?.takeIf { it.name == name && it.skeleton === skeleton && it.settings == settings }?.let { return it.clip }
	val clip = MotionPresets.clip(MotionEditorState.presetClipId(name), name, skeleton, settings, emptyMap()).takeIf { it.curves.isNotEmpty() }
	if (clip != null) presetClipCache = PresetClip(name, skeleton, settings, clip)
	return clip
}

internal fun PSD2LiveViewModel.editMotionPreset(name: String, action: String, values: Map<String, Float> = emptyMap(), disabled: Boolean? = null) {
	val state = currentWorkspaceState() ?: return
	val request = kotlinx.serialization.json.buildJsonObject {
		put("builtin", name); put("action", action)
		if (values.isNotEmpty()) putJsonObject("values") { values.forEach { (id, value) -> put(id, value) } }
		disabled?.let { put("disabled", it) }
	}
	saveDocumentEdits(state, "Edit generated motion", listOf(io.github.psd2live.application.WorkspaceDocumentOperation("motion_preset", request))) {
		failure -> if (failure != null) updateState { it.copy(statusText = failure) }
	}
}

internal fun PSD2LiveViewModel.setMotionPresetValueImpl(name: String, knobId: String, value: Float) {
	val knob = MotionPresets.knobs(name).firstOrNull { it.id == knobId } ?: return
	if (value.isFinite()) editMotionPreset(name, "update", mapOf(knobId to value.coerceIn(knob.min, knob.max)))
}

internal fun PSD2LiveViewModel.deleteMotionPresetImpl(name: String) {
	if (motionEditor.clipId == MotionEditorState.presetClipId(name)) closeMotionEditorClip()
	stopProcessMotion(name)
	editMotionPreset(name, "delete")
}

internal fun PSD2LiveViewModel.setMotionPresetEnabledImpl(name: String, enabled: Boolean) {
	if (!enabled) stopProcessMotion(name)
	editMotionPreset(name, "update", disabled = !enabled)
}

/**
 * The panel's play button: plays or pauses [clipId] the way the editor's own button does, opening it in
 * the editor first, so both show the same motion, playhead and state.
 */
internal fun PSD2LiveViewModel.toggleMotionPlaybackImpl(clipId: String) {
	if (motionEditor.clipId == clipId) {
		setMotionEditorPlaying(!motionEditor.playing)
		return
	}
	openMotionInEditor(clipId, focus = false)
	setMotionEditorPlaying(true)
}

/** The values a key may hold: the range, or a repeating parameter's turns past it. */
internal fun PSD2LiveViewModel.motionKeyLimits() : Map<String, ClosedFloatingPointRange<Float>> =
	io.github.psd2live.core.MotionLoops.keyLimits(_state.value.previewModel?.rig?.puppet?.parameters.orEmpty())

/** A transient drag projection; completed edits use the application timeline commands. */
internal fun PSD2LiveViewModel.previewMotionClips(transform: (List<MotionClip>) -> List<MotionClip>) {
	val current = _state.value
	val before = MotionCatalog.entries(current.rigEdits)
	val next = transform(before)
	if (next == before) return
	updateState { it.copy(rigEdits = MotionCatalog.replacing(it.rigEdits, next)) }
}

/**
 * One change to the clip [id]. A generated motion that is not yet edited gets its override here, in the
 * same step. The clip keeps its id and what it overrides whatever [transform] returns: a drag transforms
 * the clip it started from, which may be the generated one.
 */
internal fun PSD2LiveViewModel.previewMotionClip(id: String, transform: (MotionClip) -> MotionClip) {
	val preset = MotionEditorState.presetOf(id)
	if (preset == null) {
		previewMotionClips { clips ->
			clips.map { if (it.id == id) transform(it).copy(id = it.id, builtin = it.builtin) else it }
		}
		return
	}
	val generated = presetMotionClip(_state.value, preset) ?: return
	previewMotionClips { clips ->
		val existing = MotionClips.overrideOf(clips, preset)
		if (existing != null) clips.map { if (it.id == existing.id) transform(it).copy(id = it.id, builtin = it.builtin) else it }
		else {
			val next = transform(generated).copy(id = MotionClips.newId(clips, _state.value.timelineAids.clips.keys), name = preset, builtin = preset)
			if (next.copy(id = generated.id) == generated) clips else clips + next
		}
	}
}

/** A new clip, blank or a copy of a generated motion as it plays now, opened in the editor. */
internal fun PSD2LiveViewModel.createMotionClipImpl(fromBuiltin: String?) : String {
	val id = MotionClips.newId(motionClips, _state.value.timelineAids.clips.keys)
	saveMotionOperation("create", kotlinx.serialization.json.buildJsonObject {
		put("id", id); put("name", fromBuiltin ?: tr("animation.newMotionName")); fromBuiltin?.let { put("from_builtin", it) }
	}) { openMotionInEditor(id) }
	return id
}

internal fun PSD2LiveViewModel.duplicateMotionClipImpl(id: String) {
	if (motionClips.none { it.id == id }) return
	val nextId = MotionClips.newId(motionClips, _state.value.timelineAids.clips.keys)
	saveMotionOperation("duplicate", kotlinx.serialization.json.buildJsonObject { put("id", id); put("new_id", nextId) }) { openMotionInEditor(nextId) }
}

internal fun PSD2LiveViewModel.renameMotionClipImpl(id: String, name: String) {
	val trimmed = name.trim()
	if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) return
	val clip = motionClips.firstOrNull { it.id == id } ?: return
	if (clip.builtin != null || clip.name == trimmed) return
	saveMotionOperation("rename", kotlinx.serialization.json.buildJsonObject { put("id", id); put("name", trimmed) })
}

internal fun PSD2LiveViewModel.deleteMotionClipImpl(id: String) {
	if (motionClips.none { it.id == id }) return
	stopProcessMotion()
	saveMotionOperation("delete", kotlinx.serialization.json.buildJsonObject { put("id", id) })
	if (motionEditor.clipId == id) closeMotionEditorClip()
}

/** Loop, duration, FPS, fades or the export switch; a shorter duration drops the keys past it. */
internal fun PSD2LiveViewModel.updateMotionClipPropertiesImpl(id: String, transform: (MotionClip) -> MotionClip) {
	val clip = motionClips.firstOrNull { it.id == id } ?: editingMotionClip()?.takeIf { it.id == id } ?: return
	val next = transform(clip)
	motionController.editTimeline("properties", kotlinx.serialization.json.buildJsonObject {
		put("loop", next.loop); put("duration", next.duration); put("fps", next.fps)
		put("fade_in", next.fadeIn); put("fade_out", next.fadeOut); put("enabled", next.enabled)
	}, clip)
}

internal fun PSD2LiveViewModel.saveMotionOperation(mode: String, fields: kotlinx.serialization.json.JsonObject, completed: () -> Unit = {}) {
	val state = currentWorkspaceState() ?: return
	saveDocumentEdits(state, "Edit motion", listOf(io.github.psd2live.application.WorkspaceDocumentOperation("motion_$mode", fields))) { failure ->
		if (failure == null) completed() else updateState { it.copy(statusText = failure) }
	}
}

internal fun PSD2LiveViewModel.closeAnimationAuthoringModalImpl() {
	val wasRecorder = animationAuthoringModal == AnimationAuthoringModal.ControllerRecorder
	animationAuthoringModal = null
	if (wasRecorder) requestCanvasFocus(_state.value.activeCanvas.id)
}

internal fun PSD2LiveViewModel.applyMotionTemplateImpl(template: io.github.psd2live.core.MotionTemplate, clipName: String, mappings: Map<String, String>, onResult: (String?) -> Unit,) = motionController.applyMotionTemplate(template, clipName, mappings, onResult)

internal fun PSD2LiveViewModel.configurePlayback(
	mode: String,
	fields: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
	expectedState: String? = currentWorkspaceState(),
) : Boolean = motionController.configurePlayback(mode, fields, expectedState)

internal fun PSD2LiveViewModel.stopPlaybackForAuthoring() = motionController.stopPlaybackForAuthoring()

internal fun PSD2LiveViewModel.syncPlaybackSession() = motionController.syncPlaybackSession()

/** Commit an edited armature as one undoable project change and rebuild its derived rig. */
internal fun PSD2LiveViewModel.setSkeletonImpl(spec: io.github.psd2live.document.SkeletonSpec, expectedState: String?, onComplete: (String?) -> Unit = {}) = editSkeleton("Edit skeleton", io.github.psd2live.application.WorkspaceDocumentOperation("skeleton_put",
		kotlinx.serialization.json.buildJsonObject { put("spec", spec.toJson()) }), expectedState, onComplete)
