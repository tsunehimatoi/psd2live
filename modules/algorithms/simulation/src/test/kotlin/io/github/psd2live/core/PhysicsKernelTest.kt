/**
 * Verifies [PhysicsKernel] matches [PhysicsEngine] bit-for-bit across multi-segment, Y-input, and multi-writer setups.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.*
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PhysicsKernelTest {
    @Test fun multipleSegmentsMatchTheEngineAcrossInterpolatedStepsAndResets() {
        val ranges = listOf("tilt", "drag", "middle", "tip").associateWith { PhysicsEngine.Range(-30f, 30f, 0f) }
        val rule = RigPhysicsEdit(
            "chain", "Chain",
            inputs = listOf(PhysicsInput("tilt"), PhysicsInput("drag", type = PhysicsSourceType.X)),
            outputs = listOf(PhysicsOutput("middle", 2, 3f), PhysicsOutput("tip", 3, 2f)),
            segments = List(3) { PhysicsSegment(10f - it, .8f, .9f, 1.2f) },
        )
        val engine = PhysicsEngine(listOf(rule), ranges)
        val kernel = PhysicsKernel(listOf(rule), ranges)
        val out = FloatArray(kernel.outputs.size)
        repeat(360) { frame ->
            if (frame % 120 == 0) {
                engine.reset()
                kernel.reset()
            }
            val pose = mapOf("tilt" to 20f * sin(frame * .07f), "drag" to 16f * sin(frame * .11f))
            val values = FloatArray(kernel.parameters.size) { pose[kernel.parameters[it]] ?: kernel.defaults[it] }
            val dt = if (frame % 3 == 0) 1f / 120f else 1f / 45f
            val expected = engine.step(pose, dt)
            assertTrue(kernel.step(values, dt, out))
            for (i in out.indices) assertEquals(expected.getValue(kernel.outputs[i]).toRawBits(), out[i].toRawBits(), "frame $frame")
        }
    }

    @Test fun verticalInputsAndMultiWriterOutputsMatchBetweenEngineAndKernel() {
        val ranges = listOf("tilt", "lift", "shared").associateWith { PhysicsEngine.Range(-30f, 30f, 0f) }
        val group1 = RigPhysicsEdit(
            "g1", "Group 1",
            inputs = listOf(PhysicsInput("tilt", 100f, PhysicsSourceType.ANGLE), PhysicsInput("lift", 100f, PhysicsSourceType.Y)),
            outputs = listOf(PhysicsOutput("shared", 1, 5f, 100f, PhysicsSourceType.ANGLE)),
            segments = listOf(PhysicsSegment(10f, 0.85f, 0.9f, 1.3f)),
        )
        val group2 = RigPhysicsEdit(
            "g2", "Group 2",
            inputs = listOf(PhysicsInput("lift", 100f, PhysicsSourceType.Y, reflect = true)),
            outputs = listOf(PhysicsOutput("shared", 1, 5f, 40f, PhysicsSourceType.ANGLE)),
            segments = listOf(PhysicsSegment(8f, 0.8f, 0.85f, 1.1f)),
        )
        val engine = PhysicsEngine(listOf(group1, group2), ranges)
        val kernel = PhysicsKernel(listOf(group1, group2), ranges)
        val out = FloatArray(kernel.outputs.size)
        var maxAbsY = 0f
        repeat(120) { frame ->
            val pose = mapOf("tilt" to 18f * sin(frame * 0.09f), "lift" to 22f * sin(frame * 0.13f))
            val values = FloatArray(kernel.parameters.size) { pose[kernel.parameters[it]] ?: kernel.defaults[it] }
            val expected = engine.step(pose, 1f / 60f)
            assertTrue(kernel.step(values, 1f / 60f, out))
            for (i in out.indices) assertEquals(expected.getValue(kernel.outputs[i]).toRawBits(), out[i].toRawBits(), "frame $frame")
            maxAbsY = maxOf(maxAbsY, kotlin.math.abs(engine.strands[0].y[0]))
        }
        assertTrue(maxAbsY > 1f, "Y input must displace the pendulum root vertically")
    }
}
