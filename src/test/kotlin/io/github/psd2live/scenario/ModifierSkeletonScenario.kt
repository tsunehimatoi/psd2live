package io.github.psd2live.scenario

import io.github.psd2live.core.CanvasWeightAuthoring
import io.github.psd2live.document.BoneAttachment
import io.github.psd2live.document.BoneRole
import io.github.psd2live.core.GeometryEditStages
import io.github.psd2live.algorithms.physics.PhysicsInput
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.core.SkeletonMount
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.core.VertexGroupJournal
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.algorithms.simulation.SimKind
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.application.LayoutManifest
import io.github.psd2live.application.WorkspaceSourceImporter
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.RigIrCompiler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class ModifierSkeletonScenario {
    @TempDir lateinit var temp: Path

    @Test fun modernPresetThenSkeleton() = verifySkeleton("modern-full", bindFirst = false)
    @Test fun skeletonThenLegacyPreset() = verifySkeleton("legacy-full", bindFirst = true)

    @Test fun legacyPresetThenSkeleton() = verifySkeleton("legacy-full", bindFirst = false)
    @Test fun skeletonThenModernPreset() = verifySkeleton("modern-full", bindFirst = true)

    @Test fun canvasAccessoryNeedsNoBodyPreset() = Studio.run(temp, checks = emptySet()) {
        step("import accessory layout") {
            WorkspaceSourceImporter(runtime).importLayout(manifest(only = "sleeve_r"), null, runtime.state.value.state,
                initialConfig = PipelineConfig(atlasSize = 512))
        }
        val id = mesh("sleeve_r")
        val bone = SkeletonBone("handle", "Handle", null,
            BoneRole.CUSTOM, headX = 82f, headY = 130f, tailX = 150f, tailY = 130f,
            drawableIds = listOf(id))
        val spec = SkeletonSpec(enabled = true, bones = listOf(bone),
            attachment = BoneAttachment.CanvasAnchor)
        edit("bind canvas prop", "skeleton_put", req("spec" to spec.toJson()))
        assertTrue(motion(id, bone.parameterId, 45f) > 5)
        assertFalse(puppet.parameters.any { it.id.raw.contains("Crouch") })
        assertTrue(puppet.drawables.size == 1)
        val files = export("moc3")
        val moc = files.single { it.toString().endsWith(".moc3") }
        val cdi = Moc3.readCdi3(Files.readString(files.single { it.toString().endsWith(".cdi3.json") }))
        val imported = RigIrMapper.fromIr(Moc3Import.fromMocDocument(Moc3.read(Files.readAllBytes(moc)), cdi))
        assertTrue(imported.parameters.any { it.id.raw == bone.parameterId })
        val runtimeFile = export("p2lrt").single { it.toString().endsWith(".p2lrt") }
        System.getenv("PSD2LIVE_SKELETON_EVIDENCE")?.let {
            Files.copy(runtimeFile, Path.of(it, "accessory.p2lrt"), StandardCopyOption.REPLACE_EXISTING)
            Files.copy(moc, Path.of(it, "accessory.moc3"), StandardCopyOption.REPLACE_EXISTING)
        }
        val before = motion(id, bone.parameterId, 45f)
        for (scope in listOf("selected", "prefix")) {
            edit("apply $scope", "modifier_apply", req("scope" to scope, "id" to "skeleton-skin"))
            assertTrue(abs(before - motion(id, bone.parameterId, 45f)) < .001)
            reopen()
            assertTrue(abs(before - motion(id, bone.parameterId, 45f)) < .001)
            undo()
        }
        reopen()
        assertTrue(motion(id, bone.parameterId, 45f) > 5)
    }

    @Test fun sleeveSimulationShadowMotionAndPosedCorrectionShareTheSameStack() = Studio.run(temp, checks = emptySet()) {
        step("import sleeves") {
            WorkspaceSourceImporter(runtime).importLayout(manifest(), null, runtime.state.value.state, initialConfig = PipelineConfig(atlasSize = 512))
        }
        edit("generate body", "rig_generate", req("preset_group" to "modern-full"))
        edit("bind sleeves", "skeleton_auto", req())
        val arm = mesh("sleeve_r")
        val other = mesh("sleeve_l")
        val art = puppet.drawables.single { it.id.raw == arm }
        val pin = VertexGroup("Sleeve pin", art.id, VertexGroupKind.PIN,
            FloatArray(requireNotNull(art.mesh).vertexCount) { if (it == 0) 1f else 0f })
        val cloth = RigSimEdit("sleeve", "Sleeve cloth", SimKind.CLOTH,
            listOf(arm), inputs = listOf(PhysicsInput("ParamArmRA")),
            colliders = listOf(SimCollider(other, 0, 1, 2f)))
        val config = JsonObject(cloth.toJson() + ("automatic_weights" to JsonArray(
            listOf(VertexGroupJournal.encode(pin)))))
        edit("simulate the bound sleeve", "modifier_add", req("type" to "simulation", "version" to 1, "id" to "sleeve-cloth",
            "targets" to listOf(req("kind" to "mesh", "id" to arm)), "config" to config))
        edit("project a sleeve shadow", "shadow_put", req("kind" to "cast", "name" to "Sleeve cast",
            "casters" to listOf(arm), "receivers" to listOf(mesh("top"))))
        edit("add Wave", "motion_seed_builtin", req("builtin" to "Wave", "id" to "wave"))
        val stage = GeometryEditStages.resolve(now.model, "final").puppet
        val elbow = stage.parameters.single { it.id.raw == "ParamArmRB" }
        val angle = 90f.coerceIn(elbow.min, elbow.max)
        assertTrue(abs(angle) > 0f)
        val defaults = stage.parameters.associate { it.id to it.default }
        val pose = RigGeometryTools.geometry(stage, "mesh", arm, emptyMap()).axes
            .associate { it.parameterId.raw to defaults.getValue(it.parameterId) } + (elbow.id.raw to angle)
        val points = RigGeometryTools.geometry(stage, "mesh", arm, pose).points
        val corrected = points.copyOf().apply { this[0] += .25f }
        journal("correct elbow at the final stage", JsonArray(listOf(req("op" to "canvas_geometry",
            "kind" to "mesh", "id" to arm, "edit_stage" to "final", "correction_mode" to "delta", "preserve_image" to false,
            "key" to pose, "points" to corrected))))
        val output = RigIrCompiler.compile(now.model, simulations = true)
        val diagnostics = now.model.rig.modifierReport?.get("entries")?.jsonArray.orEmpty()
            .map { it.jsonObject }.filter { it["type"]?.jsonPrimitive?.content in setOf("simulation", "shadow.cast", "skeleton.skin") }
            .map { listOf(it["id"], it["status"], it["error"]) }
        val simulation = output.advanced.simulations.singleOrNull { sim -> sim.targets.any { it.mesh == arm } }
        assertTrue(simulation != null && simulation.colliders.isNotEmpty(), diagnostics.toString())
        assertTrue(output.advanced.colliders.any { it.mesh == other })
        assertTrue(diagnostics.all { it[1]?.jsonPrimitive?.content == "active" }, diagnostics.toString())
        val result = RigGeometryTools.geometry(puppet, "mesh", arm, pose).points
        assertTrue(abs(result[0] - corrected[0]) < .01f, "final posed vertex ${result[0]}, expected ${corrected[0]}")
        assertTrue(output.clips.single { it.id == "wave" }.curves.any { it.parameter.startsWith("ParamArm") })
        assertTrue(motion(arm, "ParamArmRA", 45f) > 10 && motion(other, "ParamArmRA", 45f) < 1)
        val mocFiles = export("moc3")
        val moc = mocFiles.single { it.toString().endsWith(".moc3") }
        val displayInfo = Moc3.readCdi3(Files.readString(mocFiles.single { it.toString().endsWith(".cdi3.json") }))
        val runtimeFile = export("p2lrt").single { it.toString().endsWith(".p2lrt") }
        val imported = RigIrMapper.fromIr(Moc3Import.fromMocDocument(Moc3.read(Files.readAllBytes(moc)), displayInfo))
        assertTrue(imported.parameters.any { it.id.raw == elbow.id.raw })
        System.getenv("PSD2LIVE_SKELETON_EVIDENCE")?.let {
            Files.copy(runtimeFile, Path.of(it, "cloth-shadow-wave.p2lrt"), StandardCopyOption.REPLACE_EXISTING)
            Files.copy(moc, Path.of(it, "cloth-shadow-wave.moc3"), StandardCopyOption.REPLACE_EXISTING)
            Files.writeString(Path.of(it, "cross-stage.txt"), "Elbow angle: $angle; corrected vertex 0 by +0.25 on X. Simulations: ${output.advanced.simulations.map { sim -> sim.id }}.\n")
        }
        reopen()
        assertTrue(output == RigIrCompiler.compile(now.model, simulations = true))
    }

    private fun manifest(only: String? = null): Path {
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
            "canvas" to req("width" to 420, "height" to 420), "layers" to layers.filter { only == null || it["id"]?.jsonPrimitive?.content == only })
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
            val skeleton = requireNotNull(now.model.config.rigEdits.skeleton)
            val upper = skeleton.bone("arm_upper_r")!!
            val fore = skeleton.bone("arm_fore_r")!!
            val cache = requireNotNull(now.model.modifierBuildOwner).meshCache().skeletonSkins
            val hits = cache.hits
            val misses = cache.misses
            val prior = puppet
            val start = System.nanoTime()
            edit("widen right elbow band", "skeleton_patch", req("edits" to listOf(
                req("kind" to "blend_width", "bone_id" to fore.id, "width" to ((fore.blendWidth ?: 1f) + 2f)))))
            val millis = (System.nanoTime() - start) / 1_000_000
            assertTrue(prior != puppet)
            System.getenv("PSD2LIVE_SKELETON_EVIDENCE")?.let {
                Files.writeString(Path.of(it, "modern-edit.txt"), "Upper right arm edit, complete workspace transaction: ${millis} ms; mesh cache hits=${cache.hits-hits}, misses=${cache.misses-misses}\n")
            }
            undo()

            val sleeve = puppet.drawables.single { it.id.raw == mesh("sleeve_r") }.id
            val raised = mapOf("ParamArmRA" to 35f)
            val surface = CanvasWeightAuthoring.surfaces(puppet, listOf(sleeve), raised, false).single()
            val channel = puppet.vertexGroups.single { it.drawableId == sleeve && it.name == upper.id }
            val vertex = channel.weights.indices.minBy { channel.weights[it] }
            val point = surface.points[vertex]
            val originalSpec = requireNotNull(now.model.config.rigEdits.skeleton)
            edit("paint posed arm", "vertex_group_paint", req("edit" to req("action" to "brush", "mode" to "set",
                "kind" to "bone", "name" to upper.id, "targets" to listOf(sleeve.raw), "pose" to raised,
                "points" to listOf(listOf(point.x, point.y)), "strength" to 1f, "radius" to 4f)))
            val paintedHead = now.historyHead
            val painted = requireNotNull(now.model.config.rigEdits.skeleton)
            val changed = puppet.vertexGroups.single { it.drawableId == sleeve && it.name == upper.id }
            assertTrue(changed.weights[vertex] > channel.weights[vertex])
            undo()
            assertTrue(now.model.config.rigEdits.skeleton == originalSpec)
            redo(child = paintedHead)
            assertTrue(now.model.config.rigEdits.skeleton == painted)
            reopen()
            assertTrue(now.model.config.rigEdits.skeleton == painted)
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
        assertTrue(binding.meshes[arm] == SkeletonMount.BoneHierarchy, "arm parent: ${puppet.drawables.single { it.id.raw == arm }.parentDeformerId}")
        assertTrue(binding.issues.none { it.mesh == arm })
        assertTrue(puppet.parameters.any { it.id.raw == "ParamArmRA" })
        assertTrue(puppet.bones.any { it.id.raw.startsWith("DeformSkel_") } || puppet.deformers.any { it.id.raw.startsWith("DeformSkel_") })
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
        val exported = RigIrMapper.fromIr(Moc3Import.fromMocDocument(moc, cdi))
        assertTrue(exported.parameters.any { it.id.raw == "ParamArmRA" })
        val exportedArm = exported.drawables.single { it.name == puppet.drawables.single { mesh -> mesh.id.raw == arm }.name }
        assertTrue(motion(exportedArm.id.raw, "ParamArmRA", 45f, exported) > 10)
        if (preset == "modern-full" && !bindFirst) {
            val cmo = export("cmo3").single { it.toString().endsWith(".cmo3") }
            val source = Cmo3.read(Files.readAllBytes(cmo)).root as CModelSource
            val imported = RigIrMapper.fromIr(Cmo3Import.fromModelSource(source))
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
                Files.copy(runtimeFile, Path.of(it, "arms.p2lrt"), StandardCopyOption.REPLACE_EXISTING)
                Files.copy(cmo, Path.of(it, "arms.cmo3"), StandardCopyOption.REPLACE_EXISTING)
                Files.copy(files.single { f -> f.toString().endsWith(".moc3") }, Path.of(it, "arms.moc3"),
                    StandardCopyOption.REPLACE_EXISTING)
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
