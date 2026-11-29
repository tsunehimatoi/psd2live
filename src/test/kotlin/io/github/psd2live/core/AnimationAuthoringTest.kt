package io.github.psd2live.core

import org.umamo.runtime.model.Parameter
import org.umamo.runtime.model.ParameterId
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
