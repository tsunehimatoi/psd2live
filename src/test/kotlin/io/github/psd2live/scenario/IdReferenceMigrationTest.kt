package io.github.psd2live.scenario

import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspaceSourceImporter
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigObjectPaste
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.project.ReferencePins
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.canvasGeometryCommand
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.cmo3AtlasPages
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.DrawableId
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class IdReferenceMigrationTest {
    @TempDir lateinit var temp: Path

    private fun rename(kind: String, from: String, to: String) =
        req("renames" to listOf(mapOf("target" to "$kind:$from", "id" to to)))

    private fun Studio.recommended() {
        step("import with live modifiers") {
            WorkspaceSourceImporter(runtime).importPsd(Characters.headPsd(temp), null, runtime.state.value.state,
                initialConfig = PipelineConfig(atlasSize = 256, exportMoc3 = false), modifiers = WorkspaceInitialModifiers.RECOMMENDED)
        }
    }

    private fun Studio.sourceLayer(name: String) = now.document.source.layers.single { it.name == name }.id.raw
    private fun Studio.scaffold() = now.model.modifierEvaluation!!.entries.single { it.instance.type == "rig.scaffold" }

    private fun Studio.pasteFace(): String {
        edit("paste the face", "object_paste", req("sources" to listOf("mesh:${mesh("face")}")))
        return now.document.rigEdits.authoringJournal.filter { it["op"]?.jsonPrimitive?.content == RigObjectPaste.OP }
            .flatMap(RigObjectPaste::copies).single().newId
    }

    @Test fun liveModifierBindingsSurviveRenamePolygonSplitAndHandEditedDepthSplit() = Studio.run(temp, checks = setOf(Studio.Check.REPLAY)) {
        recommended()
        assertEquals(ModifierStatus.ACTIVE, scaffold().status)
        val active = now.model.modifierEvaluation!!.entries.filter { it.status == ModifierStatus.ACTIVE }.map { it.instance.id }.toSet()

        // 1. Renaming a source mesh migrates live scaffold target.
        val hairLayer = sourceLayer("hair")
        val oldHair = mesh(hairLayer)
        edit("convert hair ID", "object_convert_id", rename("mesh", oldHair, "ArtMeshRenamedHair"))
        assertEquals("ArtMeshRenamedHair", mesh(hairLayer))
        assertEquals(ModifierStatus.ACTIVE, scaffold().status, scaffold().error)
        assertTrue(scaffold().instance.targets.any { it.id == "ArtMeshRenamedHair" })
        assertFalse(scaffold().instance.targets.any { it.id == oldHair })

        // 2. Hand-edited vertex position survives depth split on live modifier mesh.
        val faceLayer = sourceLayer("face")
        val faceId = mesh(faceLayer)
        val point = RigGeometryTools.geometry(puppet, "mesh", "ArtMeshRenamedHair", emptyMap()).points.copyOf()
        point[0] += .003f
        journal("move a generated vertex", JsonArray(listOf(canvasGeometryCommand(EditHierarchyMode.EDIT, "mesh", "ArtMeshRenamedHair", emptyMap(), point))))
        val beforeSplit = RigDeformationEvaluator().evaluate(puppet, emptyMap()).worldPositions.getValue(DrawableId("ArtMeshRenamedHair"))
        edit("depth split hair", "source_split_depth", req("source_id" to "ArtMeshRenamedHair", "middle_ids" to listOf(faceId),
            "back_layer_id" to "depth:back", "front_layer_id" to "depth:front"))
        val afterSplit = RigDeformationEvaluator().evaluate(puppet, emptyMap()).worldPositions
        for (layer in listOf("depth:back", "depth:front")) {
            val positions = afterSplit.getValue(DrawableId(mesh(layer)))
            assertEquals(beforeSplit.size, positions.size)
            beforeSplit.indices.forEach { assertEquals(beforeSplit[it], positions[it], .001f) }
        }

        // 3. Polygon split on face keeps live scaffold active on both pieces.
        edit("split face", "source_split_polygon", req("layer_id" to faceLayer, "names" to listOf("Upper", "Lower"),
            "piece_ids" to listOf("upper", "lower"), "polygon" to listOf(listOf(0, 0), listOf(64, 0), listOf(64, 24), listOf(0, 24))))
        assertEquals(ModifierStatus.ACTIVE, scaffold().status, scaffold().errorDetails)
        assertTrue(scaffold().instance.targets.map { it.id }.containsAll(listOf(mesh("upper"), mesh("lower"))))
        assertFalse(scaffold().instance.targets.any { it.id == faceId })
        assertTrue(now.model.modifierEvaluation!!.entries.filter { it.instance.id in active }.all { it.status == ModifierStatus.ACTIVE })
    }

    @Test fun depthSplitKeepsTheTextureOfAPastedMeshThroughReopenAndCmo3() = Studio.run(temp, Characters.head(physics = false), setOf(Studio.Check.REPLAY)) {
        val face = mesh("face")
        val copy = pasteFace()
        fun sampledPixels(): List<Int> {
            val drawable = puppet.drawables.single { it.id.raw == copy }
            val mesh = drawable.mesh!!
            val page = now.model.atlas.pages[drawable.texturePage].image
            return mesh.indices.toList().chunked(3).map { triangle ->
                val x = (triangle.map { mesh.uvs[it * 2] }.average() * page.width).toInt().coerceIn(0, page.width - 1)
                val y = (triangle.map { mesh.uvs[it * 2 + 1] }.average() * page.height).toInt().coerceIn(0, page.height - 1)
                page.getRGB(x, y)
            }
        }
        val before = sampledPixels()
        assertTrue(before.any { it ushr 24 > 0 })
        edit("split the original face", "source_split_depth", req("source_id" to face, "middle_ids" to listOf(mesh("hair"))))
        assertEquals(before, sampledPixels())
        reopen()
        assertEquals(before, sampledPixels())
        val path = export("cmo3").single { it.toString().endsWith(".cmo3") }
        val parsed = Cmo3.read(Files.readAllBytes(path))
        val source = parsed.root as CModelSource
        val drawable = RigIrMapper.fromIr(Cmo3Import.fromModelSource(source)).drawables.single { it.id.raw == copy }
        val atlas = cmo3AtlasPages(source, parsed::extractLayerPng)
        val page = ImageIO.read(atlas.pageBytes[atlas.atlasIndexByDrawableId.getValue(copy)].inputStream())
        val mesh = requireNotNull(drawable.mesh)
        assertTrue(mesh.indices.toList().chunked(3).any { triangle ->
            val x = (triangle.map { mesh.uvs[it * 2] }.average() * page.width).toInt().coerceIn(0, page.width - 1)
            val y = (triangle.map { mesh.uvs[it * 2 + 1] }.average() * page.height).toInt().coerceIn(0, page.height - 1)
            page.getRGB(x, y) ushr 24 > 0
        })
    }

    @Test fun referencePinsFollowRenamedParametersThroughReopen() {
        val document = Characters.head(physics = false).let { base ->
            base.copy(layout = base.layout.copy(referencePins = mapOf("face" to listOf(mapOf("ParamAngleX" to 20f)))))
        }
        Studio.run(temp, document, setOf(Studio.Check.REPLAY)) {
            assertContains(ReferencePins.hidden(now.document.layout.referencePins, puppet.parameters) { null }, "face")
            edit("convert the pinned angle", "object_convert_id", rename("parameter", "ParamAngleX", "ParamAngleRenamed"))
            reopen()
            assertEquals(setOf("ParamAngleRenamed"), now.document.layout.referencePins.getValue("face").single().keys)
            assertContains(ReferencePins.hidden(now.document.layout.referencePins, puppet.parameters) { null }, "face")
            assertTrue(ReferencePins.hidden(now.document.layout.referencePins, puppet.parameters) { 20f }.isEmpty())
        }
    }
}
