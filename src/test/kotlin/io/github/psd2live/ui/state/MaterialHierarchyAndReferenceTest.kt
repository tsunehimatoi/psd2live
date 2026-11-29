package io.github.psd2live.ui.state

import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.application.WorkspaceBatchEditException
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspaceMaterialFiles
import io.github.psd2live.application.WorkspaceMaterialStaging
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceReferenceModes
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.transform
import io.github.psd2live.project.LayerCanvasRect
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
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
import kotlin.test.assertFailsWith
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
    fun hierarchyDropUsesOneCommandForParentAndOrder() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                presentation.attach(host)
                host.createLayoutProject(128, 128, discardUnsaved = true)
                val file = Characters.disc(Files.createDirectories(temp.resolve("material")), size = 20)
                val staged = WorkspaceMaterialStaging.stage(WorkspaceMaterialFiles.read(listOf(file)))
                host.applyDocumentEdits(
                    requireNotNull(host.stateToken()), "Import drop fixture",
                    listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.ADD, buildJsonObject { put("staging", staged) })),
                    MutationAuthor.USER,
                )
                val materialId = host.captureQueries().layoutState()!!.layout.materials.items.single().id
                host.applyDocumentEdits(
                    requireNotNull(host.stateToken()), "Add anchor",
                    listOf(WorkspaceDocumentOperation(WorkspaceMaterialEdits.PLACE, buildJsonObject {
                        put("material_id", materialId)
                        put("layer_id", "anchor")
                    })),
                    MutationAuthor.USER,
                )
                val anchorMesh = host.captureQueries().currentPuppet()!!.drawables.single().id
                host.applyDocumentEdits(
                    requireNotNull(host.stateToken()), "Add anchor's parent",
                    listOf(WorkspaceDocumentOperation("canvas_warp", buildJsonObject {
                        put("id", "DropParent")
                        put("name", "Drop parent")
                        putJsonArray("meshes") { add(JsonPrimitive(anchorMesh.raw)) }
                    })),
                    MutationAuthor.USER,
                )
                val actions = mutableListOf<suspend (String) -> WorkspaceMutationResult>()
                MaterialController(
                    { PSD2LiveState(recentFiles = emptyList()) }, { host }, { false },
                    { _, action -> actions.add(action) }, {}, {}, {}, {},
                    FileDropRouter({ null }, { null }), { _, _ -> },
                ).use { controller ->
                    val before = host.history()
                    controller.placeMaterialInHierarchy(materialId, ImageLayerInsertion("DropParent", "anchor", inFront = false))
                    assertTrue(actions.removeAt(0)(requireNotNull(host.stateToken())).applied)
                    assertTrue(actions.isEmpty())
                    val after = host.history()
                    assertEquals(before.nodes.size + 1, after.nodes.size)
                    assertEquals(before.headNodeId, after.nodes.single { it.isHead }.parentId)
                    val puppet = host.captureQueries().currentPuppet()!!
                    val dropped = puppet.drawables.single { it.id != anchorMesh }
                    assertEquals("DropParent", dropped.parentDeformerId?.raw)
                    assertTrue(dropped.drawOrder < puppet.drawables.single { it.id == anchorMesh }.drawOrder)

                    controller.placeMaterialInHierarchy(materialId, ImageLayerInsertion("missing", "anchor"))
                    assertFailsWith<WorkspaceBatchEditException> { actions.removeAt(0)(requireNotNull(host.stateToken())) }
                    assertTrue(actions.isEmpty())
                    assertEquals(after, host.history())
                }
            }
        }
    }
}
