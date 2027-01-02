/**
 * Integration tests verifying standalone source export paths preserve CLI aliases,
 * parameter ordering, explicit modifier stacks, and static mesh exports.
 */
package io.github.psd2live.application

import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.project.WorkspaceSourceGroup
import io.github.psd2live.project.rawConfig
import io.github.psd2live.rig.model.visibleDrawableIds
import io.github.psd2live.scenario.Characters
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class SourceExportTest {
    companion object {
        private val sharedHead by lazy { Characters.head(physics = false) }
    }

    @Test fun standaloneExportKeepsCliAliasesAndParameterOrder() {
        val document = sharedHead
        val config = document.rawConfig().copy(allowEmptyArt = false)
        val expected = CliPresetBindings.build(PSD2LivePipeline(), document.source, config, ProgressListener { _, _ -> })
        val actual = PSD2LivePipeline().buildSourceExport(document.source, config)
        assertEquals(RigIrCompiler.compile(expected), RigIrCompiler.compile(actual))
        assertEquals(expected.config, actual.config)
        assertTrue(RigModifierStack.fromJson(actual.config.rigEdits.modifierStack!!).instances.any { it.outputAliases.isNotEmpty() })
    }

    @Test fun explicitStackAndStaticMeshKeepTheirOwnExportPaths() {
        val document = sharedHead
        val config = document.rawConfig()
        val explicit = config.copy(rigEdits = config.rigEdits.copy(modifierStack = RigModifierStack().toJson()))
        val actual = PSD2LivePipeline().buildSourceExport(document.source, explicit)
        assertEquals(RigIrCompiler.compile(PSD2LivePipeline().buildPreview(document.source, explicit)), RigIrCompiler.compile(actual))
        assertTrue(RigModifierStack.fromJson(actual.config.rigEdits.modifierStack!!).instances.isEmpty())
        val mesh = config.copy(meshOnly = true)
        assertEquals(RigIrCompiler.compile(PSD2LivePipeline().buildRawMeshExport(document.source, mesh)),
            RigIrCompiler.compile(PSD2LivePipeline().buildSourceExport(document.source, mesh)))
        val motion = config.copy(generateDeformers = false)
        assertEquals(RigIrCompiler.compile(PSD2LivePipeline().buildRawWithoutDeformers(document.source, motion, ProgressListener { _, _ -> })),
            RigIrCompiler.compile(PSD2LivePipeline().buildSourceExport(document.source, motion)))
    }

    /** A hidden folder leaves its layers out of every kind of export, as the eye of the layer itself does. */
    @Test fun noExportDrawsTheLayersOfAHiddenFolder() {
        val art = sharedHead.source
        val first = art.layers.first()
        fun with(layer: WorkspaceSourceLayer.() -> WorkspaceSourceLayer, vararg folders: WorkspaceSourceGroup) = WorkspaceSourceArt(art.widthPx, art.heightPx,
            art.layers.map { if (it.id == first.id) (WorkspaceSourceLayer.copyOf(it, it.order) as WorkspaceSourceLayer).layer() else it }, folders.toList())
        fun folder(path: String, visible: Boolean) = WorkspaceSourceGroup(path, path.substringAfterLast('/'), visible, 1f, false, LayerBlend.Normal, true)
        val inside: WorkspaceSourceLayer.() -> WorkspaceSourceLayer = { copy(groupPath = "Folder/Inner") }
        val config = sharedHead.rawConfig()
        for ((mode, modeConfig) in mapOf("default" to config, "mesh only" to config.copy(meshOnly = true), "no deformers" to config.copy(generateDeformers = false))) {
            fun drawn(source: SourceArt, edited: PipelineConfig = modeConfig): Set<String?> {
                val rig = PSD2LivePipeline().buildSourceExport(source, edited).rig
                return rig.puppet.visibleDrawableIds().mapTo(HashSet()) { rig.layerIdByDrawableId[it.raw] }
            }
            val all = drawn(with(inside, folder("Folder", true), folder("Folder/Inner", true)))
            assertTrue(first.id.raw in all, mode)
            val without = all - first.id.raw
            assertEquals(without, drawn(with({ copy(visible = false) })), "$mode: the layer hidden")
            assertEquals(without, drawn(with(inside, folder("Folder", false), folder("Folder/Inner", true))), "$mode: its folder hidden")
            assertEquals(all, drawn(with(inside, folder("Folder", false), folder("Folder/Inner", true)),
                modeConfig.copy(layerVisibility = mapOf(first.id.raw to true))), "$mode: shown by the settings")
        }
    }
}
