/** Verifies targeted material/folder placement, draw-order boundaries, generated-warp bindings, and persistence/export. */
package io.github.psd2live.application

import io.github.psd2live.document.settings.HistoryCompactionSettings
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceMaterialPlacementTest {
    @TempDir lateinit var temp: Path

    @Test
    fun targetedPlacementPreviewCommitOrderBoundariesValidationOptionalArgsAndFolderReopen() = runBlocking {
        withFixture { host, materialId ->
            val baseHead = host.history().headNodeId

            // 1. Public job preview + commit + save/reopen + undo/redo
            val before = host.history()
            val request = placement(materialId, "placed", parent = "Destination", anchor = "anchor")
            WorkspaceOperations(host).use { operations ->
                val context = WorkspaceOperationContext(MutationAuthor.USER)
                suspend fun job(id: String, fields: JsonObject): JsonObject {
                    val handle = operations.registry.invoke(id, JsonObject(fields + mapOf(
                        "state" to JsonPrimitive(host.stateToken()),
                        "project_id" to JsonPrimitive(host.snapshot().projectId),
                        "request_id" to JsonPrimitive("placement-test-$id"),
                    )), context).data.getValue("id").jsonPrimitive.content
                    val result = operations.registry.invoke("job_wait", buildJsonObject {
                        put("id", handle)
                        put("timeout_ms", 30_000)
                    }, context).data
                    assertEquals("completed", result.getValue("status").jsonPrimitive.content, result.toString())
                    return result.getValue("result").jsonObject
                }

                val preview = job("workspace_preview_edits", buildJsonObject {
                    putJsonArray("edits") {
                        addJsonObject { put("operation", "layer_place"); put("request", request) }
                    }
                })
                assertTrue(preview.getValue("would_commit").jsonPrimitive.boolean)
                assertEquals(before, host.history())
                val committed = job("layer_place", request)
                assertEquals(preview.getValue("candidate_revision"), committed.getValue("revision"))
                assertTrue(committed.getValue("changed").jsonArray.any { it.jsonPrimitive.content == "layer:placed" })
            }

            val after = host.history()
            assertEquals(before.nodes.size + 1, after.nodes.size)
            assertEquals(before.headNodeId, after.nodes.single { it.isHead }.parentId)
            val placed = host.puppet().meshOf("placed")
            assertEquals("Destination", placed.parentDeformerId?.raw)
            assertEquals("AnchorParent", host.puppet().meshOf("anchor").parentDeformerId?.raw)
            assertTrue(placed.drawOrder > host.puppet().meshOf("anchor").drawOrder)
            assertEquals(materialId, host.captureQueries().layoutState()!!.layerAssetIds["placed"]?.raw)
            assertNeutralPlacement(host.puppet(), "placed")

            val archive = temp.resolve("targeted.psd2live")
            host.saveProjectAt(archive)
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("reopened-store")).use { reopened ->
                    presentation.attach(reopened)
                    reopened.openProjectAt(archive, discardUnsaved = true)
                    assertEquals(after.headNodeId, reopened.history().headNodeId)
                    assertEquals(placed.id, reopened.puppet().meshOf("placed").id)
                    assertEquals(placed.parentDeformerId, reopened.puppet().meshOf("placed").parentDeformerId)
                    assertEquals(placed.drawOrder, reopened.puppet().meshOf("placed").drawOrder)
                    assertEquals(materialId, reopened.captureQueries().layoutState()!!.layerAssetIds["placed"]?.raw)
                    assertNeutralPlacement(reopened.puppet(), "placed")

                    reopened.checkoutHistory(before.headNodeId, MutationAuthor.USER)
                    assertTrue(reopened.captureQueries().layoutState()!!.layers.none { it.id.raw == "placed" })
                    assertFalse("placed" in reopened.captureQueries().layoutState()!!.layerAssetIds)
                    assertEquals(2, reopened.puppet().drawables.size)
                    reopened.checkoutHistory(after.headNodeId, MutationAuthor.USER)
                    assertEquals(placed.id, reopened.puppet().meshOf("placed").id)
                    assertEquals("Destination", reopened.puppet().meshOf("placed").parentDeformerId?.raw)
                    assertEquals(materialId, reopened.captureQueries().layoutState()!!.layerAssetIds["placed"]?.raw)
                }
            }

            // Reset to clean base fixture
            host.checkoutHistory(baseHead, MutationAuthor.USER)

            // 2. Zero, thousand, and consecutive draw-order boundary resolution
            suspend fun checkOrder(anchor: Float, neighbor: Float, inFront: Boolean, expected: List<Float>) {
                val initial = host.edit(
                    WorkspaceDocumentOperation(WorkspaceDrawOrderEdits.OP, WorkspaceDrawOrderEdits.request("anchor", anchor)),
                    WorkspaceDocumentOperation(WorkspaceDrawOrderEdits.OP, WorkspaceDrawOrderEdits.request("other", neighbor)),
                )
                val orderAnchor = host.puppet().meshOf("anchor").id.raw
                host.edit(WorkspaceDocumentOperation("layer_place", placement(materialId, "edge", "Destination", orderAnchor, inFront)))
                assertEquals(expected, listOf("anchor", "other", "edge").map { host.puppet().meshOf(it).drawOrder })
                assertEquals("Destination", host.puppet().meshOf("edge").parentDeformerId?.raw)
                assertEquals(initial.historyNodeId, host.history().nodes.single { it.isHead }.parentId)
                host.checkoutHistory(initial.historyNodeId, MutationAuthor.USER)
                assertEquals(listOf(anchor, neighbor), listOf("anchor", "other").map { host.puppet().meshOf(it).drawOrder })
            }
            checkOrder(0f, 10f, false, listOf(1f, 10f, 0f))
            checkOrder(1000f, 990f, true, listOf(999f, 990f, 1000f))
            checkOrder(380f, 381f, true, listOf(380f, 382f, 381f))
            checkOrder(999f, 1000f, true, listOf(998f, 1000f, 999f))

            // 3. Invalid targets & failed batches leave state untouched
            host.checkoutHistory(baseHead, MutationAuthor.USER)
            host.edit(
                WorkspaceDocumentOperation(WorkspaceDrawOrderEdits.OP, WorkspaceDrawOrderEdits.request("anchor", 300f)),
                WorkspaceDocumentOperation(WorkspaceDrawOrderEdits.OP, WorkspaceDrawOrderEdits.request("other", 301f)),
            )
            val errHistory = host.history()
            val errState = host.stateToken()
            val errLayout = host.captureQueries().layoutState()!!
            suspend fun rejected(parent: String?, anchor: String?, expected: String, vararg next: WorkspaceDocumentOperation) {
                val error = assertFailsWith<WorkspaceBatchEditException> {
                    host.edit(WorkspaceDocumentOperation("layer_place", placement(materialId, "unused", parent, anchor)), *next)
                }
                assertContains(error.message.orEmpty(), expected)
                assertEquals(errHistory, host.history())
                assertEquals(errState, host.stateToken())
                assertEquals(errLayout.layers, host.captureQueries().layoutState()!!.layers)
                assertEquals(errLayout.layerAssetIds, host.captureQueries().layoutState()!!.layerAssetIds)
                assertEquals(2, host.puppet().drawables.size)
                assertEquals(300f, host.puppet().meshOf("anchor").drawOrder)
                assertEquals(301f, host.puppet().meshOf("other").drawOrder)
            }
            rejected("missing", "anchor", "Parent deformer not found")
            rejected("Destination", "missing", "Anchor layer not found")
            rejected("Destination", "anchor", "Draw-order target not found",
                WorkspaceDocumentOperation(WorkspaceDrawOrderEdits.OP, WorkspaceDrawOrderEdits.request("missing", 80f)))

            // 4. Parent and anchor are independently optional
            host.checkoutHistory(baseHead, MutationAuthor.USER)
            val front = host.puppet().drawables.maxOf { it.drawOrder }
            host.edit(WorkspaceDocumentOperation("layer_place", placement(materialId, "front", parent = "Destination")))
            assertEquals("Destination", host.puppet().meshOf("front").parentDeformerId?.raw)
            assertTrue(host.puppet().meshOf("front").drawOrder > front)

            host.edit(WorkspaceDocumentOperation("layer_place", placement(materialId, "root", anchor = "anchor", inFront = false)))
            assertNull(host.puppet().meshOf("root").parentDeformerId)
            assertTrue(host.puppet().meshOf("root").drawOrder < host.puppet().meshOf("anchor").drawOrder)

            // 5. Folder placement including reference layers keeps parent, order, and material links
            host.checkoutHistory(baseHead, MutationAuthor.USER)
            host.edit(WorkspaceDocumentOperation("material_folder_create", buildJsonObject {
                put("name", "Pieces")
                put("id", "pieces")
            }))
            val secondId = addMaterial(host, "other-material")
            host.edit(
                WorkspaceDocumentOperation("material_move", buildJsonObject {
                    put("folder_id", "pieces")
                    put("ids", JsonArray(listOf(JsonPrimitive(materialId), JsonPrimitive(secondId))))
                }),
                WorkspaceDocumentOperation("material_mark_reference", buildJsonObject {
                    put("ids", JsonArray(listOf(JsonPrimitive(secondId))))
                    put("reference", true)
                }),
            )
            val beforeFolder = host.history()
            host.edit(WorkspaceDocumentOperation("layer_place", placement("pieces", parent = "Destination", anchor = "anchor", inFront = false)))
            val placedFolder = host.captureQueries().layoutState()!!
            val newLinks = (placedFolder.layerAssetIds - setOf("anchor", "other")).mapValues { it.value.raw }
            assertEquals(setOf(materialId, secondId), newLinks.values.toSet())
            assertEquals(2, newLinks.size)
            val referenceId = newLinks.entries.single { it.value == secondId }.key
            assertEquals(setOf(referenceId), placedFolder.layout.referenceLayerIds)
            val meshes = newLinks.keys.map { host.puppet().meshOf(it) }
            assertTrue(meshes.all { it.parentDeformerId?.raw == "Destination" })
            assertEquals(2, meshes.map { it.drawOrder }.distinct().size)
            assertTrue(meshes.all { it.drawOrder < host.puppet().meshOf("anchor").drawOrder })
            assertTrue(placedFolder.layers.filter { it.id.raw in newLinks }.all { it.groupPath == "Pieces" })
            assertEquals(beforeFolder.nodes.size + 1, host.history().nodes.size)
        }
    }

    @Test
    fun orderPlanningRefusesASaturatedRangeOrAnUnmovableGeneratedCopy() = runBlocking<Unit> {
        val document = io.github.psd2live.project.SyntheticProject(temp.resolve("sat"), layers = 1, size = 8, revisions = 1).tree.head().snapshot
        val model = WorkspacePreviewBuilder().build(document)
        val original = model.rig.puppet.drawables.first()
        fun withOrders(orders: IntRange, generated: Map<String, String> = emptyMap()) = model.copy(rig = model.rig.copy(
            puppet = model.rig.puppet.copy(drawables = orders.map { original.copy(id = DrawableId("slot$it"), drawOrder = it.toFloat()) }),
            layerIdByDrawableId = emptyMap(), seeThroughCopies = generated,
        ))
        fun refuses(candidate: io.github.psd2live.core.RigPreviewModel) {
            val error = assertFailsWith<IllegalArgumentException> {
                WorkspaceDrawOrderEdits.beside(document, candidate, "slot0", listOf("placed"), inFront = false, separateSlots = true)
            }
            assertContains(error.message.orEmpty(), "No free integer draw order slots")
        }
        refuses(withOrders(0..1000))
        val copied = withOrders(0..1, mapOf("slot1" to "slot0"))
        refuses(copied)
        assertFailsWith<WorkspaceGeneratedCopyEdit> {
            WorkspaceDrawOrderEdits.beside(document, copied, "slot1", listOf("placed"), inFront = false, separateSlots = true)
        }
    }

    @Test
    fun placementImageImportAndOverflowPaintUnderLiveGeneratedWarpSurviveReopenAndExport() = runBlocking {
        withGeneratedParent { host, material, parent ->
            val baseHead = host.history().headNodeId

            // 1. Place under live generated warp
            val beforePlace = host.history()
            host.edit(WorkspaceDocumentOperation("layer_place", placement(material, "placed", parent, "anchor")))
            val afterPlace = host.history()
            assertEquals(beforePlace.nodes.size + 1, afterPlace.nodes.size)
            assertEquals(beforePlace.headNodeId, afterPlace.nodes.single { it.isHead }.parentId)
            assertEquals(parent, host.puppet().meshOf("placed").parentDeformerId?.raw)
            assertTrue(host.puppet().meshOf("placed").drawOrder > host.puppet().meshOf("anchor").drawOrder)
            assertNeutralPlacement(host.puppet(), "placed")

            // 2. Painting writes directly into AssetPool without spawning silent `painted_` overflow layers
            val beforePaint = host.history()
            val original = host.puppet()
            val part = original.parts.single { OrgChild.Drawable(original.meshOf("anchor").id) in it.children }.id
            assertTrue(part.raw.startsWith("modifier:"))
            val anchorAssetBefore = host.captureQueries().layoutState()!!.assets.asset(material)!!.raster.rgba.copyOf()
            host.edit(WorkspaceDocumentOperation("source_paint_brush", buildJsonObject {
                put("layer_id", "anchor")
                put("points", JsonArray(listOf(listOf(64, 64), listOf(90, 64)).map { point -> JsonArray(point.map(::JsonPrimitive)) }))
                put("radius", 4)
                put("color", JsonArray(listOf(255, 0, 0, 255).map(::JsonPrimitive)))
            }))
            assertTrue(host.captureQueries().layoutState()!!.layers.none { it.id.raw.startsWith("painted_") },
                "Immediate-mode painting must never silently spawn painted_ overflow layers")
            assertFalse(host.captureQueries().layoutState()!!.assets.asset(material)!!.raster.rgba.contentEquals(anchorAssetBefore))
            assertEquals(beforePaint.nodes.size + 1, host.history().nodes.size)

            // 3. Import images under live generated warp
            val beforeImport = host.history()
            val files = listOf(Characters.disc(temp, "first.png", size = 16), Characters.disc(temp, "second.png", size = 18))
            val layers = host.importImages(requireNotNull(host.stateToken()), files, ImageLayerInsertion(parentDeformerId = parent)).affectedLayerIds
            assertEquals(files.size, layers.size)
            val meshIds = layers.associateWith { host.puppet().meshOf(it).id }
            val afterImport = host.history()
            assertEquals(beforeImport.nodes.size + 1, afterImport.nodes.size)
            assertEquals(beforeImport.headNodeId, afterImport.nodes.single { it.isHead }.parentId)

            fun assertAllBound() {
                val puppet = host.puppet()
                assertEquals(parent, puppet.meshOf("placed").parentDeformerId?.raw)
                assertEquals(material, host.captureQueries().layoutState()!!.layerAssetIds["placed"]?.raw)
                assertNeutralPlacement(puppet, "placed")

                assertEquals(parent, puppet.meshOf("anchor").parentDeformerId?.raw)
                assertTrue(OrgChild.Drawable(puppet.meshOf("anchor").id) in puppet.parts.single { it.id == part }.children)

                for (layer in layers) {
                    val mesh = puppet.meshOf(layer)
                    assertEquals(meshIds.getValue(layer), mesh.id)
                    assertEquals(parent, mesh.parentDeformerId?.raw)
                    assertNeutralPlacement(puppet, layer)
                }
            }
            assertAllBound()

            // Reopen verifies all 3 bindings survive persistence, plus undo/redo & CMO3 export
            reopen(host)
            assertAllBound()
            host.checkoutHistory(beforeImport.headNodeId, MutationAuthor.USER)
            assertTrue(host.captureQueries().layoutState()!!.layers.none { it.id.raw in layers })
            host.checkoutHistory(afterImport.headNodeId, MutationAuthor.USER)
            assertAllBound()

            val exportDir = temp.resolve("cmo3")
            val reportedFiles = host.exportTarget(requireNotNull(host.stateToken()), "cmo3", exportDir.toString(), emptyMap())
            val cmo3 = reportedFiles.getValue("files").jsonArray.single { it.jsonPrimitive.content.endsWith(".cmo3") }.jsonPrimitive.content
            val exported = RigIrMapper.fromIr(Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(exportDir.resolve(cmo3))).root as CModelSource))
            val parentName = host.puppet().deformers.single { it.id.raw == parent }.name
            for (layer in layers) {
                val name = host.puppet().meshOf(layer).name
                val exportedMesh = exported.drawables.single { it.name == name }
                assertEquals(parentName, exported.deformers.single { it.id == exportedMesh.parentDeformerId }.name)
            }
            assertNotEquals(baseHead, afterImport.headNodeId)
        }
    }

    private suspend fun withGeneratedParent(block: suspend (WorkspaceHost<*>, String, String) -> Unit) {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(
                presentation,
                temp.resolve("store"),
                defaultCompactionSettings = { HistoryCompactionSettings(persistFullHistoryOnSave = true) },
            ).use { host ->
                presentation.attach(host)
                host.createLayoutProject(128, 128, discardUnsaved = true)
                val material = addMaterial(host, "piece")
                host.edit(WorkspaceDocumentOperation("layer_place", placement(material, "anchor")))
                host.edit(WorkspaceDocumentOperation("rig_generate", buildJsonObject {}))
                val parent = assertNotNull(host.puppet().meshOf("anchor").parentDeformerId).raw
                assertTrue(parent.startsWith("modifier:"), "The fixture must select a live generated deformer")
                assertIs<io.github.psd2live.rig.model.Deformer.Warp>(host.puppet().deformers.single { it.id.raw == parent })
                block(host, material, parent)
            }
        }
    }

    private suspend fun reopen(host: WorkspaceHost<*>) {
        val archive = temp.resolve("generated-parent.psd2live")
        host.saveProjectAt(archive)
        host.createLayoutProject(32, 32, discardUnsaved = true)
        host.openProjectAt(archive, discardUnsaved = true)
    }

    private suspend fun withFixture(block: suspend (WorkspaceHost<HeadlessPresentation.View>, String) -> Unit) {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(
                presentation,
                temp.resolve("store"),
                defaultCompactionSettings = { HistoryCompactionSettings(persistFullHistoryOnSave = true) },
            ).use { host ->
                presentation.attach(host)
                host.createLayoutProject(128, 128, discardUnsaved = true)
                val material = addMaterial(host, "piece")
                for (layerId in listOf("anchor", "other")) {
                    host.edit(WorkspaceDocumentOperation("layer_place", placement(material, layerId)))
                }
                assertTrue(host.puppet().drawables.all { it.parentDeformerId == null })
                host.edit(WorkspaceDocumentOperation("rig_generate", buildJsonObject {}))
                for ((layerId, parent) in listOf("anchor" to "AnchorParent", "other" to "Destination")) {
                    val meshId = host.puppet().meshOf(layerId).id.raw
                    host.edit(WorkspaceDocumentOperation("canvas_rotation", buildJsonObject {
                        put("id", parent)
                        put("name", parent)
                        put("meshes", JsonArray(listOf(JsonPrimitive(meshId))))
                        put("origin", JsonArray(listOf(JsonPrimitive(48), JsonPrimitive(52))))
                    }))
                }
                block(host, material)
            }
        }
    }

    private suspend fun addMaterial(host: WorkspaceHost<*>, folder: String): String {
        val file = Characters.disc(Files.createDirectories(temp.resolve(folder)), size = 20)
        host.edit(WorkspaceDocumentOperation("material_add", buildJsonObject {
            putJsonArray("paths") { add(file.toAbsolutePath().toString()) }
        }))
        return host.captureQueries().layoutState()!!.assets.assets.last().id.raw
    }

    private suspend fun WorkspaceHost<*>.edit(vararg edits: WorkspaceDocumentOperation) =
        applyDocumentEdits(requireNotNull(stateToken()), "Test " + edits.first().operation, edits.toList(), MutationAuthor.USER)

    private fun WorkspaceHost<*>.puppet() = requireNotNull(captureQueries().currentPuppet())

    private fun PuppetModel.meshOf(layerId: String) = drawables.single { drawable ->
        atlas.tiles.any { it.id == drawable.atlasTileId && it.source?.layerKey == layerId }
    }

    private fun assertNeutralPlacement(puppet: PuppetModel, layerId: String) {
        val mesh = puppet.meshOf(layerId)
        val local = requireNotNull(mesh.mesh).positions
        val world = RigDeformationEvaluator().evaluate(puppet, emptyMap()).worldPositions.getValue(mesh.id)
        assertTrue(local.indices.any { kotlin.math.abs(local[it] - world[it]) > 1f }, "Deformer has a nonidentity canvas frame")
        val xs = world.indices.step(2).map { world[it] }
        val ys = world.indices.step(2).map { -world[it + 1] }
        assertEquals(64f, (xs.min() + xs.max()) / 2f, 1f)
        assertEquals(64f, (ys.min() + ys.max()) / 2f, 1f)
    }

    private fun placement(material: String, layer: String? = null, parent: String? = null, anchor: String? = null,
                          inFront: Boolean? = null) = buildJsonObject {
        put("material_id", material)
        layer?.let { put("layer_id", it) }
        parent?.let { put("parent_deformer_id", it) }
        anchor?.let { put("anchor_layer_id", it) }
        inFront?.let { put("in_front", it) }
    }
}
