/**
 * Regression tests for classification patch merging, typed image replacement
 * propagating to linked materials, and shared asset make-unique semantics.
 */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.project.*
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.LayerRaster
import kotlin.test.*
import io.github.psd2live.application.atlas.WorkspaceTextureCommands
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureImage

@org.junit.jupiter.api.Tag("integration")
class WorkspaceLayoutRegressionTest {
    private fun operation(name: String, vararg fields: Pair<String, String>) =
        WorkspaceDocumentOperation(name, buildJsonObject { fields.forEach { (key, value) -> put(key, value) } })

    @Test fun classificationPatchesKeepPreviouslyPendingFields() = runBlocking {
        val document = Characters.head(false)
        val model = WorkspacePreviewBuilder().build(document)
        val first = WorkspaceDocumentEdits.apply(operation("layer_classify", "layer_id" to "hair", "role" to "objects"), document, model)
        val second = WorkspaceDocumentEdits.apply(operation("layer_classify", "layer_id" to "hair", "side" to "right"), first, model)
        val pending = assertNotNull(second.layout.generation.pendingClassifications["hair"])
        assertEquals(SemanticTag.OBJECTS, pending.tag)
        assertEquals(Side.RIGHT, pending.side)
        val generated = WorkspaceGenerationEdits.generate(second, model, null)
        assertEquals(pending, generated.layerOverrides["hair"])
    }

    @Test fun typedImageReplacementTakesTheMaterialAlong() = runBlocking {
        val document = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
        val builder = WorkspacePreviewBuilder()
        val runtime = WorkspaceRuntime({ document: WorkspaceDocument -> builder.build(document) })
        val before = runtime.install(runtime.state.value.state, "test", document, builder.build(document))
        val original = document.source.layers.single { it.id.raw == "face" }.raster
        val replacement = LayerRaster(original.width, original.height, original.rgba.copyOf().also { bytes ->
            for (o in bytes.indices step 4) if (bytes[o + 3].toInt() != 0) {
                bytes[o] = -1; bytes[o + 1] = 0; bytes[o + 2] = 0
            }
        })
        val replaced = WorkspaceTextureCommands(runtime).execute(before.projectId, before.state,
            WorkspaceTextureEdit.ReplaceImage("face", WorkspaceTextureImage.Raster(replacement)), MutationAuthor.USER).commit.capture
        // The face alone showed its material: the material is its one source and follows the new image.
        val face = document.assetIdOfLayer("face")!!.raw
        assertEquals(face, replaced.document.assetIdOfLayer("face")?.raw)
        assertContentEquals(replacement.rgba, replaced.document.assets.asset(face)!!.raster.rgba)
        // Editing the material edits the face.
        val adjusted = WorkspaceDocumentCommands(runtime).execute(replaced.projectId, replaced.state, "Adjust the face's material",
            listOf(WorkspaceDocumentOperation("material_adjust", buildJsonObject { put("id", face); put("hue", 90) })), MutationAuthor.USER).capture.document
        assertContentEquals(adjusted.assets.asset(face)!!.raster.rgba, adjusted.source.layers.single { it.id.raw == "face" }.raster.rgba)
        assertFalse(replacement.rgba.contentEquals(adjusted.source.layers.single { it.id.raw == "face" }.raster.rgba))
        assertEquals(document.assetIdOfLayer("hair"), adjusted.assetIdOfLayer("hair"))
        val current = runtime.capture()
        val linked = WorkspaceTextureCommands(runtime).execute(current.projectId, current.state,
            WorkspaceTextureEdit.ReplaceImage("face", WorkspaceTextureImage.Material(document.assetIdOfLayer("hair")!!.raw)),
            MutationAuthor.USER).commit.capture.document
        assertEquals(document.assetIdOfLayer("hair"), linked.assetIdOfLayer("face"))
    }

    @Test fun sharingAssetExplicitMakeUniqueAndLayerReplaceStayConsistent() {
        val document = WorkspaceMaterialEdits.addLinked(Characters.head(false), "head.psd")
        val hair = document.assetIdOfLayer("hair")!!
        val hairRaster = document.assets.asset(hair)!!.raster
        // Bind face to hair's asset (shared reference, zero pixel copy)
        val sharing = document.rebindLayerAsset("face", hair)
        assertSame(hairRaster, sharing.source.layers.single { it.id.raw == "face" }.raster)
        // Explicit asset_make_unique forks face into its own asset without disturbing hair
        val unique = WorkspaceMaterialEdits.makeUnique(sharing, listOf("face"))
        val copy = unique.assetIdOfLayer("face")!!
        assertNotEquals(hair, copy)
        assertEquals(hair, unique.assetIdOfLayer("hair"))
        assertContentEquals(hairRaster.rgba, unique.assets.asset(copy)!!.raster.rgba)
        // Idempotent when already unique
        val again = WorkspaceMaterialEdits.makeUnique(unique, listOf("face"))
        assertEquals(copy, again.assetIdOfLayer("face"))
    }

}
