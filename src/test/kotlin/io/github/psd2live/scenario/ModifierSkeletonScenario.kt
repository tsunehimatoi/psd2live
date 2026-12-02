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

    @Test fun canvasAccessoryNeedsNoBodyPreset() = Studio.run(temp, checks = emptySet()) {
        step("import accessory layout") {
            WorkspaceSourceImporter(runtime).importLayout(manifest(), null, runtime.state.value.state,
                initialConfig = PipelineConfig(atlasSize = 512))
        }
        val id = mesh("sleeve_r")
        val bone = io.github.psd2live.core.SkeletonBone("handle", "Handle", null,
            io.github.psd2live.core.BoneRole.CUSTOM, headX = 82f, headY = 130f, tailX = 150f, tailY = 130f,
            drawableIds = listOf(id))
        val spec = io.github.psd2live.core.SkeletonSpec(enabled = true, bones = listOf(bone),
            attachment = io.github.psd2live.core.BoneAttachment.CanvasAnchor)
        edit("bind canvas prop", "skeleton_put", req("spec" to spec.toJson()))
        assertTrue(motion(id, bone.parameterId, 45f) > 5)
        assertFalse(puppet.parameters.any { it.id.raw.contains("Crouch") })
        val before = motion(id, bone.parameterId, 45f)
        for (scope in listOf("selected", "prefix")) {
            edit("apply $scope", "modifier_apply", req("scope" to scope, "id" to "skeleton-skin"))
            assertTrue(kotlin.math.abs(before - motion(id, bone.parameterId, 45f)) < .001)
            reopen()
            assertTrue(kotlin.math.abs(before - motion(id, bone.parameterId, 45f)) < .001)
            undo()
        }
        reopen()
        assertTrue(motion(id, bone.parameterId, 45f) > 5)
    }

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
        if (preset == "modern-full" && !bindFirst) {
            val upper = requireNotNull(now.model.config.rigEdits.skeleton).bone("arm_upper_r")!!
            val cache = requireNotNull(now.model.modifierBuildOwner).meshCache().skeletonSkins
            val hits = cache.hits
            val misses = cache.misses
            val prior = puppet
            val start = System.nanoTime()
            edit("widen upper right arm band", "skeleton_patch", req("edits" to listOf(
                req("kind" to "blend_width", "bone_id" to upper.id, "width" to ((upper.blendWidth ?: 1f) + 2f)))))
            val millis = (System.nanoTime() - start) / 1_000_000
            assertTrue(prior != puppet)
            System.getenv("PSD2LIVE_SKELETON_EVIDENCE")?.let {
                Files.writeString(Path.of(it, "modern-edit.txt"), "Upper right arm edit, complete workspace transaction: ${millis} ms; mesh cache hits=${cache.hits-hits}, misses=${cache.misses-misses}\n")
            }
            undo()
        }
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
        if (preset == "modern-full" && !bindFirst) {
            val cmo = export("cmo3").single { it.toString().endsWith(".cmo3") }
            val source = org.umamo.format.cmo3.Cmo3.read(Files.readAllBytes(cmo)).root as org.umamo.format.cmo3.model.custom.CModelSource
            val imported = org.umamo.interop.cmo3.Cmo3Import.fromModelSource(source)
            assertTrue(imported.parameters.any { it.id.raw == "ParamArmRA" })
            val runtimeFile = export("p2lrt").single { it.toString().endsWith(".p2lrt") }
            System.getenv("PSD2LIVE_SKELETON_EVIDENCE")?.let {
                val ir = RigIrCompiler.compile(now.model)
                Files.writeString(Path.of(it, "binding-summary.txt"), buildString {
                    for (g in ir.authoring.vertexGroups.filter { group -> group.kind == "bone" })
                        appendLine("${g.mesh} ${g.name} ${g.weights.size} ${g.weights.shared().sum()}")
                    appendLine("virtual: " + ir.advanced.virtualBones.map { d -> d.id })
                    appendLine("mounted: " + ir.meshes.associate { mesh -> mesh.id to mesh.parent })
                })
                Files.copy(runtimeFile, Path.of(it, "arms.p2lrt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                Files.copy(cmo, Path.of(it, "arms.cmo3"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                Files.copy(files.single { f -> f.toString().endsWith(".moc3") }, Path.of(it, "arms.moc3"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        if (preset == "modern-full" && !bindFirst) {
            val prior = RigIrCompiler.compile(now.model)
            for (scope in listOf("selected", "prefix")) {
                edit("apply arm skeleton $scope", "modifier_apply", req("id" to "skeleton-skin", "scope" to scope))
                assertTrue(RigIrCompiler.compile(now.model) == prior)
                reopen()
                assertTrue(RigIrCompiler.compile(now.model) == prior)
                undo()
            }
        }
        edit("disable skeleton", "skeleton_enable", req("enabled" to false))
        assertFalse(puppet.parameters.any { it.id.raw == "ParamArmRA" })
    }
}
