/** Snaps parameter pose values to their nearest existing keyform stops within evaluator tolerance. */
package io.github.psd2live.core

import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.ParameterId
import kotlin.math.abs

/** Evaluator tolerance and first-key tie breaking are shared by gesture and agent preparation. */
fun nearestKeyPose(axes: List<KeyformAxis>, pose: Map<ParameterId, Float>, defaults: Map<ParameterId, Float>): Map<ParameterId, Float> =
    buildMap {
        for ((parameter, tracks) in axes.groupBy { it.parameterId }) {
            val current = pose[parameter] ?: defaults[parameter] ?: continue
            val keys = tracks.flatMap { it.keys.toList() }.distinct().sorted()
            if (keys.isEmpty() || keys.any { abs(it - current) < EPS_KEY }) continue
            put(parameter, keys.minBy { abs(it - current) })
        }
    }
