/**
 * Verifies live pose channel scrubbing, atomic scrub commit, and view-model pose version updates.
 */
package io.github.psd2live.ui

import io.github.psd2live.application.PendingPoseCommit
import io.github.psd2live.application.PlaybackFrameData
import io.github.psd2live.application.WorkspacePose
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.LivePoseChannel
import io.github.psd2live.ui.state.PSD2LiveViewModel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ParameterScrubChannelTest {
	private lateinit var tempDir: Path
	private lateinit var vm: PSD2LiveViewModel
	private lateinit var workspace: DesktopWorkspace

	@BeforeAll
	fun setUpFixture() = runBlocking {
		tempDir = Files.createTempDirectory("psd2live-param-scrub-")
		withContext(Dispatchers.Main) {
			vm = PSD2LiveViewModel()
			workspace = DesktopWorkspace(vm, tempDir.resolve("store"))
			vm.attachWorkspace(workspace)
			val path = Characters.headPsd(tempDir)
			workspace.importPsd(path.toString(), discardUnsaved = true)
			awaitState(
				description = "initial headPsd import",
				timeoutMs = 30_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { vm.state.value.previewModel != null && !vm.state.value.isBusy }
		}
	}

	@AfterAll
	fun tearDownFixture() {
		runBlocking {
			withContext(Dispatchers.Main) {
				if (::workspace.isInitialized) workspace.close()
				if (::vm.isInitialized) vm.close()
			}
		}
		if (::tempDir.isInitialized) tempDir.toFile().deleteRecursively()
	}

	@Test
	@Order(1)
	fun livePoseChannelTracksScrubVersionAndIteratesOverrides() {
		val channel = LivePoseChannel()
		val px = ParameterId("ParamAngleX")
		val py = ParameterId("ParamAngleY")
		channel.syncParameters(
			listOf(
				Parameter(id = px, name = "Angle X", min = -30f, max = 30f, default = 0f),
				Parameter(id = py, name = "Angle Y", min = -30f, max = 30f, default = 0f),
			),
		)
		channel.syncAuthored(mapOf(px to 2f, py to 4f))

		assertFalse(channel.hasScrub())
		val v0 = channel.scrubVersion

		channel.setScrubValues(mapOf(px to 18f), mapOf(px to 18f))
		assertTrue(channel.hasScrub())
		assertTrue(channel.scrubVersion > v0)
		assertEquals(18f, channel.readValue(px, 0f))
		assertEquals(4f, channel.readValue(py, 0f))

		val seen = mutableMapOf<ParameterId, Float>()
		channel.forEachScrubValue { id, value -> seen[id] = value }
		assertEquals(mapOf(px to 18f), seen)

		val v1 = channel.scrubVersion
		channel.clearScrubValues()
		assertFalse(channel.hasScrub())
		assertTrue(channel.scrubVersion > v1)
		assertEquals(2f, channel.readValue(px, 0f))

		// Committing scrub values while a live/physics frame is active must promote both authored and live-driven
		// slots atomically so releasing the slider never flashes a 1-frame snap-back.
		channel.publishLivePose(mapOf(px to 2f, py to 9f))
		channel.setScrubValues(mapOf(px to 24f), mapOf(px to 24f))
		assertEquals(24f, channel.readValue(px, 0f))
		assertEquals(9f, channel.readValue(py, 0f))
		channel.commitScrubValues(mapOf(px to 24f))
		assertFalse(channel.hasScrub())
		assertEquals(24f, channel.readValue(px, 0f))
		assertEquals(9f, channel.readValue(py, 0f))
	}

	@Test
	@Order(2)
	fun viewModelScrubUpdatesPoseVersionCommitsOnEndAndDiscardsOnCancel() = runBlocking {
		withContext(Dispatchers.Main) {
			vm.setMouseTrackingEnabled(false)
			vm.setAnimationEnabled(false)
			awaitState(
				description = "reset tracking/animation before test",
				timeoutMs = 5_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { !vm.state.value.isBusy && !vm.state.value.poseCommitBusy }
			val parameter = requireNotNull(vm.state.value.previewModel?.rig?.puppet?.parameters?.firstOrNull())
			val slot = vm.liveParameterSlotOf(parameter.id)
			val initialValue = vm.state.value.parameterValues[parameter.id] ?: parameter.default
			val scrubbedA = ((parameter.min + parameter.max) * 0.5f + 5f).coerceIn(parameter.min, parameter.max)
			val scrubbedB = (parameter.min + 3f).coerceIn(parameter.min, parameter.max)

			val versionBefore = vm.parameterScrubVersion
			vm.beginParameterScrub()
			vm.setParameterValueFromPanel(parameter.id, scrubbedA)
			assertTrue(vm.hasActiveParameterScrub())
			assertTrue(vm.parameterScrubVersion > versionBefore)
			assertEquals(scrubbedA, vm.parameterScrubPose(vm.state.value, vm.state.value.parameterValues)[parameter.id])
			assertEquals(scrubbedA, vm.liveParameterValueAtSlot(slot, parameter.id, parameter.default))

			vm.endParameterScrub()
			assertFalse(vm.hasActiveParameterScrub())
			assertEquals(scrubbedA, vm.state.value.parameterValues[parameter.id])

			// Cancel after a second scrub leaves the previously committed value intact.
			vm.beginParameterScrub()
			vm.setParameterValueFromPanel(parameter.id, scrubbedB)
			assertEquals(scrubbedB, vm.parameterScrubPose(vm.state.value, vm.state.value.parameterValues)[parameter.id])
			vm.cancelParameterScrub()
			assertFalse(vm.hasActiveParameterScrub())
			assertEquals(scrubbedA, vm.liveParameterValueAtSlot(slot, parameter.id, parameter.default))
			assertEquals(scrubbedA, vm.state.value.parameterValues[parameter.id] ?: initialValue)

			// Signed zero (-0.0f vs +0.0f) in applyPreviewSession with a PendingPoseCommit must not
			// falsely trigger resetMotionDynamics() or disable an already-active animation flag.
			awaitState(
				description = "previous scrub commit settle",
				timeoutMs = 5_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { !vm.state.value.poseCommitBusy }
			vm.setParameterValueFromPanel(parameter.id, -0.0f)
			awaitState(
				description = "signed zero pose commit settle",
				timeoutMs = 5_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { !vm.state.value.poseCommitBusy && vm.state.value.parameterValues[parameter.id] == 0.0f }
			assertEquals(0.0f, vm.state.value.parameterValues[parameter.id])
			vm.setAnimationEnabled(true)
			awaitState(
				description = "animation enabled flag",
				timeoutMs = 5_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { vm.state.value.animationEnabled }
			val animatedState = vm.state.value
			assertTrue(animatedState.animationEnabled)
			val negZeroPose = animatedState.parameterValues + (parameter.id to -0.0f)
			vm.applyPreviewSession(
				animatedState,
				WorkspacePose(negZeroPose, animatedState.lockedParameters),
				persistedChange = false,
				commit = PendingPoseCommit(id = 999L, workspaceId = animatedState.activeWorkspace.id),
			)
			assertTrue(
				vm.state.value.animationEnabled,
				"applyPreviewSession must treat -0.0f and +0.0f as equal so it does not reset dynamics",
			)
			vm.setAnimationEnabled(false)
		}
	}

	@Test
	@Order(3)
	fun livePoseChannelNeverTearsDuringConcurrentSyncAndPublish() {
		val channel = LivePoseChannel()
		val px = ParameterId("ParamAngleX")
		val py = ParameterId("ParamAngleY")
		channel.syncParameters(
			listOf(
				Parameter(id = px, name = "Angle X", min = -30f, max = 30f, default = 0f),
				Parameter(id = py, name = "Angle Y", min = -30f, max = 30f, default = 0f),
			),
		)
		val slotX = channel.slotOf(px)
		val slotY = channel.slotOf(py)
		channel.syncAuthored(mapOf(px to 15f, py to 12f))
		channel.publishLivePose(mapOf(px to 15f, py to 12f))

		val startLatch = CountDownLatch(1)
		val stop = AtomicBoolean(false)
		val failure = AtomicReference<Throwable?>(null)

		val writerAuthored = Thread {
			startLatch.await()
			try {
				for (i in 1..4000) {
					val vx = 10f + (i % 15)
					val vy = 10f + ((i + 3) % 15)
					channel.syncAuthored(mapOf(px to vx, py to vy))
				}
			} catch (t: Throwable) {
				failure.compareAndSet(null, t)
			}
		}
		val writerLive = Thread {
			startLatch.await()
			try {
				for (i in 1..4000) {
					val vx = 20f + (i % 10)
					val vy = 20f + ((i + 5) % 10)
					channel.publishLivePose(mapOf(px to vx, py to vy))
				}
			} catch (t: Throwable) {
				failure.compareAndSet(null, t)
			}
		}
		val reader = Thread {
			startLatch.await()
			try {
				while (!stop.get()) {
					val rx = channel.readValueAtSlot(slotX, px, 0f)
					val ry = channel.readValueAtSlot(slotY, py, 0f)
					if (rx < 10f || ry < 10f) {
						throw AssertionError("Observed torn/default value during concurrent write: rx=$rx ry=$ry")
					}
				}
			} catch (t: Throwable) {
				failure.compareAndSet(null, t)
			}
		}

		writerAuthored.start()
		writerLive.start()
		reader.start()
		startLatch.countDown()
		writerAuthored.join(10_000L)
		writerLive.join(10_000L)
		stop.set(true)
		reader.join(10_000L)
		failure.get()?.let { throw it }
	}

	@Test
	@Order(4)
	fun applyPlaybackFrameDataAndApplyPreviewSessionDoNotDeadlock() = runBlocking {
		withContext(Dispatchers.Main) {
			vm.setMouseTrackingEnabled(false)
			vm.setAnimationEnabled(false)
			awaitState(
				description = "reset tracking/animation before test",
				timeoutMs = 5_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { !vm.state.value.isBusy && !vm.state.value.poseCommitBusy }
			val parameter = requireNotNull(vm.state.value.previewModel?.rig?.puppet?.parameters?.firstOrNull())
			val baseline = vm.state.value
			val projectId = requireNotNull(baseline.projectId)
			val workspaceId = baseline.activeWorkspace.id
			val stateToken = requireNotNull(vm.currentWorkspaceState())

			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(2)
			val failure = AtomicReference<Throwable?>(null)

			val tPlayback = Thread {
				startLatch.await()
				try {
					for (i in 0 until 150) {
						val value = ((i % 20) - 10).toFloat()
						vm.applyPlaybackFrameData(
							PlaybackFrameData(
								projectId = projectId,
								state = stateToken,
								workspaceId = workspaceId,
								clipId = null,
								time = 0f,
								playing = false,
								tracking = false,
								animation = false,
								elapsed = 0.0,
								smoothTracking = false,
								sequence = i.toLong() + 1L,
								activeMotion = null,
								pointerActive = false,
								values = mapOf(parameter.id to value),
							),
						)
					}
				} catch (t: Throwable) {
					failure.compareAndSet(null, t)
				} finally {
					doneLatch.countDown()
				}
			}

			val tPreviewSession = Thread {
				startLatch.await()
				try {
					for (i in 0 until 150) {
						val value = ((i % 20) - 10).toFloat()
						vm.applyPreviewSession(
							baseline,
							WorkspacePose(baseline.parameterValues + (parameter.id to value), baseline.lockedParameters),
							persistedChange = false,
						)
					}
				} catch (t: Throwable) {
					failure.compareAndSet(null, t)
				} finally {
					doneLatch.countDown()
				}
			}

			tPlayback.start()
			tPreviewSession.start()
			startLatch.countDown()
			val finished = withContext(Dispatchers.IO) { doneLatch.await(10L, TimeUnit.SECONDS) }
			assertTrue(finished, "Deadlock or hang detected between applyPlaybackFrameData and applyPreviewSession")
			failure.get()?.let { throw it }
		}
	}

	@Test
	@Order(5)
	fun fastBackToBackScrubAndTrackingIdleDoNotSnapBackOrResetPhysics() = runBlocking {
		withContext(Dispatchers.Main) {
			vm.setMouseTrackingEnabled(true)
			vm.setGeneratePhysics(true)
			awaitState(
				description = "mouse tracking and physics enable",
				timeoutMs = 10_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { !vm.state.value.isBusy && vm.state.value.mouseTrackingEnabled && vm.state.value.generatePhysics }

			val model = requireNotNull(vm.state.value.previewModel)
			val angleX = StandardParameters.ANGLE_X.takeIf { id -> model.rig.puppet.parameters.any { it.id == id } }
				?: requireNotNull(model.rig.puppet.parameters.firstOrNull()?.id)
			val slotX = vm.liveParameterSlotOf(angleX)
			val previewCanvas = vm.state.value.activeWorkspace.canvases.firstOrNull { it.mode == CanvasMode.PREVIEW }
				?: vm.state.value.activeCanvas
			val viewId = "${vm.state.value.projectOpenGeneration}/${vm.state.value.activeWorkspace.id}/${previewCanvas.id}/PREVIEW"

			vm.updatePointer(0.75f, 0.35f, owner = viewId)

			// Scrub 1
			vm.beginParameterScrub()
			vm.setParameterValueFromPanel(angleX, 18f)
			vm.endParameterScrub()

			// Immediately start Scrub 2 before Scrub 1 async commit has settled.
			val baselineDuringScrub1End = vm.state.value
			vm.beginParameterScrub()
			vm.setParameterValueFromPanel(angleX, -14f)
			assertEquals(-14f, vm.liveParameterValueAtSlot(slotX, angleX, 0f))

			vm.setAnimationEnabled(true)
			val animBefore = vm.state.value
			vm.applyPreviewSession(
				animBefore,
				WorkspacePose(baselineDuringScrub1End.parameterValues, animBefore.lockedParameters),
				persistedChange = false,
				commit = PendingPoseCommit(id = 0L, workspaceId = animBefore.activeWorkspace.id),
			)
			assertTrue(vm.state.value.animationEnabled, "In-flight commit while a newer scrub is active must not reset dynamics")
			vm.setAnimationEnabled(false)
			assertEquals(-14f, vm.liveParameterValueAtSlot(slotX, angleX, 0f))

			// Finish Scrub 2 -> value must stay -14f immediately and across async commit settlement.
			vm.endParameterScrub()
			assertEquals(-14f, vm.liveParameterValueAtSlot(slotX, angleX, 0f))
			assertEquals(-14f, vm.state.value.parameterValues[angleX])

			awaitState(
				description = "scrub 2 pose commit settle",
				timeoutMs = 5_000L,
				failureMessage = { vm.state.value.errorMessage },
			) { !vm.state.value.poseCommitBusy }
			assertEquals(-14f, vm.liveParameterValueAtSlot(slotX, angleX, 0f))

			val stateNow = vm.state.value
			vm.applyPlaybackFrameData(
				PlaybackFrameData(
					projectId = requireNotNull(stateNow.projectId),
					state = requireNotNull(vm.currentWorkspaceState()),
					workspaceId = stateNow.activeWorkspace.id,
					clipId = null,
					time = 0f,
					playing = false,
					tracking = stateNow.mouseTrackingEnabled,
					animation = false,
					elapsed = 0.0,
					smoothTracking = stateNow.smoothMouseTracking,
					sequence = Long.MAX_VALUE / 2,
					activeMotion = null,
					pointerActive = false,
					values = mapOf(angleX to 0f),
				),
				commandsSeen = null,
			)
			vm.requestSdkFrame(width = 64, height = 64, scale = 1f, offsetX = 0f, offsetY = 0f, viewId = viewId)
			assertEquals(-14f, vm.liveParameterValueAtSlot(slotX, angleX, 0f))
			assertFalse(angleX in vm.livePose.value, "Non-physics authored parameter must not be injected into livePose on preservePhysicsFrame")
			assertTrue(abs((vm.state.value.parameterValues[angleX] ?: 0f) - (-14f)) < 1e-4f)
		}
	}
}
