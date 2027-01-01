/**
 * Verifies that layout workspace uses the temporary animated preview model only while preview mode
 * is visible and leaves project history untouched.
 */
package io.github.psd2live.ui.state

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionCurveMath
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.*

@Tag("integration")
class LayoutAnimationPreviewTest {
    @TempDir lateinit var temp: Path

    @Test fun layoutUsesTheTemporaryModelOnlyWhenItsPreviewIsVisible(): Unit = runBlocking {
        val angle = ParameterId("ParamAngleZ")
        val clip = MotionClip("layout-turn", "Layout turn", loop = false, duration = 2f, fadeIn = 0f, fadeOut = 0f,
            curves = listOf(MotionCurveMath.linear(angle.raw, listOf(0f to 0f, 2f to 30f))))
        val base = Characters.withPlacedHat()
        val initialModel = io.github.psd2live.core.PSD2LivePipeline().apply { deferRuntimeBundles = true }
            .buildPreview(base.source, base.config())
        val doc = base.withScene(
            io.github.psd2live.core.scene.SceneStateMapper.fromRig(
                rig = initialModel.authored.rig,
                source = base.source,
                assets = base.assets,
                atlas = initialModel.atlas,
            ),
        )
        val archive = temp.resolve("layout-placed-hat.psd2live")
        val revision = WorkspaceRevisions.of(doc)
        val tree = WorkspaceHistoryTree(doc, revision, revision)
        val seedStore = WorkspaceStore(temp.resolve("seed-store"))
        seedStore.persistHistory("layout-preview-test", tree.state())
        ProjectRepository(writeHeadCache = false).save(
            ProjectSaveCapture("layout-preview-test", tree.state(), JsonObject(emptyMap()), null, seedStore),
            archive,
        )

        withContext(Dispatchers.Main) {
            PSD2LiveViewModel().use { viewModel ->
                DesktopWorkspace(viewModel, temp.resolve("desktop-store")).use { workspace ->
                    viewModel.attachWorkspace(workspace)
                    workspace.open(archive)
                    workspace.applyDocumentEdits(
                        workspace.snapshot().state,
                        "Add turn curve",
                        listOf(io.github.psd2live.application.WorkspaceDocumentOperation(
                            "motion_put",
                            kotlinx.serialization.json.buildJsonObject { put("clip", MotionClips.toJson(clip)) },
                        )),
                        MutationAuthor.USER,
                    )
                    viewModel.openWorkspacePreset(WorkspacePreset.LAYOUT)
                    val editing = viewModel.state.value
                    val original = assertNotNull(editing.previewModel)
                    val hat = DrawableId(original.rig.ownLayerIdByDrawableId.entries.single { it.value == "hat" }.key)
                    assertNull(viewModel.layoutAnimationPreview.value?.forState(editing))
                    assertNull(original.rig.puppet.drawables.single { it.id == hat }.parentDeformerId)

                    viewModel.setCanvasMode(editing.activeCanvas.id, CanvasMode.PREVIEW)
                    val presentation = withTimeout(10_000) { viewModel.layoutAnimationPreview.first { it != null } }!!
                    val playing = viewModel.state.value
                    val display = assertNotNull(presentation.forState(playing))
                    assertSame(original, playing.previewModel)
                    assertEquals("DeformHeadContainer", display.rig.puppet.drawables.single { it.id == hat }.parentDeformerId?.raw)
                    val head = workspace.history().headNodeId
                    viewModel.openMotionInEditor(clip.id, focus = false)
                    viewModel.setMotionEditorPlaying(true)
                    val frame = workspace.playbackFrame(0.75f)
                    val pose = frame.getValue("values").jsonObject.entries.associate { (id, value) ->
                        ParameterId(id) to value.jsonPrimitive.float
                    }
                    val rest = RigCanvasSupport.evaluateExact(display).worldPositions.getValue(hat)
                    val moved = RigCanvasSupport.evaluateExact(display, pose).worldPositions.getValue(hat)
                    assertTrue(moved.indices.maxOf { abs(moved[it] - rest[it]) } > 1f)
                    val end = workspace.playbackFrame(1f)
                    val held = if (end.getValue("values").jsonObject.getValue(angle.raw).jsonPrimitive.float == 30f) end
                        else workspace.playbackFrame(1f)
                    viewModel.applyPlaybackFrame(held)
                    val paused = viewModel.state.value.previewPanelState()
                    assertFalse(paused.animationEnabled)
                    assertEquals(30f, paused.previewParameterValues[angle])
                    val heldShape = RigCanvasSupport.evaluateExact(display, paused.previewParameterValues).worldPositions.getValue(hat)
                    assertTrue(heldShape.indices.maxOf { abs(heldShape[it] - moved[it]) } > 1f)
                    assertEquals(head, workspace.history().headNodeId)

                    viewModel.setCanvasMode(playing.activeCanvas.id, CanvasMode.EDIT)
                    awaitState(
                        description = "exit layout preview mode",
                        timeoutMs = 5_000L,
                        failureMessage = { viewModel.state.value.errorMessage },
                    ) { viewModel.state.value.activeCanvas.mode == CanvasMode.EDIT }
                    assertNull(presentation.forState(viewModel.state.value))
                    assertSame(original, viewModel.state.value.previewModel)
                }
            }
        }
    }
}
