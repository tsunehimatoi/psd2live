/**
 * Verifies physics motion baking and stereo PCM audio lip-sync envelope baking.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.application.WorkspaceMotionBakeOperations
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.test.*
import io.github.psd2live.rig.model.RigIrMapper

class AnimationBakeTest {
    @TempDir lateinit var temp: Path

    @Test fun physicsSettlesAtTheWrappedInitialPoseAndBakesASinglePassWithABoundedTail() {
        val head = Parameter(ParameterId("head"), "Head", 0f, 360f, 180f, repeat = true)
        val hair = Parameter(ParameterId("hair"), "Hair", -.35f, .35f, 0f)
        val parameters = listOf(head, hair)
        val group = RigPhysicsEdit("strand", "Strand", listOf(PhysicsInput("head", type = PhysicsSourceType.ANGLE)),
            listOf(PhysicsOutput("hair", scale = 3f)))
        val driver = MotionCurveMath.linear("head", listOf(0f to 450f, .15f to 630f, .5f to 660f))
        val source = MotionClip("turn", "Turn", loop = true, duration = .5f, curves = listOf(driver),
            events = listOf(MotionEvent(.15f, "pose")))
        val times = WorkspaceMotionBakeOperations.sampleTimes(.625f, 20)
        val baked = PhysicsMotionBake.curves(source, listOf(group), parameters, 60, 20, times) {}
        assertEquals(driver, baked.single { it.parameterId == "head" })
        assertEquals(baked, PhysicsMotionBake.curves(source.copy(loop = false), listOf(group), parameters, 60, 20, times) {})
        val keys = baked.single { it.parameterId == "hair" }.keys
        assertEquals(0f, keys.first().time)
        assertEquals(.625f, keys.last().time)
        assertTrue(keys.all { it.value in hair.min..hair.max })
        assertTrue(keys.maxOf { it.value } - keys.minOf { it.value } > .1f)

        val engine = PhysicsEngine(listOf(group), PhysicsEngine.ranges(RigIrMapper.parametersToIr(parameters)), 60f)
        val initial = engine.settle(mapOf("head" to 90f)).getValue("hair")
        assertTrue(kotlin.math.abs(initial) > .05f)
        assertEquals(initial, keys.first().value)
        for ((prior, key) in keys.zipWithNext()) {
            val steps = if (key.time == .625f) 2 else 3
            val dt = if (key.time == .625f) (.625f - prior.time) / steps else 1f / 60f
            var expected = 0f
            for (step in 1..steps) {
                val time = if (step == steps) key.time else prior.time + step * dt
                val angle = MotionClips.sample(driver, time) % 360f
                expected = engine.step(mapOf("head" to angle), dt).getValue("hair")
            }
            assertEquals(expected, key.value, 1e-5f)
        }
        assertFailsWith<IllegalArgumentException> {
            PhysicsMotionBake.curves(source, emptyList(), parameters, 60, 20, times) {}
        }
    }

    @Test fun sameFrequencyMatchesExactFixedSolverSteps() {
        val parameters = listOf(
            Parameter(ParameterId("head"), "Head", -30f, 30f, 0f),
            Parameter(ParameterId("hair"), "Hair", -1f, 1f, 0f),
        )
        val group = RigPhysicsEdit("strand", "Strand", listOf(PhysicsInput("head")),
            listOf(PhysicsOutput("hair", scale = 3f)))
        val driver = MotionCurveMath.linear("head", listOf(0f to 0f, .25f to 30f, 1f to -20f))
        val source = MotionClip("turn", "Turn", loop = true, duration = 1f, curves = listOf(driver))
        val times = WorkspaceMotionBakeOperations.sampleTimes(1.5f, 60)
        val keys = PhysicsMotionBake.curves(source, listOf(group), parameters, 60, 60, times) {}
            .single { it.parameterId == "hair" }.keys
        val engine = PhysicsEngine(listOf(group), PhysicsEngine.ranges(RigIrMapper.parametersToIr(parameters)), 60f)
        assertEquals(engine.settle(mapOf("head" to 0f)).getValue("hair"), keys.first().value)
        for (frame in 1..90) {
            val time = frame / 60f
            val expected = engine.step(mapOf("head" to MotionClips.sample(driver, time)), 1f / 60f).getValue("hair")
            assertEquals(time, keys[frame].time)
            assertEquals(expected, keys[frame].value, 1e-5f)
        }
    }

    @Test fun stereoPcmKeepsItsExactDurationAndClosedEndpoints() {
        val frames = 1250
        val format = AudioFormat(8000f, 16, 2, true, false)
        val bytes = ByteBuffer.allocate(frames * format.frameSize).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            val amplitude = if (frame in 400 until 800) 8192 else 0
            bytes.putShort(amplitude.toShort()).putShort((-amplitude).toShort())
        }
        val path = temp.resolve("mouth.wav")
        AudioInputStream(ByteArrayInputStream(bytes.array()), format, frames.toLong()).use {
            AudioSystem.write(it, AudioFileFormat.Type.WAVE, path.toFile())
        }
        val envelope = AudioLipSyncBake.analyze(path, -42f, { WorkspaceMotionBakeOperations.sampleTimes(it, 20) }, {})
        val mouth = Parameter(ParameterId("mouth"), "Opening", -1f, 1f, -1f)
        val keys = AudioLipSyncBake.curves(envelope, mouth, -1f, 1f, emptyList(), emptyMap()).single().keys
        assertEquals(frames / 8000f, envelope.duration)
        assertEquals(listOf(0f, .05f, .10f, .15f, envelope.duration), keys.map { it.time })
        assertEquals(-1f, keys.first().value)
        assertTrue(keys[1].value > .75f && keys[2].value > .75f)
        assertEquals(-1f, keys[3].value)
        assertEquals(-1f, keys.last().value)
        assertFailsWith<IllegalArgumentException> {
            AudioLipSyncBake.curves(envelope, mouth.copy(repeat = true), -1f, 1f, emptyList(), emptyMap())
        }
    }
}
