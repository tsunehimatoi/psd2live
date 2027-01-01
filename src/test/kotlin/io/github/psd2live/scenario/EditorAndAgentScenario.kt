/**
 * Verifies desktop editor and MCP agent co-editing, conflict handling, undo/redo, paint, and save/reopen consistency.
 */
package io.github.psd2live.scenario

import androidx.compose.ui.graphics.Color
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.createAgentMcpServer
import io.github.psd2live.application.*
import io.github.psd2live.core.RasterPaintEngine
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Path
import kotlin.test.*

/**
 * The editor and an agent on the same workspace, through the real desktop backend and the MCP server. The agent's
 * edits, batches, retries and conflicts behave as the contract says and show in the editor; the user's own gestures
 * (sliders, settings switches, paint sessions, undo, save, reopen) leave the editor showing exactly the committed document.
 */
@org.junit.jupiter.api.Tag("integration")
class EditorAndAgentScenario {
	@TempDir lateinit var temp: Path

	private class Editor(val vm: PSD2LiveViewModel, val workspace: DesktopWorkspace, val operations: WorkspaceOperations, val server: Server)

	private fun editor(body: suspend Editor.() -> Unit) = runBlocking {
		PSD2LiveViewModel().use { vm ->
			vm.setStateForTest(vm.state.value.copy(atlasSize = 256, exportMoc3 = false, generatePhysics = false))
			DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
				vm.attachWorkspace(workspace)
				WorkspaceOperations(workspace).use { operations ->
					Editor(vm, workspace, operations, createAgentMcpServer(workspace, operations, AgentToolProfile.CORE)).body()
				}
			}
		}
	}

	private val client = java.lang.reflect.Proxy.newProxyInstance(ClientConnection::class.java.classLoader, arrayOf(ClientConnection::class.java)) { _, method, _ ->
		if (method.name == "getSessionId") "test" else null
	} as ClientConnection

	/** An MCP tool call as an agent makes it; the structured result, or the error object. */
	private suspend fun Editor.agent(tool: String, arguments: JsonObject): JsonObject {
		val result = server.tools.getValue(tool).handler.invoke(client, CallToolRequest(CallToolRequestParams(tool, arguments)))
		return result.structuredContent ?: error("No structured result from $tool")
	}

	private suspend fun Editor.call(operation: String, request: JsonObject): JsonObject =
		agent("workspace_call", buildJsonObject { put("operation", operation); put("request", request) })

	private fun JsonObject.data(): JsonObject = this["data"]?.jsonObject?.let { it["result"]?.jsonObject ?: it }
		?: fail("Expected a result, got $this")

	private fun JsonObject.errorCode(): String = (this["error"] ?: this["data"]?.jsonObject?.get("error"))?.jsonObject?.get("code")?.jsonPrimitive?.content
		?: fail("Expected an error, got $this")

	/** Waits until the editor has applied everything queued and is idle. */
	private suspend fun Editor.settle() {
		repeat(3) { withContext(Dispatchers.Main) { yield() } }
		withTimeout(20_000) { vm.state.first { !it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy && !it.isAnalyzing && !it.isGenerating } }
		withContext(Dispatchers.Main) { yield() }
	}

	/** The editor shows the committed document: the same rig, skeleton and motions, and no error. */
	private suspend fun Editor.consistent(step: String) {
		settle()
		val state = vm.state.value
		assertNull(state.errorMessage, "[$step] the editor reports an error")
		val queries = workspace.captureQueries()
		val committed = assertNotNull(queries.currentPuppet(), "[$step] nothing is loaded")
		val shown = assertNotNull(state.previewModel, "[$step] the editor shows no model").rig.puppet
		if (Oracles.hash(committed) != Oracles.hash(shown))
			fail("[$step] the editor shows another rig than the committed one:\n    " + Oracles.difference(committed, shown).joinToString("\n    "))
		assertEquals(queries.skeletonSpec(), state.rigEdits.skeleton, "[$step] the editor shows another skeleton")
		assertEquals(queries.motionClips(), state.rigEdits.motionClips, "[$step] the editor shows other motions")
		assertEquals(workspace.snapshot().historyHeadNodeId, state.historySnapshot?.headNodeId, "[$step] the editor shows another history head")
	}

	private fun Editor.state(): String = workspace.snapshot().state

	@Test fun anAgentRigsTheCharacterAndTheEditorFollows() = editor {
		workspace.importPsd(Characters.figurePsd(temp).toString(), true)
		consistent("imported")
		val layers = workspace.snapshot().layers.associate { it.sourceName to it.id }

		// A batch whose last member fails publishes nothing, and its retry recovers the same failure.
		val history = workspace.history()
		val failing = buildJsonObject {
			put("request_id", "classify-1"); put("state", state())
			putJsonArray("edits") {
				add(buildJsonObject { put("operation", "layer_classify"); put("request", req("layer_id" to layers.getValue("sleeve_l"), "role" to "handwear", "side" to "left")) })
				add(buildJsonObject { put("operation", "parameter_update"); put("request", req("parameter_id" to "NoSuchParameter", "name" to "x")) })
			}
		}
		val failed = call("workspace_apply_edits", failing)
		failed.errorCode()
		assertEquals(history, workspace.history(), "a failed batch added history")
		assertEquals(failed, call("workspace_apply_edits", failing), "a retried request recovers another outcome")
		consistent("failed batch")

		val classified = call("workspace_apply_edits", buildJsonObject {
			put("request_id", "classify-2"); put("state", state())
			putJsonArray("edits") {
				for ((name, role) in listOf("sleeve_l" to "left", "sleeve_r" to "right")) add(buildJsonObject {
					put("operation", "layer_classify"); put("request", req("layer_id" to layers.getValue(name), "role" to "handwear", "side" to role))
				})
				add(buildJsonObject { put("operation", "rig_generate"); put("request", buildJsonObject {}) })
			}
		}).data()
		assertEquals(1, workspace.history().nodes.size - history.nodes.size, "a batch is one history node: $classified")
		call("skeleton_auto", req("state" to state())).data()
		consistent("skeleton")
		assertNotNull(vm.state.value.rigEdits.skeleton, "the editor does not show the agent's skeleton")

		// A dry run names the objects the commit then makes.
		val sleeve = vm.state.value.previewModel!!.rig.layerIdByDrawableId.entries.single { it.value == layers.getValue("sleeve_r") }.key
		val warp = buildJsonArray { add(buildJsonObject { put("operation", "canvas_warp"); put("request", req("id" to "CuffWarp", "name" to "Cuff", "meshes" to listOf(sleeve))) }) }
		val preview = call("workspace_preview_edits", buildJsonObject { put("state", state()); put("edits", warp) }).data()
		val applied = call("workspace_apply_edits", buildJsonObject { put("request_id", "warp-1"); put("state", state()); put("edits", warp) }).data()
		assertNotNull(preview["changed"], "the dry run must succeed")
		assertNotNull(applied["changed"], "the commit must succeed")
		val created = applied.getValue("changed").jsonArray.filter { it.jsonPrimitive.content.startsWith("warp:") }
		assertEquals(preview["changed"], JsonArray(created), "the dry run and the commit made different objects")
		consistent("warp")

		// An agent working from a stale state is refused without touching the workspace.
		val stale = call("workspace_apply_edits", buildJsonObject { put("request_id", "stale"); put("state", "generation:stale"); put("edits", warp) })
		assertEquals("state_conflict", stale.errorCode())

		// Every query an agent can make without arguments answers within its published result schema.
		for (definition in operations.registry.definitions().filter { it.kind == WorkspaceOperationKind.QUERY && !it.jobBacked }) {
			try { operations.registry.invoke(definition.id, JsonObject(emptyMap()), WorkspaceOperationContext(MutationAuthor.AGENT)) }
			catch (violation: WorkspaceOutputContractFailure) { fail("${definition.id} answered outside its result schema: ${violation.message}") }
			catch (_: Exception) { /* needs arguments, or a workspace in another state */ }
		}
	}

	@Test fun theUsersGesturesUndoPoseAndRuntimeSaveStayConsistent() = editor {
		workspace.importPsd(Characters.headPsd(temp).toString(), true)
		consistent("imported")
		val root = workspace.snapshot().historyHeadNodeId!!
		val angle = ParameterId("ParamAngleX")
		vm.setParameterValue(angle, -10f)
		consistent("posed")
		vm.setFeatureDisplacementEnabled(true)
		consistent("settings switch")
		vm.createMotionClip("Wave")
		consistent("motion")
		withContext(Dispatchers.Main) {
			vm.undoHistory()
			assertTrue(vm.state.value.workspaceEditBusy, "undo must be tracked while drafts and history settle")
		}
		consistent("undo")
		assertEquals(-10f, vm.state.value.parameterValues[angle], "undo moved the slider")
		withContext(Dispatchers.Main) {
			vm.redoHistory()
			assertTrue(vm.state.value.workspaceEditBusy, "redo must be tracked while drafts and history settle")
		}
		consistent("redo")
		assertEquals(-10f, vm.state.value.parameterValues[angle], "redo moved the slider")

		val archive = temp.resolve("figure.psd2live")
		val saved = vm.saveProjectNow(archive)
		assertFalse(vm.state.value.projectDirty, "a saved project is dirty")
		val nodes = workspace.history().nodes.size
		vm.saveProjectNow(archive)
		assertEquals(nodes, workspace.history().nodes.size, "saving an unchanged project added a revision")
		val shown = Oracles.hash(vm.state.value.previewModel!!.rig.puppet)
		workspace.open(archive)
		consistent("reopened")
		assertEquals(saved, workspace.snapshot().historyHeadNodeId)
		assertEquals(shown, Oracles.hash(vm.state.value.previewModel!!.rig.puppet), "the reopened project shows another rig")

		// A value only the editor's copy holds, never submitted as a draft, is not written by save.
		val padding = workspace.captureQueries().projectSettings().getValue("texturePadding").jsonPrimitive.int
		val nodesBeforeCopy = workspace.history().nodes.size
		vm.setStateForTest(vm.state.value.copy(texturePadding = padding + 3))
		vm.saveProjectNow(archive)
		assertEquals(nodesBeforeCopy, workspace.history().nodes.size, "saving wrote the editor's copy back as a revision")
		assertTrue(vm.state.value.projectDirty, "a value the save left out counts as saved")
		workspace.open(archive)
		consistent("reopened clean runtime copy")
		assertEquals(padding, vm.state.value.texturePadding, "the archive holds the editor's copy")

		workspace.checkoutHistory(root, MutationAuthor.USER)
		consistent("back to the import")

		// A slider moved while a settings switch is still committing keeps its value.
		vm.setFeatureDisplacementEnabled(true)
		vm.setParameterValue(angle, 20f)
		consistent("a slider moved during a settings commit")
		assertEquals(20f, vm.state.value.parameterValues[angle], "the slider jumped back")
	}

	@Test fun anAgentEditDuringAnOpenFieldLandsAndTheFieldCommitsOverIt() = editor {
		workspace.importPsd(Characters.headPsd(temp).toString(), true)
		consistent("imported")
		fun setting(key: String) = workspace.captureQueries().projectSettings().getValue(key).jsonPrimitive.int
		val nodes = workspace.history().nodes.size
		withContext(Dispatchers.Main) { vm.beginEditorField("texturePadding"); vm.setTexturePadding(5) }
		call("settings_update", req("state" to state(), "changes" to mapOf("alphaThreshold" to 40))).data()
		assertEquals(40, vm.state.value.alphaThreshold, "the editor does not show the agent's edit")
		assertEquals(5, vm.state.value.texturePadding, "the agent's commit dropped the open field")
		assertNotEquals(5, setting("texturePadding"), "the draft reached the runtime before the field closed")
		withContext(Dispatchers.Main) { vm.endEditorField("texturePadding") }
		consistent("field committed over the agent's edit")
		assertEquals(5, setting("texturePadding"))
		assertEquals(40, setting("alphaThreshold"))
		assertEquals(nodes + 2, workspace.history().nodes.size)

		// Both changing the same setting: the committed one wins and the editor drops its draft of it.
		withContext(Dispatchers.Main) { vm.beginEditorField("texturePadding"); vm.setTexturePadding(9) }
		call("settings_update", req("state" to state(), "changes" to mapOf("texturePadding" to 11))).data()
		assertEquals(11, vm.state.value.texturePadding)
		withContext(Dispatchers.Main) { vm.endEditorField("texturePadding") }
		settle()
		assertEquals(11, setting("texturePadding"))
		assertEquals(nodes + 3, workspace.history().nodes.size, "the dropped draft still committed")
		consistent("conflicting field dropped")

		// Queued preset fields preserve authored edits and export parity.
		call("parameter_update", req("state" to state(), "parameter_id" to "ParamAngleX", "name" to "Authored turn")).data()
		consistent("authored parameter")
		assertEquals("Authored turn", vm.state.value.previewModel!!.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name)
		vm.setHeadStrength(1.5f)
		vm.setHeadStrength(2f)
		consistent("queued preset fields")
		assertEquals(2f, vm.state.value.previewModel!!.config.headTurnStrength)
		assertEquals("Authored turn", vm.state.value.previewModel!!.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name)
		assertEquals("Authored turn", workspace.captureQueries().currentPuppet()!!.parameters.single { it.id.raw == "ParamAngleX" }.name)
	}

	@Test fun aSliderMovedWhileAnEarlierChangeCommitsKeepsItsLastValue() = editor {
		workspace.importPsd(Characters.headPsd(temp).toString(), true)
		consistent("imported")
		val nodes = workspace.history().nodes.size
		fun committed() = WorkspaceSettingsCodec.decode(workspace.captureQueries().projectSettings()).headTurnStrength
		// The first change cannot commit before the drag has moved the slider on.
		workspace.host.editMutex.withLock {
			withContext(Dispatchers.Main) {
				vm.setHeadStrength(1.1f)
				vm.beginEditorGesture()
				vm.setHeadStrength(2.3f)
			}
		}
		workspace.awaitEditorDrafts()
		assertEquals(1.1f, committed())
		assertEquals(2.3f, vm.state.value.headStrength, "the earlier commit moved the slider back")
		withContext(Dispatchers.Main) { vm.endEditorGesture() }
		consistent("slider released")
		assertEquals(2.3f, committed(), "the slider's last value was lost")
		assertEquals(2.3f, vm.state.value.previewModel!!.config.headTurnStrength)
		assertEquals(nodes + 2, workspace.history().nodes.size)
	}

	@Test fun canvasPaintRebuildsByDefaultAndCanKeepTheExistingMesh() = editor {
		workspace.importPsd(Characters.headPsd(temp).toString(), true)
		consistent("imported for painting")
		val before = workspace.captureQueries()
		val layers = assertNotNull(before.layoutState()).layers
		val layerId = layers.single { it.name == "face" }.id.raw
		val layerIds = layers.mapTo(HashSet()) { it.id.raw }
		val rig = assertNotNull(vm.state.value.previewModel).rig
		val drawableId = rig.ownLayerIdByDrawableId.entries.single { it.value == layerId }.key
		fun mesh(queries: WorkspaceQueries) = assertNotNull(
			queries.currentPuppet()?.drawables?.single { it.id.raw == drawableId }?.mesh)
		val originalMesh = mesh(before)
		val originalHead = workspace.history().headNodeId
		val outsideX = 56
		val brushY = 24
		val color = Color(0xFF3366CC)
		val rgba = listOf(0x33, 0x66, 0xCC, 0xFF)
		assertEquals(0, before.sampleSourceColor(layerId, outsideX, brushY).last())

		suspend fun paint(apply: (io.github.psd2live.ui.CanvasEditor) -> Unit): WorkspaceQueries {
			val nodeCount = workspace.history().nodes.size
			withContext(Dispatchers.Main) {
				val canvas = vm.canvasEditor
				val session = assertNotNull(canvas.startPaintSession(layerId, forceReload = true))
				assertTrue(canvas.canRebuildPaintMesh)
				session.beginStroke()
				session.segment(32.5f, brushY + 0.5f, 58.5f, brushY + 0.5f,
					RasterPaintEngine.Tip(4f), color, 1f, erase = false)
				session.recordStroke("Extend the painted layer")
				assertTrue(session.isDirty)
				apply(canvas)
			}
			consistent("committed paint")
			assertEquals(nodeCount + 1, workspace.history().nodes.size)
			return workspace.captureQueries()
		}

		val rebuilt = paint { it.commitPaintSession(rebuildMesh = true) }
		assertEquals(layerIds, assertNotNull(rebuilt.layoutState()).layers.mapTo(HashSet()) { it.id.raw })
		assertEquals(rgba, rebuilt.sampleSourceColor(layerId, outsideX, brushY))
		assertFalse(originalMesh.positions.contentEquals(mesh(rebuilt).positions))

		workspace.checkoutHistory(originalHead, MutationAuthor.USER)
		consistent("original paint history restored")
		val kept = paint { it.commitPaintSession() }
		// Single Source of Truth: painting with rebuildMesh=false writes straight into the layer's
		// authoritative pixels without spawning any hidden overflow layer, while leaving the mesh untouched.
		assertEquals(layerIds, assertNotNull(kept.layoutState()).layers.mapTo(HashSet()) { it.id.raw })
		assertEquals(rgba, kept.sampleSourceColor(layerId, outsideX, brushY))
		val keptMesh = mesh(kept)
		assertContentEquals(originalMesh.positions, keptMesh.positions)
		assertContentEquals(originalMesh.indices, keptMesh.indices)
	}

	@Test fun unbindingLastParameterFromNestedWarpKeepsChildMeshAndBezierControlsThroughUiMcpUndoAndSave() = editor {
		workspace.importPsd(Characters.headPsd(temp).toString(), true)
		consistent("imported head")

		suspend fun waitJob(response: JsonObject): JsonObject {
			val body = response.data()
			val jobId = body["id"]?.jsonPrimitive?.contentOrNull
			val terminal = body["terminal"]?.jsonPrimitive?.booleanOrNull
			if (jobId != null && terminal == false) {
				val done = call("job_wait", req("id" to jobId, "timeout_ms" to 20_000)).data()
				assertEquals("succeeded", done["status"]?.jsonPrimitive?.contentOrNull, "job failed: $done")
				return done["result"]?.jsonObject ?: done
			}
			return body
		}

		val initialPuppet = assertNotNull(vm.state.value.previewModel).rig.puppet
		val meshIds = initialPuppet.drawables.filter { it.isVisible && it.mesh != null }.map { it.id.raw }
		assertTrue(meshIds.size >= 2, "expected at least two visible meshes")
		val childMeshId = meshIds[0]
		val siblingMeshId = meshIds[1]

		// Create inner offset 8x12 Warp over childMesh, wrap it inside OuterWarp, create SiblingWarp and ParamInner.
		val childMesh = initialPuppet.drawables.single { it.id.raw == childMeshId }
		val childBounds = io.github.psd2live.core.RigGeometryTools.bounds(childMesh.mesh!!.positions)
		waitJob(call("workspace_apply_edits", buildJsonObject {
			put("request_id", "issue117-setup")
			put("state", state())
			putJsonArray("edits") {
				add(buildJsonObject {
					put("operation", "canvas_warp")
					put("request", req("id" to "InnerWarp", "name" to "Inner", "meshes" to listOf(childMeshId), "rows" to 8, "columns" to 12))
				})
				add(buildJsonObject {
					put("operation", "canvas_warp")
					put("request", buildJsonObject {
						put("id", "OuterWarp"); put("name", "Outer"); put("add_to", "parent_of_deformer")
						put("deformer_id", "InnerWarp"); putJsonArray("meshes") {}
						put("rows", 2); put("columns", 2)
						putJsonObject("bounds") {
							put("x", childBounds[0] - childBounds[2] * 0.4f)
							put("y", childBounds[1] - childBounds[3] * 0.2f)
							put("w", childBounds[2] * 1.8f)
							put("h", childBounds[3] * 1.5f)
						}
					})
				})
				add(buildJsonObject {
					put("operation", "canvas_warp")
					put("request", req("id" to "SiblingWarp", "name" to "Sibling", "meshes" to listOf(siblingMeshId), "rows" to 2, "columns" to 2))
				})
				add(buildJsonObject {
					put("operation", "parameter_create")
					put("request", req("parameter_id" to "ParamInner", "name" to "Inner", "min" to -1f, "default" to 0f, "max" to 1f))
				})
				add(buildJsonObject {
					put("operation", "keyform_apply")
					put("request", req("changes" to listOf(
						mapOf("op" to "seed", "target" to "warp:InnerWarp", "key" to mapOf("ParamInner" to 0f)),
						mapOf("op" to "seed", "target" to "warp:SiblingWarp", "key" to mapOf("ParamInner" to 0f)),
					)))
				})
				add(buildJsonObject {
					put("operation", "rig_deform")
					put("request", req("changes" to listOf(
						mapOf("target" to "warp:InnerWarp", "key" to mapOf("ParamInner" to 1f),
							"operations" to listOf(mapOf("type" to "translate", "delta" to listOf(0.06f, -0.04f)))),
						mapOf("target" to "warp:SiblingWarp", "key" to mapOf("ParamInner" to 1f),
							"operations" to listOf(mapOf("type" to "translate", "delta" to listOf(8f, -4f)))),
					)))
				})
			}
		}))
		consistent("nested warp bound")

		// Persist 8x8 Bezier divisions and a curved Bezier handle at default key {"ParamInner": 0}.
		waitJob(call("warp_bezier_divisions", buildJsonObject {
			put("state", state()); put("target", "warp:InnerWarp")
			putJsonObject("coordinate") { put("ParamInner", 0f) }
			put("rows", 8); put("columns", 8)
		}))
		consistent("bezier divisions persisted")
		val beforeControlsPreHandle = call("warp_get_controls", buildJsonObject {
			put("target", "warp:InnerWarp")
			putJsonObject("coordinate") { put("ParamInner", 0f) }
			put("detail", "points"); put("limit", 128)
		}).data()
		val anchor44 = beforeControlsPreHandle.getValue("controls").jsonArray
			.map { it.jsonObject }
			.first { it["kind"]?.jsonPrimitive?.content == "anchor" && it["row"]?.jsonPrimitive?.int == 4 && it["column"]?.jsonPrimitive?.int == 4 }
		waitJob(call("warp_bezier_handle", buildJsonObject {
			put("state", state()); put("target", "warp:InnerWarp")
			putJsonObject("coordinate") { put("ParamInner", 0f) }
			put("row", 4); put("column", 4); put("direction", "right")
			put("x", anchor44.getValue("x").jsonPrimitive.float + 0.03f)
			put("y", anchor44.getValue("y").jsonPrimitive.float - 0.02f)
			put("smooth", true)
		}))
		consistent("bezier handle persisted")

		val paramId = ParameterId("ParamInner")
		val evaluator = io.github.psd2live.rig.model.RigDeformationEvaluator()
		val beforePuppet = vm.state.value.previewModel!!.rig.puppet
		val beforeChildWorld = assertNotNull(evaluator.evaluate(beforePuppet, mapOf(paramId to 0f)).worldPositions[io.github.psd2live.rig.model.DrawableId(childMeshId)])
		val beforeChildMoved = assertNotNull(evaluator.evaluate(beforePuppet, mapOf(paramId to 1f)).worldPositions[io.github.psd2live.rig.model.DrawableId(childMeshId)])
		val beforeSiblingMoved = assertNotNull(evaluator.evaluate(beforePuppet, mapOf(paramId to 1f)).worldPositions[io.github.psd2live.rig.model.DrawableId(siblingMeshId)])
		assertFalse(beforeChildWorld.contentEquals(beforeChildMoved), "inner warp should deform child mesh at +1 before unbinding")
		val beforeControls = call("warp_get_controls", buildJsonObject {
			put("target", "warp:InnerWarp")
			putJsonObject("coordinate") { put("ParamInner", 0f) }
			put("detail", "points"); put("limit", 256)
		}).data()
		assertTrue(beforeControls.getValue("persisted").jsonPrimitive.boolean)
		assertEquals(8, beforeControls.getValue("rows").jsonPrimitive.int)
		assertEquals(8, beforeControls.getValue("columns").jsonPrimitive.int)

		// Unbind via UI right-click menu action (introduced in #55).
		withContext(Dispatchers.Main) {
			vm.selectDeformer("InnerWarp")
			vm.unbindParameterFromSelection(paramId)
		}
		consistent("ui unbind nested warp")

		suspend fun assertUnboundState(label: String) {
			val puppet = vm.state.value.previewModel!!.rig.puppet
			val afterChildWorld = assertNotNull(
				evaluator.evaluate(puppet, mapOf(paramId to 0f)).worldPositions[io.github.psd2live.rig.model.DrawableId(childMeshId)],
				"[$label] child ArtMesh disappeared after unbinding last parameter",
			)
			assertContentEquals(beforeChildWorld, afterChildWorld, "[$label] child ArtMesh moved at default pose")
			assertContentEquals(
				beforeChildWorld,
				assertNotNull(evaluator.evaluate(puppet, mapOf(paramId to 1f)).worldPositions[io.github.psd2live.rig.model.DrawableId(childMeshId)]),
				"[$label] child ArtMesh still follows unbound parameter",
			)
			assertContentEquals(
				beforeSiblingMoved,
				assertNotNull(evaluator.evaluate(puppet, mapOf(paramId to 1f)).worldPositions[io.github.psd2live.rig.model.DrawableId(siblingMeshId)]),
				"[$label] sibling Warp stopped following parameter",
			)

			val innerObj = call("workspace_inspect", req("target" to "warp:InnerWarp")).data()
			assertEquals("object", innerObj["scope"]?.jsonPrimitive?.contentOrNull)
			assertEquals(1, innerObj["forms"]?.jsonPrimitive?.intOrNull, "[$label] unbound Warp should report 1 constant form")
			assertTrue(innerObj["axes"]?.jsonObject.orEmpty().isEmpty(), "[$label] unbound Warp should report no bound axes")

			val controls = call("warp_get_controls", buildJsonObject {
				put("target", "warp:InnerWarp"); put("detail", "points"); put("limit", 256)
			}).data()
			assertTrue(controls.getValue("persisted").jsonPrimitive.boolean, "[$label] Bezier controls lost persisted=true")
			assertEquals(8, controls.getValue("rows").jsonPrimitive.int)
			assertEquals(8, controls.getValue("columns").jsonPrimitive.int)
			assertEquals(beforeControls.getValue("controls"), controls.getValue("controls"), "[$label] Bezier anchors/handles changed")
		}

		assertUnboundState("after UI unbind")

		// Undo restores the binding and +1 deformation; redo unbinds cleanly again; undo + MCP delete matches identically.
		withContext(Dispatchers.Main) { vm.undoHistory() }
		consistent("undo ui unbind")
		assertContentEquals(
			beforeChildMoved,
			assertNotNull(evaluator.evaluate(vm.state.value.previewModel!!.rig.puppet, mapOf(paramId to 1f))
				.worldPositions[io.github.psd2live.rig.model.DrawableId(childMeshId)]),
		)
		withContext(Dispatchers.Main) { vm.redoHistory() }
		consistent("redo ui unbind")
		assertUnboundState("after redo UI unbind")

		withContext(Dispatchers.Main) { vm.undoHistory() }
		consistent("undo before MCP delete")
		call("keyform_apply", req("state" to state(), "changes" to listOf(
			mapOf("op" to "delete", "target" to "warp:InnerWarp", "parameter" to "ParamInner"),
		))).data()
		consistent("mcp keyform_apply delete")
		assertUnboundState("after MCP delete")

		// Save .psd2live v3 archive and reopen: child mesh, model hash, and persisted Bezier controls survive intact.
		val savedHash = Oracles.hash(vm.state.value.previewModel!!.rig.puppet)
		val archive = temp.resolve("issue117-unbound-nested-warp.psd2live")
		vm.saveProjectNow(archive)
		workspace.open(archive)
		consistent("reopened archive")
		assertEquals(savedHash, Oracles.hash(vm.state.value.previewModel!!.rig.puppet))
		assertUnboundState("after reopen")
	}
}
