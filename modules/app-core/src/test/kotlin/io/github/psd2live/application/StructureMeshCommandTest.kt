/**
 * Integration tests verifying structure-guided remeshing, interior effect rebaking,
 * atomic batch execution, and history/project persistence round-trips.
 */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.document.interior.*
import io.github.psd2live.core.*
import io.github.psd2live.core.interior.*
import io.github.psd2live.document.interior.StructureKind
import io.github.psd2live.project.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigDeformationEvaluator
import java.nio.file.Path
import kotlin.math.*
import kotlin.test.*
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

/** A cloth panel with one drawn crease, remeshed through the document command as the GUI and MCP do. */
@org.junit.jupiter.api.Tag("integration")
class StructureMeshCommandTest {
	companion object {
		private const val SIZE = 200
		private val sharedBase: Pair<WorkspaceDocument, RigPreviewModel> by lazy {
			val rgba = ByteArray(SIZE * SIZE * 4)
			val path = (0..40).map { i -> val t = i / 40.0; (55 + 90 * t) to (60 + 70 * t - 25 * sin(PI * t)) }
			for (y in 0 until SIZE) for (x in 0 until SIZE) {
				if (hypot(max(0.0, abs(x - 100.0) - 60), max(0.0, abs(y - 100.0) - 55)) >= 18) continue
				var best = Double.POSITIVE_INFINITY; var at = 0.0
				for (k in 0 until path.size - 1) {
					val (ax, ay) = path[k]; val (bx, by) = path[k + 1]
					val dx = bx - ax; val dy = by - ay
					val t = (((x + .5 - ax) * dx + (y + .5 - ay) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
					val d = hypot(x + .5 - (ax + dx * t), y + .5 - (ay + dy * t))
					if (d < best) { best = d; at = (k + t) / (path.size - 1) }
				}
				val ink = ((.4 + 1.6 * sin(PI * at)) + .5 - best).coerceIn(0.0, 1.0) * sin(PI * at).pow(.5)
				val shade = (216 - 142 * ink).roundToInt()
				val o = (y * SIZE + x) * 4
				rgba[o] = shade.toByte(); rgba[o + 1] = (shade - 16).toByte(); rgba[o + 2] = (shade - 32).toByte(); rgba[o + 3] = -1
			}
			val layer = WorkspaceSourceLayer(LayerId("cloth"), "cloth", "", SourceLayerKind.Raster, true, 0, LayerBounds(0, 0, SIZE, SIZE), 1f,
				false, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(SIZE, SIZE, rgba), null, null, false)
			val rawDoc = WorkspaceDocument(
				source = WorkspaceSourceArt(SIZE, SIZE, listOf(layer), emptyList()),
				layerVisibility = emptyMap(),
				layerOverrides = mapOf("cloth" to LayerClassificationOverride(type = LayerType.PRESET, tag = SemanticTag.OBJECTS, side = Side.NONE)),
				parentOverrides = emptyMap(),
				rigEdits = RigEditOverlay.Empty,
				settings = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 512, generatePhysics = false, exportMoc3 = false)),
			)
			val backedDoc = rawDoc.withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
			val model = runBlocking { WorkspacePreviewBuilder().build(backedDoc) }
			val scene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(model.rig, backedDoc.source, backedDoc.assets, model.atlas)
			backedDoc.copy(scene = scene) to model
		}
	}

	private fun op(name: String, request: JsonObject) = WorkspaceDocumentOperation(name, request)
	private fun target(model: RigPreviewModel) = model.rig.puppet.drawables.single { it.mesh != null && model.rig.layerIdByDrawableId[it.id.raw] == "cloth" }

	@Test
	fun theRemeshIsOneRebuildRecordThatReplaysToTheSameMesh() = runBlocking {
		val (document, model) = sharedBase
		val builder = WorkspacePreviewBuilder()
		val drawable = target(model)
		val request = buildJsonObject { put("target", "mesh:${drawable.id.raw}") }
		val plan = WorkspaceStructureMeshEdits.plan(model, document.rigEdits, drawable.id.raw, WorkspaceStructureMeshEdits.settings(request))
		assertTrue(plan.mesh.lines.any { it.line.kind == StructureKind.FOLD }, "${plan.analysis.lines.map { it.kind }}")
		val after = WorkspaceDocumentEdits.apply(op(WorkspaceStructureMeshEdits.OP, request), document, model)
		val sceneMesh = after.scene.requireMesh(drawable.id.raw)
		assertEquals(plan.replacement.vertexCount, sceneMesh.vertexCount)
		assertContentEquals(plan.replacement.indices, sceneMesh.indices)
		val rebuilt = target(builder.build(after)).mesh!!
		assertEquals(plan.replacement.vertexCount, rebuilt.vertexCount)
		assertContentEquals(plan.replacement.indices, rebuilt.indices)
		for (i in rebuilt.positions.indices) assertEquals(plan.replacement.positions[i], rebuilt.positions[i], 1e-3f)
		// The analysis does not run again on replay: a fresh build of the saved document is the same mesh.
		val again = target(WorkspacePreviewBuilder().build(after)).mesh!!
		assertContentEquals(rebuilt.positions, again.positions)
		assertContentEquals(rebuilt.indices, again.indices)
	}

	@Test
	fun anInteriorEffectKeepsItsFoldsTakesDetectedLinesAndBakesOnTheNewMesh() = runBlocking {
		val (document, model) = sharedBase
		val drawable = target(model)
		val fold = buildJsonObject {
			put("id", "fold0"); put("purpose", "FOLD")
			put("points", buildJsonArray { add(buildJsonArray { add(100); add(150) }); add(buildJsonArray { add(150); add(150) }) })
		}
		val withEffect = WorkspaceDocumentEdits.apply(op("interior_put", buildJsonObject {
			put("target", drawable.id.raw); put("motion", InteriorMotionSettings(enabled = false).toJson())
			put("guides", buildJsonArray { add(fold) })
		}), document, model)
		val effectModel = WorkspacePreviewBuilder().build(withEffect)
		// The pure candidate includes the new mesh and its rebaked effect for every caller.
		val baked = WorkspaceDocumentEdits.apply(op(WorkspaceStructureMeshEdits.OP, buildJsonObject { put("target", drawable.id.raw) }),
			withEffect, effectModel)
		val effect = baked.rigEdits.interiorEffects.single()
		val finalModel = WorkspacePreviewBuilder().build(baked)
		assertNull(effect.issue(finalModel.authored.rig.puppet))
		assertEquals(InteriorMeshStamp.of(target(finalModel).mesh!!), effect.meshStamp)
		assertEquals("fold0", effect.guides.first().id)
		assertEquals(InteriorGuidePurpose.FOLD, effect.guides.first().purpose)
		val detected = effect.guides.filter { it.detected != null }
		assertTrue(detected.isNotEmpty())
		assertTrue(detected.all { it.purpose == InteriorGuidePurpose.TOPOLOGY && it.id.startsWith("line") })
		assertTrue(detected.any { it.detected == StructureKind.FOLD })
		// Detected kinds survive the recipe's JSON, and drawn guides write no field for it.
		val copy = NativeInteriorEffect.fromJson(Json.parseToJsonElement(effect.toJson().toString()).jsonObject)
		assertEquals(effect.guides, copy.guides)
		assertFalse("detected" in effect.toJson().toString().substringAfter("\"fold0\"").substringBefore("}"))
		// A second remesh replaces detected lines and keeps the authored fold.
		val twice = WorkspaceStructureMeshEdits.guides(effect.guides, emptyList())
		assertEquals(listOf("fold0"), twice.map { it.id })
	}

	@Test
	fun batchRemeshRebakesAtomicallyAndSurvivesHistoryAndProjectRestore(@TempDir directory: Path): Unit = runBlocking {
		val (document, base) = sharedBase
		val builder = WorkspacePreviewBuilder()
		val id = target(base).id
		val withEffect = WorkspaceDocumentEdits.apply(op("interior_put", buildJsonObject {
			put("target", id.raw); put("motion", InteriorMotionSettings(enabled = false).toJson())
		}), document, base)
		val model = builder.build(withEffect)
		val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
		val before = runtime.install(runtime.state.value.state, "remesh", withEffect, model)
		val commands = WorkspaceDocumentCommands(runtime)
		val edit = op(WorkspaceStructureMeshEdits.OP, buildJsonObject { put("target", "mesh:${id.raw}") })
		// A later failing member must not publish the remesh or its rebake.
		assertFailsWith<WorkspaceBatchEditException> {
			commands.execute(before.projectId, before.state, "Invalid remesh", listOf(edit,
				op("interior_put", buildJsonObject { put("target", "missing") })), MutationAuthor.AGENT)
		}
		assertSame(before, runtime.capture())
		assertEquals(1, runtime.history().selections.size)
		val after = commands.execute(before.projectId, before.state, "Remesh", listOf(edit), MutationAuthor.AGENT).capture
		val effect = after.document.rigEdits.interiorEffects.single()
		assertNull(effect.issue(after.model.authored.rig.puppet))
		assertEquals(2, runtime.history().selections.size)
		assertEquals(model.config.rigEdits.interiorEffects.single().id, effect.id)
		val undone = runtime.checkout(after.projectId, after.state, before.historyHead)
		assertEquals(withEffect.rigEdits.interiorEffects.single().toJson(), undone.document.rigEdits.interiorEffects.single().toJson())
		val redone = runtime.checkout(undone.projectId, undone.state, after.historyHead)
		assertEquals(effect.toJson(), redone.document.rigEdits.interiorEffects.single().toJson())
		val store = WorkspaceStore(directory.resolve("store"))
		store.persistHistory(after.projectId, runtime.history())
		val file = directory.resolve("remesh.psd2live")
		ProjectRepository(writeHeadCache = false).save(
			ProjectSaveCapture(after.projectId, runtime.history(), JsonObject(emptyMap()), null, store), file)
		ProjectRepository(writeHeadCache = false).open(file).use { opened ->
			val restored = builder.build(opened.history.head().snapshot)
			val restoredEffect = opened.history.head().snapshot.rigEdits.interiorEffects.single()
			assertEquals(effect.toJson(), restoredEffect.toJson())
			assertNull(restoredEffect.issue(restored.authored.rig.puppet))
			assertContentEquals(target(after.model).mesh!!.indices, target(restored).mesh!!.indices)
			val exported = deletionExport(restored.rig.puppet)
			val evaluator = RigDeformationEvaluator()
			val xs = effect.sources[0].let { listOf(it.min, it.default, it.max) }
			val ys = effect.sources[1].let { listOf(it.min, it.default, it.max) }
			for (x in xs) for (y in ys) {
				val pose = mapOf(ParameterId(effect.sources[0].id) to x, ParameterId(effect.sources[1].id) to y)
				val expected = evaluator.evaluate(after.model.rig.puppet, pose).worldPositions.getValue(id)
				for (puppet in listOf(redone.model.rig.puppet, restored.rig.puppet, exported)) {
					val actual = evaluator.evaluate(puppet, pose).worldPositions.getValue(id)
					for (i in expected.indices) assertEquals(expected[i], actual[i], .003f)
				}
			}
		}
	}

	@Test
	fun aRemeshThatCannotFitTheLimitChangesNothing(): Unit = runBlocking {
		val (document, model) = sharedBase
		val drawable = target(model)
		assertFails {
			WorkspaceDocumentEdits.apply(op(WorkspaceStructureMeshEdits.OP, buildJsonObject {
				put("target", drawable.id.raw); put("settings", buildJsonObject { put("max_vertices", 16) })
			}), document, model)
		}
		assertFailsWith<IllegalArgumentException> { WorkspaceStructureMeshEdits.settings(buildJsonObject {
			put("settings", buildJsonObject { put("density", 1) }) }) }
	}
}
