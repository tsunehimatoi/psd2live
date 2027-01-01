/** ViewModel extensions for PSD/CMO3/layout imports, PSD import guide orchestration, and model/target exports. */
package io.github.psd2live.ui.state

import io.github.psd2live.project.MutationAuthor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import io.github.psd2live.rig.model.ParameterId
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Stores the field as typed: trimming here would fight the text field mid-edit. Readers trim. */
internal fun PSD2LiveViewModel.setOutputPathImpl(path: String) {
	val trimmed = path.trim()
	if (trimmed.isNotBlank()) {
		lastExportDirectory = trimmed
	}
	if (path == _state.value.outputPath) return
	updateState { it.copy(outputPath = path) }
}

/**
 * The export folder [output] names, or null after reporting why not. A relative path would resolve against the
 * app's working directory, which is nowhere the user chose, so it is refused like the MCP export refuses it.
 */
internal fun PSD2LiveViewModel.exportDirectoryOf(output: String) : Path? {
	val path = runCatching { Path.of(output) }.getOrNull()
	if (path == null || !path.isAbsolute) {
		updateState { it.copy(errorMessage = tr("dialog.outputAbsolute", output)) }
		return null
	}
	return path.normalize()
}

internal fun PSD2LiveViewModel.setStatusTextImpl(text: String) {
	updateState { it.copy(statusText = text) }
}

internal fun PSD2LiveViewModel.clearExportSuccessImpl() {
	updateState { it.copy(exportSuccess = null, focusCanvasRequest = it.focusCanvasRequest + 1) }
}

internal fun PSD2LiveViewModel.prepareImportBoundary() {
    flushEditorFields()
    endSwing()
    previewRebuildJob?.cancel()
}

/** Model > Reload PSD: refresh textures in this project; starting over from a PSD still goes through analyze. */
internal fun PSD2LiveViewModel.reloadPsdImpl(path: Path) {
    if (_state.value.isBusy || _state.value.projectSaving || _state.value.analysis == null) return
    prepareImportBoundary()
    activeWorkJob = scope.launch {
        try {
            val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
            workspace.awaitEditorDrafts()
            _state.first { !it.workspaceEditBusy }
            val expected = workspace.snapshot()
            updateState { it.copy(isAnalyzing = true, isIndeterminateProgress = true, errorMessage = null, statusText = tr("status.analyzing")) }
            val result = withContext(io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
                workspace.reloadPsd(expected.state, path.toAbsolutePath().normalize().toString())
            }
            updateState { it.copy(statusText = tr(if (result.applied) "psdReload.completed" else "psdReload.unchanged")) }
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val detail = workspaceFailureMessage(failure)
            updateState { it.withLog(tr("log.failed", detail), level = LogLevel.ERROR, tag = "Analysis")
                .copy(errorMessage = detail, statusText = tr("status.failed", detail)) }
        } finally { updateState { it.copy(isAnalyzing = false, isIndeterminateProgress = false) } }
    }
}

internal fun PSD2LiveViewModel.analyzeImpl(discardUnsaved: Boolean, checkImportedMeshSplits: Boolean) {
    if (_state.value.isBusy || _state.value.projectSaving) return
    val rawInput = _state.value.inputPath.trim()
    if (rawInput.isEmpty()) { updateState { it.copy(errorMessage = tr("dialog.inputRequired")) }; return }
    val input = Path.of(rawInput)
    val name = input.fileName.toString()
    // A layout manifest (or a zip holding one) opens as a Layout project to arrange before generating.
    val layout = name.endsWith(".json", true) || name.endsWith(".zip", true)
    if (!Files.isRegularFile(input) || !(layout || name.endsWith(".psd", true))) {
        updateState { it.copy(errorMessage = tr("dialog.inputInvalid", input)) }; return
    }
    val path = input.toAbsolutePath().normalize().toString()
    val choices = startChoices
    startWorkspaceImport(discardUnsaved, tr("status.analyzing"), afterImport = {
        leaveStartPage()
        openWorkspacePreset(if (layout) WorkspacePreset.LAYOUT else WorkspacePreset.EDIT)
        if (!layout) {
            if (choices.initialMode() != io.github.psd2live.application.WorkspaceInitialModifiers.EMPTY)
                paint.importPresetContinuation.start(_state.value.projectOpenGeneration, choices)
            if (checkImportedMeshSplits) {
                offerImportMeshSplit(_state.value.previewModel?.analysis?.source?.layers.orEmpty().map { it.id.raw })
            }
            paint.resumeMeshSplits()
        }
    }) { if (layout) it.importLayout(path, discardUnsaved) else it.importPsd(path, discardUnsaved,
        io.github.psd2live.application.WorkspaceInitialModifiers.EMPTY) }
}

internal fun PSD2LiveViewModel.openPsdGuideImpl(path: Path, outputDirectory: Path?) {
    val target = path.toAbsolutePath().normalize()
    if (!_state.value.showPsdImportGuide && AppPage.PSD_GUIDE !in openPages) {
        importPsdWithDefaults(target, outputDirectory)
        return
    }
    val host = (workspaceBackend as? DesktopWorkspace)?.host ?: return
    psdGuide.request(target, outputDirectory, host, _state.value.mutedPrompts)
    showPage(AppPage.PSD_GUIDE, PSD_GUIDE_CONTENT)
}

internal fun PSD2LiveViewModel.discardPsdGuideImpl() {
    if (!psdGuide.discard((workspaceBackend as? DesktopWorkspace)?.host, _state.value.mutedPrompts)) return
    openPages = openPages - AppPage.PSD_GUIDE
    if (_state.value.analysis == null) showStartPage() else showWorkspace()
}

internal fun PSD2LiveViewModel.launchPsdGuideAction(
    stillValid: () -> Boolean = { true },
    action: (DesktopWorkspace) -> Unit,
) {
    val workspace = workspaceBackend as? DesktopWorkspace ?: return
    if (psdGuide.busy || psdGuide.saving || _state.value.isBusy || _state.value.projectSaving) return
    withSavedChanges {
        if (psdGuide.busy || psdGuide.saving || _state.value.isBusy || _state.value.projectSaving || !stillValid()) {
            return@withSavedChanges
        }
        prepareImportBoundary()
        action(workspace)
    }
}

internal fun PSD2LiveViewModel.finishPsdGuideWithDefaults(disableGuide: Boolean) {
    val draft = psdGuide.guide ?: return
    launchPsdGuideAction(stillValid = { psdGuide.guide === draft }) { workspace ->
        if (disableGuide) setPromptEnabled(AppPrompt.PSD_IMPORT_GUIDE, false)
        psdGuide.installDefaults(
            host = workspace.host,
            autoSplit = _state.value.autoDetectMeshSplitsOnImport,
            before = { preparePsdGuideExecution(workspace) },
            onSuccess = { completePsdGuideInstall(draft.path, psdGuide.outputDirectory) },
        )
    }
}

internal fun PSD2LiveViewModel.importPsdWithDefaults(target: Path, outputDirectory: Path?) = launchPsdGuideAction { workspace ->
    psdGuide.importWithDefaults(
        path = target,
        outputDirectory = outputDirectory,
        host = workspace.host,
        autoSplit = _state.value.autoDetectMeshSplitsOnImport,
        before = { preparePsdGuideExecution(workspace) },
        onSuccess = { completePsdGuideInstall(target, outputDirectory) },
        onError = ::setErrorMessage,
    )
}

internal fun PSD2LiveViewModel.createPsdGuideProjectImpl(onCompleted: (() -> Unit)? = null) {
    val draft = psdGuide.guide ?: return
    val candidate = psdGuide.finalCandidate ?: return
    launchPsdGuideAction(stillValid = { psdGuide.guide === draft && psdGuide.finalCandidate === candidate }) { workspace ->
        psdGuide.install(
            workspace.host,
            before = { preparePsdGuideExecution(workspace) },
            onSuccess = {
                completePsdGuideInstall(draft.path, psdGuide.outputDirectory)
                onCompleted?.invoke()
            },
        )
    }
}

internal suspend fun PSD2LiveViewModel.preparePsdGuideExecution(
    workspace: DesktopWorkspace,
) : io.github.psd2live.application.WorkspaceExecution {
    awaitProjectDrafts(workspace, true)
    _state.first { !it.workspaceEditBusy }
    val expected = workspace.snapshot()
    return io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)
}

internal fun PSD2LiveViewModel.completePsdGuideInstall(inputPath: Path, outputDirectory: Path?) {
    outputDirectory?.let { setOutputPath(it.toAbsolutePath().toString()) }
    setInputPath(inputPath.toString())
    psdGuide.clear()
    openPages = openPages - AppPage.PSD_GUIDE
    leaveStartPage()
    openWorkspacePreset(WorkspacePreset.EDIT)
}

/** Both adapters invoke the same application source capability; only this entry owns GUI confirmation. */
internal fun PSD2LiveViewModel.importCmo3Impl(path: Path, mode: io.github.psd2live.core.import.Cmo3ImportMode) {
    if (_state.value.isBusy || _state.value.projectSaving) return
    if (mode == io.github.psd2live.core.import.Cmo3ImportMode.NEW && _state.value.analysis != null) {
        withSavedChanges { startCmo3Import(path, mode, discardUnsaved = true) }
    } else startCmo3Import(path, mode, discardUnsaved = false)
}

internal fun PSD2LiveViewModel.startCmo3Import(path: Path, mode: io.github.psd2live.core.import.Cmo3ImportMode, discardUnsaved: Boolean) =
    startWorkspaceImport(discardUnsaved, tr("cmo3.importing"), afterImport = {
        if (mode == io.github.psd2live.core.import.Cmo3ImportMode.NEW) leaveStartPage()
    }) {
        it.importCmo3(path.toAbsolutePath().normalize(), mode, discardUnsaved)
    }

internal fun PSD2LiveViewModel.startWorkspaceImport(discardUnsaved: Boolean, status: String, afterImport: () -> Unit = {},
                                 action: suspend (io.github.psd2live.application.WorkspaceSourcePort) -> Unit) {
    prepareImportBoundary()
    activeWorkJob = scope.launch {
        try {
            val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
            awaitProjectDrafts(workspace, discardUnsaved)
            _state.first { !it.workspaceEditBusy }
            val expected = workspace.snapshot()
            updateState { it.copy(isAnalyzing = true, isIndeterminateProgress = true, errorMessage = null, statusText = status) }
            withContext(io.github.psd2live.application.WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) { action(workspace) }
            updateState { it.copy(isAnalyzing = false, isIndeterminateProgress = false) }
            afterImport()
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val detail = workspaceFailureMessage(failure)
            updateState { it.withLog(tr("log.failed", detail), level = LogLevel.ERROR, tag = "Analysis")
                .copy(errorMessage = detail, statusText = tr("status.failed", detail)) }
        } finally { updateState { it.copy(isAnalyzing = false, isIndeterminateProgress = false) } }
    }
}

internal fun PSD2LiveViewModel.generateRigImpl(targetOutputPath: String?, mode: io.github.psd2live.application.ModelExportMode) {
	if (!targetOutputPath.isNullOrBlank()) setOutputPath(targetOutputPath)
	val current = _state.value
	if (current.analysis == null) {
		updateState { it.copy(errorMessage = tr("error.noPsdLoaded")) }; return
	}
	var output = current.outputPath.trim()
	if (output.isEmpty()) {
		val input = runCatching { Path.of(current.inputPath).toAbsolutePath().normalize() }.getOrNull()
		if (input?.fileName == null) {
			updateState { it.copy(errorMessage = tr("dialog.outputRequired")) }; return
		}
		output = input.parent.resolve(input.fileName.toString().substringBeforeLast('.') + "-psd2live").toString()
		setOutputPath(output)
	}
	if (mode == io.github.psd2live.application.ModelExportMode.CONFIGURED && !current.exportCmo3 && !current.exportMoc3) {
		updateState { it.copy(errorMessage = tr("dialog.exportFormatRequired")) }; return
	}
	val directory = exportDirectoryOf(output) ?: return
	lastExportDirectory = directory.toString()
	launchWorkspaceExport(false, { port, state -> port.exportModel(state, directory.toString(), mode = mode) }) { result ->
		val files = result.getValue("files").jsonArray
		val warnings = result.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
		updateState { state ->
			state.withLogs(listOf(tr("log.outputFiles")) + files.map {
				"• " + it.jsonObject.getValue("path").jsonPrimitive.content + " (" +
					it.jsonObject.getValue("bytes").jsonPrimitive.content + " bytes)"
			}, level = LogLevel.INFO, tag = "Export").let {
				if (warnings.isEmpty()) it else it.withLogs(listOf(tr("log.warnings")) + warnings.map { text -> "• $text" },
					level = LogLevel.WARNING, tag = "Export")
			}.copy(progress = 1f, statusText = tr("status.completed", files.size, warnings.size))
		}
		reportExportSuccess(ExportSuccess(tr("dialog.exportSuccess", files.size), directory.toString(),
			tr("log.warnings").takeIf { warnings.isNotEmpty() }, warnings))
	}
}

internal fun PSD2LiveViewModel.openExportDialogImpl(kind: ExportDialogKind) {
	updateState { it.copy(exportDialogKind = kind) }
}

internal fun PSD2LiveViewModel.closeExportDialogImpl() {
	updateState {
		it.copy(
			exportDialogKind = null,
			focusCanvasRequest = it.focusCanvasRequest + 1,
		)
	}
}

internal fun PSD2LiveViewModel.openExportPsdDialogImpl() {
	if (_state.value.analysis == null) return
	updateState { it.copy(showExportPsdDialog = true) }
}

internal fun PSD2LiveViewModel.closeExportPsdDialogImpl() {
	updateState { it.copy(showExportPsdDialog = false) }
}

/** Opens the export dialog of one neutral target (File > Export as). */
internal fun PSD2LiveViewModel.openOtherExportImpl(targetId: String) {
	if (_state.value.previewModel == null) return
	updateState { it.copy(otherExportTarget = targetId) }
}

internal fun PSD2LiveViewModel.closeOtherExportImpl() {
	updateState { it.copy(otherExportTarget = null, focusCanvasRequest = it.focusCanvasRequest + 1) }
}

/** Motion clips an export can render, by id and name, compiled from the current rig. */
internal fun PSD2LiveViewModel.exportClipChoicesImpl() : List<Pair<String, String>> {
	val preview = _state.value.previewModel ?: return emptyList()
	return runCatching { io.github.psd2live.core.RigIrCompiler.compile(preview).clips.map { it.id to it.name } }.getOrDefault(emptyList())
}

/** Sets one of [target]'s settings; null restores its default. */
internal fun PSD2LiveViewModel.setOtherExportSettingImpl(target: io.github.psd2live.format.compile.ExportTarget, key: String, value: String?) {
	if (value == null) otherExportEdits.remove(target.id to key) else otherExportEdits[target.id to key] = value
}

/** The settings to send for [target]: only the ones the user changed. */
internal fun PSD2LiveViewModel.otherExportSettingsImpl(target: io.github.psd2live.format.compile.ExportTarget) : Map<String, String> =
	target.settings.mapNotNull { setting -> otherExportEdits[target.id to setting.key]?.let { setting.key to it } }.toMap()

/** The neutral targets offered beside the Cubism export. */
internal fun PSD2LiveViewModel.otherExportTargetsImpl() : List<io.github.psd2live.format.compile.ExportTarget> =
	io.github.psd2live.core.ExportService.registry(exportConfig()).targets.filter { it.id != "moc3" && it.id != "cmo3" }

/** What [target]'s settings start from before the user changes them: the project's export settings where it reads them. */
internal fun PSD2LiveViewModel.exportTargetDefaultsImpl(target: io.github.psd2live.format.compile.ExportTarget) : Map<String, String> =
	io.github.psd2live.core.ExportService.options(target, "model", exportConfig()).settings

internal fun PSD2LiveViewModel.exportConfig() : PipelineConfig = _state.value.previewModel?.config ?: PipelineConfig()

/** Exports the committed rig through [targetId] into a folder named after the target under the output path. */
internal fun PSD2LiveViewModel.exportOtherFormatImpl(targetId: String, settings: Map<String, String>) {
	val root = _state.value.outputPath.trim().takeIf { it.isNotBlank() }
		?: run { updateState { it.copy(errorMessage = tr("export.other.noOutput")) }; return }
	val name = (_state.value.projectSourceName ?: "model").substringBeforeLast('.')
	val target = (exportDirectoryOf(root) ?: return).resolve("$name-$targetId")
	launchWorkspaceExport(false, { port, state -> port.exportTarget(state, targetId, target.toString(), settings) }) { result ->
		val count = result.getValue("files").jsonArray.size
		val losses = result["losses"]?.jsonArray.orEmpty().map { it.jsonObject }
			.distinctBy { it["note"]?.jsonPrimitive?.content }
			.map { "${tr("export.loss.${it["handling"]?.jsonPrimitive?.content}")}: ${it["note"]?.jsonPrimitive?.content}" }
		addLog(tr("export.other.done", count, target.toString()), level = LogLevel.SUCCESS, tag = "Export")
		if (losses.isNotEmpty()) updateState { it.withLogs(listOf(tr("export.other.losses", losses.size)) + losses.map { line -> "• $line" },
			level = LogLevel.WARNING, tag = "Export") }
		updateState { it.copy(progress = 1f, statusText = tr("export.other.done", count, target.fileName.toString())) }
		reportExportSuccess(ExportSuccess(tr("export.other.success", tr("export.target.$targetId"), count), target.toString(),
			tr("export.other.losses", losses.size).takeIf { losses.isNotEmpty() }, losses))
	}
}

internal fun PSD2LiveViewModel.exportPsdImpl(targetPath: Path, scale: Int, includeGeneratedLayers: Boolean) {
	if (_state.value.analysis == null) {
		updateState { it.copy(errorMessage = tr("error.noPsdLoaded")) }; return
	}
	val target = targetPath.toAbsolutePath().normalize()
	launchWorkspaceExport(true, { port, state -> port.exportPsd(state, target.toString(), scale, includeGeneratedLayers) }) { result ->
		addLog(tr("log.exportPsdSuccess", target.fileName.toString(), result.getValue("layers").jsonPrimitive.int,
			result.getValue("bytes").jsonPrimitive.long), level = LogLevel.SUCCESS, tag = "Export")
		updateState { it.copy(progress = 1f, statusText = tr("exportPsd.completed", target.fileName.toString())) }
		reportExportSuccess(ExportSuccess(tr("exportPsd.success", target.fileName.toString()), target.parent.toString()))
	}
}

/**
 * Every GUI export ends here: the export's dialog closes and, unless the user turned it off, the export-success
 * dialog reports what was written and offers its folder. With it off, the log and status bar still say so.
 */
internal fun PSD2LiveViewModel.reportExportSuccess(success: ExportSuccess) {
	updateState {
		it.copy(exportDialogKind = null, showExportPsdDialog = false, otherExportTarget = null,
			exportSuccess = success.takeIf { _ -> AppPrompt.EXPORT_SUCCESS !in it.mutedPrompts },
			focusCanvasRequest = it.focusCanvasRequest + 1)
	}
}

internal fun PSD2LiveViewModel.launchWorkspaceExport(psd: Boolean,
	action: suspend (io.github.psd2live.application.WorkspaceOutputPort, String) -> kotlinx.serialization.json.JsonObject,
	succeeded: (kotlinx.serialization.json.JsonObject) -> Unit) {
	val workspace = workspaceBackend ?: return
	flushEditorFields()
	val expected = workspace.snapshot()
	val expectedProjectId = expected.projectId
	if (!expected.loaded || expectedProjectId == null) return
	val generation = _state.value.projectOpenGeneration
	activeWorkJob?.cancel()
	val exportJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
		val owner = kotlinx.coroutines.currentCoroutineContext()[Job]
		fun currentExport() = activeWorkJob === owner && _state.value.projectId == expectedProjectId &&
			_state.value.projectOpenGeneration == generation
		if (!currentExport()) return@launch
		val completion = io.github.psd2live.application.WorkspaceJobCompletion()
		// Indeterminate until the export reports a fraction: export targets render and encode without
		// reporting, and a bar stuck at 0 read as a hang.
		updateState { it.copy(isGenerating = !psd, isExportingPsd = psd, showExportPsdDialog = false,
			progress = 0f, isIndeterminateProgress = true, errorMessage = null, exportSuccess = null,
			statusText = tr("status.generating")) }
		try {
			val settled = workspace.settleEditorDrafts(expectedProjectId, expected.state)
			val progress = io.github.psd2live.application.WorkspaceJobContext { fraction, message ->
				if (currentExport()) updateState { it.copy(progress = fraction, isIndeterminateProgress = false, statusText = message) }
			}
			val result = withContext(Dispatchers.Default + completion + progress +
				io.github.psd2live.application.WorkspaceExecution(expectedProjectId, settled, MutationAuthor.USER)) {
				action(workspace, settled)
			}
			if (currentExport()) succeeded(result)
		} catch (failure: Throwable) {
			val committed = completion.result
			if (committed != null) { if (currentExport()) succeeded(committed.data) }
			else {
				if (failure is kotlinx.coroutines.CancellationException) throw failure
				val detail = workspaceFailureMessage(failure)
				if (currentExport()) updateState { it.withLog(tr("log.failed", detail), level = LogLevel.ERROR, tag = "Export")
					.copy(statusText = tr("status.failed", detail), errorMessage = detail) }
			}
		} finally { if (currentExport()) updateState { it.copy(isGenerating = false, isExportingPsd = false, isIndeterminateProgress = false) } }
	}
	activeWorkJob = exportJob
	exportJob.start()
}

internal suspend fun PSD2LiveViewModel.sampleAgentMotion(bundle: io.github.psd2live.core.CubismRuntimeBundle,
                                      parameters: List<ParameterId>, frames: Int, fps: Int,
                                      progress: (Float) -> Unit, cancelled: () -> Boolean) : List<Map<ParameterId, Float>> =
    sdkSession.sampleMotionAwait(bundle, parameters, "AgentObservation", frames, fps, progress, cancelled)
