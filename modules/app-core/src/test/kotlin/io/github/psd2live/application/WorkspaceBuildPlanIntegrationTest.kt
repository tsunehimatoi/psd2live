/**
 * Integration tests verifying workspace build plan cache reuse, fallback behavior,
 * failed modifier isolation, and geometry cache preservation during metadata edits.
 */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.document.art.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.project.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

@org.junit.jupiter.api.Tag("integration")
class WorkspaceBuildPlanIntegrationTest {
    @TempDir lateinit var temp: Path
    private val owners = mutableSetOf<ModifierBuildCacheOwner>()
    private fun retain(model: RigPreviewModel) = model.also { it.modifierBuildOwner?.let(owners::add) }
    private suspend fun measure(builder: WorkspacePreviewBuilder, document: WorkspaceDocument, current: RigPreviewModel) =
        RigBuildProfile.measureSuspending(RigBuildProfile.Operation("build-plan-test", "base", "candidate", "split", 2, 12)) {
            retain(builder.build(document, current))
        }

    private data class Fixture(val document: WorkspaceDocument, val model: RigPreviewModel, val split: RigModifierInstance)
    private suspend fun fixture(builder: WorkspacePreviewBuilder): Fixture {
        val w = 48; val h = 48
        val twoIslandRgba = ByteArray(w * h * 4)
        val singleIslandRgba = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val offset = (y * w + x) * 4
            if ((x in 2..14 && y in 2..14) || (x in 32..44 && y in 32..44)) {
                twoIslandRgba[offset] = 200.toByte(); twoIslandRgba[offset + 1] = 140.toByte()
                twoIslandRgba[offset + 2] = 120.toByte(); twoIslandRgba[offset + 3] = 255.toByte()
            }
            if (x in 16..30 && y in 16..30) {
                singleIslandRgba[offset] = 120.toByte(); singleIslandRgba[offset + 1] = 160.toByte()
                singleIslandRgba[offset + 2] = 200.toByte(); singleIslandRgba[offset + 3] = 255.toByte()
            }
        }
        val art = WorkspaceSourceArt(
            w, h,
            listOf(
                WorkspaceSourceLayer(
                    LayerId("layer-0"), "Layer 0", "", SourceLayerKind.Raster, true, 0,
                    LayerBounds(0, 0, w, h), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
                    LayerRaster(w, h, twoIslandRgba), null, null, false,
                ),
                WorkspaceSourceLayer(
                    LayerId("layer-1"), "Layer 1", "", SourceLayerKind.Raster, true, 1,
                    LayerBounds(0, 0, w, h), 1f, false, LayerBlend.Normal, ChannelMask.ALL,
                    LayerRaster(w, h, singleIslandRgba), null, null, false,
                ),
            ),
            emptyList(),
        )
        val config = PipelineConfig(atlasSize = 128, meshSpacing = 8,
            rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()))
        var document = WorkspaceDocument(
            source = art,
            layerVisibility = emptyMap(),
            layerOverrides = emptyMap(),
            parentOverrides = emptyMap(),
            rigEdits = config.rigEdits,
            settings = WorkspaceSettingsCodec.encode(config),
        ).withIngestedAssets()
        val initial = retain(builder.build(document))
        val ir = RigIrCompiler.compile(initial)
        val first = ir.meshes.first()
        val prefix = RigModifierInstance("prefix", "mesh.split", 1, listOf(ModifierTarget("mesh", ir.meshes.last().id)))
        document = document.copy(rigEdits = document.rigEdits.copy(
            modifierStack = RigModifierStack(listOf(prefix)).toJson()))
        return Fixture(document, retain(builder.build(document)),
            RigModifierInstance("split", "mesh.split", 1, listOf(ModifierTarget("mesh", first.id))))
    }

    private fun appended(f: Fixture) = f.document.copy(rigEdits = f.document.rigEdits.copy(
        modifierStack = RigModifierStack.fromJson(f.document.rigEdits.modifierStack!!).let {
            it.copy(instances = it.instances + f.split)
        }.toJson()))

    private fun assertEquivalent(expected: RigPreviewModel, actual: RigPreviewModel) {
        assertEquals(RigIrCompiler.compile(expected), RigIrCompiler.compile(actual))
        assertEquals(expected.rig.modifierReport, actual.rig.modifierReport)
        assertEquals(expected.rig.layerIdByDrawableId, actual.rig.layerIdByDrawableId)
        assertEquals(expected.rig.pageByDrawableId, actual.rig.pageByDrawableId)
        assertEquals(expected.rig.sourceBoundsByDrawableId, actual.rig.sourceBoundsByDrawableId)
        assertEquals(expected.atlas.placementByLayerId, actual.atlas.placementByLayerId)
    }

    @Test fun actualSplitReusesOnlyTheApprovedPrefixAndMatchesDisabledCaches() = runBlocking {
        val plans = mutableListOf<WorkspaceBuildPlan>()
        val enabled = WorkspacePreviewBuilder(observeBuildPlan = plans::add)
        val disabled = WorkspacePreviewBuilder(modifierCachesEnabled = false)
        val recording = RigBuildProfile.recording
        RigBuildProfile.recording = true
        try {
            val f = fixture(enabled)
            val snapshot = f.model.modifierEvaluation
            val document = appended(f)
            val hot = measure(enabled, document, f.model)
            assertEquals(WorkspaceBuildPilot.APPEND_MESH_SPLIT, plans.last().pilot)
            assertEquals(1L, hot.stages["modifier author input cache hits"]?.second)
            assertEquals(1L, hot.stages["modifier cache hits"]?.second)
            assertEquals(1L, hot.gauges["build plan invalidated modifiers"])
            val cold = measure(disabled, document, f.model)
            assertNull(cold.stages["modifier author input cache hits"])
            assertNull(cold.stages["modifier cache hits"])
            assertEquivalent(cold.value, hot.value)
            val result = RigIrCompiler.compile(hot.value)
            assertFalse(result.meshes.any { it.id == f.split.targets.single().id })
            assertTrue((0..1).all { n -> result.meshes.any { it.id == f.split.outputId("split:${f.split.targets.single().id}:$n") } })
            assertSame(snapshot, f.model.modifierEvaluation)
            assertSame(f.model.modifierBuildOwner, hot.value.modifierBuildOwner)
            assertNotSame(f.model.modifierBuildOwner, cold.value.modifierBuildOwner)
            val repeated = measure(disabled, document, cold.value)
            assertNull(repeated.stages["modifier cache hits"])
            assertNotSame(cold.value.modifierBuildOwner, repeated.value.modifierBuildOwner)
            assertEquivalent(cold.value, repeated.value)
        } finally { RigBuildProfile.recording = recording; owners.forEach { it.close() } }
    }

    @Test fun nonPilotAndUnstampedModelsKeepExistingSemanticCacheChecks() = runBlocking {
        val plans = mutableListOf<WorkspaceBuildPlan>()
        val builder = WorkspacePreviewBuilder(observeBuildPlan = plans::add)
        val recording = RigBuildProfile.recording
        RigBuildProfile.recording = true
        try {
            val f = fixture(builder)
            val changed = appended(f).let { it.copy(rigEdits = it.rigEdits.copy(physicsFps = 30)) }
            val rebuilt = measure(builder, changed, f.model)
            assertTrue(plans.last().fullyInvalidated)
            assertNull(rebuilt.stages["modifier author input cache hits"])
            assertNull(rebuilt.stages["modifier cache hits"])
            assertSame(f.model.modifierBuildOwner, rebuilt.value.modifierBuildOwner)
            assertEquals(WorkspaceBuildRoute.EXISTING_PIPELINE, plans.last().route)
            assertNull(rebuilt.gauges["build plan invalidated modifiers"])
            assertEquivalent(retain(WorkspacePreviewBuilder(modifierCachesEnabled = false).build(changed)), rebuilt.value)
            val unstamped = f.model.copy().retainModifierCachesFrom(f.model).also {
                it.modifierEvaluation = it.modifierEvaluation?.copy(buildInputs = null)
            }
            val replay = measure(builder, appended(f), unstamped)
            assertTrue(plans.last().stages.all { it.reason == WorkspaceBuildReason.FIRST_BUILD })
            assertEquals(WorkspaceBuildRoute.EXISTING_PIPELINE, plans.last().route)
            assertEquals(1L, replay.stages["modifier author input cache hits"]?.second)
            assertEquivalent(retain(WorkspacePreviewBuilder(modifierCachesEnabled = false).build(appended(f))), replay.value)
        } finally { RigBuildProfile.recording = recording; owners.forEach { it.close() } }
    }

    @Test fun failedSplitIsIsolatedAndDoesNotPoisonTheNextCandidate() = runBlocking {
        val builder = WorkspacePreviewBuilder()
        try {
            val f = fixture(builder)
            val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
            runtime.install(runtime.state.value.state, "split", f.document, f.model)
            val captured = runtime.capture()
            val snapshot = f.model.modifierEvaluation
            val other = RigIrCompiler.compile(f.model).meshes.last().id
            val badSplit = f.split.copy(config = buildJsonObject { putJsonArray("pieceIds") { add(other); add("collision-piece") } })
            val bad = f.document.copy(rigEdits = f.document.rigEdits.copy(modifierStack =
                RigModifierStack.fromJson(f.document.rigEdits.modifierStack!!).let {
                    it.copy(instances = it.instances + badSplit)
                }.toJson()))
            val isolated = retain(builder.build(bad, f.model))
            val entry = isolated.modifierEvaluation!!.entries.single { it.instance.id == badSplit.id }
            assertEquals(ModifierStatus.FAILED, entry.status)
            assertEquals(RigIrCompiler.compile(f.model).meshes, RigIrCompiler.compile(isolated).meshes)
            val committed = WorkspaceDocumentCommands(runtime).executeCandidate(captured.projectId, captured.state, "Invalid split",
                MutationAuthor.USER, mutation = { _, _ -> bad })
            val published = retain(committed.capture.model)
            assertTrue(committed.applied)
            assertNotEquals(captured.historyHead, committed.capture.historyHead)
            assertEquals(committed.capture, runtime.capture())
            assertEquivalent(isolated, published)
            assertSame(snapshot, f.model.modifierEvaluation)
            assertFalse(f.model.modifierBuildOwner!!.isClosed)
            val valid = retain(builder.build(appended(f), published))
            assertEquivalent(retain(WorkspacePreviewBuilder(modifierCachesEnabled = false).build(appended(f))), valid)
        } finally { owners.forEach { it.close() } }
    }

    @Test fun emptyStackParameterRenameKeepsExistingGeometryCachesAndMatchesColdBuild() = runBlocking {
        val plans = mutableListOf<WorkspaceBuildPlan>()
        val builder = WorkspacePreviewBuilder(observeBuildPlan = plans::add)
        val recording = RigBuildProfile.recording
        RigBuildProfile.recording = true
        try {
            val source = SyntheticProject(temp.resolve("rename"), 1, 12, 1).tree.head().snapshot
            val baseConfig = PipelineConfig(atlasSize = 64, meshSpacing = 8, rigEdits = RigEditOverlay(
                modifierStack = RigModifierStack().toJson()))
            val baseDoc = source.copy(settings = WorkspaceSettingsCodec.encode(baseConfig), rigEdits = baseConfig.rigEdits)
            val meshId = retain(builder.build(baseDoc)).rig.puppet.drawables.single().id.raw
            val hitArea = RigHitArea("hit", "Before", listOf(meshId))
            val config = baseConfig.copy(rigEdits = RigEditOverlay(
                hitAreas = listOf(hitArea), modifierStack = RigModifierStack().toJson()))
            val document = source.copy(settings = WorkspaceSettingsCodec.encode(config), rigEdits = config.rigEdits)
            val before = retain(builder.build(document))
            val stages = before.modifierBuildOwner!!.meshCache().stages
            val hits = stages.hits(RigStageCache.MESH)
            val renamed = document.copy(rigEdits = document.rigEdits.copy(hitAreas = listOf(hitArea.copy(name = "After"))))
            val hot = measure(builder, renamed, before)
            assertEquals(WorkspaceBuildRoute.EXISTING_PIPELINE, plans.last().route)
            assertEquals(1L, hot.stages["build plan route: existing_pipeline"]?.second)
            assertNull(hot.gauges["build plan invalidated modifiers"])
            assertSame(before.modifierBuildOwner, hot.value.modifierBuildOwner)
            assertTrue(stages.hits(RigStageCache.MESH) > hits)
            assertNull(hot.stages["mesh cache: adaptive mesh (miss)"])
            val cold = measure(WorkspacePreviewBuilder(modifierCachesEnabled = false), renamed, before)
            assertNotNull(cold.stages["mesh cache: adaptive mesh (miss)"])
            assertEquivalent(cold.value, hot.value)
            assertEquals("After", RigIrCompiler.compile(hot.value).hitAreas.single { it.id == "hit" }.name)
        } finally { RigBuildProfile.recording = recording; owners.forEach { it.close() } }
    }
}
