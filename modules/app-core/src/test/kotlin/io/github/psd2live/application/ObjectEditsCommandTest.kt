/**
 * Integration tests for shared object edit commands including paste, mesh duplication,
 * side-swapping rename, ID conversion, and blend-shape/repeat parameter contracts.
 */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.*
import kotlin.test.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

/** The object edits through the document commands the GUI and MCP share: paste, mesh duplication, find and replace, ID conversion. */
@org.junit.jupiter.api.Tag("integration")
class ObjectEditsCommandTest {
	companion object {
		private const val SIZE = 96
		private val sharedBase: Pair<WorkspaceDocument, RigPreviewModel> by lazy {
			fun layer(id: String, left: Int, top: Int, width: Int, height: Int, order: Int): WorkspaceSourceLayer {
				val rgba = ByteArray(width * height * 4) { if (it % 4 == 3) -1 else 90 }
				return WorkspaceSourceLayer(LayerId(id), id, "", SourceLayerKind.Raster, true, order, LayerBounds(left, top, width, height), 1f,
					false, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(width, height, rgba), null, null, false)
			}
			val layers = listOf(layer("EyeL", 10, 20, 30, 24, 0), layer("EyeClosedL", 10, 20, 30, 24, 1), layer("Body", 30, 50, 40, 40, 2))
			val rawDoc = WorkspaceDocument(
				source = WorkspaceSourceArt(SIZE, SIZE, layers, emptyList()),
				layerVisibility = emptyMap(),
				layerOverrides = layers.associate { it.id.raw to LayerClassificationOverride(type = LayerType.PRESET, tag = SemanticTag.OBJECTS, side = Side.NONE) },
				parentOverrides = emptyMap(),
				rigEdits = RigEditOverlay.Empty,
				settings = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false)),
			)
			val backedDoc = rawDoc.withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
			val model = runBlocking { WorkspacePreviewBuilder().build(backedDoc) }
			val scene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(model.rig, backedDoc.source, backedDoc.assets, model.atlas)
			backedDoc.copy(scene = scene) to model
		}
	}

	private fun op(name: String, request: JsonObject) = WorkspaceDocumentOperation(name, request)
	private fun mesh(model: RigPreviewModel, layer: String) = model.rig.puppet.drawables.first { model.rig.layerIdByDrawableId[it.id.raw] == layer && it.mesh != null }

	@Test
	fun pasteDuplicateRenameAndConvertReplayFromTheDocument() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		var (document, model) = sharedBase
		val eye = mesh(model, "EyeL"); val closed = mesh(model, "EyeClosedL")
		suspend fun apply(name: String, request: JsonObject) {
			document = WorkspaceDocumentEdits.apply(op(name, request), document, model)
			model = builder.build(document)
		}

		// Paste: the copy gets a deterministic unique ID and shows the original's layer.
		val beforeIds = model.rig.puppet.drawables.mapTo(HashSet()) { it.id.raw }
		val (_, pastePlanned) = WorkspaceObjectEdits.planned(WorkspaceObjectEdits.PASTE, model, buildJsonObject { putJsonArray("sources") { add("mesh:${eye.id.raw}") } })
		apply(WorkspaceObjectEdits.PASTE, buildJsonObject { putJsonArray("sources") { add("mesh:${eye.id.raw}") } })
		val copyId = pastePlanned.getValue("ids").jsonObject.getValue("mesh:${eye.id.raw}").jsonPrimitive.content
		assertTrue(copyId !in beforeIds)
		val copyLayerId = model.rig.layerIdByDrawableId[copyId]
		assertNotNull(copyLayerId)
		assertNotEquals("EyeL", copyLayerId)
		assertEquals(document.scene.requireMesh(eye.id.raw).assetId, document.scene.requireMesh(copyId).assetId)
		assertContentEquals(eye.mesh!!.positions, model.rig.puppet.drawables.single { it.id.raw == copyId }.mesh!!.positions)

		// Mesh duplication: the closed eye takes the open eye's topology.
		apply(WorkspaceObjectEdits.MESH_DUPLICATE, buildJsonObject { put("source", "mesh:${eye.id.raw}"); putJsonArray("targets") { add("mesh:${closed.id.raw}") } })
		val duplicated = model.rig.puppet.drawables.single { it.id == closed.id }.mesh!!
		assertContentEquals(eye.mesh.indices, duplicated.indices)
		for (i in duplicated.positions.indices) assertEquals(eye.mesh.positions[i], duplicated.positions[i], 1e-3f)

		// Find and replace: names swap sides, the copy and both eyes alike.
		val found = WorkspaceObjectEdits.find(model.rig.puppet, buildJsonObject { putJsonArray("kinds") { add("mesh") }; put("swap_sides", true) })
		assertTrue(found.isNotEmpty() && found.all { it.after.endsWith("R") })
		apply(WorkspaceObjectEdits.RENAME, buildJsonObject { putJsonArray("kinds") { add("mesh") }; put("swap_sides", true) })
		assertEquals("EyeR", model.rig.puppet.drawables.single { it.id == eye.id }.name)

		// ID conversion: the motion curve and the user's physics group follow the parameter, the layer the mesh.
		apply("parameter_create", buildJsonObject { put("parameter_id", "ParamBlink"); put("name", "Blink"); put("min", 0); put("max", 1); put("default", 1) })
		document = document.copy(rigEdits = document.rigEdits.copy(
			motionClips = listOf(MotionClip("m1", "Blink", curves = listOf(MotionCurve("ParamBlink", listOf(MotionKey(0f, 1f), MotionKey(1f, 0f)))))),
			physicsEdits = listOf(RigPhysicsEdit("custom", "Custom", inputs = listOf(PhysicsInput("ParamBlink")), outputs = listOf(PhysicsOutput("ParamBlink2"))))))
		model = builder.build(document)
		apply(WorkspaceObjectEdits.CONVERT_ID, buildJsonObject { putJsonArray("renames") {
			add(buildJsonObject { put("target", "parameter:ParamBlink"); put("id", "ParamEyeBlink") })
			add(buildJsonObject { put("target", "mesh:$copyId"); put("id", "ArtMeshEyeCopy") })
		} })
		assertTrue(model.rig.puppet.parameters.any { it.id.raw == "ParamEyeBlink" } && model.rig.puppet.parameters.none { it.id.raw == "ParamBlink" })
		assertEquals("ParamEyeBlink", document.rigEdits.motionClips.single().curves.single().parameterId)
		assertEquals("ParamEyeBlink", document.rigEdits.physicsEdits.single().inputs.single().parameter)
		assertEquals(copyLayerId, model.rig.layerIdByDrawableId["ArtMeshEyeCopy"])
		// A taken ID is refused before anything is written.
		assertFailsWith<IllegalArgumentException> {
			WorkspaceDocumentEdits.apply(op(WorkspaceObjectEdits.CONVERT_ID, buildJsonObject { putJsonArray("renames") {
				add(buildJsonObject { put("target", "mesh:ArtMeshEyeCopy"); put("id", eye.id.raw) })
			} }), document, model)
		}
		// A curve a deleted parameter left under the new ID is reported, not overwritten.
		val ghost = document.copy(rigEdits = document.rigEdits.copy(motionClips = document.rigEdits.motionClips +
			MotionClip("m2", "Ghost", curves = listOf(MotionCurve("ParamGhost", listOf(MotionKey(0f, 0f)))))))
		val leftover = assertFailsWith<IllegalArgumentException> {
			WorkspaceDocumentEdits.apply(op(WorkspaceObjectEdits.CONVERT_ID, buildJsonObject { putJsonArray("renames") {
				add(buildJsonObject { put("target", "parameter:ParamEyeBlink"); put("id", "ParamGhost") })
			} }), ghost, model)
		}
		assertTrue("m2" in leftover.message.orEmpty())
		// The saved document rebuilds to the same rig.
		val rebuilt = WorkspacePreviewBuilder().build(document).rig.puppet
		assertEquals(model.rig.puppet.drawables.map { it.id to it.name }, rebuilt.drawables.map { it.id to it.name })
		assertEquals(model.rig.puppet.parameters.map { it.id }, rebuilt.parameters.map { it.id })
	}

	/** What an MCP call returns names what its commit records: the paste's pinned IDs, the rename's matches, the duplicated meshes. */
	@Test
	fun plannedResultsNameWhatTheCommitRecords() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		val (document, model) = sharedBase
		val eye = mesh(model, "EyeL"); val closed = mesh(model, "EyeClosedL")
		val paste = buildJsonObject { putJsonArray("sources") { add("mesh:${eye.id.raw}"); add("mesh:${closed.id.raw}") } }
		val (pinned, result) = WorkspaceObjectEdits.planned(WorkspaceObjectEdits.PASTE, model, paste)
		val pasted = WorkspaceDocumentEdits.apply(op(WorkspaceObjectEdits.PASTE, pinned), document, model)
		val plannedIds = result.getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content }
		val after = builder.build(pasted)
		for (newId in plannedIds.values) {
			assertTrue(after.rig.puppet.drawables.any { it.id.raw == newId }, "Missing pasted mesh $newId")
		}
		assertEquals(eye.id.raw, after.rig.ownLayerIdByDrawableId.entries.single { it.value == "EyeL" }.key)

		val rename = buildJsonObject { putJsonArray("kinds") { add("mesh") }; put("swap_sides", true) }
		val (renamePinned, renamed) = WorkspaceObjectEdits.planned(WorkspaceObjectEdits.RENAME, after, rename)
		assertEquals(renamed.getValue("renamed").jsonArray.map { it.jsonObject.getValue("target") }, renamePinned.getValue("targets").jsonArray.toList())

		val duplicate = buildJsonObject { put("source", "mesh:${eye.id.raw}"); putJsonArray("targets") { add("mesh:${closed.id.raw}") } }
		val (_, planned) = WorkspaceObjectEdits.planned(WorkspaceObjectEdits.MESH_DUPLICATE, model, duplicate)
		val duplicated = builder.build(WorkspaceDocumentEdits.apply(op(WorkspaceObjectEdits.MESH_DUPLICATE, duplicate), document, model))
		val target = planned.getValue("targets").jsonArray.single().jsonObject
		assertEquals("mesh:${closed.id.raw}", target.getValue("target").jsonPrimitive.content)
		assertEquals(duplicated.rig.puppet.drawables.single { it.id == closed.id }.mesh!!.vertexCount, target.getValue("vertices").jsonPrimitive.int)
	}

	@Test
	fun sidesSwapOnlyWhereTheyAreWordsOfTheirOwn() {
		assertEquals("ArmR", WorkspaceObjectEdits.swapSides("ArmL"))
		assertEquals("Hair_R_01", WorkspaceObjectEdits.swapSides("Hair_L_01"))
		assertEquals("ParamEyeROpen", WorkspaceObjectEdits.swapSides("ParamEyeLOpen"))
		assertEquals("RightArm", WorkspaceObjectEdits.swapSides("LeftArm"))
		assertEquals("右目", WorkspaceObjectEdits.swapSides("左目"))
		assertEquals("Lip", WorkspaceObjectEdits.swapSides("Lip"))
		assertEquals("Cleft", WorkspaceObjectEdits.swapSides("Cleft"))
		assertEquals("eye_r", WorkspaceObjectEdits.swapSides("eye_l"))
		assertEquals("ParamEyeLOpen", WorkspaceObjectEdits.standardId("parameter", "PARAM_EYE_L_OPEN"))
		assertEquals("PartFace", WorkspaceObjectEdits.standardId("part", "PARTS_01_FACE"))
		assertEquals(null, WorkspaceObjectEdits.standardId("parameter", "ParamAngleX"))
	}

	@Test
	fun blendShapeAndRepeatParameterContractsThroughDocumentCommands() = runBlocking {
		val builder = WorkspacePreviewBuilder()
		var (document, model) = sharedBase
		suspend fun apply(name: String, request: JsonObject) {
			document = WorkspaceDocumentEdits.apply(op(name, request), document, model)
			model = builder.build(document)
		}

		// Creating a blend_shape parameter without explicit min defaults to 0..1 with neutral 0.
		apply("parameter_create", buildJsonObject {
			put("parameter_id", "ParamPuff")
			put("name", "Puff")
			put("kind", "blend_shape")
		})
		val puff = model.rig.puppet.parameters.single { it.id.raw == "ParamPuff" }
		assertEquals(ParameterKind.BLEND_SHAPE, puff.kind)
		assertEquals(0f, puff.min)
		assertEquals(1f, puff.max)
		assertEquals(0f, puff.default)

		// Unbound parameter can switch between normal and blend_shape and enable repeat.
		apply("parameter_create", buildJsonObject {
			put("parameter_id", "ParamSpin")
			put("name", "Spin")
		})
		apply("parameter_update", buildJsonObject {
			put("parameter_id", "ParamSpin")
			put("kind", "blend_shape")
			put("min", 0)
			put("max", 1)
			put("default", 0)
			put("repeat", true)
		})
		val spin = model.rig.puppet.parameters.single { it.id.raw == "ParamSpin" }
		assertEquals(ParameterKind.BLEND_SHAPE, spin.kind)
		assertTrue(spin.repeat)

		// EyeBlink / LipSync role parameters cannot enable repeat.
		apply("parameter_create", buildJsonObject {
			put("parameter_id", "ParamMouthOpenY")
			put("name", "Mouth Open")
			put("min", 0)
			put("max", 1)
			put("default", 0)
		})
		assertFailsWith<IllegalArgumentException> {
			WorkspaceDocumentEdits.apply(
				op("parameter_update", buildJsonObject {
					put("parameter_id", "ParamMouthOpenY")
					put("repeat", true)
				}),
				document,
				model,
			)
		}
	}
}
