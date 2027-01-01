/**
 * Verifies generated parameter key edits (mouth and eye ranges) persist across modifier stacks, undo/redo, and reopen.
 */
package io.github.psd2live.scenario

import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspacePresetInitialize
import io.github.psd2live.application.WorkspacePresetInitialization
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.core.ParameterKeyEdits
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.ui.ParameterKeyOwner
import io.github.psd2live.ui.parameterKeyMarks
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class GeneratedParameterKeysScenario {
    @TempDir lateinit var temp: Path

    @Test fun globalMouthKeysEditAllWritersAndSurviveUndoAndReopen() {
        val (prepared, choices) = WorkspacePresetInitialize.prepare(Characters.closedMouthHead(), WorkspaceInitialModifiers.RECOMMENDED)
        // Keep separate base/outline/capture entries, as in the reported PSD's preset stack.
        val initialized = WorkspacePresetInitialization.prepare(prepared, WorkspaceRasterWork.Direct, requireNotNull(choices),
            requestedVersions = mapOf("mouth/fitted" to 1)).first
        Studio.run(temp, initialized, setOf(Studio.Check.REPLAY)) {
            val original = now
            val parameter = ParameterId("ParamMouthOpenY")
            val definition = puppet.parameters.single { it.id == parameter }
            fun keys() = puppet.parameterKeyMarks().getValue(parameter).gridKeys
            assertEquals(listOf(0f, .05f, .25f, .5f, 1f), keys())
            fun change(action: String, value: Float, from: Float? = null) {
                val command = mapOf("op" to "parameter_keys", "parameter" to parameter.raw, "action" to action,
                    "values" to listOf(value)) + (from?.let { mapOf("from" to it) } ?: emptyMap())
                // The Parameter Properties dialog submits the definition and key edits as one batch.
                edits("$action mouth key $value",
                    "parameter_update" to req("parameter_id" to parameter.raw, "name" to definition.name,
                        "min" to definition.min, "max" to definition.max, "default" to definition.default),
                    "keyform_apply" to req("changes" to listOf(command)))
                assertEquals(definition, puppet.parameters.single { it.id == parameter }.copy(keys = definition.keys))
            }
            change("delete", .05f)
            assertEquals(listOf(0f, .25f, .5f, 1f), keys())
            change("delete", .25f)
            assertEquals(listOf(0f, .5f, 1f), keys())
            change("move", .6f, .5f)
            assertEquals(listOf(0f, .6f, 1f), keys())
            change("add", .3f)
            assertEquals(listOf(0f, .3f, .6f, 1f), keys())
            val edited = now
            val expected = RigIrCompiler.compile(edited.model)
            checkout("undo mouth key changes", original.historyHead)
            assertEquals(listOf(0f, .05f, .25f, .5f, 1f), keys())
            checkout("redo mouth key changes", edited.historyHead)
            assertEquals(expected, RigIrCompiler.compile(now.model))
            reopen()
            assertEquals(listOf(0f, .3f, .6f, 1f), keys())
            assertEquals(expected, RigIrCompiler.compile(now.model))
            val stack = RigModifierStack.fromJson(requireNotNull(now.document.rigEdits.modifierStack))
            assertTrue(stack.instances.isNotEmpty())
            val owner = stack.overrides.keys.single()
            val providers = stack.overrides.getValue(owner).first().getValue("providers").jsonArray.map { it.jsonPrimitive.content }
            assertTrue(providers.isNotEmpty())
            val previousWriter = stack.instances.indexOfFirst { it.id == providers.last() }
            assertFailsWith<IllegalArgumentException> {
                RigModifierAlgorithms.evaluator().validateOrder(stack.move(owner, previousWriter))
            }
        }
    }

    @Test fun movedEyeKeyIntermediateAddKeyAndIrisWideRangeDeformationWorkEndToEnd() {
        val eyed = Characters.eyed().let { it.copy(rigEdits = it.rigEdits.copy(modifierStack = RigModifierStack().toJson())) }
        val (prepared, choices) = WorkspacePresetInitialize.prepare(eyed, WorkspaceInitialModifiers.RECOMMENDED)
        val initialized = WorkspacePresetInitialization.prepare(prepared, WorkspaceRasterWork.Direct, requireNotNull(choices)).first
        Studio.run(temp, initialized, setOf(Studio.Check.REPLAY)) {
            val evaluator = RigDeformationEvaluator()
            val openL = ParameterId("ParamEyeLOpen")
            val openR = ParameterId("ParamEyeROpen")
            val lashL = now.model.rig.ownLayerIdByDrawableId.entries.first { it.value == "lash_l" }.key
            val lashR = now.model.rig.ownLayerIdByDrawableId.entries.first { it.value == "lash_r" }.key
            val irisL = now.model.rig.ownLayerIdByDrawableId.entries.first { it.value == "iris_l" }.key
            val whiteL = now.model.rig.ownLayerIdByDrawableId.entries.first { it.value == "white_l" }.key

            val paramL = puppet.parameters.single { it.id == openL }
            val paramR = puppet.parameters.single { it.id == openR }
            assertEquals(2f, paramL.max, "Recommended preset widens ParamEyeLOpen to 0..2")
            assertEquals(2f, paramR.max, "Recommended preset widens ParamEyeROpen to 0..2")

            fun deformVertex(meshId: String, param: ParameterId, value: Float, dx: Float) {
                val defaults = puppet.parameters.associate { it.id.raw to it.default }
                val drawable = puppet.drawables.single { it.id.raw == meshId }
                val key = drawable.geometryGrid?.axes.orEmpty()
                    .associate { it.parameterId.raw to defaults.getValue(it.parameterId.raw) } + (param.raw to value)
                val beforeWorld = evaluator.evaluate(puppet, key.mapKeys { ParameterId(it.key) }).worldPositions.getValue(DrawableId(meshId))
                val points = RigGeometryTools.geometry(puppet, "mesh", meshId, key).points
                val moved = points.copyOf().apply { this[0] += dx }
                edit("deform $meshId at ${param.raw}=$value", "keyform_apply", req("changes" to listOf(mapOf(
                    "op" to "canvas_geometry", "kind" to "mesh", "id" to meshId,
                    "edit_stage" to "auto", "correction_mode" to "delta", "preserve_image" to false,
                    "key" to key, "points" to moved.toList(),
                ))))
                val afterPoints = RigGeometryTools.geometry(puppet, "mesh", meshId, key).points
                assertEquals(moved[0], afterPoints[0], 0.001f, "$meshId must keep vertex edit at ${param.raw}=$value")
                val afterWorld = evaluator.evaluate(puppet, key.mapKeys { ParameterId(it.key) }).worldPositions.getValue(DrawableId(meshId))
                assertTrue(abs(afterWorld[0] - beforeWorld[0]) > 1e-4f, "$meshId world deformation must reflect edit at ${param.raw}=$value")
            }

            // 1. Issue #109 #1: move ParamEyeROpen 1.0 -> 0.6, then deform lash_r at 0.6, then move 0.6 -> 0.7.
            val original = now
            val initialKeysR = puppet.parameterKeyMarks().getValue(openR).gridKeys
            val moveTargetR = 0.62f
            edit("move ParamEyeROpen 1.0 -> $moveTargetR", "keyform_apply", req("changes" to listOf(mapOf(
                "op" to "parameter_keys", "parameter" to openR.raw, "action" to "move",
                "from" to 1f, "values" to listOf(moveTargetR),
            ))))
            val afterMoveKeysR = puppet.parameterKeyMarks().getValue(openR).gridKeys
            val stackAfterMove = RigModifierStack.fromJson(requireNotNull(now.document.rigEdits.modifierStack))
            val issuesAfterMove = now.model.modifierEvaluation?.entries.orEmpty()
                .flatMap { e -> e.overrideIssues.map { "${e.instance.id}(${e.instance.type}): ${it.describe()}" } }
            assertTrue(afterMoveKeysR.any { abs(it - moveTargetR) < 1e-3f },
                "Expected $moveTargetR in $afterMoveKeysR (initial=$initialKeysR, overrides=${stackAfterMove.overrides.keys}, issues=$issuesAfterMove)")
            deformVertex(lashR, openR, moveTargetR, 0.02f)
            val sculptedAtMoved = RigGeometryTools.geometry(puppet, "mesh", lashR,
                puppet.drawables.single { it.id.raw == lashR }.geometryGrid!!.axes.associate {
                    it.parameterId.raw to (if (it.parameterId == openR) moveTargetR else puppet.parameters.single { p -> p.id == it.parameterId }.default)
                }).points
            edit("move ParamEyeROpen $moveTargetR -> 0.72", "keyform_apply", req("changes" to listOf(mapOf(
                "op" to "parameter_keys", "parameter" to openR.raw, "action" to "move",
                "from" to moveTargetR, "values" to listOf(0.72f),
            ))))
            val sculptedAt072 = RigGeometryTools.geometry(puppet, "mesh", lashR,
                puppet.drawables.single { it.id.raw == lashR }.geometryGrid!!.axes.associate {
                    it.parameterId.raw to (if (it.parameterId == openR) 0.72f else puppet.parameters.single { p -> p.id == it.parameterId }.default)
                }).points
            assertEquals(sculptedAtMoved[0], sculptedAt072[0], 0.001f, "Moving a sculpted keypoint must carry the sculpt with it")

            // 2. Issue #109 #2 + User Bug 1: manually add stop 0.45, edit at 0.45, then add-key deform at 0.55.
            edit("add manual ParamEyeLOpen key 0.45", "keyform_apply", req("changes" to listOf(mapOf(
                "op" to "parameter_keys", "parameter" to openL.raw, "action" to "add",
                "values" to listOf(0.45f),
            ))))
            deformVertex(lashL, openL, 0.45f, 0.02f)
            deformVertex(lashL, openL, 0.55f, -0.02f)
            val globalMarksL = puppet.parameterKeyMarks().getValue(openL).gridKeys
            val ownerMarksL = puppet.parameterKeyMarks(ParameterKeyOwner("mesh", lashL)).getValue(openL).gridKeys
            assertTrue(globalMarksL.any { abs(it - 0.45f) < 1e-3f }, "Manual stop 0.45 must appear on parameter track")
            assertTrue(ownerMarksL.any { abs(it - 0.45f) < 1e-3f }, "Manual stop 0.45 must highlight for edited mesh")
            assertTrue(globalMarksL.any { abs(it - 0.55f) < 1e-3f }, "Add-key stop 0.55 must appear on parameter track even when parameter.keys is explicit")
            assertTrue(ownerMarksL.any { abs(it - 0.55f) < 1e-3f }, "Add-key stop 0.55 must highlight for edited mesh")
            assertTrue(ParameterKeyEdits.pointValues(puppet, openL).any { abs(it - 0.55f) < 1e-3f })

            // 3. User Bug 2: deform iris_l (initially unbound to ParamEyeLOpen) on ParamEyeLOpen (0..2).
            assertTrue(puppet.drawables.single { it.id.raw == irisL }.geometryGrid?.axes.orEmpty().none { it.parameterId == openL })
            deformVertex(irisL, openL, 1f, 0.02f)
            val irisOpenAxis = requireNotNull(puppet.drawables.single { it.id.raw == irisL }.geometryGrid?.axes?.firstOrNull { it.parameterId == openL })
            assertEquals(0f, irisOpenAxis.keys.first(), 1e-4f, "Iris ParamEyeLOpen axis must start at 0")
            assertEquals(2f, irisOpenAxis.keys.last(), 1e-4f, "Iris ParamEyeLOpen axis must cover the widened 0..2 range, not stop at 1")
            for (v in listOf(0f, 0.5f, 1f, 1.3f, 1.5f, 2f)) {
                val evaluated = evaluator.evaluate(puppet, mapOf(openL to v))
                assertTrue(DrawableId(irisL) in evaluated.worldPositions, "Iris must remain visible at ParamEyeLOpen=$v")
                assertTrue(DrawableId(whiteL) in evaluated.worldPositions, "Eye white mask must remain visible at ParamEyeLOpen=$v")
            }
            deformVertex(irisL, openL, 1.5f, -0.015f)

            val edited = now
            val expectedIr = RigIrCompiler.compile(edited.model)
            checkout("undo eye keyform edits", original.historyHead)
            checkout("redo eye keyform edits", edited.historyHead)
            assertEquals(expectedIr, RigIrCompiler.compile(now.model))
            reopen()
            assertEquals(expectedIr, RigIrCompiler.compile(now.model))
        }
    }
}
