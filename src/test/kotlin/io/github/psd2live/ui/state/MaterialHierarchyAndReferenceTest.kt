package io.github.psd2live.ui.state

import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDrawOrderEdits
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceReferenceModes
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.transform
import io.github.psd2live.project.LayerCanvasRect
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaterialHierarchyAndReferenceTest {
    @TempDir lateinit var temp: Path

    @Test
    fun referenceToLayerTransformOpPreservesRotationAndAvoidsCollisions() = runBlocking {
        val base = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
        val materialId = base.layout.layerMaterials.getValue("face")
        val added = WorkspaceMaterialEdits.addReference(base, buildJsonObject {
            put("material_id", materialId)
            put("rect", buildJsonObject {
                put("left", 40f); put("top", 60f); put("width", 100f); put("height", 80f)
            })
            put("rotation", 330f)
        })
        val ref = added.layout.references.single()
        val builder = WorkspacePreviewBuilder()
        val initialModel = builder.build(added)

        val taken = added.source.layers.mapTo(HashSet()) { it.id.raw }
        val transformOp = assertNotNull(referenceToLayerTransformOp(ref, taken))
        assertEquals(-30f, transformOp.request.getValue("rotate").jsonPrimitive.content.toFloat(), 1e-4f)

        val modeOp = WorkspaceDocumentOperation(
            WorkspaceReferenceModes.OP,
            buildJsonObject {
                put("reference_id", ref.id)
                put("mode", ReferenceMode.LAYER.key)
            },
        )
        val afterMode = WorkspaceDocumentEdits.apply(modeOp, added, initialModel)
        val afterModel = builder.build(afterMode)
        val afterTransform = WorkspaceDocumentEdits.apply(transformOp, afterMode, afterModel)

        val layerId = transformOp.request.getValue("layer_id").jsonPrimitive.content
        val layer = afterTransform.source.layers.single { it.id.raw == layerId }
        assertTrue(layerId in afterTransform.layout.referenceLayerIds)
        val t = layer.transform
        assertTrue(t != LayerTransform.IDENTITY)
        assertTrue(abs(t.a - 0.8660254f) < 1e-3f && abs(t.b - (-0.5f)) < 1e-3f)

        assertNull(referenceToLayerTransformOp(io.github.psd2live.project.LayoutReference("mat", LayerCanvasRect(0f, 0f, 10f, 10f), rotation = 0f), emptySet()))
    }

    @Test
    fun besideDrawOrderPlanOpensGapsAtZeroThousandAndConsecutiveNeighbors() {
        val document = Characters.head(false)
        val model = runBlocking { WorkspacePreviewBuilder().build(document) }
        val drawables = model.rig.puppet.drawables.sortedBy { it.drawOrder }
        assertTrue(drawables.size >= 2)
        val firstLayer = model.rig.ownLayerIdByDrawableId[drawables[0].id.raw] ?: drawables[0].id.raw
        val secondLayer = model.rig.ownLayerIdByDrawableId[drawables[1].id.raw] ?: drawables[1].id.raw

        val atZero = besideDrawOrderPlan(model, mapOf(firstLayer to 0f, secondLayer to 10f), firstLayer, inFront = false)
        assertIs<DrawOrderPlacementPlan.Ready>(atZero)
        assertEquals(0, atZero.order)
        assertEquals(listOf(firstLayer to 1), atZero.shiftTargets)

        val highOverrides = drawables.dropLast(1).mapIndexed { i, d ->
            (model.rig.ownLayerIdByDrawableId[d.id.raw] ?: d.id.raw) to (i * 10f)
        }.toMap()
        val lastLayer = model.rig.ownLayerIdByDrawableId[drawables.last().id.raw] ?: drawables.last().id.raw
        val atThousand = besideDrawOrderPlan(model, highOverrides + (lastLayer to 1000f), lastLayer, inFront = true)
        assertIs<DrawOrderPlacementPlan.Ready>(atThousand)
        assertEquals(1000, atThousand.order)
        assertEquals(listOf(lastLayer to 999), atThousand.shiftTargets)

        val consecutive = besideDrawOrderPlan(model, mapOf(firstLayer to 380f, secondLayer to 381f), firstLayer, inFront = true)
        assertIs<DrawOrderPlacementPlan.Ready>(consecutive)
        assertEquals(381, consecutive.order)
        assertEquals(listOf(secondLayer to 382), consecutive.shiftTargets)

        val blocked = besideDrawOrderPlan(
            model.copy(rig = model.rig.copy(seeThroughCopies = mapOf(drawables[0].id.raw to "copy"))),
            mapOf(firstLayer to 0f, secondLayer to 1f),
            firstLayer,
            inFront = false,
        )
        assertIs<DrawOrderPlacementPlan.Blocked>(blocked)
    }

    @Test
    fun generatedProjectDropSupportsSingleUndoReopenAndBindFailureRollback() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                presentation.attach(host)
                // Bootstrap a real generated project via layout + rig_generate
                host.createLayoutProject(128, 128, discardUnsaved = true)
                val png = temp.resolve("piece.png")
                val img = java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_ARGB).apply {
                    for (y in 0 until 32) for (x in 0 until 32) setRGB(x, y, 0xFF336699.toInt())
                }
                javax.imageio.ImageIO.write(img, "PNG", png.toFile())
                val entries = io.github.psd2live.application.WorkspaceMaterialFiles.read(listOf(png))
                val token = io.github.psd2live.application.WorkspaceMaterialStaging.stage(entries)
                val baseState = requireNotNull(host.snapshot().state)
                val matAdded = host.applyDocumentEdits(
                    baseState,
                    "Add material",
                    listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.ADD, buildJsonObject { put("staging", token) })),
                    MutationAuthor.USER,
                )
                val addedMatId = host.captureQueries().layoutState()!!.layout.materials.items.first().id
                val anchorPlaced = host.applyDocumentEdits(
                    requireNotNull(matAdded.state),
                    "Place anchor",
                    listOf(
                        WorkspaceDocumentOperation(WorkspaceMaterialEdits.PLACE, buildJsonObject {
                            put("material_id", addedMatId); put("layer_id", "anchor_layer")
                        }),
                        WorkspaceDocumentOperation("layer_tag", buildJsonObject {
                            putJsonArray("layer_ids") { add(kotlinx.serialization.json.JsonPrimitive("anchor_layer")) }
                            putJsonArray("set") { add(kotlinx.serialization.json.JsonPrimitive("face")) }
                        }),
                        WorkspaceDocumentOperation("rig_generate", buildJsonObject {}),
                    ),
                    MutationAuthor.USER,
                )
                val beforeHead = anchorPlaced.historyNodeId
                val modelBefore = requireNotNull(host.captureQueries().currentPuppet())
                val anchorDrawable = modelBefore.drawables.single()
                assertTrue(anchorDrawable.mesh != null)
                val anchorOrder = kotlin.math.round(anchorDrawable.drawOrder).toInt()
                val targetOrder = if (anchorOrder < 1000) anchorOrder + 10 else anchorOrder - 1

                // Single-step atomic drop beside anchor
                val placed = host.applyDocumentEdits(
                    requireNotNull(anchorPlaced.state),
                    "Place material beside anchor",
                    listOf(
                        WorkspaceDocumentOperation(WorkspaceMaterialEdits.PLACE, buildJsonObject {
                            put("material_id", addedMatId); put("layer_id", "dropped_layer")
                        }),
                        WorkspaceDocumentOperation(
                            WorkspaceDrawOrderEdits.OP,
                            WorkspaceDrawOrderEdits.request("dropped_layer", targetOrder.toFloat()),
                        ),
                    ),
                    MutationAuthor.USER,
                )
                assertTrue(placed.applied)
                val afterDrop = host.captureQueries()
                val placedDrawable = afterDrop.currentPuppet()!!.drawables.single { it.id.raw != anchorDrawable.id.raw }
                assertTrue("mesh:${placedDrawable.id.raw}" in placed.affectedObjectIds)
                assertTrue(placedDrawable.mesh != null && placedDrawable.mesh!!.vertexCount > 0)
                assertEquals(targetOrder.toFloat(), placedDrawable.drawOrder)

                // Save and reopen preserves placed layer, mesh and draw order
                val archive = temp.resolve("drop-check.psd2live")
                host.saveProjectAt(archive)
                host.createLayoutProject(32, 32, discardUnsaved = true)
                host.openProjectAt(archive, discardUnsaved = true)
                val reopened = host.captureQueries()
                assertTrue(reopened.currentPuppet()!!.drawables.any { it.id.raw == placedDrawable.id.raw && it.drawOrder == targetOrder.toFloat() })

                // One undo reverts placement + mesh + drawOrder + layer completely
                host.checkoutHistory(beforeHead, MutationAuthor.USER)
                val afterUndo = host.captureQueries()
                assertEquals(1, afterUndo.currentPuppet()!!.drawables.size)
                assertTrue(afterUndo.layoutState()!!.layers.none { it.id.raw == "dropped_layer" })

                // Bind failure rolls back placed layer cleanly via checkoutHistory
                val placedForBadBind = host.applyDocumentEdits(
                    requireNotNull(host.snapshot().state),
                    "Place before failing bind",
                    listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.PLACE, buildJsonObject {
                        put("material_id", addedMatId); put("layer_id", "bad_bind_layer")
                    })),
                    MutationAuthor.USER,
                )
                val badDrawableId = placedForBadBind.affectedObjectIds
                    .first { it.startsWith("mesh:") }
                    .removePrefix("mesh:")
                assertFails {
                    host.applyDocumentEdits(
                        requireNotNull(placedForBadBind.state),
                        "Bind missing deformer",
                        listOf(WorkspaceDocumentOperation("rig_edit_structure", buildJsonObject {
                            putJsonArray("edits") {
                                add(buildJsonObject {
                                    put("action", "bind"); put("kind", "mesh")
                                    put("id", badDrawableId)
                                    put("parent_id", "missing_deformer"); put("space", "canvas")
                                })
                            }
                        })),
                        MutationAuthor.USER,
                    )
                }
                host.checkoutHistory(beforeHead, MutationAuthor.USER)
                val afterRollback = host.captureQueries()
                assertEquals(1, afterRollback.currentPuppet()!!.drawables.size)
                assertTrue(afterRollback.layoutState()!!.layers.none { it.id.raw == "bad_bind_layer" })
            }
        }
    }
}
