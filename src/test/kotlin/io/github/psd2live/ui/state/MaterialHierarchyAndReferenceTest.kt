package io.github.psd2live.ui.state

import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceMaterialEdits
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceReferenceModes
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.transform
import io.github.psd2live.project.LayerCanvasRect
import io.github.psd2live.project.LayoutReference
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaterialHierarchyAndReferenceTest {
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

        assertNull(referenceToLayerTransformOp(LayoutReference("mat", LayerCanvasRect(0f, 0f, 10f, 10f), rotation = 0f), emptySet()))
    }

    @Test
    fun besideDrawOrderComputesIntegerSlotAroundAnchorAndRespectsOverrides() {
        val document = Characters.head(false)
        val model = runBlocking { WorkspacePreviewBuilder().build(document) }
        val drawables = model.rig.puppet.drawables.sortedBy { it.drawOrder }
        assertTrue(drawables.size >= 2)
        val first = drawables.first()
        val firstLayer = model.rig.ownLayerIdByDrawableId[first.id.raw] ?: first.id.raw
        val overrides = mapOf(firstLayer to 100f)

        val inFront = assertNotNull(besideDrawOrder(model, overrides, firstLayer, inFront = true))
        val behind = assertNotNull(besideDrawOrder(model, overrides, firstLayer, inFront = false))
        assertTrue(inFront > 100)
        assertTrue(behind < 100)
    }
}
