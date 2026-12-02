package io.github.psd2live.scenario

import io.github.psd2live.application.LayoutManifest
import io.github.psd2live.application.WorkspaceSourceImporter
import io.github.psd2live.core.PipelineConfig
import io.github.psd2live.core.RigIrCompiler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import org.umamo.format.moc3.Moc3
import org.umamo.format.png.PngCodec
import org.umamo.format.raster.RasterImage
import org.umamo.interop.moc3.import.Moc3Import
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModifierSkeletonScenario {
    @TempDir lateinit var temp: Path

    @Test fun modernPresetThenSkeleton() = verifySkeleton("modern-full", bindFirst = false)
    @Test fun skeletonThenLegacyPreset() = verifySkeleton("legacy-full", bindFirst = true)

    @Test fun legacyPresetThenSkeleton() = verifySkeleton("legacy-full", bindFirst = false)
    @Test fun skeletonThenModernPreset() = verifySkeleton("modern-full", bindFirst = true)

    private fun manifest(): Path {
        fun layer(id: String, x: Int, y: Int, w: Int, h: Int, vararg tags: String): JsonObject {
            val png = "$id.png"
            Files.write(temp.resolve(png), PngCodec.write(RasterImage(w, h, ByteArray(w * h * 4) { -1 })))
            return req("id" to id, "name" to id, "tags" to tags.toList(), "image" to req("path" to png, "width" to w, "height" to h),
                "rect" to req("left" to x, "top" to y, "width" to w, "height" to h))
        }
        val layers = listOf(layer("top", 160, 115, 100, 125, "top"), layer("neck", 195, 101, 30, 28, "neck"),
            layer("face", 168, 24, 84, 92, "face"), layer("sleeve_l", 258, 120, 82, 28, "arm", "left"),
            layer("sleeve_r", 80, 120, 82, 28, "arm", "right"))
        val layout = req("format" to LayoutManifest.FORMAT, "version" to LayoutManifest.VERSION,
            "canvas" to req("width" to 420, "height" to 420), "layers" to layers)
        return Files.writeString(temp.resolve("figure.json"), layout.toString())
    }

    private fun verifySkeleton(preset: String, bindFirst: Boolean) = Studio.run(temp, checks = emptySet()) {
        val layout = manifest()
        step("import layout") {
            WorkspaceSourceImporter(runtime).importLayout(layout, null, runtime.state.value.state,
                initialConfig = PipelineConfig(atlasSize = 512))
        }
        if (bindFirst) edit("bind skeleton before generation", "skeleton_auto", req())
        edit("generate preset", "rig_generate", req("preset_group" to preset))
        if (!bindFirst) edit("bind skeleton after generation", "skeleton_auto", req())
        val original = requireNotNull(now.model.config.rigEdits.skeleton).bones.first()
        edit("rename bone atomically", "skeleton_patch", req("edits" to listOf(
            req("kind" to "rename", "bone_id" to original.id, "name" to "Edited bone"))))
        assertTrue(now.model.config.rigEdits.skeleton?.bone(original.id)?.name == "Edited bone")
        undo()
        assertTrue(now.model.config.rigEdits.skeleton?.bone(original.id)?.name == original.name)
        val arm = mesh("sleeve_r")
        val binding = requireNotNull(now.model.rig.skeletonBinding) { now.model.rig.modifierReport.toString() }
        assertTrue(binding.meshes[arm] == io.github.psd2live.core.SkeletonMount.BoneHierarchy, "arm parent: ${puppet.drawables.single { it.id.raw == arm }.parentDeformerId}")
        assertTrue(binding.issues.none { it.mesh == arm })
        assertTrue(puppet.parameters.any { it.id.raw == "ParamArmRA" })
        assertTrue(puppet.deformers.any { it.id.raw.startsWith("DeformSkel_") })
        assertTrue(motion(arm, "ParamArmRA", 45f) > 10)
        assertTrue(motion(mesh("sleeve_l"), "ParamArmRA", 45f) < 1)
        for (name in listOf("Wave", "Cheer")) {
            edit("seed $name", "motion_seed_builtin", req("builtin" to name, "id" to name.lowercase()))
            val clip = RigIrCompiler.compile(now.model).clips.single { it.id == name.lowercase() }
            assertTrue(clip.curves.any { it.parameter.startsWith("ParamArm") })
        }
        reopen()
        val files = export("moc3")
        val motions = files.filter { it.fileName.toString().endsWith(".motion3.json") }
        for (name in listOf("wave", "cheer")) {
            val file = motions.single { name in it.fileName.toString().lowercase() }
            val curves = Json.parseToJsonElement(Files.readString(file)).jsonObject.getValue("Curves").jsonArray
            assertTrue(curves.any { it.jsonObject.getValue("Id").jsonPrimitive.content.startsWith("ParamArm") })
        }
        val cdi = Moc3.readCdi3(Files.readString(files.single { it.toString().endsWith(".cdi3.json") }))
        assertTrue(cdi.parameters.any { it.id == "ParamArmRA" })
        val moc = Moc3.read(Files.readAllBytes(files.single { it.toString().endsWith(".moc3") }))
        val exported = Moc3Import.fromMocDocument(moc, cdi)
        assertTrue(exported.parameters.any { it.id.raw == "ParamArmRA" })
        val exportedArm = exported.drawables.single { it.name == puppet.drawables.single { mesh -> mesh.id.raw == arm }.name }
        assertTrue(motion(exportedArm.id.raw, "ParamArmRA", 45f, exported) > 10)
        edit("disable skeleton", "skeleton_enable", req("enabled" to false))
        assertFalse(puppet.parameters.any { it.id.raw == "ParamArmRA" })
    }
}
