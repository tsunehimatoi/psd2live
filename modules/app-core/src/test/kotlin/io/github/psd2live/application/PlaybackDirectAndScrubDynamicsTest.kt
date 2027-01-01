/**
 * Integration tests for direct playback/physics evaluation, JSON contract parity,
 * and preserving physics momentum across restart and author pose commits.
 */
package io.github.psd2live.application

import io.github.psd2live.algorithms.physics.PhysicsInput
import io.github.psd2live.algorithms.physics.PhysicsOutput
import io.github.psd2live.algorithms.physics.PhysicsSegment
import io.github.psd2live.algorithms.physics.PhysicsSourceType
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.rig.model.ParameterId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class PlaybackDirectAndScrubDynamicsTest {
	@TempDir lateinit var temp: Path

	private fun createPhysicsRuntime(): WorkspaceRuntime<RigPreviewModel> {
		val (doc, model) = sharedFixture
		val builder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { d, prev -> builder.build(d, prev) })
		runtime.install(
			expectedState = runtime.state.value.state,
			projectId = "test-proj",
			document = doc,
			model = model,
			history = null,
			auxiliary = JsonObject(emptyMap()),
			discardUnsaved = true,
		)
		return runtime
	}

	companion object {
		private val sharedFixture: Pair<io.github.psd2live.project.WorkspaceDocument, RigPreviewModel> by lazy {
			val root = java.nio.file.Files.createTempDirectory("playback-dyn-shared-")
			root.toFile().deleteOnExit()
			val rawSource = SyntheticProject(root.resolve("src"), 1, 12, 1).tree.head().snapshot
			val source = rawSource.withIngestedAssets(AssetOrigin.USER_IMPORT)
			val physics = RigPhysicsEdit(
				id = "hair_dyn",
				name = "Hair",
				inputs = listOf(PhysicsInput("ParamAngleX", 100f, PhysicsSourceType.X)),
				outputs = listOf(PhysicsOutput("ParamHairOut", 1, 1.5f)),
				segments = listOf(PhysicsSegment(length = 10f, mobility = 0.85f, delay = 0.8f, acceleration = 1.5f)),
			)
			val config = PipelineConfig(
				atlasSize = 64,
				meshSpacing = 8,
				generatePhysics = true,
				rigEdits = RigEditOverlay(
					physicsEdits = listOf(physics),
					modifierStack = RigModifierStack().toJson(),
				),
			)
			val initialDoc = source.copy(settings = WorkspaceSettingsCodec.encode(config), rigEdits = config.rigEdits)
			val builder = WorkspacePreviewBuilder()
			val baseModel = runBlocking { builder.build(initialDoc) }
			val baseScene = SceneStateMapper.fromRig(baseModel.rig, source.source, source.assets, baseModel.atlas)
			val extraParams = listOf(
				SceneParameterNode("ParamAngleX", "Angle X", -30f, 30f, 0f),
				SceneParameterNode("ParamHairOut", "Hair Out", -10f, 10f, 0f),
			).filter { p -> baseScene.parameters.none { it.id == p.id } }
			val doc = initialDoc.withScene(
				baseScene.copy(
					parameters = baseScene.parameters + extraParams,
					physics = listOf(physics),
				),
			)
			doc to runBlocking { builder.build(doc) }
		}
	}

	@Test
	fun restartPreservesPhysicsMomentumOnlyWhenPreserveDynamicsIsTrue(): Unit = runBlocking {
		val runtime = createPhysicsRuntime()
		val capture = runtime.capture()
		val playback = WorkspacePlaybackSessions(runtime)
		val angleX = ParameterId("ParamAngleX")
		val hairOut = ParameterId("ParamHairOut")

		var latestOut = 0f
		repeat(15) {
			val res = playback.physicsData(
				projectId = capture.projectId,
				state = capture.state,
				workspaceId = "main",
				inputs = mapOf(angleX to 25f),
				dt = 1f / 60f,
				playing = false,
			)
			latestOut = res.outputs.getValue(hairOut)
		}
		assertTrue(abs(latestOut) > 0.01f, "Expected excited pendulum before restart, got $latestOut")

		playback.restart(capture.projectId, capture.state, "main", preserveDynamics = true)
		val continued = playback.physicsData(
			projectId = capture.projectId,
			state = capture.state,
			workspaceId = "main",
			inputs = mapOf(angleX to 25f),
			dt = 1f / 60f,
			playing = false,
		).outputs.getValue(hairOut)
		assertTrue(abs(continued) > 0.01f, "Expected preserved pendulum continuation, got $continued")

		playback.restart(capture.projectId, capture.state, "main", preserveDynamics = false)
		val afterReset = playback.physicsData(
			projectId = capture.projectId,
			state = capture.state,
			workspaceId = "main",
			inputs = mapOf(angleX to 0f),
			dt = 1f / 60f,
			playing = false,
		).outputs.getValue(hairOut)
		assertEquals(0f, afterReset, 1e-4f)
	}

	@Test
	fun directFrameAndPhysicsMatchJsonContractsAndAuthorPoseCommitPreservesDynamics(): Unit = runBlocking {
		val runtime = createPhysicsRuntime()
		val playbackDirect = WorkspacePlaybackSessions(runtime)
		val playbackJson = WorkspacePlaybackSessions(runtime)
		val cap0 = runtime.capture()
		val angleX = ParameterId("ParamAngleX")
		val hairOut = ParameterId("ParamHairOut")

		val directFrame = playbackDirect.frameData("main", dt = 1f / 60f, initialTracking = false, initialSmoothTracking = false)
		val jsonFrame = playbackJson.frame("main", dt = 1f / 60f, initialTracking = false, initialSmoothTracking = false)
		assertEquals(jsonFrame.getValue("project_id").jsonPrimitive.content, directFrame.projectId)
		assertEquals(jsonFrame.getValue("workspace_id").jsonPrimitive.content, directFrame.workspaceId)
		assertEquals(jsonFrame.getValue("playing").jsonPrimitive.boolean, directFrame.playing)
		assertEquals(jsonFrame.getValue("animation").jsonPrimitive.boolean, directFrame.animation)
		assertEquals(jsonFrame.getValue("tracking").jsonPrimitive.boolean, directFrame.tracking)
		val jsonValues = jsonFrame.getValue("values").jsonObject.mapValues { it.value.jsonPrimitive.float }
		assertEquals(jsonValues[angleX.raw], directFrame.values[angleX])

		repeat(5) {
			val directPhys = playbackDirect.physicsData(cap0.projectId, cap0.state, "main", mapOf(angleX to 20f), 1f / 60f, playing = false)
			val jsonPhys = playbackJson.physics(
				cap0.projectId,
				cap0.state,
				"main",
				buildJsonObject {
					put("state", cap0.state)
					put("dt", 1f / 60f)
					put("playing", false)
					putJsonObject("values") { put(angleX.raw, 20f) }
				},
			)
			assertEquals(jsonPhys.getValue("settled").jsonPrimitive.boolean, directPhys.settled)
			val jsonOut = jsonPhys.getValue("outputs").jsonObject.getValue(hairOut.raw).jsonPrimitive.float
			assertEquals(jsonOut, directPhys.outputs.getValue(hairOut), 1e-5f)
		}
		val excitedDirect = playbackDirect.physicsData(cap0.projectId, cap0.state, "main", mapOf(angleX to 20f), 1f / 60f, playing = false)
		assertTrue(abs(excitedDirect.outputs.getValue(hairOut)) > 0f)

		HeadlessPresentation().use { presentation ->
			val host = WorkspaceHost(
				presentation = presentation,
				storeRoot = temp.resolve("host-store"),
			)
			presentation.attach(host)
			try {
				val doc = runtime.capture().document
				val preview = runtime.capture().model
				val expectation = host.captureProjectOpen(discardUnsaved = true)
				host.installProject(
					id = "host-proj",
					file = null,
					source = temp.resolve("dummy.psd"),
					state = HeadlessPresentation.View(projectId = "host-proj"),
					tree = WorkspaceHistoryTree(doc, WorkspaceRevisions.of(doc), WorkspaceRevisions.of(doc)),
					store = WorkspaceStore(temp.resolve("host-store")),
					expectation = expectation,
					discardUnsaved = true,
					auxiliary = PreviewSessions.initial(preview.rig.puppet.parameters, listOf("main")),
				)
				val initialState = host.snapshot().state
				repeat(15) {
					host.previewPhysicsDirect(initialState, mapOf(angleX to 25f), 1f / 60f, playing = false)
				}
				withContext(PendingPoseCommit(id = 42L, workspaceId = "main")) {
					host.authorPose(
						buildJsonObject {
							put("state", initialState)
							putJsonObject("values") { put(angleX.raw, 25f) }
						},
						MutationAuthor.USER,
					)
				}
				val nextState = host.snapshot().state
				val afterCommit = host.previewPhysicsDirect(nextState, mapOf(angleX to 25f), 1f / 60f, playing = false)
				assertTrue(
					abs(afterCommit.outputs.getValue(hairOut)) > 0.01f,
					"GUI authorPose commit must preserve running physics momentum across restart, got ${afterCommit.outputs[hairOut]}",
				)
			} finally {
				host.close()
			}
		}
	}
}
