/** Samples world-space mesh and deformer trajectories across a motion clip. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.*

/**
 * Where an object goes through a motion, frame by frame (Cubism's locus of tracks): the centre of the chosen meshes,
 * or a deformer's pivot (rotation) or middle (warp), in world coordinates. The motion is played over [base] the way the
 * editor plays it - frozen tracks held, repeating parameters wrapped - without physics or tracking.
 */
object MotionTrajectory {
	class Track(val times: FloatArray, val points: FloatArray) {
		val size: Int get() = times.size

		/** The sample nearest [time]. */
		fun indexAt(time: Float): Int = times.indices.minByOrNull { kotlin.math.abs(times[it] - time) } ?: 0
	}

	const val MAX_SAMPLES = 241

	/** What a trajectory evaluates: the chosen meshes and a deformer probe, alone. Built once per model and selection. */
	class Probes constructor(val parameters: List<Parameter>, val ids: List<DrawableId>, val model: PuppetModel) {
		val evaluator = RigDeformationEvaluator()
	}

	fun probes(puppet: PuppetModel, drawableIds: Set<String>, deformerId: String?): Probes? {
		val probes = puppet.drawables.filter { it.id.raw in drawableIds }.toMutableList()
		puppet.deformers.firstOrNull { it.id.raw == deformerId }?.let { deformer ->
			// A probe point under the deformer: its pivot is the local origin, a warp's middle is (0.5, 0.5).
			val point = if (deformer is Deformer.Warp) floatArrayOf(0.5f, 0.5f) else floatArrayOf(0f, 0f)
			probes += Drawable(DrawableId("__trajectory_${deformer.id.raw}"), deformer.name, deformer.id, BlendMode.Normal, emptyList(),
				DrawableMesh(point, FloatArray(point.size), intArrayOf()), null)
		}
		if (probes.isEmpty()) return null
		return Probes(puppet.parameters, probes.map { it.id }, puppet.copy(drawables = probes, glues = emptyList()).withDerivedRenderRoot())
	}

	fun sample(
		puppet: PuppetModel,
		clip: MotionClip,
		drawableIds: Set<String>,
		deformerId: String?,
		base: Map<ParameterId, Float>,
		frozen: Map<ParameterId, Float> = emptyMap(),
		cancelled: () -> Boolean = { false },
	): Track? = probes(puppet, drawableIds, deformerId)?.let { sample(it, clip, base, frozen, emptySet(), cancelled) }

	/** The track of [probes] through [clip]; a [locked] parameter keeps its [base] value, as the editor plays it. */
	fun sample(
		probes: Probes,
		clip: MotionClip,
		base: Map<ParameterId, Float>,
		frozen: Map<ParameterId, Float> = emptyMap(),
		locked: Set<ParameterId> = emptySet(),
		cancelled: () -> Boolean = { false },
	): Track? = synchronized(probes) {
		val count = (kotlin.math.ceil(clip.duration * clip.fps).toInt() + 1).coerceIn(2, MAX_SAMPLES)
		val times = FloatArray(count) { clip.duration * it / (count - 1) }
		val points = FloatArray(count * 2)
		for (i in 0 until count) {
			if (cancelled()) return null
			val motion = (MotionClips.sampleAll(clip, times[i].toDouble(), loop = false) + frozen).filterKeys { it !in locked }
			val world = probes.evaluator.evaluate(probes.model, boundedPreviewPose(base + motion, probes.parameters)).worldPositions
			var x = 0.0
			var y = 0.0
			var n = 0
			for (probe in probes.ids) {
				val positions = world[probe] ?: continue
				for (v in 0 until positions.size / 2) { x += positions[v * 2]; y += positions[v * 2 + 1]; n++ }
			}
			// A hidden object at this frame keeps the last place it was seen.
			if (n == 0) {
				if (i > 0) { points[i * 2] = points[i * 2 - 2]; points[i * 2 + 1] = points[i * 2 - 1] }
				continue
			}
			points[i * 2] = (x / n).toFloat()
			points[i * 2 + 1] = (y / n).toFloat()
		}
		Track(times, points)
	}
}
