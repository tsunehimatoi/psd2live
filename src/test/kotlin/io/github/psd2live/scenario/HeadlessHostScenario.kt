package io.github.psd2live.scenario

import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.createAgentMcpServer
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.PuppetModel
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

/**
 * The MCP endpoint on the workspace host without a window: no view model or Compose state exists, and an agent still
 * lays out a project, generates it, renders views, saves, reopens and exports it. The same calls on the desktop
 * editor's host give the same document.
 */
@org.junit.jupiter.api.Tag("integration")
class HeadlessHostScenario {
	@TempDir lateinit var temp: Path

	private val client = java.lang.reflect.Proxy.newProxyInstance(ClientConnection::class.java.classLoader, arrayOf(ClientConnection::class.java)) { _, method, _ ->
		if (method.name == "getSessionId") "test" else null
	} as ClientConnection

	private class Agent(val backend: WorkspaceBackend, val server: Server)

	private suspend fun Agent.call(operation: String, request: JsonObject): JsonObject {
		suspend fun invokeOnce(op: String, reqObj: JsonObject): JsonObject {
			val result = server.tools.getValue("workspace_call").handler.invoke(client,
				CallToolRequest(CallToolRequestParams("workspace_call", buildJsonObject { put("operation", op); put("request", reqObj) })))
			val content = result.structuredContent ?: error("No structured result from $op")
			if (content["ok"]?.jsonPrimitive?.boolean != true) fail("$op failed: $content")
			return content["data"]?.jsonObject ?: fail("$op gave no data: $content")
		}
		var data = invokeOnce(operation, request)
		var polls = 0
		while (operation != "job_wait" && data["terminal"] == JsonPrimitive(false) && polls < 4) {
			polls++
			data = invokeOnce("job_wait", buildJsonObject { put("id", data.getValue("id")); put("timeout_ms", 30_000) })
		}
		if (data["status"]?.jsonPrimitive?.contentOrNull in setOf("failed", "cancelled")) {
			fail("$operation job did not succeed: $data")
		}
		return data["result"]?.jsonObject ?: data
	}

	private suspend fun Agent.state(): String = call("workspace_inspect", req("scope" to "project")).getValue("state").jsonPrimitive.content

	private suspend fun Agent.edit(operation: String, vararg fields: Pair<String, Any?>) =
		call(operation, req("state" to state(), *fields))

	/** A Layout project laid out against a reference, generated and saved; returns the saved head's revision. */
	private suspend fun Agent.layOut(files: Path): String {
		edit("project_create", "width" to 64, "height" to 64, "discard_unsaved" to true)
		edit("material_import", "paths" to listOf(Characters.disc(files, size = 32).toString()))
		val reference = call("material_list", req()).getValue("items").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
		edit("layout_set_reference", "material_id" to reference)
		edit("material_crop", "id" to reference, "new_id" to "close",
			"canvas_rect" to mapOf("left" to 16, "top" to 16, "width" to 32, "height" to 32))
		edit("layer_place", "material_id" to "close", "layer_id" to "close")
		edit("layer_tag", "layer_ids" to listOf("close"), "set" to listOf("face"))
		edit("rig_generate")
		return backend.snapshot().revisionId.ifBlank { fail("No revision after generating") }
	}

	@Test fun anAgentBuildsAProjectWithoutAWindow() = runBlocking {
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("store")).use { host ->
				presentation.attach(host)
				WorkspaceOperations(host).use { operations ->
					val agent = Agent(host, createAgentMcpServer(host, operations, AgentToolProfile.CORE))
					val revision = agent.layOut(Files.createDirectories(temp.resolve("files")))
					assertTrue(host.hasUnsavedChanges(), "a new project has unsaved changes")

					val view = agent.call("view_render_model", req("viewport" to mapOf("mode" to "canvas_rect", "left" to 0, "top" to 0, "width" to 64, "height" to 64),
						"reference" to mapOf("mode" to "difference", "opacity" to 1), "target_long_edge" to 128))
					assertNotNull(view["referenceDifference"], "the view compared nothing with the reference")

					val archive = temp.resolve("headless.psd2live")
					agent.edit("project_save_as", "path" to archive.toString())
					assertTrue(Files.isRegularFile(archive) && !host.hasUnsavedChanges(), "saving left the project unsaved")
					assertEquals(archive.toString(), host.captureQueries().snapshot().projectFile, "the queries do not report where it was saved")
					agent.edit("project_save")

					agent.edit("project_create", "width" to 32, "height" to 32, "discard_unsaved" to true)
					agent.edit("project_open", "path" to archive.toString(), "discard_unsaved" to true)
					assertEquals(revision, host.snapshot().revisionId, "the reopened project is another document")

					val output = Files.createDirectories(temp.resolve("export"))
					agent.edit("project_export_model", "output_directory" to output.toString())
					assertTrue(Files.list(output).use { files -> files.anyMatch { it.fileName.toString().endsWith(".model3.json") } },
						"the export wrote no model")
				}
			}
		}
	}

	@Test fun registeredAssetPlacementsShareMaterialsAndKeepTheirExistingContract() = runBlocking {
		val image = Characters.disc(temp, size = 32)
		val archive = temp.resolve("registered.psd2live")
		var materialId = ""
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("source")).use { host ->
				presentation.attach(host)
				WorkspaceOperations(host).use { operations ->
					val agent = Agent(host, createAgentMcpServer(host, operations, AgentToolProfile.CORE))
					agent.edit("project_create", "width" to 128, "height" to 128, "discard_unsaved" to true)
					agent.edit("material_import", "paths" to listOf(image.toString()))
					val base = agent.call("material_list", req()).getValue("items").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
					agent.edit("layer_place", "material_id" to base, "layer_id" to "source")
					val prior = host.snapshot().revisionId
					val reference = agent.edit("asset_prepare_reference", "layer_id" to "source", "piece_id" to "Generated prop",
						"background_color" to "#FFFFFF", "target_long_edge" to 64,
						"target_anchors" to mapOf("root" to mapOf("x" to 65, "y" to 52), "tip" to mapOf("x" to 65, "y" to 75)))
					val asset = agent.edit("asset_import_png", "reference_id" to reference.getValue("id").jsonPrimitive.content,
						"png_path" to image.toString(), "require_transparency" to true)
					val assetId = asset.getValue("assetId").jsonPrimitive.content
					val registration = agent.edit("asset_register", "asset_id" to assetId, "mode" to "absolute",
						"transform" to mapOf("x" to 20, "y" to 30, "scale_x" to 1))
					assertEquals(prior, host.snapshot().revisionId, "Staging and registering are auxiliary edits")
					val registrationId = registration.getValue("id").jsonPrimitive.content
					suspend fun place(id: String, trim: Boolean) = agent.edit("layer_add_from_asset", "asset_id" to assetId,
						"registration_id" to registrationId, "name" to "Generated prop", "layer_id" to id, "trim_transparent" to trim)
					val first = place("one", false)
					assertEquals("one", first.getValue("affectedLayerIds").jsonArray.single().jsonPrimitive.content)
					assertTrue(first.getValue("applied").jsonPrimitive.boolean)
					place("two", false)
					place("trimmed", true)
					val materials = agent.call("material_list", req("recursive" to true, "query" to "Generated prop")).getValue("items").jsonArray.map { it.jsonObject }
					assertEquals(2, materials.size, "Identical placements share an item; a crop is a separate default")
					val full = materials.single { it.getValue("width").jsonPrimitive.int == 32 }
					materialId = full.getValue("id").jsonPrimitive.content
					assertEquals(2, full.getValue("references").jsonPrimitive.int)
					for (id in listOf("one", "two")) {
						val sample = agent.call("source_sample_color", req("layer_id" to id, "x" to 20, "y" to 30))
						assertEquals(0, sample.getValue("rgba").jsonArray[3].jsonPrimitive.int)
					}
					agent.edit("project_save_as", "path" to archive.toString())
				}
			}
		}
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("receiver")).use { host ->
				presentation.attach(host)
				WorkspaceOperations(host).use { operations ->
					val agent = Agent(host, createAgentMcpServer(host, operations, AgentToolProfile.CORE))
					agent.edit("project_open", "path" to archive.toString())
					val item = agent.call("material_get", req("id" to materialId))
					assertEquals(listOf("one", "two"), item.getValue("layers").jsonArray.map { it.jsonPrimitive.content })
					agent.edit("layer_place", "material_id" to materialId, "layer_id" to "from-library")
					val reused = agent.call("material_get", req("id" to materialId))
					assertEquals(listOf("from-library", "one", "two"), reused.getValue("layers").jsonArray.map { it.jsonPrimitive.content })
				}
			}
		}
	}

	@Test fun registeredAssetAddsAndRepositionsUnderGeneratedAndAuthoredParents() = runBlocking {
		val png = temp.resolve("registered-art.png")
		val pixels = BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB)
		for (y in 8..20) for (x in 6..17) pixels.setRGB(x, y, 0xFF6AC340.toInt())
		ImageIO.write(pixels, "png", png.toFile())
		val archive = temp.resolve("registered-under-parent.psd2live")
		var generatedParent = ""
		var movedMesh = ""
		var placedMaterial = ""
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("registered-source")).use { host ->
				presentation.attach(host)
				WorkspaceOperations(host).use { operations ->
					val agent = Agent(host, createAgentMcpServer(host, operations, AgentToolProfile.CORE))
					agent.edit("project_create", "width" to 128, "height" to 128)
					agent.edit("material_import", "paths" to listOf(png.toString()))
					val material = agent.call("material_list", req()).getValue("items").jsonArray.single().jsonObject
						.getValue("id").jsonPrimitive.content
					agent.edit("layer_place", "material_id" to material, "layer_id" to "reference")
					agent.edit("rig_generate")
					val reference = agent.edit("asset_prepare_reference", "layer_id" to "reference", "piece_id" to "Registered prop",
						"background_color" to "#FFFFFF",
						"target_anchors" to mapOf("root" to mapOf("x" to 54, "y" to 54), "tip" to mapOf("x" to 72, "y" to 72)))
					generatedParent = reference.getValue("source_parent_id").jsonPrimitive.content
					assertTrue(generatedParent.startsWith("modifier:"))
					assertIs<Deformer.Warp>(host.captureQueries().currentPuppet()!!.deformers.single { it.id.raw == generatedParent })
					val asset = agent.edit("asset_import_png", "reference_id" to reference.getValue("id").jsonPrimitive.content,
						"png_path" to png.toString(), "require_transparency" to true).getValue("assetId").jsonPrimitive.content
					suspend fun register(x: Int, y: Int) = agent.edit("asset_register", "asset_id" to asset, "mode" to "absolute",
						"transform" to mapOf("x" to x, "y" to y, "scale_x" to 1)).getValue("id").jsonPrimitive.content
					val first = register(12, 18)
					val second = register(38, 42)
					suspend fun add(id: String, parent: String? = null, trim: Boolean = true): JsonObject {
						val request = buildList<Pair<String, Any?>> {
							addAll(listOf("asset_id" to asset, "registration_id" to first, "name" to id,
								"layer_id" to id, "group_path" to "Props", "trim_transparent" to trim))
							parent?.let { add("parent_deformer_id" to it) }
						}
						return agent.edit("layer_add_from_asset", *request.toTypedArray())
					}
					suspend fun reject(reason: String, action: suspend () -> JsonObject) {
						val history = host.history()
						val token = host.stateToken()
						val result = runCatching { action() }
						val error = result.exceptionOrNull()?.message ?: result.getOrNull()?.get("error")?.toString()
						assertContains(error.orEmpty(), reason)
						assertEquals(history, host.history())
						assertEquals(token, host.stateToken())
					}
					fun bounds(id: String) = host.captureQueries().layoutState()!!.layers.single { it.id.raw == id }.bounds
					reject("Reference parent no longer exists") { add("invalid", "missing") }
					val beforeDisable = host.history().headNodeId
					agent.edit("modifier_enable", "id" to generatedParent.split(':', limit = 3)[1], "enabled" to false)
					reject("Reference parent no longer exists") { add("stale-reference") }
					agent.edit("history_checkout", "node_id" to beforeDisable)
					val before = host.history()
					val result = add("inferred")
					assertTrue(result.getValue("applied").jsonPrimitive.boolean)
					assertEquals(listOf("inferred"), result.getValue("affectedLayerIds").jsonArray.map { it.jsonPrimitive.content })
					val added = host.history()
					assertEquals(before.nodes.size + 1, added.nodes.size)
					assertEquals(before.headNodeId, added.nodes.single { it.isHead }.parentId)
					val made = host.captureQueries().currentPuppet()!!.assetMesh("inferred")
					assertEquals(generatedParent, made.parentDeformerId?.raw)
					assertEquals(LayerBounds(18, 26, 12, 13), bounds("inferred"))
					agent.edit("history_checkout", "node_id" to before.headNodeId)
					assertTrue(host.captureQueries().layoutState()!!.layers.none { it.id.raw == "inferred" })
					agent.edit("history_checkout", "node_id" to added.headNodeId)
					assertEquals(made.id, host.captureQueries().currentPuppet()!!.assetMesh("inferred").id)

					add("explicit", generatedParent, trim = false)
					assertEquals(generatedParent, host.captureQueries().currentPuppet()!!.assetMesh("explicit").parentDeformerId?.raw)
					assertEquals(LayerBounds(12, 18, 32, 32), bounds("explicit"))
					val beforeMove = host.history()
					agent.edit("layer_set_placement", "layer_id" to "inferred", "registration_id" to second)
					val moving = host.captureQueries().currentPuppet()!!.assetMesh("inferred")
					assertEquals(made.id, moving.id)
					assertEquals(generatedParent, moving.parentDeformerId?.raw)
					assertEquals(LayerBounds(44, 50, 12, 13), bounds("inferred"))
					assertEquals(beforeMove.nodes.size + 1, host.history().nodes.size)
					movedMesh = moving.id.raw
					placedMaterial = host.captureQueries().layoutState()!!.layout.layerMaterials.getValue("inferred")

					agent.edit("layer_place", "material_id" to material, "layer_id" to "manual-anchor")
					val anchor = host.captureQueries().currentPuppet()!!.assetMesh("manual-anchor").id.raw
					agent.edit("canvas_rotation", "id" to "AuthoredParent", "name" to "Authored parent", "meshes" to listOf(anchor))
					add("authored", "AuthoredParent")
					assertEquals("AuthoredParent", host.captureQueries().currentPuppet()!!.assetMesh("authored").parentDeformerId?.raw)
					agent.edit("layer_set_placement", "layer_id" to "authored", "registration_id" to second)
					assertEquals("AuthoredParent", host.captureQueries().currentPuppet()!!.assetMesh("authored").parentDeformerId?.raw)
					assertEquals(LayerBounds(44, 50, 12, 13), bounds("authored"))
					val beforeFinalize = host.history()
					agent.edit("layer_finalize_placement", "layer_id" to "inferred")
					assertEquals(beforeFinalize.nodes.size + 1, host.history().nodes.size)
					reject("Placement is finalized") {
						agent.edit("layer_set_placement", "layer_id" to "inferred", "registration_id" to first)
					}
					agent.edit("project_save_as", "path" to archive.toString())
				}
			}
		}
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("registered-receiver")).use { host ->
				presentation.attach(host)
				host.openProjectAt(archive, discardUnsaved = true)
				val mesh = host.captureQueries().currentPuppet()!!.assetMesh("inferred")
				assertEquals(movedMesh, mesh.id.raw)
				assertEquals(generatedParent, mesh.parentDeformerId?.raw)
				val layout = host.captureQueries().layoutState()!!
				assertEquals(placedMaterial, layout.layout.layerMaterials["inferred"])
				assertEquals(LayerBounds(44, 50, 12, 13), layout.layers.single { it.id.raw == "inferred" }.bounds)
			}
		}
	}

	private fun PuppetModel.assetMesh(layer: String) = drawables.single { drawable ->
		atlas.tiles.any { it.id == drawable.atlasTileId && it.source?.layerKey == layer }
	}

	@Test fun timelineAidsKeepTheStateWhenNothingChangesAndADeletedMotionsIdStaysTaken() = runBlocking {
		HeadlessPresentation().use { presentation ->
			WorkspaceHost(presentation, temp.resolve("store")).use { host ->
				presentation.attach(host)
				WorkspaceOperations(host).use { operations ->
					val agent = Agent(host, createAgentMcpServer(host, operations, AgentToolProfile.CORE))
					agent.layOut(Files.createDirectories(temp.resolve("files")))
					agent.edit("parameter_create", "parameter_id" to "ParamWheel", "name" to "Wheel", "min" to 0, "max" to 360, "default" to 0, "repeat" to true)
					val marked = agent.edit("timeline_bookmark_set", "parameter" to "ParamWheel", "bookmarked" to true).getValue("state").jsonPrimitive.content
					val again = agent.call("timeline_bookmark_set", req("state" to marked, "parameter" to "ParamWheel", "bookmarked" to true))
					assertEquals(marked, again.getValue("state").jsonPrimitive.content, "bookmarking a bookmarked parameter made the held state stale")

					val existingIds = host.captureQueries().motionClips().mapTo(HashSet()) { it.id }
					agent.edit("motion_create", "name" to "Custom spin")
					val firstId = host.captureQueries().motionClips().single { it.name == "Custom spin" }.id
					assertTrue(firstId !in existingIds)
					agent.edit("motion_set_key", "id" to firstId, "parameter" to "ParamWheel", "key" to mapOf("time" to 0, "value" to 0))
					agent.edit("timeline_freeze_set", "clip_id" to firstId, "parameter" to "ParamWheel", "frozen" to true, "value" to 90)
					agent.edit("motion_delete", "id" to firstId)
					agent.edit("motion_create", "name" to "Custom wave")
					val created = host.captureQueries().motionClips().single { it.name == "Custom wave" }.id
					assertNotEquals(firstId, created, "a new motion took the deleted one's ID and its frozen track")
					assertEquals(mapOf("ParamWheel" to 90f), host.savedProjectData().data.timelineAids.clip(firstId).frozen,
						"deleting the motion dropped the aids an undo would find")
					assertTrue(host.savedProjectData().data.timelineAids.clip(created).isEmpty, "the new motion inherited aids")
				}
			}
		}
	}

	@Test fun theDesktopHostGivesTheSameDocument() = runBlocking {
		val desktop = PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("desktop")).use { workspace ->
				vm.attachWorkspace(workspace)
				WorkspaceOperations(workspace).use { operations ->
					Agent(workspace, createAgentMcpServer(workspace, operations, AgentToolProfile.CORE))
						.layOut(Files.createDirectories(temp.resolve("desktop-files"))) to vm.state.value.rawConfig()
				}
			}
		}
		val headless = HeadlessPresentation(desktop.second).use { presentation ->
			WorkspaceHost(presentation, temp.resolve("headless")).use { host ->
				presentation.attach(host)
				WorkspaceOperations(host).use { operations ->
					Agent(host, createAgentMcpServer(host, operations, AgentToolProfile.CORE)).layOut(Files.createDirectories(temp.resolve("headless-files")))
				}
			}
		}
		assertEquals(desktop.first, headless, "the same calls built different documents on the two hosts")
	}

	@Test fun theHeadlessDefaultsAreTheEditorsOwn() {
		val editor = PSD2LiveViewModel().use { it.state.value.rawConfig() }
		assertEquals(editor, PipelineConfig(), "a headless project would start from other settings than one made in the editor")
	}
}
