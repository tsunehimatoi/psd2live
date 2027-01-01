/**
 * Development tool verifying legacy skeleton conversion and modifier upgrade parity, editing, reopening, and export.
 */
package io.github.psd2live.tools

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.application.WorkspaceModifierConversionMismatch
import io.github.psd2live.core.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.scenario.Studio
import io.github.psd2live.scenario.req
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

class SkeletonConversionTool {
    @TempDir lateinit var temp: Path

    @Test fun convertOldSkeleton() {
        requireTools()
        val sample = Sample.fromEnvironment()
        val legacy = System.getenv("PSD2LIVE_RECIPE") == "legacy"
        val mode = System.getenv("PSD2LIVE_CONVERSION_MODE") ?: "full"
        val mesh = mode == "mesh"
        val upgrade = mode == "upgrade"
        val plain = PSD2LivePipeline().buildPreview(sample.path, PipelineConfig(
            meshOnly = mesh, recipe = if (legacy) io.github.psd2live.document.settings.RigRecipe.Legacy else PipelineConfig().recipe))
        val automatic = SkeletonAutoBuilder.build(plain.analysis, plain.rig)
        val tail = System.getenv("PSD2LIVE_TEST_TAIL") == "1"
        val baseSpec = if (!tail) automatic else {
            val upper = automatic.bones.first { it.role == BoneRole.UPPER_ARM && it.drawableIds.isNotEmpty() }
            val forearm = automatic.bones.first { it.role == BoneRole.FOREARM && it.parentId == upper.id }
            automatic.copy(bones = automatic.bones.map { bone ->
                when (bone.id) {
                    upper.id -> bone.copy(role = BoneRole.TAIL, chainIndex = 1, parameterOverride = "ParamProbeTail1")
                    forearm.id -> bone.copy(role = BoneRole.TAIL, chainIndex = 2, parameterOverride = "ParamProbeTail2")
                    else -> bone
                }
            })
        }
        val owner = baseSpec.bones.first { it.role == BoneRole.UPPER_ARM && it.drawableIds.isNotEmpty() }
        val meshId = owner.drawableIds.first()
        val raw = requireNotNull(SkeletonManualWeights.capture(baseSpec, plain.rig.puppet, meshId))
        val painted = SkeletonManualWeights.paint(baseSpec, raw, owner.id, raw.positions[0], raw.positions[1],
            25f, 1f, SkeletonWeightBrushMode.REPLACE, .35f)
        val spec = baseSpec.copy(attachment = if (mesh) BoneAttachment.CanvasAnchor else baseSpec.attachment,
            manualWeights = mapOf(meshId to painted))
        val custom = MotionClip("custom-arm", "Custom arm", curves = listOf(MotionCurve(owner.parameterId,
            listOf(MotionKey(0f, 0f), MotionKey(1f, 12f)))))
        val config = plain.config
        val doc = WorkspaceDocument(plain.analysis.source, config.layerVisibility,
            config.layerOverrides, config.parentOverrides, config.rigEdits.copy(skeleton = spec, motionClips = if (mesh) emptyList() else listOf(custom)),
            WorkspaceSettingsCodec.encode(config)).withIngestedAssets()
        Studio.run(temp, doc, emptySet()) {
            if (mesh) {
                val target = puppet.drawables.first { it.mesh != null && it.id.raw.contains("Hair") }
                edit("author swing", "swing_put", req("id" to "swing_probe", "targets" to listOf(target.id.raw),
                    "kind" to "lateral", "parameters" to listOf("ParamSwingProbe"), "physics_enabled" to false))
                val cloth = puppet.drawables.first { it.mesh != null && it.id.raw.contains("wear", ignoreCase = true) &&
                    it.id.raw !in SkeletonCanvasSkin.boundMeshes(now.document.rigEdits) }
                val sim = io.github.psd2live.algorithms.simulation.RigSimEdit("cloth_probe", "Cloth", io.github.psd2live.algorithms.simulation.SimKind.CLOTH,
                    listOf(cloth.id.raw), inputs = listOf(PhysicsInput("ParamAngleX")))
                edit("author simulation", "simulation_put", sim.toJson())
                check(now.document.rigEdits.simEdits.single().bake != null)
            }
            val old = RigIrCompiler.compile(now.model, simulations = true)
            println("legacy physics: " + old.physics.groups.map { it.id })
            if (tail) assertTrue(old.physics.groups.any { it.id.startsWith("PhysicsSkel_") })
            val baselineGroups = old.authoring.vertexGroups.filter { it.kind == "bone" }
            assertTrue(baselineGroups.isNotEmpty(), "The legacy compiler must emit the actual skin channels")
            try {
                if (upgrade) edit("upgrade old skeleton", "modifier_switch", req("group" to "modern"))
                else edit("convert old skeleton", "modifier_convert", req())
            }
            catch (failure: Throwable) {
                generateSequence(failure) { it.cause }.filterIsInstance<WorkspaceModifierConversionMismatch>()
                    .forEach { println("Conversion mismatch: ${it.fields} ${it.objects}") }
                val candidate = io.github.psd2live.application.WorkspaceModifierConversion.capture(now.document, now.model)
                val inspect = kotlinx.coroutines.runBlocking { builder.build(candidate) }
                val actual = RigIrCompiler.compile(inspect, simulations = true)
                for (a in old.meshes) {
                    val b = actual.meshes.find { it.id == a.id } ?: continue
                    if (a == b) continue
                    println(a.id + ": " + a.javaClass.declaredFields.filter { f -> f.isAccessible = true; f.get(a) != f.get(b) }.map { it.name })
                }
                println("rest: ${old.restPose} => ${actual.restPose}")
                println("advanced: " + old.advanced.javaClass.declaredFields.filter { f -> f.isAccessible = true; f.get(old.advanced) != f.get(actual.advanced) }.map { it.name })
                println("Candidate entries " + inspect.modifierEvaluation?.entries?.map { "${it.instance.type} ${it.status}: ${it.error}" })
                throw failure
            }
            val converted = RigIrCompiler.compile(now.model, simulations = true)
            check(now.document.rigEdits.skeleton == spec)
            if (upgrade) {
                check(now.document.rigEdits.motionClips == listOf(custom))
                val expectedPhysics = old.physics.groups.map { it.id }.filter { it.startsWith("PhysicsSkel_") }
                check(converted.physics.groups.map { it.id }.containsAll(expectedPhysics)) { "Upgraded preset lost tail/wing physics" }
                check(converted.clips.single { it.id == custom.id }.curves == old.clips.single { it.id == custom.id }.curves)
            } else {
                if (mesh) assertTrue(old == converted, "mesh-only conversion changed the compiled rig")
                assertTrue(baselineGroups == converted.authoring.vertexGroups.filter { it.kind == "bone" })
                assertTrue(old.physics.groups == converted.physics.groups)
            }
            val bone = spec.bones.first { it.role.limb && it.drawableIds.isNotEmpty() }
            edit("adjust converted limb", "skeleton_patch", req("edits" to listOf(req(
                "kind" to "blend_width", "bone_id" to bone.id, "width" to ((bone.blendWidth ?: 1f) + 2f)))))
            val edited = RigIrCompiler.compile(now.model)
            reopen()
            assertTrue(edited == RigIrCompiler.compile(now.model))
            assertTrue(moc3().parameters.any { it.id.raw == bone.parameterId })
            val file = export("p2lrt").single { it.toString().endsWith(".p2lrt") }
            assertTrue(Files.newInputStream(file).use { it.readNBytes(8) }
                .contentEquals(byteArrayOf(80, 50, 76, 82, 84, 0, 0, 0)))
            System.getenv("PSD2LIVE_SKELETON_EVIDENCE")?.let {
                Files.copy(file, Path.of(it, "converted-$mode-${if (tail) "tail" else sample.name}.p2lrt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
