/** Verifies LegacyJournalReplay conversion of pre-v3 authoring journal records onto PuppetModel rigs. */
package io.github.psd2live.migration

import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigWarpTopology
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.TextureCoordinates
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.migration.legacy.LegacyJournalReplay
import io.github.psd2live.migration.legacy.LegacyPanelEdits
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.DeformPathPoint
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.scenario.Characters
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive

/** The records of old `authoringJournal`s, as releases up to 4.1.4 wrote them, on a small rig. */
class LegacyJournalReplayTest {
	private val p = ParameterId("p")

	/** A warp keyed on `p` holds the meshes `a` and `b`, glued, `b` masked by `a`; `c` lies beside it. `a` has a path and a vertex group. */
	private fun rig(): PuppetModel {
		fun lattice(shift: Float) = WarpLatticeForm(floatArrayOf(0f, 0f, 10f + shift, 0f, 0f, 10f, 10f + shift, 10f))
		val axis = listOf(KeyformAxis(p, floatArrayOf(0f, 1f)))
		val warp = Deformer.Warp(DeformerId("W"), "Warp", null, PartId("P"), 1, 1, false,
			KeyformGrid(axis, listOf(KeyformCell(intArrayOf(0), lattice(0f)), KeyformCell(intArrayOf(1), lattice(4f)))))
		val mesh = DrawableMesh(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), intArrayOf(0, 1, 2, 1, 3, 2))
		val keyed = KeyformGrid(axis, listOf(KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(8))), KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(8) { 0.5f }))))
		fun drawable(id: String, parent: DeformerId?, masks: List<String> = emptyList(), grid: KeyformGrid<MeshDeltaForm>? = null) =
			Drawable(DrawableId(id), id, parent, BlendMode.Normal, masks.map(::DrawableId), mesh, grid, texturePage = 0)
		return PuppetModel(
			parameters = listOf(Parameter(p, "P", 0f, 1f, 0f)),
			parts = listOf(Part(PartId("P"), "Part", listOf(OrgChild.Drawable(DrawableId("a")), OrgChild.Drawable(DrawableId("b"))))),
			deformers = listOf(warp),
			drawables = listOf(drawable("a", warp.id, grid = keyed), drawable("b", warp.id, listOf("a")), drawable("c", null)),
			rootChildren = listOf(OrgChild.Part(PartId("P")), OrgChild.Drawable(DrawableId("c"))),
			rootPartId = null,
			glues = listOf(Glue(DrawableId("a"), DrawableId("b"), listOf(GluePair(1, 0, 0.5f, 0.5f)))),
			parameterTree = listOf(ParameterNode.Param(p)),
			canvasWidth = 64f,
			canvasHeight = 64f,
			deformPaths = listOf(DeformPath("path", DrawableId("a"), listOf(DeformPathPoint(0, 1, 2, 1f, 0f, 0f), DeformPathPoint(1, 3, 2, 0f, 1f, 0f)))),
			vertexGroups = listOf(VertexGroup("tip", DrawableId("a"), VertexGroupKind.PIN, floatArrayOf(0f, 0f, 1f, 1f))),
		).withDerivedRenderRoot()
	}

	private fun entry(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
	private fun replay(vararg entries: String, model: PuppetModel = rig()) = LegacyJournalReplay.replay(model, entries.map(::entry))
	private fun PuppetModel.mesh(id: String) = drawables.single { it.id.raw == id }
	private fun PuppetModel.warp(id: String) = deformers.single { it.id.raw == id } as Deformer.Warp

	private val paste = """{"op":"object_paste","objects":[{"kind":"warp","id":"W","new_id":"W2"},
		{"kind":"mesh","id":"a","new_id":"a2","paths":{"path":"path2"}},{"kind":"mesh","id":"b","new_id":"b2"},
		{"kind":"parameter","id":"p","new_id":"q"}]}"""

	@Test
	fun pastedObjectsReferToEachOtherAndLaterEditsFindThem() {
		val pasted = replay(paste, """{"op":"structure","edits":[{"action":"rename","kind":"warp","id":"W2","name":"Second"}]}""")
		assertEquals(listOf("W", "W2"), pasted.deformers.map { it.id.raw })
		assertEquals("Second", pasted.warp("W2").name)
		assertEquals(pasted.warp("W").geometryGrid, pasted.warp("W2").geometryGrid, "a copied warp keeps its keyforms on the same parameter")
		assertEquals(listOf("a", "a2", "b", "b2", "c"), pasted.drawables.map { it.id.raw })
		assertEquals(DeformerId("W2"), pasted.mesh("a2").parentDeformerId)
		assertEquals(listOf(DrawableId("a2")), pasted.mesh("b2").maskedBy)
		assertEquals(listOf("a", "a2", "b", "b2"), pasted.parts.single().children.map { (it as OrgChild.Drawable).id.raw })
		assertEquals(listOf("a" to "b", "a2" to "b2"), pasted.glues.map { it.meshA.raw to it.meshB.raw })
		assertEquals(listOf("path" to "a", "path2" to "a2"), pasted.deformPaths.map { it.id to it.drawableId.raw })
		assertEquals(listOf("a", "a2"), pasted.vertexGroups.map { it.drawableId.raw })
		assertEquals(listOf("p", "q"), pasted.parameters.map { it.id.raw })
		assertEquals(listOf("p", "q"), pasted.parameterTree.map { (it as ParameterNode.Param).id.raw })
	}

	@Test
	fun aPasteOntoATakenIdOrOfAMissingObjectIsNamedWithItsEntry() {
		for ((id, newId) in listOf("W" to "W", "gone" to "W2")) {
			val failure = assertFailsWith<IllegalStateException> {
				replay("""{"op":"rig_checkpoint"}""", """{"op":"object_paste","objects":[{"kind":"warp","id":"$id","new_id":"$newId"}]}""")
			}
			assertTrue("#1 (op=object_paste)" in failure.message!!, failure.message)
		}
	}

	/** 4.1 stored a drag as whole steps of 2^q for the vertices that moved. */
	@Test
	fun draggedPointsMoveByTheirRecordedSteps() {
		val before = RigGeometryTools.geometry(rig(), "warp", "W", mapOf("p" to 1f)).points
		val warped = replay("""{"op":"canvas_geometry","kind":"warp","id":"W","key":{"p":1},"pose":{"p":1},"v":2,"n":8,"q":-2,"i":[1,3],"d":[3,-4,0,8]}""")
		val expected = before.copyOf().also { it[2] += 0.75f; it[3] -= 1f; it[7] += 2f }
		assertContentEquals(expected, RigGeometryTools.geometry(warped, "warp", "W", mapOf("p" to 1f)).points)
		assertContentEquals(rig().warp("W").geometryGrid!!.cells[0].form.controlPoints, warped.warp("W").geometryGrid!!.cells[0].form.controlPoints)

		val dragged = replay("""{"op":"canvas_geometry","kind":"mesh","id":"c","key":{},"v":2,"n":8,"q":0,"d":[1,2,0,0,0,0,0,0]}""")
		assertContentEquals(floatArrayOf(1f, 2f, 1f, 0f, 0f, 1f, 1f, 1f), dragged.mesh("c").mesh!!.positions)
	}

	@Test
	fun draggedPointsOfAnotherMeshAreRefusedRatherThanDropped() {
		val failure = assertFailsWith<IllegalStateException> {
			replay("""{"op":"canvas_geometry","kind":"mesh","id":"c","key":{},"v":2,"n":6,"q":0,"d":[1,2,0,0,0,0]}""")
		}
		assertTrue("3 points, target has 4" in failure.message!!, failure.message)
	}

	/** 4.1 computed the checksum in `expected` from another text. */
	@Test
	fun aNewWarpLatticeIsAcceptedByItsSurfaceAndNotByItsChecksum() {
		val recorded = JsonObject(RigWarpTopology.prepare(rig(), "W", 2, 2) + ("expected" to JsonPrimitive("written by 4.1")))
		val warp = LegacyJournalReplay.replay(rig(), listOf(recorded)).warp("W")
		assertEquals(2 to 2, warp.rows to warp.columns)
		assertContentEquals(floatArrayOf(0f, 0f, 7f, 0f, 14f, 0f), warp.geometryGrid!!.cells[1].form.controlPoints.copyOf(6))

		val other = replay("""{"op":"canvas_geometry","kind":"warp","id":"W","key":{"p":1},"v":2,"n":8,"q":0,"i":[3],"d":[5,5]}""")
		assertFailsWith<IllegalStateException> { LegacyJournalReplay.replay(other, listOf(recorded)) }
	}

	/** A generated mesh, its texture and all, and the record of a triangle in its place: two old vertices and the middle of the third's triangle. */
	private class Rebuild(parent: String?, extra: String = "") {
		private val rig = Characters.head(physics = false).let { head ->
			PSD2LivePipeline().buildPreview(head.source, head.config().let { it.copy(rigEdits = it.rigEdits.copy(modifierStack = RigModifierStack().toJson())) }).rig.puppet
		}
		val drawable = rig.drawables.first()
		val old = drawable.mesh!!
		val artwork = TextureCoordinates(rig, drawable).toCanvas(old.uvs)
		val offsets = FloatArray(old.positions.size) { it.toFloat() }
		val model = rig.copy(
			drawables = rig.drawables.map { if (it.id == drawable.id) it.copy(geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), MeshDeltaForm(offsets))))) else it },
			glues = listOf(Glue(drawable.id, rig.drawables.last().id, listOf(GluePair(1, 0, 0.5f, 0.5f)))),
		)
		fun inside(values: FloatArray) = values.copyOf(4) + FloatArray(2) { (values[it] + values[2 + it] + values[4 + it]) / 3f }
		private val third = 1f / 3f
		val record = """{"op":"canvas_mesh_rebuild","id":"${drawable.id.raw}","parent":${parent?.let { "\"$it\"" }},"points":${inside(old.positions).toList()},
			"texture_canvas":${inside(artwork).toList()},"triangles":[0,1,2],"sources":[[0],[1],[0,1,2,$third,$third,$third]],
			"glue_map":${List(old.vertexCount) { if (it == 1) 2 else 0 }}$extra}"""
	}

	@Test
	fun aRebuiltMeshTakesItsKeyformsGluesAndTextureFromTheOldOne() {
		val rebuild = Rebuild(parent = null)
		val model = replay(rebuild.record, model = rebuild.model)
		val drawable = model.mesh(rebuild.drawable.id.raw)
		assertContentEquals(rebuild.inside(rebuild.old.positions), drawable.mesh!!.positions)
		assertContentEquals(rebuild.inside(rebuild.offsets), drawable.geometryGrid!!.cells.single().form.positionDeltas, "the keyform is taken over")
		assertEquals(2, model.glues.single().pairs.single().indexA)
		TextureCoordinates(model, drawable).toCanvas(drawable.mesh.uvs).forEachIndexed { i, value -> assertEquals(rebuild.inside(rebuild.artwork)[i], value, 1e-2f) }

		assertFailsWith<IllegalStateException> { replay(Rebuild(parent = null).record.replace("\"glue_map\":[0,", "\"glue_map\":["), model = rebuild.model) }
	}

	/** Its points are then in the space of a deformer a modifier makes, and the modifiers have not run. */
	@Test
	fun aMeshRebuiltUnderAModifierGoesWhereItsArtworkIs() {
		val rebuild = Rebuild(parent = "modifier:m1:head")
		val moved = rebuild.model.copy(drawables = rebuild.model.drawables.map { drawable ->
			if (drawable.id != rebuild.drawable.id) drawable
			else drawable.copy(mesh = DrawableMesh(FloatArray(rebuild.old.positions.size) { rebuild.old.positions[it] + 5f }, rebuild.old.uvs, rebuild.old.indices))
		})
		val positions = replay(rebuild.record, model = moved).mesh(rebuild.drawable.id.raw).mesh!!.positions
		rebuild.inside(rebuild.old.positions).forEachIndexed { i, value -> assertEquals(value + 5f, positions[i], 1e-2f) }
	}

	/** An old import rests on the canvas and is keyed from there; the record moves the rest and the keyforms have to stay. */
	@Test
	fun aRebuiltImportedMeshKeepsWhereItsKeyformsLead() {
		val plain = Rebuild(parent = null)
		val rest = FloatArray(plain.old.positions.size) { plain.old.positions[it] / 100f }
		val rebuild = Rebuild(parent = null, extra = ""","previous_parent_points":${rest.toList()}""")
		val record = JsonObject(entry(rebuild.record) + ("points" to JsonArray(rebuild.inside(rest).map(::JsonPrimitive))))
		val drawable = LegacyJournalReplay.replay(rebuild.model, listOf(record)).mesh(rebuild.drawable.id.raw)
		val led = FloatArray(6) { drawable.mesh!!.positions[it] + drawable.geometryGrid!!.cells.single().form.positionDeltas[it] }
		val before = rebuild.inside(FloatArray(rest.size) { rebuild.old.positions[it] + rebuild.offsets[it] })
		before.forEachIndexed { i, value -> assertEquals(value, led[i], 1e-3f) }
	}

	@Test
	fun offsetsRecordedOnAnotherMeshAreTakenOntoThisOneByTheirAnchors() {
		val set = replay("""{"op":"set","target":"mesh:c","key":{"p":1},"rest_positions":[0,0,1,0,0,1],"geometry":{"positionDeltas":[2,3,2,3,2,3]}}""")
		val grid = set.mesh("c").geometryGrid!!
		assertContentEquals(floatArrayOf(2f, 3f, 2f, 3f, 2f, 3f, 2f, 3f), grid.cells.single { it.coordinate.single() == grid.axes.single().keys.indexOfFirst { key -> key == 1f } }.form.positionDeltas)
	}

	private fun created(id: String, extra: String = "") = """{"op":"canvas_mesh_create","id":"$id","layer_id":"badge","source_id":"art-0","source":"badge",
		"source_bounds":[10,20,30,40],"parent":"W","part":"Q","parts":[{"id":"P","name":"Part"},{"id":"Q","name":"Inner"}],"name":"Badge","blend":"Normal","opacity":0.5,
		"order":510,"visible":true,"selectable":true,"multiply":[1,1,1],"screen":[0,0,0],"invert_mask":false,"alpha_blend":"Over","culling":false,"masks":["a"],
		"user_data":"","positions":[0,0,1,0,0,1],"triangles":[0,1,2],"canvas_uvs":[10,20,30,20,10,40],"paths":[],
		"parameters":[{"id":"q","name":"Q","min":-1,"max":1,"default":0,"kind":"NORMAL","repeat":false}],
		"geometry":{"axes":[{"id":"q","keys":[0,1]}],"cells":[[[0],[0,0,0,0,0,0]],[[1],[1,1,1,1,1,1]]]},
		"channels":{"OPACITY":{"axes":[{"id":"p","keys":[0]}],"cells":[[[0],0.25]]}}$extra}"""

	private fun built(model: PuppetModel, layers: Map<String, String>) = BuiltRig(model, emptyMap(), emptyMap(), layers, 0f, 0f, 1f, 1f, emptyList())

	/** Artwork added after the import: the generator meshes it too, and the record's mesh is the one that stays. */
	@Test
	fun theMeshOfAddedArtworkIsTheRecordedOne() {
		val journal = listOf(created("New"), """{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"New","name":"Found"}]}""").map(::entry)
		val rig = LegacyJournalReplay.replay(AuthoredRig(built(rig(), mapOf("a" to "layer a", "c" to "badge"))), journal).rig
		val mesh = rig.puppet.mesh("New")
		assertEquals(listOf("a", "b", "New"), rig.puppet.drawables.map { it.id.raw })
		assertEquals(mapOf("a" to "layer a", "New" to "badge"), rig.layerIdByDrawableId)
		assertEquals("Found", mesh.name)
		assertEquals(DeformerId("W"), mesh.parentDeformerId)
		assertEquals(listOf(OrgChild.Part(PartId("Q"))), rig.puppet.parts.single { it.id.raw == "P" }.children.drop(2))
		assertEquals(listOf(OrgChild.Drawable(DrawableId("New"))), rig.puppet.parts.single { it.id.raw == "Q" }.children)
		assertContentEquals(floatArrayOf(10f, 20f, 30f, 20f, 10f, 40f), TextureCoordinates(rig.puppet, mesh).toCanvas(mesh.mesh!!.uvs))
		assertEquals(listOf("p", "q"), rig.puppet.parameters.map { it.id.raw })
		assertContentEquals(FloatArray(6) { 1f }, mesh.geometryGrid!!.cells[1].form.positionDeltas)
		assertEquals(ChannelValue.Scalar(0.25f), mesh.channelGrids.gridsByChannel.getValue(FormChannel.OPACITY).cells.single().form)
	}

	@Test
	fun aRecordThatReplacesAMeshPutsItInItsPlace() {
		val rig = LegacyJournalReplay.replay(AuthoredRig(built(rig(), mapOf("b" to "badge"))), listOf(entry(created("b", ""","replace":true""")))).rig
		assertEquals(listOf("a", "b", "c"), rig.puppet.drawables.map { it.id.raw })
		assertEquals(3, rig.puppet.mesh("b").mesh!!.vertexCount)
		assertEquals(rig().parts, rig.puppet.parts)
		val taken = assertFailsWith<IllegalStateException> { LegacyJournalReplay.replay(AuthoredRig(built(rig(), emptyMap())), listOf(entry(created("b")))).rig }
		assertTrue("already exists" in taken.message!!, taken.message)
	}

	@Test
	fun deformersFromAnotherProjectComeWithTheirKeyforms() {
		val common = """"opacity":0.5,"multiply":[1,1,1],"screen":[0,0,0],"selectable":true,"visible":false,"enabled":true,"channels":{}"""
		val model = replay(
			"""{"op":"object_import_deformer","kind":"rotation","id":"R","name":"Turn","parent":"W","part":"P","base_angle":5,"flip_x":true,"flip_y":false,"handle_length":9,$common,
				"geometry":{"axes":[{"parameter":"p","keys":[0]}],"cells":[{"coordinate":[0],"value":{"originX":1,"originY":2,"angle":3,"scale":4}}]}}""",
			"""{"op":"object_import_deformer","kind":"warp","id":"V","name":"Bend","parent":"R","part":null,"rows":1,"columns":1,"quad":true,$common,
				"geometry":{"axes":[],"cells":[{"coordinate":[],"value":[0,0,1,0,0,1,1,1]}]}}""",
		)
		val rotation = model.deformers.single { it.id.raw == "R" } as Deformer.Rotation
		assertEquals(listOf(1f, 2f, 3f, 4f), rotation.geometryGrid!!.cells.single().form.let { listOf(it.originX, it.originY, it.angle, it.scale) })
		assertEquals(listOf(DeformerId("W"), PartId("P"), 5f, 9f, true, 0.5f, false),
			listOf(rotation.parent, rotation.partId, rotation.baseAngle, rotation.handleLength, rotation.flipX, rotation.opacity, rotation.isVisible))
		assertEquals(DeformerId("R") to true, model.warp("V").let { it.parent to it.isQuadTransform })
		assertContentEquals(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), model.warp("V").geometryGrid!!.cells.single().form.controlPoints)
	}

	@Test
	fun aDeletedLayerTakesItsMeshesAndWhatIsBoundToThem() {
		val remaining = replay("""{"op":"layer_delete","layer_id":"layer","meshes":["a","already gone"]}""")
		assertEquals(listOf("b", "c"), remaining.drawables.map { it.id.raw })
		assertTrue(remaining.glues.isEmpty() && remaining.deformPaths.isEmpty() && remaining.vertexGroups.isEmpty())
		assertTrue(remaining.mesh("b").maskedBy.isEmpty())
	}

	/** An edit of an object the generated rig no longer has was skipped, and the others of its entry were not. */
	@Test
	fun anEditOfAMissingMeshLeavesTheRestOfItsEntry() {
		val edited = replay("""{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"gone","name":"Gone"},
			{"action":"rename","kind":"mesh","id":"c","name":"Renamed"},{"action":"bind","kind":"mesh","id":"c","parent_id":"gone","space":"local"}]}""")
		assertEquals("Renamed", edited.mesh("c").name)
		assertNull(edited.mesh("c").parentDeformerId)
	}

	@Test
	fun whatIsKnownOfAMeshFollowsItsCopiesNamesAndDeletion() {
		val journal = listOf(paste, """{"op":"convert_id","renames":[{"kind":"mesh","from":"a","to":"b9"},{"kind":"warp","from":"W","to":"b"}]}""",
			"""{"op":"layer_delete","layer_id":"layer","meshes":["b","b2"]}""").map(::entry)
		assertEquals(mapOf("a2" to "layer a", "b9" to "layer a", "c" to "layer c"),
			LegacyJournalReplay.carry(mapOf("a" to "layer a", "b" to "layer b", "c" to "layer c"), journal))
		// The first mesh of a layer is the layer's own, also after it was renamed.
		val own = LegacyJournalReplay.carry(mapOf("a" to "layer a"), journal.take(2)) { "$it, pasted" }
		assertEquals(listOf("b9" to "layer a", "a2" to "layer a, pasted"), own.toList())
	}

	/** An applied effect leaves parameters behind that later edits move, under the names later conversions gave them. */
	@Test
	fun editsOfGeneratedParametersWaitForTheGenerators() {
		val journal = listOf("""{"op":"modifier_applied","panel_after_generation":["p","gone"]}""",
			"""{"op":"structure","edits":[{"action":"delete","kind":"parameter","id":"gone"},{"action":"move","kind":"parameter","id":"p","parent_id":"Folder"},
				{"action":"rename","kind":"mesh","id":"a","name":"Mine"}]}""",
			"""{"op":"convert_id","renames":[{"kind":"parameter","from":"p","to":"q"}]}""").map(::entry)
		val panel = LegacyPanelEdits(RigEditOverlay.Empty, JsonObject(emptyMap()), journal)
		fun move(id: String) = entry("""{"action":"move","kind":"parameter","id":"$id","parent_id":"Folder"}""")
		assertEquals(listOf(true, false), listOf("q", "gone").map { panel.waits(move(it)) })
		val folder = ParameterNode.Group(ParameterGroupId("Folder"), "Folder", true, emptyList())
		val generated = rig().let { it.copy(parameters = it.parameters.map { p -> p.copy(id = ParameterId("q")) }, parameterTree = listOf(ParameterNode.Param(ParameterId("q")), folder)) }
		val placed = panel.applyTo(generated).parameterTree.single() as ParameterNode.Group
		assertEquals(listOf(ParameterNode.Param(ParameterId("q"))), placed.children)
	}

	@Test
	fun anUnreadableRecordIsNamedWithItsEntry() {
		val artless = entry("""{"op":"canvas_mesh_create","id":"m","layer_id":"badge","source_id":"art-0","source":"badge","name":"m"}""")
		val moves = entry("""{"op":"canvas_geometry","kind":"mesh","id":"a","key":{},"v":3,"n":6,"q":0,"d":[1,0,0,0,0,0]}""")
		for ((index, journal, reason) in listOf(Triple(1, listOf(entry("""{"op":"rig_checkpoint"}"""), artless), "no source_bounds"), Triple(0, listOf(moves), "Unknown record"))) {
			val failure = assertFailsWith<IllegalStateException> { LegacyJournalReplay.replay(AuthoredRig(built(rig(), emptyMap())), journal) }
			for (part in listOf("#$index (op=${journal[index].getValue("op").jsonPrimitive.content})", reason, "4.1.4")) assertTrue(part in failure.message!!, failure.message)
		}
	}

	@Test
	fun recordsAboutTheRigChangeNothingAndEditsWithoutAConversionAreNamed() {
		val model = rig()
		assertSame(model, replay("""{"op":"rig_checkpoint"}""", """{"op":"rig_mesh_seed","layer_id":"l","mesh":null}""", """{"op":"layer_membership"}""", model = model))
		assertFalse(LegacyJournalReplay.changesRig(entry("""{"op":"mesh_generation_baseline"}""")))
		val failure = assertFailsWith<IllegalStateException> { replay("""{"op":"layer_membership"}""", """{"op":"art_primitive"}""") }
		assertTrue("#1 (art_primitive)" in failure.message!! && "4.1.4" in failure.message!!, failure.message)
	}
}
