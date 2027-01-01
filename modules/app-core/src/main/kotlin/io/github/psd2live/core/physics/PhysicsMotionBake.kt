/** Simulates exported physics across a motion clip and bakes driven parameters into keyframes. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.ceil

/** Follow a single pass of a motion with the model's exported physics, then key its driven parameters. */
object PhysicsMotionBake {
    fun curves(
        source: MotionClip,
        groups: List<RigPhysicsEdit>,
        parameters: List<Parameter>,
        physicsFps: Int,
        fps: Int,
        times: FloatArray,
        checkpoint: () -> Unit,
    ): List<MotionCurve> {
        require(groups.isNotEmpty()) { "Enable at least one physics group before baking a motion" }
        val outputs = groups.flatMap { it.outputs }.map { it.parameter }.distinct()
        val sourceCurves = source.curves.filterNot { it.parameterId in outputs }
        require(sourceCurves.size + outputs.size <= 256) { "A motion may contain at most 256 curves" }
        val touched = groups.flatMap { it.parameters }.toSet()
        val relevant = parameters.filter { it.id.raw in touched }
        val driving = source.curves.filter { it.parameterId in touched }
        val ranges = PhysicsEngine.ranges(RigIrMapper.parametersToIr(relevant))
        val engine = PhysicsEngine(groups, ranges, physicsFps.toFloat())
        val keys = outputs.associateWith { ArrayList<MotionKey>(times.size) }

        fun inputs(time: Float): Map<String, Float> = boundedPreviewPose(
            driving.associate { ParameterId(it.parameterId) to MotionClips.sample(it, time) }, relevant,
        ).mapKeys { it.key.raw }

        fun capture(time: Float, values: Map<String, Float>) {
            for ((id, track) in keys) {
                val range = ranges.getValue(id)
                val value = requireNotNull(values[id]) { "Physics did not produce an output for $id" }
                track += MotionKey(time, value.coerceIn(range.min, range.max), MotionInterpolation.LINEAR)
            }
        }

        // The animation key rate controls the output density. The solver still sees the drive between
        // those keys even when the artist picks a low output rate.
        val solverRate = maxOf(60, physicsFps)
        val frameStep = 1f / fps
        checkpoint()
        capture(0f, engine.settle(inputs(0f), cancelled = { checkpoint(); false }))
        for (frame in 1 until times.size) {
            val time = times[frame]
            val previous = times[frame - 1]
            // Subtracting two float timestamps can put a nominal step below the solver's fixed step.
            val span = if (frame < times.lastIndex || time == frame.toFloat() / fps) frameStep else time - previous
            val steps = ceil(span.toDouble() * solverRate - 1e-4).toInt().coerceAtLeast(1)
            val dt = span / steps
            var out = emptyMap<String, Float>()
            for (step in 1..steps) {
                checkpoint()
                val at = if (step == steps) time else previous + step * dt
                out = engine.step(inputs(at), dt)
            }
            capture(time, out)
        }
        return sourceCurves + keys.map { (id, track) -> MotionCurve(id, track) }
    }
}
