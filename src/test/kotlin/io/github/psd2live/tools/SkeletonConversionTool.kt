package io.github.psd2live.tools

import io.github.psd2live.application.WorkspaceModifierConversionMismatch
import io.github.psd2live.core.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceSettingsCodec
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
        val plain = PSD2LivePipeline().buildPreview(sample.path, if (legacy) PipelineConfig(recipe = io.github.psd2live.core.recipe.RigRecipe.Legacy) else PipelineConfig())
        val automatic = SkeletonAutoBuilder.build(plain.analysis, plain.rig)
        val tail = System.getenv("PSD2LIVE_TEST_TAIL") == "1"
        val spec = if (!tail) automatic else {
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
        val config = plain.config
        val doc = WorkspaceDocument(plain.analysis.source, config.layerVisibility, config.deletedLayerIds,
            config.layerOverrides, config.parentOverrides, config.rigEdits.copy(skeleton = spec),
            WorkspaceSettingsCodec.encode(config))
        Studio.run(temp, doc, emptySet()) {
            val old = RigIrCompiler.compile(now.model, simulations = true)
            println("legacy physics: " + old.physics.groups.map { it.id })
            if (tail) assertTrue(old.physics.groups.any { it.id.startsWith("PhysicsSkel_") })
            val baselineGroups = old.authoring.vertexGroups.filter { it.kind == "bone" }
            assertTrue(baselineGroups.isNotEmpty(), "The legacy compiler must emit the actual skin channels")
            try { edit("convert old skeleton", "modifier_convert", req()) }
            catch (failure: Throwable) {
                generateSequence(failure) { it.cause }.filterIsInstance<WorkspaceModifierConversionMismatch>()
                    .forEach { println("Conversion mismatch: ${it.fields} ${it.objects}") }
                val candidate = io.github.psd2live.application.WorkspaceModifierConversion.capture(now.document, now.model)
                val inspect = kotlinx.coroutines.runBlocking { builder.build(candidate) }
                println("Candidate entries " + inspect.modifierEvaluation?.entries?.map { "${it.instance.type} ${it.status}: ${it.error}" })
                throw failure
            }
            val converted = RigIrCompiler.compile(now.model, simulations = true)
            assertTrue(baselineGroups == converted.authoring.vertexGroups.filter { it.kind == "bone" })
            assertTrue(old.physics.groups == converted.physics.groups)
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
                Files.copy(file, Path.of(it, "converted-${sample.name}.p2lrt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
