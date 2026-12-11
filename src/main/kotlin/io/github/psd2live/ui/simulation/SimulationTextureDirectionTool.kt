package io.github.psd2live.ui.simulation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.core.sim.SimMeshTextureDirections
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimTriangleDirection
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CanvasEditor
import kotlinx.serialization.json.JsonArray
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.hypot

/**
 * Canvas brush tool for painting sparse per-triangle cloth texture directions ([SimTextureDirections]).
 *
 * Interactions:
 * - Drag across a cloth simulation's target mesh(es) to paint grain direction along the stroke tangent.
 * - Hold Alt (or toggle Erase mode) and drag to erase painted directions back to the pin-distance gradient fallback.
 * - Esc during a stroke cancels with zero commit; releasing commits once via `simulation_put` (one history step).
 */
internal class SimulationTextureDirectionTool(private val editor: CanvasEditor) {
	class TargetMesh(
		val drawable: Drawable,
		val mesh: DrawableMesh,
		val positions: FloatArray,
		val topology: String,
		val savedField: SimMeshTextureDirections?,
		val topologyValid: Boolean,
	)

	class Scene(
		val sim: RigSimEdit,
		val puppet: PuppetModel,
		val geometry: RigDeformedGeometry,
		val targets: List<TargetMesh>,
	)

	var brushRadius by mutableStateOf(SimulationTextureDirectionGeometry.DEFAULT_BRUSH_RADIUS)
	var eraseMode by mutableStateOf(false)
	var hoverScreen by mutableStateOf<Offset?>(null)
		private set

	/** Active stroke draft keyed by mesh ID -> triangle index -> direction; null when idle. */
	var draftByMesh by mutableStateOf<Map<String, Map<Int, SimTriangleDirection>>?>(null)
		private set

	private class Stroke(
		val simId: String,
		val scene: Scene,
		val initialByMesh: Map<String, Map<Int, SimTriangleDirection>>,
		val erasing: Boolean,
		var lastWorld: Offset,
		val modifiedMeshes: MutableSet<String> = LinkedHashSet(),
	)

	private var stroke: Stroke? = null

	val dragging: Boolean get() = stroke != null
	val activeErasing: Boolean get() = stroke?.erasing ?: eraseMode

	/** Resolves the active simulation, preferring the selected simulation or a cloth body on the selected layer. */
	fun activeSimulation(): RigSimEdit? {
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
			sims.firstOrNull { it.kind == SimKind.CLOTH && it.targets.any { m -> m in meshIds } }?.let { return it }
			sims.firstOrNull { it.targets.any { m -> m in meshIds } }?.let { return it }
		}
		return sims.firstOrNull { it.kind == SimKind.CLOTH } ?: sims.first()
	}

	fun scene(): Scene? {
		val state = editor.state
		val model = state.previewModel ?: return null
		val sim = activeSimulation() ?: return null
		val geometry = editor.evaluatedGeometry() ?: return null
		val puppet = model.rig.puppet
		val savedByMesh = sim.textureDirections.associateBy { it.mesh }
		val targets = sim.targets.mapNotNull { meshId ->
			val drawable = puppet.drawables.firstOrNull { it.id.raw == meshId } ?: return@mapNotNull null
			val mesh = drawable.mesh?.takeIf { it.indices.size >= 3 } ?: return@mapNotNull null
			val positions = geometry.worldPositions[drawable.id] ?: return@mapNotNull null
			val topology = SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(mesh))
			val saved = savedByMesh[meshId]
			val valid = saved == null || SimulationTextureDirectionGeometry.topologyMatches(saved, mesh)
			TargetMesh(drawable, mesh, positions, topology, saved, valid)
		}
		return Scene(sim, puppet, geometry, targets)
	}

	fun displayedTriangles(scene: Scene, meshId: String): Map<Int, SimTriangleDirection> {
		val draft = draftByMesh?.takeIf { stroke?.simId == scene.sim.id }
		if (draft != null) return draft[meshId].orEmpty()
		val target = scene.targets.firstOrNull { it.drawable.id.raw == meshId } ?: return emptyMap()
		val saved = target.savedField ?: return emptyMap()
		return if (target.topologyValid) saved.triangles.associateBy { it.triangle } else emptyMap()
	}

	fun missing(): String? {
		val state = editor.state
		if (state.previewModel == null) return tr("sim.noModel")
		val sim = activeSimulation() ?: return tr("sim.textureDir.noSimulation")
		if (sim.kind != SimKind.CLOTH) return tr("sim.textureDir.clothOnly")
		val scene = scene() ?: return tr("sim.textureDir.noTargetMesh")
		if (scene.targets.isEmpty()) return tr("sim.textureDir.noTargetMesh")
		return null
	}

	fun hover(pos: Offset) {
		hoverScreen = pos
	}

	fun clearHover() {
		hoverScreen = null
	}

	fun press(pos: Offset, viewport: CanvasViewport, alt: Boolean): Boolean {
		hoverScreen = pos
		val reason = missing()
		if (reason != null) {
			editor.error = reason
			return true
		}
		if (!editor.editable) return true
		val scene = scene() ?: return true
		editor.viewModel.selectedSimulationId = scene.sim.id

		val initial = scene.targets.associate { target ->
			val active = target.savedField?.takeIf { target.topologyValid }?.triangles.orEmpty()
			target.drawable.id.raw to active.associateBy { it.triangle }
		}
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)
		val erasing = eraseMode xor alt
		draftByMesh = initial
		stroke = Stroke(scene.sim.id, scene, initial, erasing, world)
		if (erasing) {
			applySegment(stroke!!, world, world)
		}
		return true
	}

	fun move(pos: Offset, viewport: CanvasViewport) {
		hoverScreen = pos
		val s = stroke ?: return
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)
		val dist = hypot(world.x - s.lastWorld.x, world.y - s.lastWorld.y)
		if (!s.erasing && dist < SimulationTextureDirectionGeometry.MIN_STROKE_WORLD) return
		applySegment(s, s.lastWorld, world)
		s.lastWorld = world
	}

	private fun applySegment(s: Stroke, startWorld: Offset, endWorld: Offset) {
		val currentDraft = draftByMesh ?: return
		val dx = endWorld.x - startWorld.x
		val dy = endWorld.y - startWorld.y
		var updatedAll: MutableMap<String, Map<Int, SimTriangleDirection>>? = null
		for (target in s.scene.targets) {
			val meshId = target.drawable.id.raw
			val touched = SimulationTextureDirectionGeometry.touchedTriangles(
				target.positions, target.mesh.indices, startWorld, endWorld, brushRadius,
			)
			if (touched.isEmpty()) continue
			val beforeMesh = (updatedAll ?: currentDraft)[meshId].orEmpty()
			var nextMesh: MutableMap<Int, SimTriangleDirection>? = null
			for (t in touched) {
				if (s.erasing) {
					if (t in beforeMesh) {
						if (nextMesh == null) nextMesh = LinkedHashMap(beforeMesh)
						nextMesh.remove(t)
					}
				} else {
					val a = target.mesh.indices[t * 3]
					val b = target.mesh.indices[t * 3 + 1]
					val c = target.mesh.indices[t * 3 + 2]
					val dir = SimulationTextureDirectionGeometry.solveTriangleDirection(target.positions, t, a, b, c, dx, dy) ?: continue
					if (beforeMesh[t] != dir) {
						if (nextMesh == null) nextMesh = LinkedHashMap(beforeMesh)
						nextMesh[t] = dir
					}
				}
			}
			if (nextMesh != null) {
				if (updatedAll == null) updatedAll = LinkedHashMap(currentDraft)
				updatedAll[meshId] = nextMesh
				s.modifiedMeshes += meshId
			}
		}
		if (updatedAll != null) {
			draftByMesh = updatedAll
		}
	}

	fun release() {
		val s = stroke ?: return
		val finalDraft = draftByMesh
		stroke = null
		draftByMesh = null
		if (finalDraft == null || s.modifiedMeshes.isEmpty()) return
		val changes = s.modifiedMeshes.mapNotNull { meshId ->
			val next = finalDraft[meshId].orEmpty()
			if (next == s.initialByMesh[meshId].orEmpty()) return@mapNotNull null
			meshId to next
		}.toMap()
		submitPaint(s.scene, changes)
	}

	/** Esc: cancels an in-progress paint/erase stroke with zero document commit. */
	fun cancel(): Boolean {
		if (stroke == null) return false
		stroke = null
		draftByMesh = null
		return true
	}

	fun clearAll() {
		if (!editor.editable) return
		val sim = activeSimulation() ?: return
		if (sim.textureDirections.isEmpty()) return
		editor.viewModel.putSimulationTextureDirections(sim.id, JsonArray(emptyList()))
	}

	fun fillUniform(dx: Float, dy: Float) {
		if (!editor.editable) return
		val scene = scene() ?: return
		if (scene.sim.kind != SimKind.CLOTH || scene.targets.isEmpty()) return
		val changes = scene.targets.mapNotNull { target ->
			val filled = SimulationTextureDirectionGeometry.fillUniform(target.mesh, target.positions, dx, dy)
				?: return rejectOversizedPaint()
			if (filled.isEmpty()) null else target.drawable.id.raw to filled
		}.toMap()
		submitPaint(scene, changes)
	}

	private fun submitPaint(scene: Scene, changes: Map<String, Map<Int, SimTriangleDirection>>) {
		if (changes.isEmpty()) return
		if (!SimulationTextureDirectionGeometry.patchFits(scene.sim.textureDirections, changes.mapValues { it.value.size })) {
			rejectOversizedPaint()
			return
		}
		val patches = scene.targets.mapNotNull { target ->
			val id = target.drawable.id.raw
			changes[id]?.let { SimMeshTextureDirections(id, target.topology, it.values.sortedBy { direction -> direction.triangle }) }
		}
		editor.viewModel.putSimulationTextureDirections(scene.sim.id, SimulationTextureDirectionGeometry.encodePatch(patches))
	}

	private fun rejectOversizedPaint() {
		editor.error = tr("sim.textureDir.limit", SimTextureDirections.MAX_MESHES, SimTextureDirections.MAX_TRIANGLES)
	}

	fun hint(): String {
		missing()?.let { return it }
		return if (activeErasing) tr("sim.textureDir.hintErase") else tr("sim.textureDir.hint")
	}
}
