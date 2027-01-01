/**
 * Integration tests verifying public reference mode transitions keep rotated reference
 * geometry, opacity, and placement intact across project save and reopen.
 */
package io.github.psd2live.application

import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigDeformationEvaluator
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class WorkspaceReferenceModesTest {
    @TempDir lateinit var temp: Path

    @Test
    fun publicModeChangesKeepTheRotatedReferenceInPlaceAcrossReopen() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                presentation.attach(host)
                host.createLayoutProject(128, 128, discardUnsaved = true)
                val file = Characters.disc(Files.createDirectories(temp.resolve("material")), size = 20)
                host.applyDocumentEdits(requireNotNull(host.stateToken()), "Import reference fixture",
                    listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.ADD, buildJsonObject {
                        putJsonArray("paths") { add(file.toAbsolutePath().toString()) }
                    })),
                    MutationAuthor.USER)
                val material = assertNotNull(host.layoutState()).assets.userAssets().single().id.raw
                val rect = LayerCanvasRect(17.25f, 24.5f, 61.5f, 38.25f)
                WorkspaceOperations(host).use { operations ->
                    val context = WorkspaceOperationContext(MutationAuthor.USER)
                    var requestNumber = 0
                    suspend fun edit(operation: String, fields: JsonObject) {
                        val requested = operations.registry.invoke(operation, JsonObject(fields + mapOf(
                            "state" to JsonPrimitive(host.stateToken()),
                            "project_id" to JsonPrimitive(host.snapshot().projectId),
                            "request_id" to JsonPrimitive("reference-mode-${++requestNumber}"),
                        )), context).data.getValue("id").jsonPrimitive.content
                        val result = operations.registry.invoke("job_wait", buildJsonObject {
                            put("id", requested)
                            put("timeout_ms", 30_000)
                        }, context).data
                        assertEquals("completed", result.getValue("status").jsonPrimitive.content, result.toString())
                    }

                    edit("layout_add_reference", buildJsonObject {
                        put("material_id", material)
                        putJsonObject("rect") {
                            put("left", rect.left); put("top", rect.top); put("width", rect.width); put("height", rect.height)
                        }
                        put("rotation", 330f)
                        put("opacity", 0.65f)
                    })
                    suspend fun toLayer(referenceId: String): String {
                        val initialNodes = host.history().nodes.size
                        edit("reference_set_mode", buildJsonObject { put("reference_id", referenceId); put("mode", "layer") })
                        assertEquals(initialNodes + 1, host.history().nodes.size)
                        return assertNotNull(host.layoutState()).layout.referenceLayerIds.single()
                    }
                    val layer = toLayer(assertNotNull(host.layoutState()).references.single().id)
                    assertReferenceMesh(host, layer, rect)

                    val archive = temp.resolve("rotated-reference.psd2live")
                    host.saveProjectAt(archive)
                    host.createLayoutProject(64, 64, discardUnsaved = true)
                    host.openProjectAt(archive, discardUnsaved = true)
                    assertReferenceMesh(host, layer, rect)

                    edit("reference_set_mode", buildJsonObject { put("layer_id", layer); put("mode", "background") })
                    val afterRemoval = assertNotNull(host.layoutState())
                    assertTrue(afterRemoval.layers.none { it.id.raw == layer })
                    val reference = afterRemoval.references.single()
                    assertEquals(material, reference.assetId.raw)
                    assertEquals(rect.left, reference.rect.left, 1e-3f)
                    assertEquals(rect.top, reference.rect.top, 1e-3f)
                    assertEquals(rect.width, reference.rect.width, 1e-3f)
                    assertEquals(rect.height, reference.rect.height, 1e-3f)
                    assertEquals(330f, reference.rotation, 1e-3f)
                    assertEquals(0.65f, reference.opacity, 1e-3f)
                    assertTrue(reference.under)

                    val imageArchive = temp.resolve("reference-image.psd2live")
                    host.saveProjectAt(imageArchive)
                    host.createLayoutProject(64, 64, discardUnsaved = true)
                    host.openProjectAt(imageArchive, discardUnsaved = true)
                    assertEquals(reference, assertNotNull(host.layoutState()).references.single())

                    val secondLayer = toLayer(reference.id)
                    assertNotEquals(layer, secondLayer)
                    assertReferenceMesh(host, secondLayer, rect)
                }
            }
        }
    }

    private fun assertReferenceMesh(host: WorkspaceHost<*>, layer: String, rect: LayerCanvasRect) {
        val puppet = assertNotNull(host.captureQueries().currentPuppet())
        val mesh = puppet.drawables.single { drawable ->
            puppet.atlas.tiles.any { it.id == drawable.atlasTileId && it.source?.layerKey == layer }
        }
        assertEquals(0.65f, mesh.opacity, 1e-3f)
        val world = RigDeformationEvaluator().evaluate(puppet, emptyMap()).worldPositions.getValue(mesh.id)
        val canvas = floatArrayOf(rect.left, rect.top, rect.right, rect.top, rect.right, rect.bottom, rect.left, rect.bottom)
        val centerX = rect.left + rect.width / 2f
        val centerY = rect.top + rect.height / 2f
        val radians = Math.toRadians(-30.0).toFloat()
        assertEquals(canvas.size, world.size)
        for (i in canvas.indices step 2) {
            val x = canvas[i] - centerX
            val y = canvas[i + 1] - centerY
            assertEquals(centerX + x * cos(radians) - y * sin(radians), world[i], 1e-3f)
            assertEquals(centerY + x * sin(radians) + y * cos(radians), -world[i + 1], 1e-3f)
        }
    }
}
