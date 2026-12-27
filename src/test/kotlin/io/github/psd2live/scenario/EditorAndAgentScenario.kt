package io.github.psd2live.scenario

import androidx.compose.ui.graphics.Color
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.createAgentMcpServer
import io.github.psd2live.application.*
import io.github.psd2live.core.RasterPaintEngine
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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

		// Queued preset fields preserve authored journal edits and export parity.
		call("parameter_update", req("state" to state(), "parameter_id" to "ParamAngleX", "name" to "Authored turn")).data()
		consistent("authored parameter")
		val original = vm.state.value.rigEdits.authoringJournal.toList()
		vm.setHeadStrength(1.5f)
		vm.setHeadStrength(2f)
		consistent("queued preset fields")
		assertEquals(2f, vm.state.value.previewModel!!.config.headTurnStrength)
		assertEquals(original, vm.state.value.rigEdits.authoringJournal.take(original.size))
		assertEquals("Authored turn", vm.state.value.previewModel!!.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name)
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

		val rebuilt = paint { it.commitPaintSession() }
		assertEquals(layerIds, assertNotNull(rebuilt.layoutState()).layers.mapTo(HashSet()) { it.id.raw })
		assertEquals(rgba, rebuilt.sampleSourceColor(layerId, outsideX, brushY))
		assertFalse(originalMesh.positions.contentEquals(mesh(rebuilt).positions))

		workspace.checkoutHistory(originalHead, MutationAuthor.USER)
		consistent("original paint history restored")
		val kept = paint { it.commitPaintSession(rebuildMesh = false) }
		val overflow = assertNotNull(kept.layoutState()).layers.single { it.id.raw !in layerIds }
		assertEquals(0, kept.sampleSourceColor(layerId, outsideX, brushY).last())
		assertEquals(rgba, kept.sampleSourceColor(overflow.id.raw, outsideX, brushY))
		val keptMesh = mesh(kept)
		assertContentEquals(originalMesh.positions, keptMesh.positions)
		assertContentEquals(originalMesh.indices, keptMesh.indices)
	}
}
