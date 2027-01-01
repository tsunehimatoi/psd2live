/**
 * Canvas brush tool for painting per-vertex cloth and hair collision modes (solid, directed, or erase).
 */
package io.github.psd2live.ui.simulation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.core.sim.CollisionVertexKind
import io.github.psd2live.core.sim.CollisionVertexPaint
import io.github.psd2live.core.sim.SimCollisionPaint
import io.github.psd2live.core.sim.SimMeshCollisionPaint
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.ui.CanvasEditor
import kotlin.math.hypot

/** Painting mode for the cloth/hair collision brush ([SimulationCollisionPaintTool]). */
internal enum class CollisionBrushMode {
	/** Isotropic solid collision (intensity = brushStrength: 1.0 rigid, lower soft cushion). */
	SOLID,
	/** Directional keep-out edge (e.g. left skirt edge stays left, right stays right, slit parts outward). */
	DIRECTED,
	/** Free overlap / opening (erases collision on painted vertices so cloth overlaps freely). */
	ERASE,
}

/** Optional direction lock when painting [CollisionBrushMode.DIRECTED] edges. */
internal enum class CollisionDirectionLock {
	/** Follows the live brush stroke direction on canvas. */
	STROKE,
	LEFT,
	RIGHT,
	UP,
	DOWN,
}

/**
 * Direct spatial canvas brush for painting per-vertex cloth/hair collision behavior ([SimCollisionPaint]):
 * - Paint **Solid** (warm orange) where cloth must stay outside obstacles (strength controls rigidity vs cushion).
 * - Paint **Directed** (colored arrows) along skirt edges, slit borders, sleeves or hems to define exact keep-out direction.
 * - Paint **Erase / Overlap** (or hold Alt) to mark openings/front overlap zones where cloth drapes freely over body parts.
 * - Commits once per stroke via `simulation_put` (one undoable history node).
 */
internal class SimulationCollisionPaintTool(private val editor: CanvasEditor) {
	class TargetMesh(
		val drawable: Drawable,
		val mesh: DrawableMesh,
		val positions: FloatArray,
		val savedVertices: Map<Int, CollisionVertexPaint>,
		val explicitlyAuthored: Boolean,
	)

	class Scene(
		val sim: RigSimEdit,
		val puppet: PuppetModel,
		val geometry: RigDeformedGeometry,
		val targets: List<TargetMesh>,
	)

	var brushMode by mutableStateOf(CollisionBrushMode.DIRECTED)
	var directionLock by mutableStateOf(CollisionDirectionLock.LEFT)
	var brushRadius by mutableStateOf(36f)
	var brushStrength by mutableStateOf(1f)

	@Volatile var hoverScreen: Offset? = null
		private set

	@Volatile private var draftByMesh: LinkedHashMap<String, LinkedHashMap<Int, CollisionVertexPaint>>? = null
	@Volatile private var activeSimId: String? = null
	@Volatile private var activeErase: Boolean = false
	@Volatile private var lastWorldPos: Offset? = null
	@Volatile private var strokeDir: Offset? = null
	@Volatile private var strokeChanged: Boolean = false

	@Volatile var liveVersion: Long = 0L
		private set
	private val overlayTick = mutableStateOf(0L)

	val dragging: Boolean get() = draftByMesh != null

	internal fun observeLiveOverlay(): Long = if (!editor.canvasComposited) overlayTick.value else liveVersion

	private fun bumpLive() {
		val next = liveVersion + 1L
		liveVersion = next
		if (!editor.canvasComposited) overlayTick.value = next
		SkiaGpu.requestAllRedraws()
	}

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
			sims.firstOrNull { sim -> sim.targets.any { it in meshIds } }?.let { return it }
		}
		return sims.first()
	}

	fun scene(): Scene? {
		val state = editor.state
		val model = state.previewModel ?: return null
		val sim = activeSimulation() ?: return null
		val geometry = editor.evaluatedGeometry() ?: return null
		val savedByMesh = sim.collisionPaint.associateBy { it.mesh }
		val targets = sim.targets.mapNotNull { meshId ->
			val drawable = model.rig.puppet.drawables.firstOrNull { it.id.raw == meshId } ?: return@mapNotNull null
			val mesh = drawable.mesh ?: return@mapNotNull null
			val positions = geometry.worldPositions[drawable.id] ?: return@mapNotNull null
			val saved = savedByMesh[meshId]
			TargetMesh(
				drawable = drawable,
				mesh = mesh,
				positions = positions,
				savedVertices = saved?.vertices?.associateBy { it.vertex }.orEmpty(),
				explicitlyAuthored = saved != null,
			)
		}
		if (targets.isEmpty()) return null
		return Scene(sim, model.rig.puppet, geometry, targets)
	}

	fun displayedVertices(scene: Scene, meshId: String): Map<Int, CollisionVertexPaint> {
		val draft = draftByMesh?.takeIf { activeSimId == scene.sim.id }
		if (draft != null) return draft[meshId].orEmpty()
		return scene.targets.firstOrNull { it.drawable.id.raw == meshId }?.savedVertices.orEmpty()
	}

	fun missing(): String? {
		if (editor.state.previewModel == null) return tr("sim.noModel")
		if (activeSimulation() == null) return tr("sim.obstacle.noSimulation")
		return null
	}

	fun hover(pos: Offset) {
		if (hoverScreen != pos) {
			hoverScreen = pos
			bumpLive()
		}
	}

	fun clearHover() {
		if (hoverScreen != null) {
			hoverScreen = null
			bumpLive()
		}
	}

	fun press(pos: Offset, viewport: CanvasViewport, alt: Boolean): Boolean {
		val scene = scene() ?: run {
			editor.error = missing()
			return true
		}
		if (!editor.editable) return true
		editor.viewModel.selectedSimulationId = scene.sim.id
		val draft = LinkedHashMap<String, LinkedHashMap<Int, CollisionVertexPaint>>()
		for (t in scene.targets) {
			draft[t.drawable.id.raw] = LinkedHashMap(t.savedVertices)
		}
		draftByMesh = draft
		activeSimId = scene.sim.id
		activeErase = alt || brushMode == CollisionBrushMode.ERASE
		strokeChanged = false
		hoverScreen = pos
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)
		lastWorldPos = world
		strokeDir = lockedDirectionVector()
		applyDab(scene, world, viewport)
		bumpLive()
		return true
	}

	fun move(pos: Offset, viewport: CanvasViewport) {
		hoverScreen = pos
		val scene = scene() ?: return
		if (draftByMesh == null) {
			bumpLive()
			return
		}
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)
		val prev = lastWorldPos
		if (prev != null) {
			val dx = world.x - prev.x
			val dy = world.y - prev.y
			val dist = hypot(dx, dy)
			if (directionLock == CollisionDirectionLock.STROKE && dist >= 3f) {
				strokeDir = Offset(dx / dist, dy / dist)
			}
			// Interpolate brush dabs along fast drags so thin skirt borders never skip vertices.
			val stepPx = (brushRadius * 0.35f).coerceAtLeast(4f)
			val steps = (dist / stepPx).toInt().coerceIn(1, 32)
			for (s in 1..steps) {
				val f = s.toFloat() / steps
				applyDab(scene, Offset(prev.x + dx * f, prev.y + dy * f), viewport)
			}
		} else {
			applyDab(scene, world, viewport)
		}
		lastWorldPos = world
		bumpLive()
	}

	fun release() {
		val draft = draftByMesh ?: return
		val simId = activeSimId
		val changed = strokeChanged
		draftByMesh = null
		activeSimId = null
		lastWorldPos = null
		strokeDir = null
		strokeChanged = false
		bumpLive()
		if (simId != null && changed) {
			val entries = draft.entries.map { (meshId, verts) ->
				SimMeshCollisionPaint(meshId, verts.values.filter { it.kind != CollisionVertexKind.NONE && it.weight > 1e-4f }.sortedBy { it.vertex })
			}
			editor.viewModel.putSimulationCollisionPaint(simId, entries)
		}
	}

	fun cancel(): Boolean {
		if (draftByMesh == null) return false
		draftByMesh = null
		activeSimId = null
		lastWorldPos = null
		strokeDir = null
		strokeChanged = false
		bumpLive()
		return true
	}

	private fun lockedDirectionVector(): Offset? = when (directionLock) {
		CollisionDirectionLock.LEFT -> Offset(-1f, 0f)
		CollisionDirectionLock.RIGHT -> Offset(1f, 0f)
		CollisionDirectionLock.UP -> Offset(0f, 1f)
		CollisionDirectionLock.DOWN -> Offset(0f, -1f)
		CollisionDirectionLock.STROKE -> null
	}

	private fun applyDab(scene: Scene, world: Offset, viewport: CanvasViewport) {
		val draft = draftByMesh ?: return
		val radiusWorld = (brushRadius / viewport.scale.toFloat()).coerceAtLeast(4f)
		val r2 = radiusWorld * radiusWorld
		val erasing = activeErase
		val dir = lockedDirectionVector() ?: strokeDir

		for (t in scene.targets) {
			val meshId = t.drawable.id.raw
			val map = draft.getOrPut(meshId) { LinkedHashMap() }
			val positions = t.positions
			val vCount = positions.size / 2
			for (v in 0 until vCount) {
				val vx = positions[v * 2]
				val vy = positions[v * 2 + 1]
				val dx = vx - world.x
				val dy = vy - world.y
				if (dx * dx + dy * dy > r2) continue
				if (erasing) {
					if (map.remove(v) != null || !t.explicitlyAuthored) {
						strokeChanged = true
					}
				} else if (brushMode == CollisionBrushMode.SOLID) {
					val next = CollisionVertexPaint(v, CollisionVertexKind.SOLID, brushStrength.coerceIn(0.05f, 1f))
					if (map[v] != next) {
						map[v] = next
						strokeChanged = true
					}
				} else if (brushMode == CollisionBrushMode.DIRECTED) {
					if (dir != null) {
						val next = CollisionVertexPaint(v, CollisionVertexKind.DIRECTED, brushStrength.coerceIn(0.05f, 1f), dir.x, dir.y).normalized()
						if (map[v] != next) {
							map[v] = next
							strokeChanged = true
						}
					}
				}
			}
		}
	}

	/** 1-click preset: automatically paints left/right skirt silhouette edges while leaving center free to overlap. */
	fun applyPresetSkirtSides() {
		val scene = scene() ?: return
		if (!editor.editable) return
		val entries = scene.targets.map { t ->
			SimCollisionPaint.presetSkirtSides(t.drawable.id.raw, t.positions, t.mesh.indices)
		}
		editor.viewModel.putSimulationCollisionPaint(scene.sim.id, entries)
	}

	/** 1-click preset: paints all vertices solid (strength = current brushStrength); erase openings afterward. */
	fun applyPresetAllSolid() {
		val scene = scene() ?: return
		if (!editor.editable) return
		val entries = scene.targets.map { t ->
			SimCollisionPaint.presetAllSolid(t.drawable.id.raw, t.positions.size / 2, weight = brushStrength)
		}
		editor.viewModel.putSimulationCollisionPaint(scene.sim.id, entries)
	}

	/** 1-click preset: paints all vertices directed upward (`+Y`) to drape on shoulders or shelves. */
	fun applyPresetTopDrape() {
		val scene = scene() ?: return
		if (!editor.editable) return
		val entries = scene.targets.map { t ->
			SimCollisionPaint.presetTopDrape(t.drawable.id.raw, t.positions.size / 2, weight = brushStrength)
		}
		editor.viewModel.putSimulationCollisionPaint(scene.sim.id, entries)
	}

	/** Clears all painted collision vertices (resets to unpainted / legacy automatic mode). */
	fun clearAll() {
		val sim = activeSimulation() ?: return
		if (!editor.editable) return
		editor.viewModel.putSimulationCollisionPaint(sim.id, emptyList())
	}

	fun hint(): String {
		missing()?.let { return it }
		return when (brushMode) {
			CollisionBrushMode.SOLID -> tr("sim.collisionPaint.hintSolid")
			CollisionBrushMode.DIRECTED -> tr("sim.collisionPaint.hintDirected")
			CollisionBrushMode.ERASE -> tr("sim.collisionPaint.hintErase")
		}
	}
}
