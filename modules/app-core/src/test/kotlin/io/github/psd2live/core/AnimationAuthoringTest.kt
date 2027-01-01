/**
 * Verifies animation authoring, template retargeting, deferred motion tracks, and Cubism JSON normalization.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.Curve
import io.github.psd2live.format.model.Parameter as IrParameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.Cubism3Json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AnimationAuthoringTest {
    private val head = Parameter(ParameterId("head"), "Head", -30f, 30f, 0f)
    private val eye = Parameter(ParameterId("eye"), "Eye", 0f, 1f, 1f)

    @Test fun mapsMultipleTargetsAndRecordsOnlyTheOperatedParameters() {
        val parameters = listOf(head, eye, head.copy(id = ParameterId("unused")))
        val controller = ParameterController(
            listOf(ParameterControlTarget("head", -10f, 0f, 30f)),
            listOf(ParameterControlTarget("eye", 1f, 1f, 0f)),
        )
        assertEquals(mapOf(head.id to -5f, eye.id to .5f), controller.pose(-.5f, .5f, parameters))
        val take = ParameterMotionRecording(parameters, 30)
        take.sample(0f, controller.pose(0f, 0f, parameters))
        take.sample(.5f, controller.pose(-.5f, .5f, parameters))
        assertFailsWith<IllegalArgumentException> { take.sample(.6f, mapOf(eye.id to 2f, head.id to 4f)) }
        take.sample(.8f, mapOf(head.id to 10f))
        take.sample(.81f, mapOf(head.id to 15f))
        val clip = take.finish("recorded", "Recorded", 1f)
        assertEquals(setOf("head", "eye"), clip.curves.map { it.parameterId }.toSet())
        assertEquals(0f, MotionClips.sample(clip.curve("head")!!, .4f))
        assertEquals(-5f, MotionClips.sample(clip.curve("head")!!, .5f))
        assertEquals(15f, MotionClips.sample(clip.curve("head")!!, .8f))
        assertEquals(.5f, MotionClips.sample(clip.curve("eye")!!, 1f))
    }

    @Test fun roundTripsAndRetargetsTemplatesAroundTheNeutralValue() {
        val source = MotionClip("source", "Pose", duration = 1f, curves = listOf(
            MotionCurve("head", listOf(MotionKey(0f, -30f), MotionKey(.5f, 0f, outHandle = MotionHandle(.33f, 15f)), MotionKey(1f, 30f))),
        ), events = listOf(MotionEvent(.5f, "turn")))
        val template = MotionTemplate.fromJson(MotionTemplate.capture(source, listOf(head)).toJson())
        val target = Parameter(ParameterId("neck"), "Neck", -5f, 40f, 10f)
        val instance = template.instantiate("copy", "Copy", listOf(target), mapOf("head" to "neck"))
        assertEquals(listOf(-5f, 10f, 40f), instance.curves.single().keys.map { it.value })
        assertEquals(15f, instance.curves.single().keys[1].outHandle.y)
        assertEquals(source.events, instance.events)
        assertEquals(source.curves, template.instantiate("same", "Same", listOf(head)).curves)
        assertFailsWith<IllegalArgumentException> { template.instantiate("missing", "Missing", listOf(target)) }
    }

    @Test fun repeatingTemplatesPreserveRevolutionsAndCantTurnIntoClampedCurves() {
        val angle = head.copy(min = 0f, max = 360f, repeat = true)
        val keys = listOf(linearKey(0f, 0f), linearKey(1f, 540f))
        val source = MotionClip("spin", "Spin", duration = 1f, curves = listOf(MotionCurve("head", keys)))
        val template = MotionTemplate.capture(source, listOf(angle))
        val target = angle.copy(max = 720f)
        assertEquals(1080f, template.instantiate("scaled", "Scaled", listOf(target)).curves.single().keys.last().value)
        assertFailsWith<IllegalArgumentException> { template.instantiate("clamped", "Clamped", listOf(target.copy(repeat = false))) }
    }

    @Test fun restoresGeneratedParameterTracksAfterModifierEvaluation() {
        val authored = IrParameter("head", "Head", -30f, 30f, 0f)
        val generated = IrParameter("eye", "Eye", 0f, 1f, 1f)
        val evaluatedCurve = Curve("head", 0f, -5f, emptyList())
        val evaluatedClip = Clip("mixed", "Mixed", "Mixed", "mixed", 2f, 30f, false, curves = listOf(evaluatedCurve))
        val removed = evaluatedClip.copy(id = "removed", file = "removed")
        val input = RigIR(Canvas(1f, 1f), listOf(authored), clips = listOf(evaluatedClip, removed))
        val output = input.copy(parameters = input.parameters + generated, clips = listOf(evaluatedClip))
        val eyeCurve = MotionCurve("eye", listOf(linearKey(0f, .5f)))
        val mixed = MotionClip("mixed", "Mixed", curves = listOf(MotionCurve("head", listOf(linearKey(0f, 0f))), eyeCurve))
        val onlyGenerated = MotionClip("new", "Mixed", curves = listOf(eyeCurve))
        val overlay = RigEditOverlay(modifierStack = RigModifierStack().toJson(), motionClips = listOf(
            mixed, onlyGenerated, mixed.copy(id = "removed"), onlyGenerated.copy(id = "disabled", enabled = false),
        ))
        val final = RigIrCompiler.completeDeferredMotionTracks(input, output, listOf(head, eye), PipelineConfig(rigEdits = overlay))
        assertEquals(listOf("mixed", "new"), final.clips.map { it.id })
        assertEquals(listOf("mixed", "mixed2"), final.clips.map { it.file })
        assertEquals(listOf(evaluatedCurve, MotionGenerator.curve(eyeCurve)), final.clips.first().curves)
        assertEquals(listOf(MotionGenerator.curve(eyeCurve)), final.clips.last().curves)
    }

    @Test fun deferredMotionTracksPreserveAuthoredClipOrderBeforeModifierClipsAndCurveOrder() {
        val authored = IrParameter("head", "Head", -30f, 30f, 0f)
        val generated = IrParameter("eye", "Eye", 0f, 1f, 1f)
        val evaluatedCurve = Curve("head", 0f, -5f, emptyList())
        val evaluatedClip = Clip("second", "Second", "Second", "second", 2f, 30f, false, curves = listOf(evaluatedCurve))
        val modifierClip = Clip("mod_idle", "Idle", "Idle", "idle", 2f, 30f, true, curves = listOf(evaluatedCurve))
        val input = RigIR(Canvas(1f, 1f), listOf(authored), clips = listOf(evaluatedClip))
        val output = input.copy(parameters = input.parameters + generated, clips = listOf(evaluatedClip, modifierClip))
        val eyeCurve = MotionCurve("eye", listOf(linearKey(0f, .5f)))
        val firstGeneratedOnly = MotionClip("first", "First", curves = listOf(eyeCurve))
        val secondMixed = MotionClip("second", "Second", curves = listOf(eyeCurve, MotionCurve("head", listOf(linearKey(0f, 0f)))))
        val stack = RigModifierStack().add("motion", 1, listOf(io.github.psd2live.core.modifier.ModifierTarget("mesh", "m")),
            MotionClips.toJson(MotionClip("mod_idle", "Idle")), id = "m1", outputAliases = mapOf("motion" to "mod_idle"))
        val overlay = RigEditOverlay(modifierStack = stack.toJson(), motionClips = listOf(firstGeneratedOnly, secondMixed))
        val final = RigIrCompiler.completeDeferredMotionTracks(input, output, listOf(head, eye), PipelineConfig(rigEdits = overlay))
        assertEquals(listOf("first", "second", "mod_idle"), final.clips.map { it.id })
        assertEquals(listOf("eye", "head"), final.clips[1].curves.map { it.parameter })
    }

    @Test fun cubismDecimalNormalizationPreservesCurveIdsAndEvents() {
        val id = "modifier:m6:636861696e2d706172616d65746572"
        val text = Cubism3Json.normalize("""{"Id":"$id","Event":"2E+2","Next":-2E+2,"Small":1e-7,"Plain":0.0000001}""")
        val json = Json.parseToJsonElement(text).jsonObject
        assertEquals(id, json.getValue("Id").jsonPrimitive.content)
        assertEquals("2E+2", json.getValue("Event").jsonPrimitive.content)
        assertEquals("-200", json.getValue("Next").jsonPrimitive.content)
        assertEquals("0.0000001", json.getValue("Small").jsonPrimitive.content)
        assertEquals("0.0000001", json.getValue("Plain").jsonPrimitive.content)
    }

    @Test fun rejectsDuplicateTargetsAndOutOfRangeControllerSettings() {
        assertFailsWith<IllegalArgumentException> {
            val target = ParameterControlTarget("head", -30f, 0f, 30f)
            ParameterController(listOf(target), listOf(target))
        }
        assertFailsWith<IllegalArgumentException> {
            ParameterController(listOf(ParameterControlTarget("head", -31f, 0f, 30f))).pose(0f, 0f, listOf(head))
        }
        assertTrue(ParameterController(listOf(ParameterControlTarget("head", 30f, 0f, -30f))).pose(-1f, 0f, listOf(head)).getValue(head.id) > 0f)
    }
}
