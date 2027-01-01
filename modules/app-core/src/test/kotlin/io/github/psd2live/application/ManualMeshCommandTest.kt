/**
 * Integration tests for manual mesh topology commands and interior effect rebaking
 * shared between the canvas and MCP.
 */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.document.interior.*
import io.github.psd2live.core.*
import io.github.psd2live.core.interior.*
import io.github.psd2live.project.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import io.github.psd2live.rig.edit.MeshManualOps
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.document.art.*
import io.github.psd2live.rig.model.DrawableMesh
import kotlin.math.*
import kotlin.test.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

/** Hand placement through the document command the canvas and MCP share: replay, history, project restore and interior meshes. */
@org.junit.jupiter.api.Tag("integration")
class ManualMeshCommandTest {
	companion object {
		private const val SIZE = 96
		private val sharedBase: Pair<WorkspaceDocument, RigPreviewModel> by lazy {
			val rgba = ByteArray(SIZE * SIZE * 4)
			for (y in 0 until SIZE) for (x in 0 until SIZE) {
				if (hypot(max(0.0, abs(x - 48.0) - 26), max(0.0, abs(y - 48.0) - 26)) >= 10) continue
				val shade = (200 - y - 30 * sin(x / 6.0)).roundToInt().coerceIn(0, 255)
				val o = (y * SIZE + x) * 4
				rgba[o] = shade.toByte(); rgba[o + 1] = (shade - 20).toByte(); rgba[o + 2] = (shade - 40).toByte(); rgba[o + 3] = -1
			}
			val layer = WorkspaceSourceLayer(LayerId("panel"), "panel", "", SourceLayerKind.Raster, true, 0, LayerBounds(0, 0, SIZE, SIZE), 1f,
				false, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(SIZE, SIZE, rgba), null, null, false)
			val rawDoc = WorkspaceDocument(
				source = WorkspaceSourceArt(SIZE, SIZE, listOf(layer), emptyList()),
				layerVisibility = emptyMap(),
				layerOverrides = mapOf("panel" to LayerClassificationOverride(type = LayerType.PRESET, tag = SemanticTag.OBJECTS, side = Side.NONE)),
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
	private fun mesh(model: RigPreviewModel): DrawableMesh = target(model).mesh!!
	private fun target(model: RigPreviewModel) = model.rig.puppet.drawables.single { it.mesh != null && model.rig.layerIdByDrawableId[it.id.raw] == "panel" }

	/** The centroid of the triangle [ordinal] in the mesh's own space: always inside the mesh. */
	private fun inside(mesh: DrawableMesh, ordinal: Int): Pair<Float, Float> {
		val corners = (0..2).map { mesh.indices[ordinal * 3 + it] }
		return corners.sumOf { mesh.positions[it * 2].toDouble() }.toFloat() / 3f to corners.sumOf { mesh.positions[it * 2 + 1].toDouble() }.toFloat() / 3f
	}

	private fun addPoints(id: String, vararg points: Pair<Float, Float>) = op("canvas_topology", buildJsonObject {
		put("id", id); put("action", "add_points"); put("vertices", JsonArray(emptyList()))
		put("anchors", buildJsonArray { points.forEach { (x, y) -> add(buildJsonObject { put("x", x); put("y", y) }) } })
	})

	@Test
	fun pointsEdgesAndRetriangulationReplayFromTheJournal(): Unit = runBlocking {
		val (document, model) = sharedBase
		val builder = WorkspacePreviewBuilder()
		val id = target(model).id.raw
		val before = mesh(model)
		val added = WorkspaceDocumentEdits.apply(addPoints(id, inside(before, 0), inside(before, before.triangleCount / 2)), document, model)
		assertEquals(before.vertexCount + 2, added.scene.requireMesh(id).vertexCount)
		val addedModel = builder.build(added)
		assertEquals(before.vertexCount + 2, mesh(addedModel).vertexCount)
		assertTrue(MeshManualOps.isLegal(mesh(addedModel)))
		// An inner edge of the edited mesh, deleted: it flips, so the vertices stay and the triangulation changes.
		val edges = MeshTopology.edgeUses(mesh(addedModel).indices).filterValues { it.size == 2 }.keys
		val edge = edges.first { MeshManualOps.deleteEdges(mesh(addedModel), setOf(it)) != null }
		val deleted = WorkspaceDocumentEdits.apply(op("canvas_topology", buildJsonObject {
			put("id", id); put("action", "delete_edges"); put("vertices", JsonArray(emptyList()))
			put("edges", buildJsonArray { add(buildJsonArray { add(edge.endpointLow); add(edge.endpointHigh) }) })
		}), added, addedModel)
		val deletedModel = builder.build(deleted)
		assertEquals(mesh(addedModel).vertexCount, mesh(deletedModel).vertexCount)
		assertFalse(edge in MeshTopology.uniqueEdges(mesh(deletedModel).indices))
		// A fresh build of the saved document replays the same mesh.
		val again = mesh(WorkspacePreviewBuilder().build(deleted))
		assertContentEquals(mesh(deletedModel).positions, again.positions)
		assertContentEquals(mesh(deletedModel).indices, again.indices)
		// A command the mesh cannot take fails rather than writing a no-op.
		assertFails {
			WorkspaceDocumentEdits.apply(op("canvas_topology", buildJsonObject {
				put("id", id); put("action", "add_points"); put("vertices", JsonArray(emptyList()))
				put("anchors", buildJsonArray { add(buildJsonObject { put("x", before.positions[0]); put("y", before.positions[1]) }) })
			}), document, model)
		}
	}

	@Test
	fun aPointAddedToAnInteriorMeshBakesTheEffectAgain(): Unit = runBlocking {
		val (document, base) = sharedBase
		val builder = WorkspacePreviewBuilder()
		val id = target(base).id.raw
		val withEffect = WorkspaceDocumentEdits.apply(op("interior_put", buildJsonObject {
			put("target", id); put("motion", InteriorMotionSettings(enabled = false).toJson())
		}), document, base)
		val model = builder.build(withEffect)
		val stamp = withEffect.rigEdits.interiorEffects.single().meshStamp
		val after = WorkspaceDocumentEdits.apply(addPoints(id, inside(mesh(model), 0)), withEffect, model)
		val effect = after.rigEdits.interiorEffects.single()
		assertNotEquals(stamp, effect.meshStamp)
		val rebuilt = builder.build(after)
		assertNull(effect.issue(rebuilt.authored.rig.puppet))
		assertEquals(mesh(model).vertexCount + 1, mesh(rebuilt).vertexCount)
	}
}
