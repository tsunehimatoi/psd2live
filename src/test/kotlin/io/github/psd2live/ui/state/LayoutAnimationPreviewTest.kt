package io.github.psd2live.ui.state

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionCurveMath
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.scenario.Characters
import io.github.psd2live.scenario.Studio
import io.github.psd2live.scenario.req
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import kotlin.test.*

class LayoutAnimationPreviewTest {
    @TempDir lateinit var temp: Path

    @Test fun layoutUsesTheTemporaryModelOnlyWhenItsPreviewIsVisible(): Unit = runBlocking {
        val angle = ParameterId("ParamAngleZ")
        val clip = MotionClip("layout-turn", "Layout turn", loop = false, duration = 2f, fadeIn = 0f, fadeOut = 0f,
            curves = listOf(MotionCurveMath.linear(angle.raw, listOf(0f to 0f, 2f to 30f))))
        lateinit var archive: Path
        Studio.run(temp, Characters.withPlacedHat()) {
            edit("add a turn curve", "motion_put", req("clip" to MotionClips.toJson(clip)))
            archive = save()
        }
        PSD2LiveViewModel().use { viewModel ->
            DesktopWorkspace(viewModel, temp.resolve("desktop-store")).use { workspace ->
                viewModel.attachWorkspace(workspace)
                workspace.open(archive)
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
                assertNull(presentation.forState(viewModel.state.value))
                assertSame(original, viewModel.state.value.previewModel)

                val saved = temp.resolve("Layout-preview.psd2live")
                assertEquals(head, workspace.save(saved))
                workspace.open(saved)
                viewModel.openWorkspacePreset(WorkspacePreset.LAYOUT)
                val reopened = viewModel.state.value
                val reloaded = assertNotNull(reopened.previewModel)
                assertNotSame(original, reloaded)
                assertNull(presentation.forState(reopened))
                viewModel.setCanvasMode(reopened.activeCanvas.id, CanvasMode.PREVIEW)
                withTimeout(10_000) {
                    viewModel.layoutAnimationPreview.first { it?.forState(viewModel.state.value) != null }
                }
                assertNull(reloaded.rig.puppet.drawables.single { it.id == hat }.parentDeformerId)

                System.getenv("PSD2LIVE_LAYOUT_PREVIEW_EVIDENCE")?.let { directory ->
                    val target = Files.createDirectories(Path.of(directory)).resolve(saved.fileName)
                    Files.copy(saved, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
}
