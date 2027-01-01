/**
 * Shared simulation target resolution and barycentric triangle hit-testing helpers for canvas tools.
 */
package io.github.psd2live.ui.simulation

import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.ui.CanvasEditor
import kotlin.math.abs

/**
 * Resolves the active simulation body for canvas simulation tools, preferring the explicitly selected
 * simulation, then one targeting the selected layer (optionally matching [preferKind] first).
 */
internal fun resolveActiveSimulation(editor: CanvasEditor, preferKind: SimKind? = null): RigSimEdit? {
	val state = editor.state
	val sims = SimulationCatalog.entries(state.rigEdits)
	if (sims.isEmpty()) return null
	editor.viewModel.selectedSimulationId?.let { id ->
		sims.firstOrNull { it.id == id }?.let { return it }
	}
	val model = state.previewModel
	val layerId = state.selectedLayerId
	if (model != null && layerId != null) {
		val meshIds = model.rig.puppet.drawables
			.filter { (model.rig.ownLayerIdByDrawableId[it.id.raw] ?: it.id.raw) == layerId }
			.mapTo(HashSet()) { it.id.raw }
		if (preferKind != null) {
			sims.firstOrNull { it.kind == preferKind && it.targets.any { m -> m in meshIds } }?.let { return it }
		}
		sims.firstOrNull { it.targets.any { m -> m in meshIds } }?.let { return it }
	}
	return if (preferKind != null) sims.firstOrNull { it.kind == preferKind } ?: sims.first() else sims.first()
}

/** True when world point `(px, py)` lies inside triangle `(a, b, c)` of flat `[x0, y0, ...]` [positions]. */
internal fun pointInTriangle(positions: FloatArray, a: Int, b: Int, c: Int, px: Float, py: Float): Boolean {
	if (maxOf(a, b, c) * 2 + 1 >= positions.size) return false
	val ax = positions[a * 2]; val ay = positions[a * 2 + 1]
	val bx = positions[b * 2]; val by = positions[b * 2 + 1]
	val cx = positions[c * 2]; val cy = positions[c * 2 + 1]
	val v0x = cx - ax; val v0y = cy - ay
	val v1x = bx - ax; val v1y = by - ay
	val v2x = px - ax; val v2y = py - ay
	val dot00 = v0x * v0x + v0y * v0y
	val dot01 = v0x * v1x + v0y * v1y
	val dot02 = v0x * v2x + v0y * v2y
	val dot11 = v1x * v1x + v1y * v1y
	val dot12 = v1x * v2x + v1y * v2y
	val denom = dot00 * dot11 - dot01 * dot01
	if (abs(denom) <= 1e-8f) return false
	val inv = 1f / denom
	val u = (dot11 * dot02 - dot01 * dot12) * inv
	val v = (dot00 * dot12 - dot01 * dot02) * inv
	return u >= -1e-4f && v >= -1e-4f && u + v <= 1.0001f
}
