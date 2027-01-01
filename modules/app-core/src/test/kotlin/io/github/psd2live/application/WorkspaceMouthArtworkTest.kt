/**
 * Integration tests for mouth artwork selection, explicit opening activation,
 * clipping retention, undo/redo, and round-trip export in workspace documents.
 */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.MouthVisibilityCustomization
import io.github.psd2live.project.*
import io.github.psd2live.scenario.Studio
import io.github.psd2live.scenario.req
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.document.art.*
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.visibleDrawableIds
import java.nio.file.Files
import kotlin.test.*
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

@org.junit.jupiter.api.Tag("integration")
class WorkspaceMouthArtworkTest {
    @org.junit.jupiter.api.io.TempDir lateinit var temp: java.nio.file.Path
    private fun layer(id: String, name: String, group: String, bounds: LayerBounds, visible: Boolean = true,
                      clipped: Boolean = false): WorkspaceSourceLayer {
        val rgba = ByteArray(bounds.width * bounds.height * 4) { 127 }
        for (i in 3 until rgba.size step 4) rgba[i] = -1
        return WorkspaceSourceLayer(LayerId(id), name, group, SourceLayerKind.Raster, visible, 0, bounds,
            1f, clipped, LayerBlend.Normal, ChannelMask.ALL, LayerRaster(bounds.width, bounds.height, rgba), null, null, false)
    }
    private fun document(duplicate: Boolean = false): WorkspaceDocument {
        val hidden = listOf(
            layer("base", "Layer 1", "mouth/interior", LayerBounds(20, 20, 60, 60)),
            layer("upper", "Layer 2", "mouth/interior", LayerBounds(20, 20, 60, 2)),
            layer("lower", "Layer 3", "mouth/interior", LayerBounds(20, 78, 60, 2)),
            layer("tooth", "upper teeth", "mouth/interior", LayerBounds(30, 20, 40, 10), clipped = true),
            layer("tongue", "tongue", "mouth/interior", LayerBounds(35, 50, 30, 30), clipped = true),
            layer("alternate", "Layer 4", "mouth/interior", LayerBounds(30, 30, 20, 20), visible = false))
        val extra = if (!duplicate) emptyList() else hidden.map { it.copy(id = LayerId(it.id.raw + "-copy"), groupPath = "mouth/alternate") }
        val source = WorkspaceSourceArt(100, 100, hidden + extra +
            layer("seam", "upper lip line", "mouth/closed", LayerBounds(20, 49, 60, 2)),
            listOf("mouth/interior", "mouth/alternate").map { WorkspaceSourceGroup(it, it.substringAfterLast('/'), false, 1f,
                false, LayerBlend.Normal, true) })
        return WorkspaceDocument(source, emptyMap(), emptyMap(), emptyMap(), RigEditOverlay())
    }
    @Test fun selectsOnlyTheCompleteConstructionAndPreservesTheSource() {
        val original = document()
        val result = WorkspaceMouthArtwork.prepare(original)
        assertSame(original.source, result.source)
        assertEquals(setOf("base", "upper", "lower", "tooth", "tongue"), result.layerVisibility.filterValues { it }.keys)
        assertEquals(PartRole.UPPER_LINE, result.layerOverrides["upper"]?.role)
        assertEquals(PartRole.LOWER_LINE, result.layerOverrides["lower"]?.role)
        assertEquals(PartRole.CLOSED_LINE, result.layerOverrides["seam"]?.role)
        assertFalse(result.source.isEffectivelyVisible(result.source.layers.first()))
    }
    @Test fun ambiguousCompleteSetsAreNotEnabledTogether() {
        val original = document(duplicate = true)
        assertEquals(original, WorkspaceMouthArtwork.prepare(original))
    }
    @Test fun separateTeethAndTongueAreOptionalForAnOpening() {
        val original = document().let { document -> document.copy(source = WorkspaceSourceArt(
            document.source.widthPx, document.source.heightPx,
            document.source.layers.filterNot { it.id.raw in setOf("tooth", "tongue") }, document.source.groups)) }
        val result = WorkspaceMouthArtwork.prepare(original)
        assertEquals(setOf("base", "upper", "lower"), result.layerVisibility.filterValues { it }.keys)
        assertEquals(false, result.layerVisibility["seam"])
    }
    @Test fun anExplicitlyHiddenSeamDoesNotTriggerArtworkSelection() {
        val original = document().copy(layerVisibility = mapOf("seam" to false))
        assertEquals(original, WorkspaceMouthArtwork.prepare(original))
    }
    @Test fun explicitLayerChoicesWin() {
        val original = document().copy(layerVisibility = mapOf("tongue" to false),
            layerOverrides = mapOf("upper" to LayerClassificationOverride(tag = SemanticTag.MOUTH, role = PartRole.PLAIN)))
        val result = WorkspaceMouthArtwork.prepare(original)
        assertEquals(false, result.layerVisibility["tongue"])
        assertEquals(PartRole.PLAIN, result.layerOverrides["upper"]?.role)
    }
    @Test fun zeroOpacityLayersAreNotTreatedAsVisibleOrSelected() {
        val zeroSeam = layer("seam", "upper lip line", "mouth/closed", LayerBounds(20, 49, 60, 2)).copy(opacity = 0f)
        val doc = document().let { d ->
            d.copy(source = WorkspaceSourceArt(d.source.widthPx, d.source.heightPx,
                d.source.layers.filterNot { it.id.raw == "seam" } + zeroSeam, d.source.groups))
        }
        assertEquals(doc, WorkspaceMouthArtwork.prepare(doc))
    }
    @Test fun multipleVisibleOverlappingMouthBasesKeepOnlyThePrimaryOne() {
        val primary = layer("m1", "mouth", "", LayerBounds(20, 20, 60, 40))
        val secondary = layer("m2", "mouth 2", "", LayerBounds(25, 25, 50, 20))
        val doc = WorkspaceDocument(WorkspaceSourceArt(100, 100, listOf(primary, secondary), emptyList()),
            emptyMap(), emptyMap(), emptyMap(), RigEditOverlay())
        val prepared = WorkspaceMouthArtwork.prepare(doc)
        assertEquals(false, prepared.layerVisibility["m2"])
        assertEquals(null, prepared.layerVisibility["m1"])
    }

    @Test fun usingHiddenOpeningArtworkIsExplicitUndoableAndReopensWithTheSameBindings() = Studio.run(temp, checks = emptySet()) {
        val source = WorkspaceSourceArt(100, 100, listOf(
            layer("close", "mouth close", "mouth", LayerBounds(24, 44, 52, 3)),
            layer("open", "mouth open", "mouth", LayerBounds(24, 40, 52, 22), visible = false),
            layer("tooth", "upper teeth", "mouth", LayerBounds(29, 40, 42, 5), visible = false),
            layer("tongue", "tongue", "mouth", LayerBounds(32, 55, 36, 7), visible = false),
            layer("ordinary", "paper notes", "mouth", LayerBounds(28, 43, 41, 9), visible = false),
            layer("face", "face", "", LayerBounds(5, 5, 90, 90)),
        ).mapIndexed { i, layer -> layer.copy(order = i) },
            listOf(WorkspaceSourceGroup("mouth", "mouth", true, 1f, false, LayerBlend.Normal, true)))
        val path = temp.resolve("swap.psd")
        Files.write(path, PsdWriter.write(source.widthPx, source.heightPx, source.layers, source.groups))
        step("normal PSD import") {
            WorkspaceSourceImporter(runtime).importPsd(path.toAbsolutePath(), null, runtime.state.value.state,
                initialConfig = PipelineConfig(atlasSize = 256, generatePhysics = false, seeThroughEyes = false),
                modifiers = WorkspaceInitialModifiers.CUSTOM, preset = WorkspaceInitialPreset(mouthOutline = false, clothing = false))
        }
        val before = now
        val instance = before.model.modifierEvaluation!!.entries.map { it.instance }.single(MouthVisibilityCustomization::supports)
        val opening = WorkspaceMouthArtwork.hiddenOpening(before.model, instance)
        val names = setOf("mouth open", "upper teeth", "tongue")
        assertEquals(names, opening.map { it.source.name }.toSet())
        assertTrue(WorkspaceMouthArtwork.openingNotice(opening).contains("mouth open"))
        assertTrue(before.document.layerVisibility.isEmpty())
        val openingLayer = opening.single { it.source.name == "mouth open" }.source.id.raw
        val authorChoseHidden = before.model.copy(config = before.model.config.copy(layerVisibility = mapOf(openingLayer to false)))
        assertTrue(WorkspaceMouthArtwork.hiddenOpening(authorChoseHidden, instance).isEmpty())
        assertTrue(WorkspaceMouthArtwork.hiddenOpening(before.model, instance.copy(enabled = false)).isEmpty())

        fun exported(model: RigPreviewModel) = RigIrMapper.fromIr(Moc3Import.fromMocDocument(Moc3.read(
            model.runtimeBundle.assets.single { it.path.endsWith(".moc3") }.bytes), null))
        val openingLayerIds = opening.mapTo(HashSet()) { it.source.id.raw }
        val ids = before.model.rig.ownLayerIdByDrawableId.filterValues { it in openingLayerIds }.keys
        assertEquals(3, ids.size)
        assertTrue(exported(before.model).drawables.none { it.id.raw in ids })
        val histBefore = runtime.history()
        edit("use only the matched artwork", WorkspaceMouthArtwork.USE_OPENING, req("id" to instance.id))
        assertEquals(histBefore.selections.size + 1, runtime.history().selections.size)
        assertSame(before.document.source, now.document.source)
        assertEquals(openingLayerIds.associateWith { true }, now.document.layerVisibility)
        assertEquals(before.document.rigEdits, now.document.rigEdits)
        assertTrue(now.document.source.layers.filter { it.name in names + "paper notes" }.none { it.visible })
        assertTrue(WorkspaceMouthArtwork.hiddenOpening(now.model, instance).isEmpty())
        assertTrue(puppet.visibleDrawableIds().mapTo(HashSet()) { it.raw }.containsAll(ids))
        val after = exported(now.model)
        assertTrue(after.drawables.mapTo(HashSet()) { it.id.raw }.containsAll(ids))
        val values = after.parameters.associate { it.id to it.default }
        for (mesh in after.drawables.filter { it.id.raw in ids }) {
            fun alpha(open: Float) = mesh.channelGrids.scalarAt(FormChannel.OPACITY, mesh.opacity,
                { param -> if (param == StandardParameters.MOUTH_OPEN) open else values[param] ?: 0f })
            assertEquals(0f, alpha(0f), .001f)
            assertEquals(1f, alpha(.5f), .001f)
            assertEquals(1f, alpha(1f), .001f)
        }
        reopen("save and cold reopen the recovered project")
        assertTrue(exported(now.model).drawables.mapTo(HashSet()) { it.id.raw }.containsAll(ids))
        undo("return to the original imported revision")
        assertEquals(before.revision, now.revision)
        assertTrue(exported(now.model).drawables.none { it.id.raw in ids })
    }
    @Test fun selectionAndClippingSurviveReopeningAndExport() {
        val original = document().copy(settings = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 256)),
            rigEdits = RigEditOverlay(modifierStack = io.github.psd2live.core.modifier.RigModifierStack().toJson()))
        val (candidate, choices) = WorkspacePresetInitialize.prepare(original, WorkspaceInitialModifiers.RECOMMENDED)
        val (initialized, preview) = WorkspacePresetInitialization.prepare(candidate, WorkspaceRasterWork.Direct, choices!!)
        val baseMouth = preview.modifierEvaluation!!.entries.filter { it.instance.type in setOf("mouth", "mouth/fitted") }
        assertTrue(baseMouth.isNotEmpty())
        assertTrue(baseMouth.all { it.status == io.github.psd2live.core.modifier.ModifierStatus.ACTIVE }, baseMouth.toString())
        fun masks(model: RigPreviewModel): Map<String, List<String>> = model.rig.puppet.drawables
            .filter { model.rig.layerIdByDrawableId[it.id.raw] in setOf("tooth", "tongue") && it.textureSourceId == null }
            .associate { it.id.raw to it.maskedBy.map { mask -> mask.raw } }
        fun visibleAncestors(model: RigPreviewModel, id: String) {
            var child: io.github.psd2live.rig.model.OrgChild = io.github.psd2live.rig.model.OrgChild.Drawable(io.github.psd2live.rig.model.DrawableId(id))
            val visited = hashSetOf<io.github.psd2live.rig.model.PartId>()
            while (true) {
                val parent = model.rig.puppet.parts.singleOrNull { child in it.children } ?: break
                assertTrue(parent.isVisible, "Selected mouth material has a hidden parent")
                assertTrue(visited.add(parent.id))
                child = io.github.psd2live.rig.model.OrgChild.Part(parent.id)
            }
        }
        val expected = masks(preview)
        assertTrue(expected.size == 2 && expected.values.all { it.size == 1 })
        expected.keys.forEach { visibleAncestors(preview, it) }
        fun paintedPixels(open: Float): Int {
            val visible = initialized.renderVisibleLayers(preview).intersect(preview.rig.layerIdByDrawableId.values.toSet())
            val image = javax.imageio.ImageIO.read(WorkspaceViewRenderer.modelComposite(preview, "mouth",
                mapOf("ParamMouthOpenY" to open), visible, emptySet(), WorkspaceViewFrame.CanvasRect(Bounds(0f, 0f, 100f, 100f)),
                WorkspaceViewBackground.TRANSPARENT, WorkspaceViewOutputSpec(128)).png.inputStream())
            return (0 until image.width).sumOf { x -> (0 until image.height).count { y -> image.getRGB(x, y) ushr 24 > 127 } }
        }
        assertTrue(paintedPixels(1f) > paintedPixels(0f) * 2, "Selecting the construction must visibly open its hidden cavity")
        val files = linkedMapOf<String, ByteArray>()
        io.github.psd2live.format.compile.Compiler.export(io.github.psd2live.targets.cubism.Cmo3Target(),
            RigIrCompiler.compile(preview, tileArt = true), io.github.psd2live.format.compile.ExportOptions("mouth")) { path, bytes -> files[path] = bytes }
        val lazy = Cmo3ModelImport.prepareLazyScene(files.getValue("mouth.cmo3"), "mouth.cmo3", "mouth.cmo3", preview.config)
        val (imported, _) = PSD2LivePipeline().buildPreviewFromScene(
            assets = lazy.assets,
            scene = lazy.scene,
            atlas = lazy.atlas,
            rigEdits = lazy.config.rigEdits,
            config = lazy.config,
            source = lazy.source,
        )
        for ((id, clips) in expected) {
            assertEquals(clips, imported.rig.puppet.drawables.single { it.id.raw == id }.maskedBy.map { it.raw })
            visibleAncestors(imported, id)
        }
    }

}
