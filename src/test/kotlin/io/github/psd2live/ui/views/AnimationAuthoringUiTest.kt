/** Verifies animation authoring defaults, controller recording, physics/lip-sync baking, and modal focus. */
package io.github.psd2live.ui.views

import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionClips
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.core.MotionCurveMath
import io.github.psd2live.algorithms.motion.MotionInterpolation
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.core.MotionKeyRef
import io.github.psd2live.core.MotionTemplate
import io.github.psd2live.core.ParameterController
import io.github.psd2live.core.ParameterMotionRecording
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import io.github.psd2live.testing.awaitState
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class AnimationAuthoringUiTest {
	@TempDir lateinit var temp: Path
	private fun param(id: String, min: Float = -30f, default: Float = 0f, max: Float = 30f, repeat: Boolean = false) =
		Parameter(ParameterId(id), id, min, max, default, repeat = repeat)

	@Test
	fun defaultControllerAxesPreferAngleXAndAngleYIncludingRenames() {
		val params = listOf(param("ParamBody"), param("CustomHeadX"), param("CustomHeadY"))
		val (xTargets, yTargets) = AnimationAuthoringDefaults.defaultControllerAxes(
			params,
			mapOf("ParamAngleX" to "CustomHeadX", "ParamAngleY" to "CustomHeadY"),
		)
		assertEquals(listOf("CustomHeadX"), xTargets.map { it.parameterId })
		assertEquals(listOf("CustomHeadY"), yTargets.map { it.parameterId })
	}

	@Test
	fun defaultLipSyncParameterSkipsRepeatingAndMatchesRenamedMouth() {
		val params = listOf(
			param("ParamRepeat", min = 0f, max = 1f, repeat = true),
			param("MouthOpenRenamed", min = 0f, default = 0f, max = 1f),
		)
		assertEquals(
			"MouthOpenRenamed",
			AnimationAuthoringDefaults.defaultLipSyncParameterId(params, mapOf("ParamMouthOpenY" to "MouthOpenRenamed")),
		)
		assertEquals(
			null,
			AnimationAuthoringDefaults.defaultLipSyncParameterId(listOf(param("LoopOnly", 0f, 0f, 1f, repeat = true))),
		)
	}

	@Test
	fun buildTemplateTargetMappingMatchesExactAndRenamedIds() {
		val sourceParams = listOf(param("ParamAngleX"), param("ParamOldSmile", 0f, 0f, 1f))
		val clip = MotionClip(
			id = "src",
			name = "Template",
			duration = 1f,
			fps = 30f,
			curves = listOf(
				MotionCurve("ParamAngleX", listOf(MotionKey(0f, 0f, MotionInterpolation.LINEAR), MotionKey(1f, 15f, MotionInterpolation.LINEAR))),
				MotionCurve("ParamOldSmile", listOf(MotionKey(0f, 0f, MotionInterpolation.LINEAR), MotionKey(1f, 1f, MotionInterpolation.LINEAR))),
			),
		)
		val template = MotionTemplate.capture(clip, sourceParams)
		val targetParams = listOf(param("ParamAngleX"), param("ParamNewSmile", 0f, 0f, 1f))
		val mapped = AnimationAuthoringDefaults.buildTemplateTargetMapping(
			template,
			targetParams,
			mapOf("ParamOldSmile" to "ParamNewSmile"),
		)
		assertEquals("ParamAngleX", mapped["ParamAngleX"])
		assertEquals("ParamNewSmile", mapped["ParamOldSmile"])
	}

	@Test
	fun recordedControllerTakeCommitsViaMotionPut() = runBlocking {
		val doc = Characters.head(false)
		val model = WorkspacePreviewBuilder().build(doc)
		val parameters = model.rig.puppet.parameters
		val (xTargets, yTargets) = AnimationAuthoringDefaults.defaultControllerAxes(parameters)
		val controller = ParameterController(xTargets, yTargets)
		val recording = ParameterMotionRecording(parameters, fps = 30)
		recording.sample(0f, controller.pose(0f, 0f, parameters))
		recording.sample(0.25f, controller.pose(0.8f, -0.5f, parameters))
		val clip = recording.finish(
			id = MotionClips.newId(MotionCatalog.entries(doc.rigEdits), emptySet()),
			name = "Take",
			duration = 0.5f,
		)
		val updated = WorkspaceDocumentEdits.apply(
			WorkspaceDocumentOperation("motion_put", buildJsonObject { put("clip", MotionClips.toJson(clip)) }),
			doc,
			model,
		)
		assertTrue(MotionCatalog.entries(updated.rigEdits).any { it.id == clip.id && it.curves.isNotEmpty() })
	}

	@Test
	fun closingRecorderRestoresCanvasFocusForProjectShortcuts() = runBlocking {
		val model = WorkspacePreviewBuilder().build(Characters.head(false))
		PSD2LiveViewModel().use { vm ->
			withContext(Dispatchers.Main) {
				vm.setStateForTest(vm.state.value.copy(analysis = model.analysis, previewModel = model))
				val focusRequest = vm.state.value.focusCanvasRequest
				vm.openControllerRecorderDialog()
				assertEquals(PSD2LiveViewModel.AnimationAuthoringModal.ControllerRecorder, vm.animationAuthoringModal)

				vm.closeAnimationAuthoringModal()

				assertNull(vm.animationAuthoringModal)
				assertEquals(focusRequest + 1, vm.state.value.focusCanvasRequest)
			}
		}
	}

	@Test
	fun bakeKeepsTheProjectCapturedBeforeSettlingEditorDrafts() = runBlocking {
		val psd = Characters.headPsd(temp).toString()
		PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("workspace-switch")).use { workspace ->
				vm.attachWorkspace(workspace)
				workspace.importPsd(psd, discardUnsaved = true)
				val originalProject = workspace.snapshot().projectId
				val switchingWorkspace = object : WorkspaceBackend by workspace {
					override suspend fun settleEditorDrafts(projectId: String, state: String): String {
						val settled = workspace.settleEditorDrafts(projectId, state)
						workspace.importPsd(psd, discardUnsaved = true)
						return settled
					}
				}
				val wav = writeTestWave(temp.resolve("switch.wav"))
				val result = CompletableDeferred<String?>()
				withContext(Dispatchers.Main) {
					vm.attachWorkspace(switchingWorkspace)
					// Both projects have this parameter, so re-reading the active project would successfully write there.
					vm.bakeLipSyncToMotion(wav, "ParamAngleX", fps = 30, gain = 1f) { result.complete(it) }
				}
				assertNotNull(withTimeout(15_000) { result.await() })
				assertTrue(originalProject != workspace.snapshot().projectId)
				assertTrue(workspace.motionClips().isEmpty())
				assertNull(vm.motionEditor.clipId)
			}
		}
	}

	@Test
	fun bakePhysicsAndLipSyncUseWorkspaceOperationsAndSupportCancellation() = runBlocking {
		PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("workspace")).use { workspace ->
				vm.attachWorkspace(workspace)
				workspace.importPsd(Characters.headPsd(temp).toAbsolutePath().toString(), discardUnsaved = true)
				val input = "ParamBakeDrive"
				val output = "ParamBakeSway"
				val mouth = "ParamMouthCustom"
				val source = MotionClip(
					id = "drive",
					name = "Drive",
					loop = true,
					duration = 0.49f,
					fadeIn = 0f,
					fadeOut = 0f,
					curves = listOf(MotionCurveMath.linear(input, listOf(0f to 0f, 0.2f to 25f, 0.49f to 0f))),
				)
				fun paramOp(id: String, min: Float, max: Float, default: Float) = WorkspaceDocumentOperation(
					"parameter_create",
					buildJsonObject {
						put("parameter_id", id); put("name", id); put("min", min); put("max", max); put("default", default)
					},
				)
				workspace.applyDocumentEdits(
					workspace.snapshot().state,
					"Prepare bake workspace",
					listOf(
						paramOp(input, -30f, 30f, 0f),
						paramOp(output, -30f, 30f, 0f),
						paramOp(mouth, -1f, 1f, -1f),
						WorkspaceDocumentOperation("settings_update", buildJsonObject {
							putJsonObject("changes") { put("generatePhysics", true) }
						}),
						WorkspaceDocumentOperation("physics_config", buildJsonObject { put("fps", 60) }),
						WorkspaceDocumentOperation("physics_put", buildJsonObject {
							put("id", "BakePendulum"); put("name", "Bake pendulum")
							putJsonArray("inputs") {
								addJsonObject { put("parameter", input); put("weight", 100); put("type", "x") }
							}
							putJsonArray("outputs") {
								addJsonObject { put("parameter", output); put("vertex", 1); put("scale", 25) }
							}
							put("segment_count", 2); put("length", 20)
						}),
						WorkspaceDocumentOperation("motion_put", buildJsonObject { put("clip", MotionClips.toJson(source)) }),
					),
					MutationAuthor.USER,
				)
				awaitState(
					description = "custom mouth parameter to appear in preview model",
					timeoutMs = 10_000L,
					failureMessage = { vm.state.value.errorMessage },
				) { vm.state.value.previewModel?.rig?.puppet?.parameters?.any { it.id.raw == mouth } == true }

				assertTrue(vm.canBakePhysics(source))
				val beforeHead = workspace.history().headNodeId
				val beforeHistorySize = workspace.history().nodes.size
				val beforeClips = workspace.motionClips()
				val physicsDone = CompletableDeferred<String?>()
				vm.bakePhysicsToMotion(source, fps = 30, tailSeconds = 0.125f) { physicsDone.complete(it) }
				assertNull(withTimeout(15_000) { physicsDone.await() })
				val physicsClipId = assertNotNull(vm.motionEditor.clipId)
				val bakedPhysics = workspace.motionClips().single { it.id == physicsClipId }
				assertNotNull(bakedPhysics.curve(output))
				assertEquals(source.duration + 0.125f, bakedPhysics.duration, 1e-4f)
				assertTrue(vm.motionClips.any { it.id == physicsClipId })
				// Only one new clip and one history node are written (source clip stays untouched).
				assertEquals(beforeClips.size + 1, workspace.motionClips().size)
				assertEquals(beforeHistorySize + 1, workspace.history().nodes.size)
				assertTrue(workspace.history().headNodeId != beforeHead)

				// Unedited built-in presets cannot implicitly materialize an override on failure or cancel.
				val uneditedIdle = MotionClip(
					id = "Idle",
					name = "Idle",
					loop = true,
					duration = 1f,
					curves = source.curves,
				)
				val uneditedEditorIdle = uneditedIdle.copy(id = "preset:Idle")
				assertFalse(vm.canBakePhysics(uneditedIdle))
				assertFalse(vm.canBakePhysics(uneditedEditorIdle))
				val headBeforeUnedited = workspace.history().headNodeId
				val nodesBeforeUnedited = workspace.history().nodes.size
				val clipsBeforeUnedited = workspace.motionClips()
				vm.openBakePhysicsDialog(uneditedIdle)
				assertNull(vm.animationAuthoringModal)
				assertNotNull(vm.state.value.errorMessage)
				for (candidate in listOf(uneditedIdle, uneditedEditorIdle)) {
					val rejected = CompletableDeferred<String?>()
					vm.bakePhysicsToMotion(candidate, fps = 30, tailSeconds = 0.25f) { rejected.complete(it) }
					assertNotNull(withTimeout(5_000) { rejected.await() })
					assertEquals(headBeforeUnedited, workspace.history().headNodeId)
					assertEquals(nodesBeforeUnedited, workspace.history().nodes.size)
					assertEquals(clipsBeforeUnedited, workspace.motionClips())
				}

				val wavPath = writeTestWave(temp.resolve("mouth.wav"))
				val lipDone = CompletableDeferred<String?>()
				vm.bakeLipSyncToMotion(wavPath, mouth, fps = 20, gain = 2.5f) { lipDone.complete(it) }
				assertNull(withTimeout(15_000) { lipDone.await() })
				val lipClipId = assertNotNull(vm.motionEditor.clipId)
				val bakedLip = workspace.motionClips().single { it.id == lipClipId }
				val lipKeys = assertNotNull(bakedLip.curve(mouth)).keys
				assertEquals(-1f, lipKeys.first().value)
				assertEquals(-1f, lipKeys.last().value)
				assertTrue(lipKeys.any { it.value > 0f })

				// Typing into the numeric field stages each valid prefix. Project save flushes only the final value.
				val beforeField = workspace.history()
				val selected = lipKeys[1]
				withContext(Dispatchers.Main) {
					vm.motionEditor.selection = setOf(MotionKeyRef(mouth, selected.time))
					vm.stageMotionKeyField { _, key -> key.copy(value = 0f) }
					vm.stageMotionKeyField { _, key -> key.copy(value = 0.4f) }
					vm.stageMotionKeyField { _, key -> key.copy(value = 0.42f) }
					assertFalse(vm.state.value.workspaceEditBusy)
					assertEquals(bakedLip, workspace.motionClips().single { it.id == lipClipId })
					vm.flushEditorFields()
				}
				awaitState(
					description = "workspace edit settle",
					timeoutMs = 5_000L,
					failureMessage = { vm.state.value.errorMessage },
				) { !vm.state.value.workspaceEditBusy }
				val changed = workspace.motionClips().single { it.id == lipClipId }
				assertEquals(lipKeys.map { if (it == selected) it.copy(value = 0.42f) else it }, changed.curve(mouth)?.keys)
				val afterField = workspace.history()
				assertEquals(beforeField.nodes.size + 1, afterField.nodes.size)
				assertEquals(beforeField.headNodeId, afterField.nodes.single { it.isHead }.parentId)

				// Cancel on Main before the queued bake enters its coroutine body.
				val clipsBeforeCancel = workspace.motionClips()
				val historyBeforeCancel = workspace.history()
				val cancelledResult = CompletableDeferred<String?>()
				withContext(Dispatchers.Main) {
					vm.bakePhysicsToMotion(source, fps = 30, tailSeconds = 0.5f) { cancelledResult.complete(it) }
					assertTrue(vm.state.value.canvasEditBusy)
					vm.cancelMotionBake()
				}
				awaitState(
					description = "workspace edit settle",
					timeoutMs = 5_000L,
					failureMessage = { vm.state.value.errorMessage },
				) { !vm.state.value.workspaceEditBusy }
				assertFalse(vm.state.value.canvasEditBusy)
				assertFalse(cancelledResult.isCompleted)
				assertEquals(clipsBeforeCancel, workspace.motionClips())
				assertEquals(historyBeforeCancel.headNodeId, workspace.history().headNodeId)
				assertEquals(historyBeforeCancel.nodes.size, workspace.history().nodes.size)

				// Solver failure (missing physics) on an authored clip leaves motions and history unchanged.
				workspace.applyDocumentEdits(
					workspace.snapshot().state,
					"Disable physics",
					listOf(WorkspaceDocumentOperation("settings_update", buildJsonObject {
						putJsonObject("changes") { put("generatePhysics", false) }
					})),
					MutationAuthor.USER,
				)
				val headBeforeSolverFail = workspace.history().headNodeId
				val nodesBeforeSolverFail = workspace.history().nodes.size
				val clipsBeforeSolverFail = workspace.motionClips()
				val solverFail = CompletableDeferred<String?>()
				vm.bakePhysicsToMotion(source, fps = 30, tailSeconds = 0.25f) { solverFail.complete(it) }
				assertNotNull(withTimeout(10_000) { solverFail.await() })
				assertEquals(headBeforeSolverFail, workspace.history().headNodeId)
				assertEquals(nodesBeforeSolverFail, workspace.history().nodes.size)
				assertEquals(clipsBeforeSolverFail, workspace.motionClips())
			}
		}
	}

	private fun writeTestWave(path: Path): Path {
		val frames = 1250
		val format = AudioFormat(8000f, 16, 2, true, false)
		val bytes = ByteBuffer.allocate(frames * format.frameSize).order(ByteOrder.LITTLE_ENDIAN)
		for (frame in 0 until frames) {
			val amplitude = if (frame in 400 until 800) 8192 else 0
			bytes.putShort(amplitude.toShort()).putShort((-amplitude).toShort())
		}
		AudioInputStream(ByteArrayInputStream(bytes.array()), format, frames.toLong()).use {
			AudioSystem.write(it, AudioFileFormat.Type.WAVE, path.toFile())
		}
		return path
	}
}
