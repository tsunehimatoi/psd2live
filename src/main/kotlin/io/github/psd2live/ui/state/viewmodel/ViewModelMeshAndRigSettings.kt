/** ViewModel extensions for global/per-layer mesh settings, rig recipe/tuning presets, and physics group editing. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.core.MotionClips
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.PhysicsGroup
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import io.github.psd2live.ui.state.PSD2LiveViewModel.TakenDraft

internal fun PSD2LiveViewModel.updateMeshProjectSetting(
	patch: kotlinx.serialization.json.JsonObject,
	localFallback: (PSD2LiveState) -> PSD2LiveState,
) {
	workspaceBackend?.takeUnless { editorSessions.anyOpen }?.let { workspace ->
		val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
		runWorkspaceCommand { state -> port.updateProjectSettings(state, patch) }
		return
	}
	updateState(localFallback)
	schedulePreviewRebuild()
	editorChanged()
}

/** Applies the global mesh defaults in one rebuild (panel “no selection” mode). */
internal fun PSD2LiveViewModel.setGlobalMeshSettingsImpl(settings: MeshSettings) = updateMeshProjectSetting(
	patch = kotlinx.serialization.json.buildJsonObject {
		put("meshOuterMargin", settings.outerMargin.coerceIn(0f, 32f)); put("meshEdgeMode", settings.edgeMode.name)
		put("meshEdgeWidth", settings.edgeWidth.coerceIn(0.5f, 32f)); put("meshMaxEdgeDistance", settings.maxEdgeDistance.coerceIn(1.5f, 128f))
		put("meshSpacing", settings.maxEdgeDistance.toInt().coerceIn(16, 128)); put("meshInteriorDensity", settings.interiorDensity.coerceIn(6f, 256f))
		put("meshFillAlgorithm", settings.fillAlgorithm.name); put("meshSuppressBoundaryDiagonals", settings.suppressBoundaryDiagonals)
		put("meshFillParameters", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
		put("meshWrap", settings.wrap.coerceIn(io.github.psd2live.core.MeshWrap.range))
	},
) {
	it.copy(
		meshOuterMargin = settings.outerMargin.coerceIn(0f, 32f),
		meshEdgeMode = settings.edgeMode,
		meshEdgeWidth = settings.edgeWidth.coerceIn(0.5f, 32f),
		meshMaxEdgeDistance = settings.maxEdgeDistance.coerceIn(1.5f, 128f),
		meshSpacing = settings.maxEdgeDistance.toInt().coerceIn(16, 128),
		meshInteriorDensity = settings.interiorDensity.coerceIn(6f, 256f),
		meshFillAlgorithm = settings.fillAlgorithm,
		meshSuppressBoundaryDiagonals = settings.suppressBoundaryDiagonals,
		meshFillParameters = settings.fillParameters,
		meshWrap = settings.wrap.coerceIn(io.github.psd2live.core.MeshWrap.range),
	)
}

/** Switches what every mesh length is measured in; the meshes are rebuilt like any global mesh change. */
internal fun PSD2LiveViewModel.setMeshUnitsImpl(units: io.github.psd2live.document.MeshUnits) {
	if (state.value.meshUnits == units) return
	updateMeshProjectSetting(kotlinx.serialization.json.buildJsonObject { put("meshUnits", units.name) }) {
		it.copy(meshUnits = units)
	}
}

/** Switches what mesh outlines are traced from; the meshes are rebuilt like any global mesh change. */
internal fun PSD2LiveViewModel.setMeshTraceImpl(trace: io.github.psd2live.document.MeshTrace) {
	if (state.value.meshTrace == trace) return
	updateMeshProjectSetting(kotlinx.serialization.json.buildJsonObject { put("meshTrace", trace.name) }) {
		it.copy(meshTrace = trace)
	}
}

/** Switches whether meshes cover every pixel with any alpha; the meshes are rebuilt like any global mesh change. */
internal fun PSD2LiveViewModel.setMeshAlphaCoverageImpl(enabled: Boolean) {
	if (state.value.meshAlphaCoverage == enabled) return
	updateMeshProjectSetting(kotlinx.serialization.json.buildJsonObject { put("meshAlphaCoverage", enabled) }) {
		it.copy(meshAlphaCoverage = enabled)
	}
}

internal fun PSD2LiveViewModel.setPartMeshSettingsImpl(layerId: String, settings: MeshSettings) {
	clearMeshSettingsPreviewState(layerId)
    workspaceBackend?.let { workspace ->
        val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
        runWorkspaceCommand { state -> port.setLayerMeshSettings(state, layerId, meshSettingFields(settings), false) }
        return
    }
	updateState { it.copy(meshOverrides = it.meshOverrides + (layerId to settings)) }
	schedulePreviewRebuild()
    editorChanged()
}

internal fun PSD2LiveViewModel.resetPartMeshSettingsImpl(layerId: String) {
	clearMeshSettingsPreviewState(layerId)
    workspaceBackend?.let { workspace ->
        val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
        runWorkspaceCommand(after = { offerMeshSplitAfterMeshSettings(layerId) }) { state -> port.setLayerMeshSettings(state, layerId, null, true) }
        return
    }
	updateState { it.copy(meshOverrides = it.meshOverrides - layerId) }
	schedulePreviewRebuild()
    editorChanged()
	scope.launch { previewRebuildJob?.join(); offerMeshSplitAfterMeshSettings(layerId) }
}

internal fun PSD2LiveViewModel.previewPartMeshSettingsImpl(layerId: String, settings: MeshSettings) {
	val changed = synchronized(stateLock) {
		if (previewMeshSettingsOverrides[layerId] == settings) false else {
			if (previewMeshSettingsOverrides.isEmpty()) previewMeshSettingsBaseline = _state.value.previewModel
			previewMeshSettingsOverrides[layerId] = settings
			true
		}
	}
	if (changed) schedulePreviewRebuild()
}

internal fun PSD2LiveViewModel.cancelPartMeshSettingsPreviewImpl(layerId: String) {
	var removed = false
	val baseline = synchronized(stateLock) {
		if (previewMeshSettingsOverrides.remove(layerId) != null) removed = true
		if (previewMeshSettingsOverrides.isEmpty()) {
			previewMeshSettingsBaseline.also { previewMeshSettingsBaseline = null }
		} else null
	}
	if (!removed) return
	if (baseline != null) {
		previewRebuildJob?.cancel()
		updateState {
			it.copy(
				previewModel = baseline,
				analysis = baseline.analysis,
				rigEdits = baseline.config.rigEdits,
				progress = 1f,
				statusText = tr("status.layerChangesApplied"),
				errorMessage = null,
			)
		}
		refreshSdkSession(baseline)
	} else {
		schedulePreviewRebuild()
	}
}

internal fun PSD2LiveViewModel.confirmPartMeshSettingsPreviewImpl(layerId: String, settings: MeshSettings) {
    workspaceBackend?.let { workspace ->
        cancelPartMeshSettingsPreview(layerId)
        val port: io.github.psd2live.application.WorkspaceSettingsPort = workspace
        runWorkspaceCommand(after = { offerMeshSplitAfterMeshSettings(layerId) }) { state ->
            port.setLayerMeshSettings(state, layerId, meshSettingFields(settings), false)
        }
        return
    }
	val currentPreview = _state.value.previewModel
	val previewIsReady = synchronized(stateLock) {
		val ready = previewMeshSettingsOverrides[layerId] == settings &&
			currentPreview?.config?.meshOverrides?.get(layerId) == settings
		previewMeshSettingsOverrides.remove(layerId)
		if (previewMeshSettingsOverrides.isEmpty()) previewMeshSettingsBaseline = null
		ready
	}
	if (previewIsReady && currentPreview != null) {
		updateState {
			it.copy(
				meshOverrides = it.meshOverrides + (layerId to settings),
				rigEdits = currentPreview.config.rigEdits,
			)
		}
		editorChanged()
		offerMeshSplitAfterMeshSettings(layerId)
	} else {
		setPartMeshSettings(layerId, settings)
		scope.launch { previewRebuildJob?.join(); offerMeshSplitAfterMeshSettings(layerId) }
	}
}

internal fun PSD2LiveViewModel.clearMeshSettingsPreviewState(layerId: String) {
	synchronized(stateLock) {
		previewMeshSettingsOverrides.remove(layerId)
		if (previewMeshSettingsOverrides.isEmpty()) previewMeshSettingsBaseline = null
	}
}

internal fun PSD2LiveViewModel.setRigTuningImpl(id: String, value: Float) = editPresetSettings(buildJsonObject {
    put("rigTuning", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeRigTuning(_state.value.rigTuning.with(id, value)))
})

/** Puts the rig values [ids] back to their defaults. */
internal fun PSD2LiveViewModel.resetRigTuningImpl(ids: List<String>) = editPresetSettings(buildJsonObject {
    val defaults = io.github.psd2live.document.settings.RigTuning()
    val reset = ids.fold(_state.value.rigTuning) { t, id -> t.with(id, defaults.toMap().getValue(id)) }
    put("rigTuning", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeRigTuning(reset))
})

internal fun PSD2LiveViewModel.editRig(change: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = editPresetSettings(buildJsonObject {
    putJsonObject(io.github.psd2live.document.settings.WorkspaceSettingsCodec.RIG, change)
})

/** Switches the rig module [id] on or off; the modules that build on it go with it ([io.github.psd2live.document.settings.RigModules.dependents]). */
internal fun PSD2LiveViewModel.setRigModuleImpl(id: String, on: Boolean) = editRig {
    putJsonObject("modules") {
        putJsonObject(id) { put("on", on) }
        if (!on) io.github.psd2live.document.settings.RigModules.dependents(id).forEach { putJsonObject(it.id) { put("on", false) } }
    }
}

internal fun PSD2LiveViewModel.setRigModuleValueImpl(id: String, knob: String, value: Float) = editRig {
    val range = requireNotNull(io.github.psd2live.document.settings.RigModules.module(id)?.knob(knob)).range
    putJsonObject("modules") { putJsonObject(id) { putJsonObject("values") { put(knob, value.coerceIn(range)) } } }
}

/**
 * Starts the head turn from the style [index] (0 the default, then [io.github.psd2live.core.fit.TurnStyle.PRESETS]):
 * every other value of `face.depth-turn` goes back to its default, so the style shows as it is.
 */
internal fun PSD2LiveViewModel.applyTurnStyleImpl(index: Int) = editRig {
    val module = io.github.psd2live.document.settings.RigModules.FACE_DEPTH_TURN
    putJsonObject("modules") { putJsonObject(module.id) { putJsonObject("values") {
        for (knob in module.knobs) put(knob.id, if (knob.id == "style") index.toFloat().coerceIn(knob.range) else knob.default)
    } } }
}

internal fun PSD2LiveViewModel.setRigBaseValueImpl(area: String, knob: String, value: Float) = editRig {
    val base = _state.value.recipe.base(area)
    val range = requireNotNull(base.knob(knob)).range
    putJsonObject("bases") { putJsonObject(area) { put("base", base.id); putJsonObject("values") { put(knob, value.coerceIn(range)) } } }
}

/**
 * Switches every module on or off at once, as one history step: [on] lists those to keep on. A module's values stay
 * as they were.
 */
internal fun PSD2LiveViewModel.setRigModulesImpl(on: Set<String>) = editRig {
    putJsonObject("modules") {
        for (module in io.github.psd2live.document.settings.RigModules.modules) putJsonObject(module.id) { put("on", module.id in on) }
    }
}

/**
 * Moves [feature]'s [handle] to ([move] canvas pixels from where the fit put it), or returns it there when null: one
 * change of the rig recipe, one history step ([io.github.psd2live.document.settings.FeatureHandles]).
 */
internal fun PSD2LiveViewModel.moveFeatureHandleImpl(feature: String, handle: String, move: Pair<Float, Float>?) = editRig {
    putJsonObject("moves") {
        putJsonObject(feature) {
            if (move == null) put(handle, kotlinx.serialization.json.JsonNull)
            else put(handle, kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive(move.first)); add(kotlinx.serialization.json.JsonPrimitive(move.second))
            })
        }
    }
}

/** Puts every handle of [features] back where the art's fit put it, as one history step. */
internal fun PSD2LiveViewModel.resetFeatureMovesImpl(features: Collection<String>) = editRig {
    putJsonObject("moves") { for (feature in features) put(feature, kotlinx.serialization.json.JsonNull) }
}

/** Every area back on its default base and every module on at its defaults. */
internal fun PSD2LiveViewModel.resetRigImpl() = editRig {
    putJsonObject("bases") { io.github.psd2live.document.settings.RigModules.areas.forEach { put(it.id, kotlinx.serialization.json.JsonNull) } }
    putJsonObject("modules") { io.github.psd2live.document.settings.RigModules.modules.forEach { put(it.id, kotlinx.serialization.json.JsonNull) } }
}

/** Opens or folds one area's card in the rig modules folder. */
internal fun PSD2LiveViewModel.toggleRigAreaImpl(area: String) = updateState {
    it.copy(rigAreasExpanded = if (area in it.rigAreasExpanded) it.rigAreasExpanded - area else it.rigAreasExpanded + area)
}

internal fun PSD2LiveViewModel.setTexturePaddingImpl(padding: Int) {
	val clamped = padding.coerceIn(0, 32)
	updateState {
		val nextAtlas = if (it.atlas.config.safetyMarginPx == clamped) it.atlas
			else it.atlas.copy(config = it.atlas.config.copy(safetyMarginPx = clamped))
		it.copy(texturePadding = clamped, atlas = nextAtlas)
	}
	schedulePreviewRebuild()
    editorChanged()
}

internal fun PSD2LiveViewModel.setAlphaThresholdImpl(threshold: Int) {
	updateState { it.copy(alphaThreshold = threshold.coerceIn(0, 255)) }
	schedulePreviewRebuild()
    editorChanged()
}

internal fun PSD2LiveViewModel.setMouthShapeCurveImpl(shape: String, curve: io.github.psd2live.document.MouthCurve) {
    require(shape in io.github.psd2live.document.MouthCurve.presets + "custom")
    editPresetSettings(buildJsonObject {
        put("mouthShape", shape)
        putJsonArray("mouthCurve") { curve.points.forEach { point ->
            add(buildJsonObject { put("x", point.x); put("y", point.y) })
        } }
    })
}

internal fun PSD2LiveViewModel.setSeeThroughOpacityImpl(opacity: Float) = editPresetSettings(buildJsonObject {
    put("seeThroughOpacity", opacity.coerceIn(io.github.psd2live.core.SeeThroughLayers.OPACITY_RANGE))
})

internal fun PSD2LiveViewModel.setMouthColorImpl(color: Int?) {
    require(color == null || color in 0..0xFFFFFF)
    editPresetSettings(buildJsonObject { put("mouthColor", color?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull) })
}

/** All preset controls project settings patches; only the application prepares the rig and releases poses. */
internal fun PSD2LiveViewModel.editPresetSettings(changes: kotlinx.serialization.json.JsonObject, after: suspend () -> Unit = {}) {
    val backend = workspaceBackend
    var shouldRebuildPreview = false
    var taken: TakenDraft? = null
    synchronized(stateLock) {
        val current = _state.value
        val settings = io.github.psd2live.application.WorkspaceSettingsIntent.patchSettings(
            WorkspaceStateCodec.settings(current), changes, current.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL)
        if (settings == WorkspaceStateCodec.settings(current)) return
        editorSettingsIntents.add(changes)
        editorSettingsEffects.add(changes to after)
        updateState { WorkspaceStateCodec.decode(settings, it) }
        if (editorSessions.anyOpen) {
            shouldRebuildPreview = true
        } else {
            taken = takeEditorChangeLocked(backend)
        }
    }
    val pending = taken
    if (shouldRebuildPreview) {
        schedulePreviewRebuild()
    } else if (pending != null && backend != null) {
        submitTakenEditorChange(backend, pending, "Updated model presets")
    }
}

internal fun PSD2LiveViewModel.setMeshOnlyImpl(enabled: Boolean) = editPresetSettings(buildJsonObject { put("meshOnly", enabled) }) {
    if (enabled) { resetPreviewPhysics(); stopProcessMotion() }
}

internal fun PSD2LiveViewModel.setMotionBasicImpl(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionBasic", enabled) }) {
    if (!enabled) closePresetGroupMotion(skeleton = false)
}

/** Closes the editor on, and stops, a generated motion of the group just switched off. */
internal fun PSD2LiveViewModel.closePresetGroupMotion(skeleton: Boolean) {
    val names = MotionClips.BUILTIN_NAMES.filter { MotionClips.isSkeletonPreset(it) == skeleton }
    if (names.any { motionEditor.clipId == MotionEditorState.presetClipId(it) }) closeMotionEditorClip()
    if (names.any { it.equals(processActiveMotion, ignoreCase = true) }) stopProcessMotion()
}

internal fun PSD2LiveViewModel.setMotionNodImpl(enabled: Boolean) {
    if (!enabled) stopProcessMotion("nod")
    editPresetSettings(buildJsonObject { put("motionNod", enabled) }) { if (enabled) triggerMotion("Nod") }
}

internal fun PSD2LiveViewModel.setMotionShakeImpl(enabled: Boolean) {
    if (!enabled) stopProcessMotion("shake")
    editPresetSettings(buildJsonObject { put("motionShake", enabled) }) { if (enabled) triggerMotion("Shake") }
}

internal fun PSD2LiveViewModel.setMotionSkeletonImpl(enabled: Boolean) = editPresetSettings(buildJsonObject { put("motionSkeleton", enabled) }) {
    if (!enabled) closePresetGroupMotion(skeleton = true)
}

internal fun PSD2LiveViewModel.setGeneratePhysicsImpl(enabled: Boolean) = editPresetSettings(buildJsonObject { put("generatePhysics", enabled) }) {
    if (!enabled) resetPreviewPhysics()
}

internal fun PSD2LiveViewModel.setPresetPhysics(id: String, enabled: Boolean) {
	submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Enabled(id, enabled))
}

// region Physics groups

/** Every physics group of the current model, as export sees it; see [PhysicsCatalog.groups]. */
internal fun PSD2LiveViewModel.physicsGroupsImpl(state: PSD2LiveState) : List<PhysicsGroup> {
	val model = state.previewModel ?: return emptyList()
	if (state.rigEdits.modifierStack != null) return PhysicsCatalog.groups(model, model.config.copy(rigEdits = state.rigEdits))
	val externalAtlas = state.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL
	val key = listOf(model.analysis, model.rig.puppet, state.rigEdits.interiorEffects, state.rigEdits.physicsEdits, state.rigEdits.disabledPhysicsIds, state.rigEdits.physicsOrder,
		state.rigEdits.skeleton, state.rigEdits.swingEdits, state.physicsFrontHair, state.physicsBackHair, state.physicsEyeJelly,
		state.hairSimulationFront, state.hairSimulationBack, externalAtlas, model.config.recipe)
	physicsCatalogCache?.let { (k, groups) -> if (k == key) return groups }
	val groups = PhysicsCatalog.groups(if (externalAtlas) PhysicsGenerator.Presets(false, false, false)
		else PhysicsGenerator.Presets.present(model.analysis, model.config),
		PhysicsGenerator.Presets(state.physicsFrontHair, state.physicsBackHair, state.physicsEyeJelly),
		state.rigEdits, model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }, model.rig.puppet)
	physicsCatalogCache = key to groups
	return groups
}

/** Makes [edit] the version of its group; a slider drag inside a gesture commits once. */
internal fun PSD2LiveViewModel.putPhysicsGroupImpl(edit: RigPhysicsEdit) {
	submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Put(edit))
}

internal fun PSD2LiveViewModel.setPhysicsGroupEnabledImpl(id: String, enabled: Boolean) {
	submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Enabled(id, enabled))
}

/** Deletes a user group, or returns a replaced generated one to its generated values. */
internal fun PSD2LiveViewModel.removePhysicsGroupImpl(id: String) {
	if (_state.value.rigEdits.physicsEdits.none { it.id == id }) return
	submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Delete(id))
}

/** Adds a new pendulum, a copy of [from] without its outputs when given, and returns its ID. */
internal fun PSD2LiveViewModel.createPhysicsGroupImpl(from: RigPhysicsEdit?, onCreated: (String) -> Unit = {}) {
	submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Create(
		from?.let { tr("physics.copyName", it.name) } ?: tr("physics.newName"), from?.id), onCreated)
}

/** Sets each output's scale so the swing measured in [peaks] just reaches its parameter's end. */
internal fun PSD2LiveViewModel.fitPhysicsScalesImpl(id: String, peaks: Map<Int, Float>) {
	submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.FitObserved(id, peaks.toMap()))
}

internal fun PSD2LiveViewModel.applyPhysicsPresetImpl(id: String, preset: io.github.psd2live.core.PhysicsPresets.Preset) {
	submitPhysicsIntent(io.github.psd2live.application.WorkspacePhysicsIntent.Preset(id, preset))
}

/** Imports a physics3.json's groups as user groups and returns the first one's ID. */
internal fun PSD2LiveViewModel.importPhysicsImpl(path: String, onCreated: (String) -> Unit = {}) {
	val port: io.github.psd2live.application.WorkspacePhysicsPort = workspaceBackend ?: return
	var report: kotlinx.serialization.json.JsonObject? = null
	runWorkspaceCommand(after = {
		val imported = report?.get("imported")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
		addLog(tr("physics.import.done", imported.size, java.nio.file.Path.of(path).fileName), tag = "Physics")
		report?.get("disabled")?.jsonArray?.takeIf { it.isNotEmpty() }?.let { disabled ->
			addLog(tr("physics.import.disabled", disabled.joinToString { it.jsonPrimitive.content }), level = LogLevel.WARNING, tag = "Physics")
		}
		report?.get("missing_parameters")?.jsonObject?.forEach { (group, missing) ->
			addLog(tr("physics.import.missing", group, missing.jsonArray.joinToString { it.jsonPrimitive.content }), level = LogLevel.WARNING, tag = "Physics")
		}
		imported.firstOrNull()?.let(onCreated)
	}) { state ->
		val result = port.importPhysics(path, state); report = result.second; result.first
	}
}

internal fun PSD2LiveViewModel.submitPhysicsIntent(intent: io.github.psd2live.application.WorkspacePhysicsIntent, onCreated: (String) -> Unit = {}) {
	val workspace = workspaceBackend ?: return
	if (editorSessions.anyOpen && intent !is io.github.psd2live.application.WorkspacePhysicsIntent.Create) {
		val current = _state.value
		val model = current.previewModel ?: return
		val prepared = runCatching {
			val document = WorkspaceStateCodec.document(current)
			val operation = io.github.psd2live.application.WorkspacePhysicsIntents.operation(document, model, intent)
			io.github.psd2live.application.WorkspacePhysicsEdits.apply(operation, document, model)
		}.getOrElse { failure -> setErrorMessage(failure.message); return }
		updateState { it.copy(rigEdits = prepared.rigEdits,
			generatePhysics = prepared.settings["generatePhysics"]?.jsonPrimitive?.boolean ?: it.generatePhysics,
			physicsFrontHair = prepared.settings["physicsFrontHair"]?.jsonPrimitive?.boolean ?: it.physicsFrontHair,
			physicsBackHair = prepared.settings["physicsBackHair"]?.jsonPrimitive?.boolean ?: it.physicsBackHair,
			physicsEyeJelly = prepared.settings["physicsEyeJelly"]?.jsonPrimitive?.boolean ?: it.physicsEyeJelly) }
		scheduleRuntimeBundleUpdate()
		editorChanged()
		return
	}
	val port: io.github.psd2live.application.WorkspacePhysicsPort = workspace
	var created: String? = null
	runWorkspaceCommand(after = { created?.let(onCreated) }) { state ->
		val result = port.editPhysics(intent, state)
		created = result.second["created"]?.jsonPrimitive?.content
		result.first
	}
}

// endregion

// region Authored motions
