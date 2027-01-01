/** Resolves the effective parameter coordinate for deformation tools from axes and selection. */
package io.github.psd2live.core
import io.github.psd2live.document.ParameterKind

import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.rig.model.*
import kotlin.math.abs

/** Existing axes and the panel's selected inputs address the same pose for every deformation tool. */
fun canvasDeformationCoordinate(
    model: PuppetModel,
    axes: List<KeyformAxis>,
    pose: Map<String, Float>,
    selected: List<String>,
): Map<String, Float> = buildMap {
    val parameters = model.parameters.associateBy { it.id.raw }
    for (id in axes.map { it.parameterId.raw } + selected) {
        val p = parameters[id] ?: continue
        if (p.kind == ParameterKind.NORMAL) put(id, pose[id] ?: p.default)
    }
    val active = model.parameters.filter { it.kind == ParameterKind.BLEND_SHAPE && abs(pose[it.id.raw] ?: it.default) >= EPS_KEY }
    val chosen = active.firstOrNull { it.id.raw in selected } ?: active.singleOrNull()
    chosen?.let { put(it.id.raw, pose[it.id.raw] ?: it.default) }
}
