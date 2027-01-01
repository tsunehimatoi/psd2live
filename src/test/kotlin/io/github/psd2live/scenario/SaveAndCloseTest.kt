/**
 * Integration tests covering project save, close, discard, concurrent edits, session recovery,
 * editor field draft rebasing, timeline key drag, and authored pose persistence.
 */
package io.github.psd2live.scenario

import io.github.psd2live.document.*
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspaceInitialPreset
import io.github.psd2live.project.*
import io.github.psd2live.ui.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

@org.junit.jupiter.api.Tag("integration")
class SaveAndCloseTest {
    @TempDir lateinit var temp: Path

    @Test fun projectWithDocumentOnlySettingsCanBeSavedAndClosedFromTheDesktop() = runBlocking {
        val archive = temp.resolve("headless.psd2live")
        val headStrength = 1.06f
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("headless-store")).use { host ->
                presentation.attach(host)
                host.importPsd(Characters.headPsd(temp).toString(), modifiers = WorkspaceInitialModifiers.CUSTOM,
                    preset = WorkspaceInitialPreset(headStrength = headStrength))
                host.saveProjectAt(archive)
            }
        }
        val atlas = ProjectRepository().open(archive).use { opened ->
            assertFalse("atlasArrangement" in opened.presentation)
            assertFalse("headStrength" in opened.presentation)
            val snapshot = opened.history.head().snapshot
            assertNotNull(snapshot.rigEdits.modifierStack)
            assertEquals(headStrength, WorkspaceSettingsCodec.decode(snapshot.settings).headTurnStrength)
            snapshot.atlas
        }
        PSD2LiveViewModel().use { vm ->
            DesktopWorkspace(vm, temp.resolve("desktop-store")).use { workspace ->
                vm.attachWorkspace(workspace)
                vm.openProjectNow(archive)
                assertEquals(headStrength, vm.state.value.headStrength)
                val initialMotions = workspace.motionClips()
                withContext(Dispatchers.Main) { vm.createMotionClip() }
                withTimeout(20_000) { vm.state.first { !it.workspaceEditBusy && it.projectDirty } }
                val head = workspace.snapshot().historyHeadNodeId
                val motions = workspace.motionClips()
                assertEquals(initialMotions.size + 1, motions.size)

                vm.saveProjectNow()
                assertFalse(vm.state.value.projectDirty, "Saving current content must clear the desktop dirty flag")
                assertFalse(workspace.hasUnsavedChanges())
                assertEquals(atlas, vm.state.value.atlas)
                vm.confirmUnsavedChanges = { fail("Saved current content must close without a prompt") }
                var closed = false
                withContext(Dispatchers.Main) { vm.withSavedChanges { closed = true } }
                assertTrue(closed)
                workspace.open(archive)
                assertEquals(head, workspace.snapshot().historyHeadNodeId)
                assertEquals(motions, workspace.motionClips())
                assertEquals(atlas, vm.state.value.atlas)
                assertFalse(vm.state.value.projectDirty)
            }
        }
    }

    private fun editor(body: suspend (PSD2LiveViewModel, DesktopWorkspace) -> Unit) = runBlocking {
        PSD2LiveViewModel().use { vm ->
            vm.setStateForTest(vm.state.value.copy(atlasSize = 256, exportMoc3 = false, generatePhysics = false))
            DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
                vm.attachWorkspace(workspace)
                workspace.importPsd(Characters.headPsd(temp).toString(), true)
                body(vm, workspace)
            }
        }
    }

    private fun changePresentation(vm: PSD2LiveViewModel) {
        val layer = vm.state.value.analysis!!.layers.first().source.id.raw
        vm.selectLayer(layer)
        vm.selectLayers(listOf(layer))
        vm.deselectLayers(listOf(layer))
        vm.selectHistoryNode(vm.state.value.historySnapshot!!.headNodeId)
        vm.setParameterSearchQuery("Angle")
        vm.setHierarchyView(width = 250f, collapsed = true, search = "layer")
        vm.setHistoryView(1.5f, 10f, 20f, "edit", true)
        vm.setHistoryCompressed(false)
        vm.setDrawOrderRulerWidth(45f)
        vm.setInspectorCollapsed(true)
        vm.setDynamicsSubExpanded(true)
        vm.setSimulationPresetsExpanded(true)
        vm.setStrengthSubExpanded(true)
        vm.setRigModulesExpanded(true)
        vm.setLogPanelExpanded(true)
        vm.setLogPanelHeight(200f)
        vm.setWorkspaceLayout(vm.state.value.activeWorkspace.id, "{\"layout\":[]}")
        vm.setCanvasView(2f, 30f, 40f)
        vm.setCanvasViewOptions(options = vm.state.value.activeCanvas.view.copy(showMesh = true))
        vm.setCanvasMode(vm.state.value.activeCanvas.id, CanvasMode.PREVIEW)
        vm.setAnimationEnabled(true)
        vm.setMouseTrackingEnabled(false)
        vm.setSmoothMouseTracking(true)
        vm.clearLogs()
    }

    private fun showsTheRuntime(vm: PSD2LiveViewModel, workspace: DesktopWorkspace) =
        WorkspaceRevisions.of(WorkspaceStateCodec.document(vm.state.value)) == workspace.snapshot().revisionId

    private suspend fun idle(vm: PSD2LiveViewModel, workspace: DesktopWorkspace) {
        workspace.awaitEditorDrafts()
        withContext(Dispatchers.Main) {
            withTimeout(20_000) { vm.state.first { !it.editorDraftBusy && !it.workspaceEditBusy && !it.canvasEditBusy } }
        }
    }

    private suspend fun openWithInterveningEdit(
        vm: PSD2LiveViewModel,
        workspace: DesktopWorkspace,
        file: Path,
        discard: Boolean,
        edit: suspend () -> Unit,
    ) {
        val expected = workspace.captureProjectOpen(discard)
        ProjectRepository().open(file).use { opened ->
            edit()
            val loaded = workspace.installProject(opened.projectId, opened.file, opened.source,
                WorkspaceStateCodec.decode(opened.presentation), opened.history, opened.store, expected, discard, opened.presentation)
            workspace.rememberProjectDirectory(opened.transferDirectory())
            vm.refreshWorkspaceRenderer(loaded.model)
        }
    }

    private suspend fun duringSave(
        workspace: DesktopWorkspace,
        path: Path,
        edit: suspend () -> Unit,
    ) = coroutineScope {
        val staged = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val repository = ProjectRepository(writeArchive = { root, target, id ->
            staged.complete(Unit)
            check(resume.await(20, TimeUnit.SECONDS))
            ProjectArchive.write(root, target, id)
        })
        val save = async { workspace.save(path, repository = repository) }
        try { withTimeout(20_000) { staged.await() }; edit() }
        finally { resume.countDown() }
        save.await()
    }

    @Test fun presentationChangesAndRevertedFieldsDoNotRequireSaveOrAddHistory() = editor { vm, workspace ->
        val archive = temp.resolve("presentation.psd2live")
        vm.saveProjectNow(archive)
        val version = vm.state.value.projectEditVersion
        val identity = vm.state.value.saveIdentity
        val contentVersion = vm.lifecycle.capture()!!.contentVersion
        val token = workspace.stateToken()
        val head = workspace.snapshot().historyHeadNodeId
        repeat(2) { changePresentation(vm) }
        assertFalse(vm.state.value.projectDirty)
        assertFalse(workspace.hasUnsavedChanges())
        assertEquals(version, vm.state.value.projectEditVersion)
        assertSame(identity, vm.state.value.saveIdentity)
        assertEquals(contentVersion, vm.lifecycle.capture()!!.contentVersion)
        assertEquals(token, workspace.stateToken())
        assertEquals(head, workspace.snapshot().historyHeadNodeId)
        var closed = false
        vm.confirmUnsavedChanges = { fail("Presentation must not trigger Save/Discard") }
        vm.withSavedChanges { closed = true }
        assertTrue(closed)

        // Reverting an uncommitted field or model gesture back to its saved value clears dirty without adding history.
        val before = vm.state.value
        vm.setOutputPath(temp.resolve("different-output").toString())
        assertTrue(vm.state.value.projectDirty)
        vm.setOutputPath(before.outputPath)
        assertFalse(vm.state.value.projectDirty)
        vm.beginEditorField("model-setting")
        vm.setMouthThickness(4f)
        withTimeout(20_000) { vm.state.first { it.previewModel?.config?.mouthThickness == 4f } }
        vm.setMouthThickness(before.mouthThickness)
        vm.endEditorField("model-setting")
        idle(vm, workspace)
        assertEquals(head, workspace.snapshot().historyHeadNodeId)
        assertFalse(vm.state.value.projectDirty)

        vm.saveProjectNow(archive)
        workspace.open(archive)
        assertTrue(workspace.playbackFrame(0f).getValue("smooth_tracking").jsonPrimitive.boolean)
        assertEquals(TabCamera(2f, 30f, 40f), vm.state.value.activeCanvas.camera)
        assertFalse(vm.state.value.historyCompressed)
        assertTrue(vm.state.value.smoothMouseTracking)
        assertFalse(vm.state.value.projectDirty)
        assertEquals(head, workspace.snapshot().historyHeadNodeId)
    }

    @Test fun unsavedChangesDiscardAndInterveningEditsAreEnforced() = editor { vm, workspace ->
        val archive = temp.resolve("protected.psd2live")
        vm.saveProjectNow(archive)
        val savedModel = Oracles.hash(vm.state.value.previewModel!!.rig.puppet)

        // Unsaved changes reject direct open; broken archive preserves current project.
        vm.setOutputPath(temp.resolve("unsaved-output").toString())
        val current = vm.state.value
        assertFailsWith<io.github.psd2live.application.WorkspaceUnsavedChanges> { vm.openProjectNow(archive) }
        val broken = temp.resolve("broken.psd2live")
        Files.writeString(broken, "invalid archive")
        assertFails { vm.openProjectNow(broken, discardUnsaved = true) }
        assertEquals(current.saveIdentity, vm.state.value.saveIdentity)
        assertEquals(current.projectOpenGeneration, vm.state.value.projectOpenGeneration)
        assertTrue(vm.state.value.projectDirty)

        // Cancel keeps the workspace; discard replaces it through GUI entry.
        val generation = vm.state.value.projectOpenGeneration
        var prompts = 0
        vm.confirmUnsavedChanges = { prompts++; 2 }
        vm.openProject(archive)
        assertEquals(generation, vm.state.value.projectOpenGeneration)
        vm.confirmUnsavedChanges = { prompts++; 1 }
        vm.openProject(archive)
        withTimeout(20_000) {
            vm.awaitOpeningProject()
            vm.state.first { it.projectOpenGeneration > generation }
        }
        assertEquals(2, prompts)
        assertFalse(vm.state.value.projectDirty)

        // Discarding opens despite intervening presentation updates and clears old recovery.
        workspace.updateParameter(WorkspaceUpdateParameterRequest("ParamAngleX", workspace.stateToken()!!, name = "Discard this edit"))
        workspace.flushProjectPersistence()
        assertNotNull(workspace.sessionRecovery.pending())
        openWithInterveningEdit(vm, workspace, archive, true) { changePresentation(vm) }
        workspace.flushProjectPersistence()
        assertFalse(vm.state.value.projectDirty)
        assertNull(workspace.sessionRecovery.pending())
        assertEquals(savedModel, Oracles.hash(vm.state.value.previewModel!!.rig.puppet))

        // Discard does not authorize losing an edit made AFTER opening started.
        val openGen = vm.state.value.projectOpenGeneration
        assertFailsWith<IllegalArgumentException> {
            openWithInterveningEdit(vm, workspace, archive, true) {
                workspace.updateParameter(WorkspaceUpdateParameterRequest("ParamAngleX", workspace.stateToken()!!, name = "Keep the newer edit"))
            }
        }
        assertEquals(openGen, vm.state.value.projectOpenGeneration)
        assertTrue(vm.state.value.projectDirty)
        assertEquals("Keep the newer edit", vm.state.value.previewModel!!.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name)
    }

    @Test fun concurrentEditsAndFailedWritesDuringArchiveSaveStaySafe() = editor { vm, workspace ->
        val archive = temp.resolve("concurrent.psd2live")
        vm.saveProjectNow(archive)
        val originalBytes = Files.readAllBytes(archive)

        // Failed archive write keeps previous archive intact and allows clean retry.
        vm.setOutputPath(temp.resolve("changed-output").toString())
        val failingRepo = ProjectRepository(writeArchive = { _, _, _ -> throw java.io.IOException("Archive write failed") })
        assertFailsWith<java.io.IOException> { workspace.save(archive, repository = failingRepo) }
        assertContentEquals(originalBytes, Files.readAllBytes(archive))
        assertTrue(vm.state.value.projectDirty)
        assertEquals("Archive write failed", vm.state.value.projectSaveError)
        vm.saveProjectNow(archive)
        assertFalse(vm.state.value.projectDirty)
        assertNull(vm.state.value.projectSaveError)

        // Agent edit during archive write remains unsaved while archive keeps captured version.
        val nameBefore = vm.state.value.previewModel!!.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name
        duringSave(workspace, archive) {
            workspace.updateParameter(WorkspaceUpdateParameterRequest("ParamAngleX", workspace.stateToken()!!, name = "Later edit"))
        }
        assertTrue(vm.state.value.projectDirty)
        ProjectRepository().open(archive).use { saved ->
            val model = io.github.psd2live.application.WorkspacePreviewBuilder().build(saved.history.head().snapshot)
            assertEquals(nameBefore, model.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name)
        }
        vm.saveProjectNow(archive)
        assertFalse(vm.state.value.projectDirty)

        // Pose edits require saving while camera changes do not, and both survive save/reopen.
        val head = workspace.snapshot().historyHeadNodeId
        duringSave(workspace, archive) {
            workspace.setPreviewSession(buildJsonObject {
                put("state", workspace.stateToken()); put("mode", "set")
                putJsonObject("values") { put("ParamAngleX", 20f) }
            })
        }
        assertTrue(vm.state.value.projectDirty)
        assertEquals(head, workspace.snapshot().historyHeadNodeId)
        vm.saveProjectNow(archive)
        duringSave(workspace, archive) { vm.setCanvasView(2f, 30f, 40f) }
        assertFalse(vm.state.value.projectDirty)
        vm.saveProjectNow(archive)
        workspace.open(archive)
        assertEquals(20f, vm.state.value.parameterValues[ParameterId("ParamAngleX")])
        assertEquals(TabCamera(2f, 30f, 40f), vm.state.value.activeCanvas.camera)
        assertFalse(vm.state.value.projectDirty)
    }

    @Test fun saveAndCloseQueuedDuringAnEditWaitsAndGuardsClosing() = editor { vm, workspace ->
        val archive = temp.resolve("queued.psd2live")
        vm.saveProjectNow(archive)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blockEdit = AtomicBoolean(true)
        vm.attachWorkspace(object : WorkspaceBackend by workspace {
            override suspend fun deleteLayer(layerId: String, expectedState: String, taskId: String?): WorkspaceMutationResult {
                if (blockEdit.getAndSet(false)) { entered.complete(Unit); release.await() }
                return workspace.deleteLayer(layerId, expectedState, taskId)
            }
        })
        val layer = vm.state.value.analysis!!.layers.first().source.id.raw
        vm.deleteLayer(layer)
        withTimeout(20_000) { entered.await() }
        // Cancel withdraws a queued close while letting save finish; re-queueing completes after edit settles.
        val cancelledClose = AtomicBoolean()
        vm.confirmUnsavedChanges = { 0 }
        vm.withSavedChanges { cancelledClose.set(true) }
        assertEquals(false, vm.queuedProjectSave)
        vm.confirmUnsavedChanges = { 2 }
        vm.withSavedChanges { cancelledClose.set(true) }
        release.complete(Unit)
        withTimeout(20_000) { vm.state.first { !it.workspaceEditBusy && !it.projectDirty && !it.projectSaving } }
        withContext(Dispatchers.Main) { yield() }
        assertFalse(cancelledClose.get())
        assertNull(vm.queuedProjectSave)
        workspace.open(archive)
        assertTrue(vm.state.value.analysis!!.source.layers.none { it.id.raw == layer })

        // An edit still running when the archive finishes cannot be marked saved.
        val archive2 = temp.resolve("in-flight.psd2live")
        val entered2 = CompletableDeferred<Unit>()
        val release2 = CompletableDeferred<Unit>()
        vm.attachWorkspace(object : WorkspaceBackend by workspace {
            override suspend fun deleteLayer(layerId: String, expectedState: String, taskId: String?): WorkspaceMutationResult {
                entered2.complete(Unit); release2.await()
                return workspace.deleteLayer(layerId, expectedState, taskId)
            }
        })
        try {
            duringSave(workspace, archive2) {
                vm.deleteLayer(vm.state.value.analysis!!.layers.first().source.id.raw)
                withTimeout(20_000) { entered2.await() }
            }
            assertTrue(vm.state.value.workspaceEditBusy)
            assertTrue(vm.state.value.projectDirty)
        } finally { release2.complete(Unit) }
        withTimeout(20_000) { vm.state.first { !it.workspaceEditBusy } }
        vm.saveProjectNow(archive2)
        assertFalse(vm.state.value.projectDirty)
    }

    @Test fun sessionRecoveryArchiveCleanupAndImmutableSourceBytesHold() = editor { vm, workspace ->
        // External source changes or deletion never mutate saved original PSD bytes.
        val source = Path.of(vm.state.value.loadedInputPath!!)
        val originalPsdBytes = Files.readAllBytes(source)
        val modelHash = Oracles.hash(vm.state.value.previewModel!!.rig.puppet)
        Files.writeString(source, "External file was changed after import")
        val changed = temp.resolve("changed-origin.psd2live")
        vm.saveProjectNow(changed)
        java.util.zip.ZipFile(changed.toFile()).use { zip ->
            assertContentEquals(originalPsdBytes, zip.getInputStream(zip.getEntry("source/original.psd")).use { it.readAllBytes() })
        }
        Files.delete(source)
        val deleted = temp.resolve("deleted-origin.psd2live")
        vm.saveProjectNow(deleted)
        workspace.open(deleted)
        val firstDir = Path.of(vm.state.value.loadedInputPath!!).parent.parent
        assertTrue(Files.isDirectory(firstDir))
        assertEquals(modelHash, Oracles.hash(vm.state.value.previewModel!!.rig.puppet))
        assertEquals(modelHash, Oracles.hash(io.github.psd2live.application.WorkspaceModelLoader.load(deleted).rig.puppet))

        // Reopening releases the replaced archive temp directory.
        workspace.open(deleted)
        val secondDir = Path.of(vm.state.value.loadedInputPath!!).parent.parent
        workspace.flushProjectPersistence()
        assertFalse(Files.exists(firstDir))
        assertTrue(Files.isDirectory(secondDir))
        workspace.close()
        assertFalse(Files.exists(secondDir))
    }

    @Test fun auxiliaryOnlyChangesAndWorkspaceContentRecoverTogetherAndDiscardCleansUp() = editor { vm, workspace ->
        val archive = temp.resolve("complete-recovery.psd2live")
        vm.saveProjectNow(archive)
        val head = workspace.snapshot().historyHeadNodeId!!
        val layer = vm.state.value.analysis!!.layers.first().source.id.raw
        workspace.setPreviewSession(buildJsonObject {
            put("state", workspace.stateToken()); put("mode", "set")
            putJsonObject("values") { put("ParamAngleX", 20f) }
            putJsonObject("locks") { put("ParamAngleX", true) }
        })
        vm.saveParameterSnapshot("Recovery pose")
        vm.editHistoryAnnotation(head, "Recovery title", "Recovery note", true)
        vm.toggleLayerVisibility(layer)
        vm.setOutputPath(temp.resolve("recovered-output").toString())
        val expected = vm.state.value
        val expectedModel = Oracles.hash(expected.previewModel!!.rig.puppet)
        workspace.flushProjectPersistence()
        val session = assertNotNull(workspace.sessionRecovery.pending())
        assertEquals(head, workspace.snapshot().historyHeadNodeId)
        workspace.close()

        PSD2LiveViewModel().use { reopened ->
            DesktopWorkspace(reopened, temp.resolve("recovery-store")).use { replacement ->
                reopened.attachWorkspace(replacement)
                replacement.restoreSession(session)
                assertEquals(expected.parameterSnapshots, reopened.state.value.parameterSnapshots)
                assertEquals(expected.historyAnnotations, reopened.state.value.historyAnnotations)
                assertEquals(expected.parameterValues, reopened.state.value.parameterValues)
                assertEquals(expected.lockedParameters, reopened.state.value.lockedParameters)
                assertEquals(expected.layerVisibility, reopened.state.value.layerVisibility)
                assertEquals(expected.outputPath, reopened.state.value.outputPath)
                assertEquals(head, replacement.snapshot().historyHeadNodeId)
                assertEquals(expectedModel, Oracles.hash(reopened.state.value.previewModel!!.rig.puppet))
                assertTrue(reopened.state.value.projectDirty)
                replacement.prepareClose(io.github.psd2live.application.WorkspaceCloseReason.DISCARDED)
                replacement.close()
                assertNull(replacement.sessionRecovery.pending())
            }
        }
    }

    @Test fun editorFieldDraftRebaseYieldAndCheckoutDiscardStayConsistent() = editor { vm, workspace ->
        val archive = temp.resolve("carried.psd2live")
        vm.saveProjectNow(archive)

        // Open field carried cleanly over an unrelated external commit and saves cleanly.
        vm.beginEditorField("probe-thickness")
        vm.setMouthThickness(4f)
        workspace.updateParameter(WorkspaceUpdateParameterRequest("ParamAngleX", workspace.stateToken()!!, name = "Renamed axis"))
        vm.endEditorField("probe-thickness")
        idle(vm, workspace)
        assertNull(vm.state.value.errorMessage)
        assertEquals(4f, vm.state.value.mouthThickness)
        assertEquals("Renamed axis", vm.state.value.previewModel!!.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name)

        // Yielded derived setting keeps the agent's value where a switch would derive it.
        fun boolSetting(key: String) = workspace.captureQueries().projectSettings().getValue(key).jsonPrimitive.boolean
        vm.beginEditorField("probe-mesh-only")
        vm.setMeshOnly(true)
        workspace.updateProjectSettings(workspace.stateToken()!!, buildJsonObject { put("generateDeformers", false) })
        workspace.updateProjectSettings(workspace.stateToken()!!, buildJsonObject { put("generateDeformers", true) })
        vm.endEditorField("probe-mesh-only")
        idle(vm, workspace)
        assertTrue(boolSetting("meshOnly"))
        assertTrue(boolSetting("generateDeformers"))
        assertTrue(showsTheRuntime(vm, workspace))

        // History checkout discards an open field with a log warning and forgets its switches.
        val root = workspace.history().nodes.first().id
        val rootThickness = WorkspaceSettingsCodec.decode(workspace.history().nodes.first().let {
            workspace.captureQueries().projectSettings()
        }).mouthThickness
        vm.beginEditorField("probe-discard")
        vm.setMouthThickness(rootThickness + 2f)
        workspace.checkoutHistory(root, MutationAuthor.AGENT)
        assertNotEquals(rootThickness + 2f, vm.state.value.mouthThickness)
        assertTrue(vm.state.value.logEntries.any { it.message == io.github.psd2live.i18n.tr("log.editorDraftDiscarded") })
        val head = workspace.snapshot().historyHeadNodeId
        vm.endEditorField("probe-discard")
        idle(vm, workspace)
        assertEquals(head, workspace.snapshot().historyHeadNodeId)
        assertTrue(showsTheRuntime(vm, workspace))

        // Re-asserting a value after yielding it commits properly.
        fun padding() = workspace.captureQueries().projectSettings().getValue("texturePadding").jsonPrimitive.int
        val start = padding()
        vm.setStateForTest(vm.state.value.copy(texturePadding = start + 7))
        workspace.updateProjectSettings(workspace.stateToken()!!, buildJsonObject { put("texturePadding", start + 9) })
        assertEquals(start + 9, vm.state.value.texturePadding)
        vm.setTexturePadding(start + 7)
        idle(vm, workspace)
        assertEquals(start + 7, padding())
        assertTrue(showsTheRuntime(vm, workspace))
    }

    @Test fun timelineKeyDragAndParameterDefaultAuthoredPosePersistCleanly() = editor { vm, workspace ->
        val archive = temp.resolve("timeline-pose.psd2live")
        // Changing a parameter default preserves the authored pose through save and reopen.
        workspace.createParameter(WorkspaceCreateParameterRequest("ParamProbe", workspace.stateToken()!!, "Probe", default = 0.25f))
        workspace.updateParameter(WorkspaceUpdateParameterRequest("ParamProbe", workspace.stateToken()!!, default = 0.75f))
        val probe = ParameterId("ParamProbe")
        assertEquals(0.25f, workspace.authoredPose(vm.state.value.activeWorkspace.id).values[probe])

        // Timeline samples cancel cleanly or commit once even across a concurrent commit publication.
        withContext(Dispatchers.Main) { vm.createMotionClip() }
        idle(vm, workspace)
        withContext(Dispatchers.Main) { vm.addMotionCurve("ParamAngleX") }
        idle(vm, workspace)
        val origin = withContext(Dispatchers.Main) { assertNotNull(vm.editingMotionClip()) }
        val before = workspace.history().nodes.size
        vm.beginMotionKeyDrag()
        vm.dragMotionKeys(.1f)
        vm.dragMotionKeys(.2f)
        assertEquals(before, workspace.history().nodes.size)
        vm.cancelMotionKeyDrag()
        assertEquals(origin, vm.editingMotionClip())
        assertEquals(before, workspace.history().nodes.size)
        vm.beginMotionKeyDrag()
        vm.dragMotionKeys(.1f)
        vm.dragMotionKeys(.3f)
        vm.endMotionKeyDrag()
        vm.endMotionKeyDrag()
        idle(vm, workspace)
        assertEquals(before + 1, workspace.history().nodes.size)
        assertEquals(.3f, vm.editingMotionClip()!!.curves.first().keys.first().time, .0001f)

        val head = workspace.snapshot().historyHeadNodeId
        val model = Oracles.hash(vm.state.value.previewModel!!.rig.puppet)
        vm.saveProjectNow(archive)
        assertFalse(vm.state.value.projectDirty)
        assertEquals(head, workspace.snapshot().historyHeadNodeId)
        workspace.open(archive)
        assertFalse(vm.state.value.projectDirty)
        assertEquals(0.25f, vm.state.value.parameterValues[probe])
        assertEquals(model, Oracles.hash(vm.state.value.previewModel!!.rig.puppet))
    }

    @Test fun recoveryRetryPersistsCurrentVersionWithoutAddingHistory() = editor { _, workspace ->
        val before = workspace.snapshot()
        val nodes = workspace.history().nodes.size
        workspace.retryPersistence()
        val saved = withTimeout(20_000) { workspace.observePersistence().first {
            it.state == before.state && it.phase == io.github.psd2live.application.WorkspacePersistencePhase.SAVED
        } }
        assertEquals(before.projectId, saved.projectId)
        assertEquals(before.state, workspace.stateToken())
        assertEquals(nodes, workspace.history().nodes.size)
        assertTrue(workspace.hasUnsavedChanges(), "A recovery checkpoint is not the user's project archive")
    }
}
