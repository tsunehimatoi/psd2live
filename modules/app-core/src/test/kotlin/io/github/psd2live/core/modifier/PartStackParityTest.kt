/**
 * Verifies parity between expanded and folded part modifier stacks across RigIR evaluation,
 * declared parameters, stage profiling, and installed plugin worker execution.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.document.*
import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.core.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.rawConfig
import io.github.psd2live.scenario.Characters
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.*

class PartStackParityTest {
    @TempDir lateinit var temp: Path
    @Test fun fittedEyeWideKeepsAuthoredValuesAndChildIdentity() = compare(Characters.eyed(), "eye", "eye/fitted", "eye.wide", checkInstalledWorker = false, checkStageProfile = false)
    @Test fun mouthOutlineKeepsColorRasterPathsStageProfileAndWorkerParity() = compare(Characters.mouthed(), "mouth", "mouth/fitted", "mouth.outline", checkInstalledWorker = true, checkStageProfile = true)
    @Test fun browShapeKeepsAuthoredValuesAndChildIdentity() = compare(Characters.browed(), "brow", "brow/fitted", "brow.shape", checkInstalledWorker = false, checkStageProfile = false)

    private fun compare(
        document: WorkspaceDocument,
        partName: String,
        baseType: String,
        childType: String,
        checkInstalledWorker: Boolean,
        checkStageProfile: Boolean,
    ) {
        val config = RigModifierPipeline.ordinaryConfig(document.rawConfig()).copy(meshSpacing = 40)
        val analysis = CharacterAnalyzer.analyze(document.source, config)
        val atlas = AtlasEngine.packClassifiedLayers(analysis.layers, config.atlas.config)
        val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, config), analysis)
        val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
        val input = RigIrMapper.toIr(ordinary.puppet)
        val subConfig = buildJsonObject {
            put("scaffold", "structure")
            if (RigLegacyBindings.spec(childType).module?.base != null) put("base", "base")
            putJsonObject("values") {
                RigLegacyBindings.spec(childType).knobs.firstOrNull()?.let { knob ->
                    put(knob.id, knob.range.start + (knob.range.endInclusive - knob.range.start) * .63f)
                }
            }
            if (childType == "mouth.outline") put("color", 0x563421)
        }
        val expanded = RigModifierStack().add("rig.scaffold", 2, targets, id = "structure")
            .add(baseType, 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "base")
            .add(childType, 1, targets, subConfig, id = "authored-child")
        val folded = expanded.copy(instances = RigPartFolding.foldAll(expanded.instances,
            freshInstanceIds = expanded.instances.mapTo(hashSetOf()) { it.id }))
        assertEquals(2, folded.instances.size, "The fixture must actually fold")
        assertEquals(folded, RigModifierStack.fromJson(Json.parseToJsonElement(folded.toJson().toString()).jsonObject))

        fun sourceFor(stack: RigModifierStack) = RigModifierSource(
            analysis, atlas, config.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())),
            ordinary.layerIdByDrawableId, materialBase = ordinary.puppet,
        )
        fun evaluate(stack: RigModifierStack): io.github.psd2live.format.model.RigIR =
            RigModifierAlgorithms.evaluator(sourceFor(stack), stack).evaluate(input, stack).rig

        val expected = evaluate(expanded)
        val actual = evaluate(folded)
        assertEquals(expected, actual)

        val source = sourceFor(folded)
        val part = folded.instances.last()
        for (declared in source.partParameters(part)) assertEquals(declared, actual.parameters.single { it.id == declared.id })

        if (checkStageProfile) {
            val recording = RigBuildProfile.recording
            val observer = ModifierAlgorithmStages.observer
            try {
                RigBuildProfile.recording = true
                val measured = RigBuildProfile.measure(
                    RigBuildProfile.Operation("part-stage", "before", "after", partName,
                        input.meshes.size, input.meshes.sumOf { (it.geometry?.positions?.size?.toLong() ?: 0) / 2 }),
                ) { evaluate(folded) }
                assertEquals(actual, measured.value, "Stage observation must preserve every RigIR field and raster")
                val stages = measured.stages.filterKeys { it.startsWith("algorithm stage:") }
                assertEquals(
                    setOf("algorithm stage: part $partName base: $baseType", "algorithm stage: part $partName sub: $childType"),
                    stages.keys,
                )
                assertTrue(stages.values.all { it.second == 1L })
                RigBuildProfile.recording = false
                ModifierAlgorithmStages.observer = { _, _ -> error("broken observer") }
                assertEquals(actual, evaluate(folded), "Observer failure must not change part output")
            } finally {
                RigBuildProfile.recording = recording
                ModifierAlgorithmStages.observer = observer
                RigBuildProfile.reset()
            }
        }

        if (checkInstalledWorker) {
            val artifact = assertNotNull(BundledAlgorithmArtifacts.find(part.type, 1))
            val staging = Files.createDirectory(temp.resolve("package"))
            val manifest = Json.parseToJsonElement(artifact.bytes.decodeToString()).jsonObject
            Files.writeString(staging.resolve("plugin.json"), JsonObject(manifest + ("version" to JsonPrimitive("0.9.0"))).toString())
            artifact.manifest.files.keys.forEach { name -> assertNotNull(artifact.open(name)).use { Files.copy(it, staging.resolve(name)) } }
            val preferences = Preferences.userRoot().node("part-worker/${UUID.randomUUID()}")
            val store = ModifierPluginStore(temp.resolve("installed"), preferences)
            try {
                val installed = store.install(staging.toString())
                val definitions = BuiltinModifierPlugins.definitions(source)
                val worker = ModifierPluginCatalog.definitions(store, captured = definitions, resolveRasters = source::resolveRasters)
                    .single { it.pluginReference == installed.reference && it.type != part.type }
                val registry = RigModifierRegistry(definitions.map { if (it.type == part.type) worker.copy(type = part.type, pluginReference = null) else it })
                val result = RigModifierEvaluator(registry, resolveRasters = source::resolveRasters)
                    .evaluate(input, folded.copy(instances = folded.instances.map { it.copy(plugin = null) })).rig
                assertEquals(actual, result, "Real part worker must retain child ownership and resources")
            } finally {
                store.snapshot().forEach { ModifierPluginWorkers.stop(it.reference) }
                preferences.removeNode()
            }
        }
    }
}
