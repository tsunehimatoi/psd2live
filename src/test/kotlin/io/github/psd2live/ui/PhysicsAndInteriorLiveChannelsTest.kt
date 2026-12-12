package io.github.psd2live.ui

import androidx.compose.runtime.snapshots.Snapshot
import io.github.psd2live.algorithms.physics.PhysicsInput
import io.github.psd2live.algorithms.physics.PhysicsOutput
import io.github.psd2live.algorithms.physics.PhysicsSegment
import io.github.psd2live.algorithms.physics.PhysicsSourceType
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.PhysicsEngine
import io.github.psd2live.document.interior.InteriorMotionSettings
import io.github.psd2live.document.interior.InteriorSurfaceSettings
import io.github.psd2live.document.interior.NativeInteriorEffect
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.InteriorController
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.physics.PendulumHandle
import io.github.psd2live.ui.views.physics.PendulumRuntime
import io.github.psd2live.ui.views.physics.computeResponseTraceOffUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhysicsAndInteriorLiveChannelsTest {
	@TempDir lateinit var temp: Path

	private fun samplePhysics(): Pair<RigPhysicsEdit, Map<String, PhysicsEngine.Range>> {
		val setting = RigPhysicsEdit(
			id = "hair_front",
			name = "Front Hair",
			inputs = listOf(PhysicsInput("ParamAngleX", 100f, PhysicsSourceType.X)),
			outputs = listOf(PhysicsOutput("ParamHairFront", 1, 1.5f)),
			segments = listOf(PhysicsSegment(length = 10f, mobility = 0.85f, delay = 0.8f, acceleration = 1.5f)),
		)
		val ranges = mapOf(
			"ParamAngleX" to PhysicsEngine.Range(-30f, 30f, 0f),
			"ParamHairFront" to PhysicsEngine.Range(-1f, 1f, 0f),
		)
		return setting to ranges
	}

	@Test
	fun pendulumRuntimePeaksAndHoverAvoidComposeSnapshotChurn() {
		val (setting, ranges) = samplePhysics()
		val runtime = PendulumRuntime()
		runtime.syncCommitted(setting, ranges, 60)

		val reads = mutableListOf<Any>()
		val writes = mutableListOf<Any>()
		val snapshot = Snapshot.takeMutableSnapshot(
			readObserver = { reads.add(it) },
			writeObserver = { writes.add(it) },
		)
		try {
			snapshot.enter {
				runtime.hovered = PendulumHandle.Length(0)
				runtime.active = PendulumHandle.Length(0)
				runtime.dropVertex = 1
				runtime.audition.target(1f, 0f)
				val frame = runtime.audition.step(mapOf("ParamAngleX" to 25f), 1f / 60f, steps = 10)
				runtime.publishPeaks(200_000_000L, frame, composited = true)
				val _peaks = runtime.peaks
				val _hovered = runtime.hovered
				val _active = runtime.active
				val _drop = runtime.dropVertex
				assertNotNull(_peaks)
				assertNotNull(_hovered)
				assertNotNull(_active)
				assertEquals(1, _drop)
				runtime.resetPeaks(composited = true)
			}
		} finally {
			snapshot.dispose()
		}
		assertTrue(reads.isEmpty(), "Expected zero Compose snapshot reads in composited mode, got $reads")
		assertTrue(writes.isEmpty(), "Expected zero Compose snapshot writes in composited mode, got $writes")
		assertTrue(runtime.peaks.isEmpty())
		assertTrue(runtime.peaksVersion > 0L)
	}

	@Test
	fun pendulumRuntimeDraftUpdatesAuditionLiveAndCommitsOnceOnRelease() {
		val (initial, ranges) = samplePhysics()
		val runtime = PendulumRuntime()
		runtime.syncCommitted(initial, ranges, 60)

		val committed = mutableListOf<RigPhysicsEdit>()
		runtime.beginDraft(initial)
		assertTrue(runtime.isDrafting)

		// Simulate rapid pointer moves during a slider or handle drag.
		assertTrue(runtime.updateDraft(composited = true) { s ->
			s.copy(segments = s.segments.map { it.copy(length = 14.5f) })
		})
		assertTrue(runtime.updateDraft(composited = true) { s ->
			s.copy(segments = s.segments.map { it.copy(length = 18.0f, mobility = 0.95f) })
		})
		assertEquals(0, committed.size, "Must not commit while drag is in progress")
		assertEquals(18.0f, runtime.audition.frameOrNull()?.setting?.segments?.first()?.length)
		assertEquals(0.95f, runtime.currentSetting(initial).segments.first().mobility)
		assertEquals(18.0f, runtime.liveSettingFlow.value?.segments?.first()?.length)

		// Release commits once and holds pendingCommit until committed state catches up.
		runtime.finishDraft({ committed.add(it) }, composited = true)
		assertFalse(runtime.isDrafting)
		assertEquals(1, committed.size)
		assertEquals(18.0f, committed.single().segments.first().length)
		assertEquals(18.0f, runtime.currentSetting(initial).segments.first().length)

		// Once committed arrives, subsequent Undo (syncCommitted with initial) takes effect immediately.
		val landed = committed.single()
		runtime.syncCommitted(landed, ranges, 60)
		assertEquals(18.0f, runtime.currentSetting(landed).segments.first().length)
		runtime.syncCommitted(initial, ranges, 60)
		assertEquals(10.0f, runtime.currentSetting(initial).segments.first().length)

		// A no-op drag must not commit.
		runtime.beginDraft(initial)
		runtime.finishDraft({ committed.add(it) }, composited = true)
		assertEquals(1, committed.size)
	}

	@Test
	fun responseTraceEvaluatesOffUiThreadAndCachesReach() = runBlocking {
		val (setting, ranges) = samplePhysics()
		val runtime = PendulumRuntime()
		runtime.syncCommitted(setting, ranges, 60)

		val trace = computeResponseTraceOffUi(setting, ranges, 60)
		assertNotNull(trace)
		assertTrue(trace.times.isNotEmpty())
		assertTrue("ParamHairFront" in trace.outputs)

		runtime.latestResponseKey = Triple(setting, ranges, 60)
		runtime.latestResponseTrace = trace
		assertEquals(trace.reach, runtime.cachedResponseReach(setting, ranges, 60))
		val modified = setting.copy(segments = setting.segments.map { it.copy(length = 12f) })
		assertNull(runtime.cachedResponseReach(modified, ranges, 60))
	}

	@Test
	fun interiorControllerCompositedTrialStepsWithoutComposeSnapshotChurn() = runBlocking {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
					vm.attachWorkspace(workspace)
					val path = Characters.headPsd(temp)
					workspace.importPsd(path.toString(), discardUnsaved = true)
					withTimeout(30_000L) {
						while (vm.state.value.previewModel == null || vm.state.value.isBusy) delay(10L)
					}
					val model = requireNotNull(vm.state.value.previewModel)
					val drawable = requireNotNull(model.rig.puppet.drawables.firstOrNull { it.mesh != null })
					val mesh = drawable.mesh!!
					val sources = model.rig.puppet.parameters.filter { !it.repeat && it.min < it.default && it.default < it.max }.take(2)
					val irSources = io.github.psd2live.rig.model.RigIrMapper.parametersToIr(sources)
					val dynParam = io.github.psd2live.format.model.Parameter("test_interior_dyn_out", "Dyn Out", -1f, 1f, 0f)
					val form = io.github.psd2live.format.model.MeshShape(
						io.github.psd2live.format.model.Floats.wrap(FloatArray(mesh.positions.size)),
						0f,
						1f,
						io.github.psd2live.format.model.Rgb.White,
						io.github.psd2live.format.model.Rgb.Black,
					)
					val stamp = io.github.psd2live.core.interior.InteriorMeshStamp.of(mesh)
					val effect = NativeInteriorEffect(
						id = "test_interior",
						target = drawable.id.raw,
						name = drawable.name,
						enabled = true,
						settings = InteriorSurfaceSettings(),
						motion = InteriorMotionSettings(enabled = true),
						sources = irSources,
						created = emptySet(),
						generated = listOf(dynParam),
						bindings = listOf(
							io.github.psd2live.format.model.BlendBinding(
								irSources[0].id,
								io.github.psd2live.format.model.Floats.values(irSources[0].min, irSources[0].default, irSources[0].max),
								1,
								listOf(form, null, form),
							),
						),
						groups = listOf(
							RigPhysicsEdit(
								id = "test_interior_dyn",
								name = "Interior Dyn",
								inputs = listOf(PhysicsInput(irSources[0].id, 100f, PhysicsSourceType.X)),
								outputs = listOf(PhysicsOutput(dynParam.id, 1, 1.0f)),
								segments = listOf(PhysicsSegment(length = 10f, mobility = 0.8f, delay = 0.8f, acceleration = 1.5f)),
							),
						),
						meshStamp = stamp,
						guides = emptyList(),
						errorPixels = 0.0,
						tolerancePixels = 4.0,
					)

					val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
					val controller = InteriorController(
						state = { vm.state.value },
						backend = { workspace },
						scope = scope,
						editorFor = vm::canvasEditorFor,
						editVisibility = {},
						setView = { _, _, _, _, _ -> },
					)
					try {
						controller.setCompositedTrial(true)
						controller.poseTarget = 0.8f to -0.3f
						assertTrue(controller.trialActive)
						controller.startTrial(effect)
						assertTrue(controller.trialValues.isNotEmpty())
						val versionAfterStart = controller.trialVersion

						// Move target and step inside snapshot observer: zero Compose snapshot reads/writes.
						controller.poseTarget = -0.9f to 0.4f
						assertTrue(controller.trialActive)

						val reads = mutableListOf<Any>()
						val writes = mutableListOf<Any>()
						val snapshot = Snapshot.takeMutableSnapshot(
							readObserver = { reads.add(it) },
							writeObserver = { writes.add(it) },
						)
						try {
							snapshot.enter {
								val changed = controller.stepTrial(1f / 60f)
								assertTrue(changed)
								val pose = controller.poseFor(vm.state.value)
								assertTrue(pose.isNotEmpty())
								assertTrue(ParameterId("test_interiorTrial0") in pose)
							}
						} finally {
							snapshot.dispose()
						}
						assertTrue(reads.isEmpty(), "Expected zero Compose snapshot reads during composited trial, got $reads")
						assertTrue(writes.isEmpty(), "Expected zero Compose snapshot writes during composited trial, got $writes")
						assertTrue(controller.trialVersion > versionAfterStart)

						controller.stopTrial()
						assertFalse(controller.trialActive)
						assertNull(controller.poseTarget)
						assertTrue(controller.trialValues.isEmpty())
					} finally {
						controller.close()
						scope.cancel()
					}
				}
			}
		}
	}
}
