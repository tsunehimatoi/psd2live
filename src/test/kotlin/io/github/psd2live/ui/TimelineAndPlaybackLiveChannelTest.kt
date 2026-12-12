package io.github.psd2live.ui

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionHandle
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionCurveMath
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.scenario.Studio
import io.github.psd2live.scenario.req
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.LiveHoverChannel
import io.github.psd2live.ui.state.MotionKeyRef
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.previewPanelState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TimelineAndPlaybackLiveChannelTest {
	@TempDir lateinit var temp: Path

	@Test
	fun liveHoverChannelDeduplicatesAndIncrementsVersion() {
		val channel = LiveHoverChannel()
		assertNull(channel.hoveredLayerId)
		assertNull(channel.hoveredDeformerId)
		assertEquals(0L, channel.version)

		assertFalse(channel.update(null, null))
		assertEquals(0L, channel.version)

		assertTrue(channel.update("layer_a", null))
		assertEquals("layer_a", channel.hoveredLayerId)
		assertNull(channel.hoveredDeformerId)
		assertEquals(1L, channel.version)

		assertFalse(channel.update("layer_a", null))
		assertEquals(1L, channel.version)

		assertTrue(channel.update(null, "deform_1"))
		assertNull(channel.hoveredLayerId)
		assertEquals("deform_1", channel.hoveredDeformerId)
		assertEquals(2L, channel.version)

		assertTrue(channel.clear())
		assertNull(channel.hoveredLayerId)
		assertNull(channel.hoveredDeformerId)
		assertEquals(3L, channel.version)
	}

	@Test
	fun viewModelHoverRoutesToLiveChannelWhenCompositedWithoutMutatingUiState() {
		PSD2LiveViewModel().use { vm ->
			vm.compositorActiveCheck = { true }
			val stateBefore = vm.state.value
			val v0 = vm.liveHoverVersion()

			vm.setHoveredItem("layer_hair", null)
			assertEquals("layer_hair", vm.liveHoveredLayerId())
			assertNull(vm.liveHoveredDeformerId())
			assertTrue(vm.liveHoverVersion() > v0)
			assertSame(stateBefore, vm.state.value, "Composited hover must not replace global _uiState")
			assertNull(vm.state.value.hoveredLayerId)

			val v1 = vm.liveHoverVersion()
			vm.setHoveredItem("layer_hair", null)
			assertEquals(v1, vm.liveHoverVersion())

			vm.setHoveredItem(null, "deform_head")
			assertNull(vm.liveHoveredLayerId())
			assertEquals("deform_head", vm.liveHoveredDeformerId())
			assertTrue(vm.liveHoverVersion() > v1)
			assertSame(stateBefore, vm.state.value)

			vm.setHoveredItem(null, null)
			assertNull(vm.liveHoveredLayerId())
			assertNull(vm.liveHoveredDeformerId())

			// Software fallback still updates _uiState.
			vm.compositorActiveCheck = { false }
			vm.setHoveredItem("layer_eye", null)
			assertEquals("layer_eye", vm.state.value.hoveredLayerId)
			assertEquals("layer_eye", vm.liveHoveredLayerId())
		}
	}

	@Test
	fun compositedPlaybackAndPlayheadScrubAvoidUiStateChurnAndSyncOnEnd() = runBlocking {
		val angle = ParameterId("ParamAngleX")
		val clip = MotionClip(
			id = "scrub-test",
			name = "Scrub test",
			loop = false,
			duration = 2f,
			fadeIn = 0f,
			fadeOut = 0f,
			curves = listOf(MotionCurveMath.linear(angle.raw, listOf(0f to -20f, 2f to 20f))),
		)
		lateinit var archive: Path
		Studio.run(temp, Characters.head(physics = false)) {
			edit("add scrub test clip", "motion_put", req("clip" to MotionClips.toJson(clip)))
			archive = save()
		}

		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("store-playback")).use { workspace ->
					vm.attachWorkspace(workspace)
					workspace.open(archive)
					withTimeout(30_000L) {
						while (vm.state.value.previewModel == null || vm.state.value.isBusy) delay(10L)
					}

					vm.setCanvasMode(vm.state.value.activeCanvas.id, CanvasMode.PREVIEW)
					vm.openMotionInEditor(clip.id, focus = false)
					val releasePanel = vm.registerCompositedTimelinePanel()
					try {
						vm.compositorActiveCheck = { true }

						// 1. Live playback frame routes through LivePoseChannel without updating previewParameterValues.
						vm.setMotionEditorPlaying(true)
						val playingState = vm.state.value
						val previewValuesBefore = playingState.previewPanelState().previewParameterValues
						val liveVersionBefore = vm.livePoseVersion
						val midFrame = workspace.playbackFrame(0.5f)
						vm.applyPlaybackFrame(midFrame, commandsSeen = null)
						assertEquals(
							previewValuesBefore,
							vm.state.value.previewPanelState().previewParameterValues,
							"Active composited playback must not churn previewParameterValues in _uiState",
						)
						assertTrue(vm.livePoseVersion > liveVersionBefore)
						assertTrue(vm.motionEditor.livePlayhead > 0f)

						// 2. Stopping playback syncs final previewParameterValues into _uiState.
						vm.setMotionEditorPlaying(false)
						val pausedFrame = workspace.playbackFrame(0f)
						vm.applyPlaybackFrame(pausedFrame, commandsSeen = null)
						assertFalse(vm.motionEditor.playing)
						assertNotNull(vm.state.value.previewPanelState().previewParameterValues[angle])

						// 3. Timeline ruler scrub routes through live playhead + LivePoseChannel without Compose snapshot churn.
						val snapshotPlayheadBefore = vm.motionEditor.playhead
						vm.beginMotionPlayheadScrub()
						assertTrue(vm.motionEditor.scrubbing)
						assertTrue(vm.parameterScrubActive)

						val stateDuringScrub = vm.state.value
						val scrubVersionBefore = vm.parameterScrubVersion
						vm.scrubMotionPlayhead(1.5f)
						assertEquals(1.5f, vm.motionEditor.livePlayhead, 0.001f)
						assertEquals(snapshotPlayheadBefore, vm.motionEditor.playhead, 0.001f, "Scrub must not mutate Compose playhead snapshot")
						assertSame(stateDuringScrub, vm.state.value, "Composited playhead scrub must not mutate _uiState")
						assertTrue(vm.parameterScrubVersion > scrubVersionBefore)
						assertTrue(vm.hasActiveParameterScrub())
						assertEquals(10f, vm.liveParameterValueNonSnapshot(angle, 0f), 0.1f)

						vm.endMotionPlayheadScrub()
						assertFalse(vm.motionEditor.scrubbing)
						assertEquals(1.5f, vm.motionEditor.playhead, 0.001f)
						assertEquals(10f, vm.state.value.previewPanelState().previewParameterValues[angle] ?: Float.NaN, 0.2f)
					} finally {
						releasePanel()
					}
				}
			}
		}
	}

	@Test
	fun timelineKeyAndHandleDragUseLiveDraftWithoutMutatingRigEditsUntilRelease() = runBlocking {
		val angle = ParameterId("ParamAngleX")
		val clip = MotionClip(
			id = "drag-test",
			name = "Drag test",
			loop = false,
			duration = 2f,
			fadeIn = 0f,
			fadeOut = 0f,
			curves = listOf(MotionCurveMath.linear(angle.raw, listOf(0.5f to 0f, 1.5f to 10f))),
		)
		lateinit var archive: Path
		Studio.run(temp, Characters.head(physics = false)) {
			edit("add drag test clip", "motion_put", req("clip" to MotionClips.toJson(clip)))
			archive = save()
		}

		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("store-drag")).use { workspace ->
					vm.attachWorkspace(workspace)
					workspace.open(archive)
					withTimeout(30_000L) {
						while (vm.state.value.previewModel == null || vm.state.value.isBusy) delay(10L)
					}

					vm.compositorActiveCheck = { true }
					vm.openMotionInEditor(clip.id, focus = false)
					val origin = requireNotNull(vm.editingMotionClip())
					val initialRef = MotionKeyRef(angle.raw, 0.5f)
					vm.motionEditor.selection = setOf(initialRef)

					val rigEditsBefore = vm.state.value.rigEdits
					val draftVersionBefore = vm.motionEditor.liveDraftVersion
					val historyBefore = workspace.history().nodes.size

					// Dragging keys updates non-snapshot liveDraftClip without mutating rigEdits or Compose selection.
					vm.beginMotionKeyDrag()
					vm.dragMotionKeys(dt = 0.25f, dv = 0f, normalized = false)
					assertSame(rigEditsBefore, vm.state.value.rigEdits, "Key drag must not mutate _state.rigEdits per move")
					assertEquals(setOf(initialRef), vm.motionEditor.selection, "Key drag must not mutate Compose selection per move")
					assertTrue(vm.motionEditor.liveDraftVersion > draftVersionBefore)
					assertEquals(0.75f, vm.motionEditor.effectiveClip(origin).curve(angle.raw)!!.keys.first().time, 0.001f)
					assertEquals(0.75f, vm.motionEditor.effectiveSelection().single().time, 0.001f)

					// Cancelling clears the live draft and preserves original state.
					vm.cancelMotionKeyDrag()
					assertNull(vm.motionEditor.liveDraftClip)
					assertEquals(origin, vm.motionEditor.effectiveClip(origin))
					assertEquals(historyBefore, workspace.history().nodes.size)

					// Dragging handle updates live draft without mutating rigEdits, then commits once on release.
					vm.beginMotionKeyDrag()
					vm.dragMotionHandle(initialRef, outgoing = true, handle = MotionHandle(0.4f, 5f))
					assertSame(rigEditsBefore, vm.state.value.rigEdits)
					val draftedHandle = vm.motionEditor.effectiveClip(origin).curve(angle.raw)!!.keys.first().outHandle
					assertEquals(0.4f, draftedHandle.x, 0.001f)
					assertEquals(5f, draftedHandle.y, 0.001f)

					vm.endMotionKeyDrag()
					assertNull(vm.motionEditor.liveDraftClip)
					withTimeout(15_000L) {
						while (workspace.history().nodes.size == historyBefore || vm.state.value.workspaceEditBusy) delay(10L)
					}
					assertEquals(historyBefore + 1, workspace.history().nodes.size)
					assertNotEquals(origin, vm.editingMotionClip())
					assertEquals(0.4f, vm.editingMotionClip()!!.curve(angle.raw)!!.keys.first().outHandle.x, 0.001f)
				}
			}
		}
	}
}
