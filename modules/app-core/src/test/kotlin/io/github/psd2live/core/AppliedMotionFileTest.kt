/**
 * Verifies applied motion file persistence, revision identity, filename stems, and captured range round-trips.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceModifierEdits
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.project.*
import io.github.psd2live.targets.cubism.Cubism3Json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

class AppliedMotionFileTest {
    @TempDir lateinit var temp: Path

    @Test fun generatedMotionKeepsItsOutputAfterApplyingAndReopening() {
        val project = SyntheticProject(temp, 1, 12, 1)
        val pipeline = PSD2LivePipeline()
        val baseOverlay = RigEditOverlay.Empty.copy(modifierStack = RigModifierStack().toJson())
        val config = PipelineConfig(atlasSize = 64, meshSpacing = 8, rigEdits = baseOverlay)
        val initialDoc = project.tree.head().snapshot.copy(
            settings = WorkspaceSettingsCodec.encode(config),
            rigEdits = baseOverlay,
            scene = project.tree.head().snapshot.scene.copy(
                parameters = listOf(SceneParameterNode("Drive", "Drive", -1f, 1f, 0f)),
            ),
        )
        val initialBase = pipeline.buildPreview(initialDoc.source, initialDoc.config())
        val target = ModifierTarget("mesh", initialBase.rig.puppet.drawables.single().id.raw)
        val paramCmd = buildJsonObject {
            put("op", "structure")
            putJsonArray("edits") {
                add(buildJsonObject {
                    put("action", "create"); put("kind", "parameter")
                    put("id", "Drive"); put("name", "Drive")
                    put("min", -1f); put("max", 1f); put("default", 0f)
                    put("parameter_kind", "NORMAL"); put("repeat", false)
                })
            }
        }
        val seedStack = ModifierAuthorEdits.insert(RigModifierStack(), listOf(target), id = "seed_drive")
            .withOverrides("seed_drive", listOf(paramCmd))
        val overlay = RigEditOverlay.Empty.copy(modifierStack = seedStack.toJson())
        val document = initialDoc.copy(
            settings = WorkspaceSettingsCodec.encode(config.copy(rigEdits = overlay)),
            rigEdits = overlay,
        )
        val base = pipeline.buildPreview(document.source, document.config())
        val clip = MotionClip("draft", "Turn", duration = 1f,
            curves = listOf(MotionCurve("Drive", listOf(MotionKey(0f, 0f), MotionKey(1f, .5f)))),
            events = listOf(MotionEvent(.5f, "halfway")))
        val stack = seedStack.add("motion", 1, listOf(target), MotionClips.toJson(clip))
        val instance = stack.instances.last()
        val generated = document.copy(rigEdits = overlay.copy(modifierStack = stack.toJson()))
        val preview = pipeline.buildPreview(generated.source, generated.config())
        val expected = RigIrCompiler.compile(preview)
        val output = expected.clips.single()
        assertEquals(instance.outputId("motion"), output.id)
        assertEquals(RigIrCompiler.compile(base), expected.copy(clips = emptyList()))

        val applied = WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_apply",
            buildJsonObject { put("id", instance.id) }), generated, preview)
        val revision = WorkspaceRevisions.of(applied)
        project.tree.commit(project.tree.head().node.id, applied, revision, revision, "Apply motion", "user")
        project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
        val restored = WorkspaceStore(project.store.root).loadHistory(SyntheticProject.PROJECT)!!.head().snapshot
        assertTrue(RigModifierStack.fromJson(restored.rigEdits.modifierStack!!).instances.isEmpty())
        assertEquals(output.id, restored.rigEdits.motionClips.single().id)
        assertEquals(output.file, restored.rigEdits.motionClips.single().fileStem)
        val rebuilt = RigIrCompiler.compile(PSD2LivePipeline().buildPreviewFromScene(
            restored.assets, restored.scene, restored.atlas, restored.rigEdits, restored.config(), source = restored.source,
        ).first)
        assertEquals(expected, rebuilt)
        val export = assertNotNull(Cubism3Json.motion3(rebuilt.clips.single(), rebuilt.parameters.map { it.id }.toSet()))
        val json = Json.parseToJsonElement(export).jsonObject
        assertEquals("Drive", json.getValue("Curves").jsonArray.single().jsonObject.getValue("Id").jsonPrimitive.content)
        assertEquals("halfway", json.getValue("UserData").jsonArray.single().jsonObject.getValue("Value").jsonPrimitive.content)
    }

    @Test fun canonicalRevisionIdentityIsolatesFieldLikeTextAndUnsortedMaps() {
        val clipA = MotionClip("old", "Name, fileStem=stem_a", events = listOf(MotionEvent(0f, "Value, authoringJournal=[]")))
        val clipB = MotionClip("old", "Name", events = listOf(MotionEvent(0f, "Value, authoringJournal=[]")), fileStem = "stem_a")
        val docA = WorkspaceDocument(
            WorkspaceSourceArt(1, 1, emptyList(), emptyList()),
            emptyMap(), emptyMap(), emptyMap(),
            RigEditOverlay.Empty.copy(
                motionClips = listOf(clipA),
                touchPolicies = linkedMapOf("MeshB" to 1, "MeshA" to 2),
            ),
        )
        val docAReordered = docA.copy(
            rigEdits = docA.rigEdits.copy(
                touchPolicies = linkedMapOf("MeshA" to 2, "MeshB" to 1),
            ),
        )
        val docB = docA.copy(rigEdits = docA.rigEdits.copy(motionClips = listOf(clipB)))
        repeat(3) {
            assertEquals(WorkspaceRevisions.reference(docA), WorkspaceRevisions.of(docA))
            assertEquals(WorkspaceRevisions.of(docA), WorkspaceRevisions.of(docAReordered))
            assertNotEquals(WorkspaceRevisions.of(docA), WorkspaceRevisions.of(docB))
        }
    }

    @Test fun materializedFileNamesSurviveRenamingAndJsonRoundTrip() {
        val clip = MotionClip("motion", "Original", fileStem = "modifier_6d31")
        assertEquals(clip, MotionClips.fromJson(MotionClips.toJson(clip)))
        assertEquals("modifier_6d31", MotionClips.exportStems(listOf(clip.copy(name = "Renamed"))).getValue(clip.id))
        assertFailsWith<IllegalArgumentException> { clip.copy(fileStem = "../outside") }
        assertFailsWith<IllegalArgumentException> { MotionClips.exportStems(listOf(clip, clip.copy(id = "other"))) }
    }

    @Test fun appliedLegacyNamesRemainPlayableAndOnlyConflictWithExistingGeneratedFiles() {
        val clip = MotionClip("Blink", "Renamed", fileStem = "blink", curves = listOf(MotionCurve("ParamEyeLOpen", listOf(MotionKey(0f, 1f)))))
        assertEquals("blink", MotionClips.exportStems(listOf(clip)).getValue(clip.id))
        assertEquals(clip, OneShotMotionPlayer.clipOf("blink", null, listOf(clip)))
        assertFailsWith<IllegalArgumentException> { MotionClips.exportStems(listOf(clip), setOf("BLINK")) }
        val unnamed = MotionClip("custom", "Blink")
        assertEquals("blink2", MotionClips.exportStems(listOf(clip, unnamed)).getValue(unnamed.id))
    }

    @Test fun capturedJumpKeysSurviveSerializationWithoutNormalizingAwayTheJump() {
        val keys = listOf(MotionKey(0f, 0f), MotionKey(.4f, .02f, MotionInterpolation.LINEAR),
            MotionKey(.4f, 0f, MotionInterpolation.LINEAR), MotionKey(1f, 1f))
        val clip = MotionClip("talk", "Talk", curves = listOf(MotionCurve("Mouth", keys)),
            capturedRanges = mapOf("Mouth" to MotionParameterRange(0f, 1f)))
        val restored = MotionClips.fromJson(MotionClips.toJson(clip))
        assertEquals(clip, restored)
        assertEquals(MotionGenerator.curve(clip.curves.single()), MotionGenerator.curve(restored.curves.single()))
        assertEquals(3, MotionClips.fromJson(MotionClips.toJson(clip.copy(capturedRanges = emptyMap()))).curves.single().keys.size)
    }

    @Test fun capturedRangesPreserveControlsUntilTheParameterActuallyChanges() {
        val parameter = io.github.psd2live.rig.model.Parameter(io.github.psd2live.rig.model.ParameterId("ParamBreath"), "Breath", 0f, 1f, 0f)
        val curve = MotionCurve("ParamBreath", listOf(MotionKey(0f, 0f, outHandle = MotionHandle(y = -0.000000167f)), MotionKey(1f, 1f)))
        val original = MotionClip("motion", "Motion", curves = listOf(curve),
            capturedRanges = mapOf("ParamBreath" to MotionParameterRange(0f, 1f)))
        val restored = MotionClips.fromJson(MotionClips.toJson(original))
        assertEquals(original, restored)
        assertEquals(curve, MotionClips.reconcileParameters(listOf(restored), listOf(parameter)).single().curves.single())
        assertEquals(curve, MotionClips.withParameterRange(listOf(restored), "ParamBreath", 0f, 1f).single().curves.single())
        val changed = MotionClips.reconcileParameters(listOf(restored), listOf(parameter.copy(max = .5f))).single()
        assertEquals(.5f, changed.curves.single().keys.last().value)
        assertEquals(0f, changed.curves.single().keys.first().outHandle.y)
        assertEquals(changed, MotionClips.reconcileParameters(listOf(changed), listOf(parameter.copy(max = .5f))).single())
        val renamed = ModelSidecars.withIdRenamed(RigEditOverlay.Empty.copy(motionClips = listOf(original)),
            "parameter", "ParamBreath", "Breathing").motionClips.single()
        assertEquals(setOf("Breathing"), renamed.capturedRanges.keys)
        assertTrue(MotionClips.withoutParameter(listOf(renamed), "Breathing").single().capturedRanges.isEmpty())
        assertTrue(MotionClips.reconcileParameters(listOf(restored), emptyList()).single().capturedRanges.isEmpty())
    }

    @Test fun newFileMetadataUsesANewerClipsSchemaAndPersistsInTheWorkingStore() = runBlocking {
        val project = SyntheticProject(temp, 1, 8, 1)
        val before = project.tree.head().snapshot
        val ordinary = MotionClip("motion", "Original")
        val clip = ordinary.copy(fileStem = "modifier_6d31", capturedRanges = mapOf("ParamBreath" to MotionParameterRange(0f, 1f)))
        val document = before.copy(rigEdits = before.rigEdits.copy(motionClips = listOf(clip)))
        val revision = WorkspaceRevisions.of(document)
        assertNotEquals(WorkspaceRevisions.of(document.copy(rigEdits = document.rigEdits.copy(motionClips = listOf(ordinary)))), revision)
        project.tree.commit(project.tree.head().node.id, document, revision, revision, "Apply motion", "user")
        project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
        val restored = WorkspaceStore(project.store.root).loadHistory(SyntheticProject.PROJECT)!!.head().snapshot
        assertEquals(clip, restored.rigEdits.motionClips.single())
        assertEquals(revision, WorkspaceRevisions.of(restored))
        val archive = temp.resolve("clips-metadata.psd2live")
        val repository = ProjectRepository(writeHeadCache = false)
        repository.save(ProjectSaveCapture(SyntheticProject.PROJECT, project.tree.state(), JsonObject(emptyMap()), null, project.store), archive)
        repository.open(archive, io.github.psd2live.project.LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
            assertEquals(clip, opened.history.head().snapshot.rigEdits.motionClips.single())
        }
    }
}
