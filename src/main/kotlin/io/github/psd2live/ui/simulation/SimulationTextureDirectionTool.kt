/**
 * Canvas brush tool for painting and erasing sparse per-triangle cloth texture directions.
 */
package io.github.psd2live.ui.simulation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.core.sim.SimMeshTextureDirections
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimTriangleDirection
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.ui.CanvasEditor
import kotlinx.serialization.json.JsonArray
import java.util.WeakHashMap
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
		val savedTriangles: Map<Int, SimTriangleDirection> = if (topologyValid && savedField != null) {
			savedField.triangles.associateBy { it.triangle }
		} else {
			emptyMap()
		},
	)

	class Scene(
		val sim: RigSimEdit,
		val puppet: PuppetModel,
		val geometry: RigDeformedGeometry,
		val targets: List<TargetMesh>,
	) {
		val targetsByMeshId: Map<String, TargetMesh> = targets.associateBy { it.drawable.id.raw }
	}

	var brushRadius by mutableStateOf(SimulationTextureDirectionGeometry.DEFAULT_BRUSH_RADIUS)
	var eraseMode by mutableStateOf(false)

	@Volatile var hoverScreen: Offset? = null
		private set

	/** Active mutable stroke draft keyed by mesh ID -> triangle index -> direction; null when idle. */
	@Volatile private var mutableDraftByMesh: LinkedHashMap<String, LinkedHashMap<Int, SimTriangleDirection>>? = null

	/** Read-only view of the active stroke draft; null when idle. */
	val draftByMesh: Map<String, Map<Int, SimTriangleDirection>>?
		get() = mutableDraftByMesh

	/** Monotonic live-draw counter bumped on hover/stroke updates without invalidating Compose composition. */
	@Volatile var liveVersion: Long = 0L
		private set

	/** Observed exclusively inside the overlay's draw pass (never composition) so CompositedCanvas & fallback redraw. */
	private val overlayTick = mutableStateOf(0L)

	private var cachedScene: Scene? = null
	private val topologyCache = WeakHashMap<DrawableMesh, String>()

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

	internal fun observeLiveOverlay(): Long = if (!editor.canvasComposited) overlayTick.value else liveVersion

	private fun bumpLive() {
		val next = liveVersion + 1L
		liveVersion = next
		if (!editor.canvasComposited) overlayTick.value = next
		SkiaGpu.requestAllRedraws()
	}

	private fun topologyOf(mesh: DrawableMesh): String =
		topologyCache.getOrPut(mesh) { SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(mesh)) }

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
		val cached = cachedScene
		if (cached != null && cached.sim == sim && cached.puppet === puppet && cached.geometry === geometry) {
			return cached
		}
		val savedByMesh = sim.textureDirections.associateBy { it.mesh }
		val targets = sim.targets.mapNotNull { meshId ->
			val drawable = puppet.drawables.firstOrNull { it.id.raw == meshId } ?: return@mapNotNull null
			val mesh = drawable.mesh?.takeIf { it.indices.size >= 3 } ?: return@mapNotNull null
			val positions = geometry.worldPositions[drawable.id] ?: return@mapNotNull null
			val topology = topologyOf(mesh)
			val saved = savedByMesh[meshId]
			val triCount = mesh.indices.size / 3
			val valid = saved == null || (saved.topology == topology && saved.triangles.all { it.triangle < triCount })
			TargetMesh(drawable, mesh, positions, topology, saved, valid)
		}
		return Scene(sim, puppet, geometry, targets).also { cachedScene = it }
	}

	fun displayedTriangles(scene: Scene, meshId: String): Map<Int, SimTriangleDirection> {
		val draft = mutableDraftByMesh?.takeIf { stroke?.simId == scene.sim.id }
		if (draft != null) return draft[meshId].orEmpty()
		return scene.targetsByMeshId[meshId]?.savedTriangles.orEmpty()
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
		if (hoverScreen == pos) return
		hoverScreen = pos
		bumpLive()
	}

	fun clearHover() {
		if (hoverScreen == null) return
		hoverScreen = null
		bumpLive()
	}

	fun press(pos: Offset, viewport: CanvasViewport, alt: Boolean): Boolean {
		hoverScreen = pos
		val reason = missing()
		if (reason != null) {
			editor.error = reason
			bumpLive()
			return true
		}
		if (!editor.editable) {
			bumpLive()
			return true
		}
		val scene = scene() ?: run {
			bumpLive()
			return true
		}
		editor.viewModel.selectedSimulationId = scene.sim.id

		val initial = LinkedHashMap<String, Map<Int, SimTriangleDirection>>(scene.targets.size)
		val draft = LinkedHashMap<String, LinkedHashMap<Int, SimTriangleDirection>>(scene.targets.size)
		for (target in scene.targets) {
			val meshId = target.drawable.id.raw
			val saved = target.savedTriangles
			initial[meshId] = LinkedHashMap(saved)
			draft[meshId] = LinkedHashMap(saved)
		}
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)
		val erasing = eraseMode xor alt
		mutableDraftByMesh = draft
		stroke = Stroke(scene.sim.id, scene, initial, erasing, world)
		if (erasing) {
			applySegment(stroke!!, world, world)
		}
		bumpLive()
		return true
	}

	fun move(pos: Offset, viewport: CanvasViewport) {
		val movedHover = hoverScreen != pos
		hoverScreen = pos
		val s = stroke
		if (s == null) {
			if (movedHover) bumpLive()
			return
		}
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)
		val dist = hypot(world.x - s.lastWorld.x, world.y - s.lastWorld.y)
		if (!s.erasing && dist < SimulationTextureDirectionGeometry.MIN_STROKE_WORLD) {
			if (movedHover) bumpLive()
			return
		}
		val painted = applySegment(s, s.lastWorld, world)
		s.lastWorld = world
		if (painted || movedHover) bumpLive()
	}

	private fun applySegment(s: Stroke, startWorld: Offset, endWorld: Offset): Boolean {
		val currentDraft = mutableDraftByMesh ?: return false
		val dx = endWorld.x - startWorld.x
		val dy = endWorld.y - startWorld.y
		var changedAny = false
		for (target in s.scene.targets) {
			val meshId = target.drawable.id.raw
			val touched = SimulationTextureDirectionGeometry.touchedTriangles(
				target.positions, target.mesh.indices, startWorld, endWorld, brushRadius,
			)
			if (touched.isEmpty()) continue
			val meshMap = currentDraft.getOrPut(meshId) { LinkedHashMap() }
			var changedMesh = false
			for (t in touched) {
				if (s.erasing) {
					if (meshMap.remove(t) != null) {
						changedMesh = true
					}
				} else {
					val a = target.mesh.indices[t * 3]
					val b = target.mesh.indices[t * 3 + 1]
					val c = target.mesh.indices[t * 3 + 2]
					val dir = SimulationTextureDirectionGeometry.solveTriangleDirection(target.positions, t, a, b, c, dx, dy) ?: continue
					if (meshMap[t] != dir) {
						meshMap[t] = dir
						changedMesh = true
					}
				}
			}
			if (changedMesh) {
				s.modifiedMeshes += meshId
				changedAny = true
			}
		}
		return changedAny
	}

	fun release() {
		val s = stroke ?: return
		val finalDraft = mutableDraftByMesh
		stroke = null
		mutableDraftByMesh = null
		bumpLive()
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
		mutableDraftByMesh = null
		bumpLive()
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
