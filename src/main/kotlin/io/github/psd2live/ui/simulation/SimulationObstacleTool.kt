package io.github.psd2live.ui.simulation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry.PlacedScreenCapsule
import java.util.Locale
import kotlin.math.hypot

/**
 * Canvas tool for editing capsule obstacles ([SimCollider] / `obstacles`) of a simulation body.
 *
 * Interactions:
 * - Click-drag on any non-target mesh to add a capsule (click for a circle, drag to span two vertices).
 * - Drag a capsule body to move both endpoints along its bound mesh.
 * - Drag endpoint A or B to re-anchor it to another vertex on its bound mesh (Shift-drag a circle center to split into a capsule).
 * - Drag a radius handle to resize radius A or B (Shift locks both radii together).
 * - Alt-click an obstacle or press Delete/Backspace to remove it.
 * - Esc during a drag cancels with zero document commit; releasing commits once via `simulation_put` (one history step).
 */
internal class SimulationObstacleTool(private val editor: CanvasEditor) {
	sealed interface Part {
		val index: Int

		data class Body(override val index: Int) : Part
		data class EndpointA(override val index: Int) : Part
		data class EndpointB(override val index: Int) : Part
		data class RadiusA(override val index: Int) : Part
		data class RadiusB(override val index: Int) : Part
	}

	class Scene(
		val sim: RigSimEdit,
		val puppet: PuppetModel,
		val geometry: RigDeformedGeometry,
		val candidates: List<Drawable>,
	)

	@Volatile var hover: Part? = null
		private set

	/** Candidate `(meshId, vertexIndex)` under the pointer when hovering empty space, showing where a new obstacle attaches. */
	@Volatile var hoverCandidate: Pair<String, Int>? = null
		private set

	/** Selected obstacle index within the active simulation's collider list. */
	var selectedIndex by mutableStateOf<Int?>(null)

	/** Default radius (world px) for newly created obstacles on the canvas. */
	var defaultRadius by mutableStateOf(SimulationObstacleGeometry.DEFAULT_RADIUS)

	/** Default friction (0..1) for newly created obstacles on the canvas. */
	var defaultFriction by mutableStateOf(0f)

	/** Local draft during an active drag; null when idle so the overlay reads committed [RigSimEdit.colliders]. */
	@Volatile var draftColliders: List<SimCollider>? = null
		private set

	/** Monotonic live-draw counter bumped on hover/drag changes without invalidating Compose composition. */
	@Volatile var liveVersion: Long = 0L
		private set

	/** Observed exclusively inside the overlay's draw pass (never composition) so CompositedCanvas & fallback redraw. */
	private val overlayTick = mutableStateOf(0L)

	/** Reusable scratch path owned by this tool so tapered capsules allocate zero [Path] instances per frame. */
	internal val scratchPath = Path()

	private var cachedScene: Scene? = null
	private var cachedSceneModel: RigPreviewModel? = null
	private var cachedVisibleLayers: Set<String>? = null
	private var cachedPinnedAway: Set<String>? = null

	internal fun observeLiveOverlay(): Long = if (!editor.canvasComposited) overlayTick.value else liveVersion

	private fun bumpLive() {
		val next = liveVersion + 1L
		liveVersion = next
		if (!editor.canvasComposited) overlayTick.value = next
		SkiaGpu.requestAllRedraws()
	}

	private class Drag(
		val part: Part,
		val simId: String,
		val scene: Scene,
		val initialColliders: List<SimCollider>,
		val previousSelected: Int?,
		val grabWorld: Offset,
		val original: SimCollider,
		val origWorldA: Offset,
		val origWorldB: Offset,
		val creating: Boolean,
		val splitCircle: Boolean,
	) {
		var changed: Boolean = creating
	}

	private var drag: Drag? = null

	val dragging: Boolean get() = drag != null
	val creating: Boolean get() = drag?.creating == true
	val active: Part? get() = drag?.part

	/** Resolves the simulation body currently targeted by the obstacle tool. */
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
		val visible = state.effectiveVisibleLayerIds
		val pinned = state.pinnedAwayReferenceIds
		val cached = cachedScene
		if (cached != null &&
			cached.sim == sim &&
			cachedSceneModel === model &&
			cached.geometry === geometry &&
			cachedVisibleLayers == visible &&
			cachedPinnedAway == pinned
		) {
			return cached
		}
		val candidates = SimulationObstacleGeometry.candidateMeshes(
			model = model,
			excludedTargets = sim.targets.toSet(),
			visibleLayerIds = visible,
			pinnedAwayReferenceIds = pinned,
		)
		return Scene(sim, model.rig.puppet, geometry, candidates).also {
			cachedScene = it
			cachedSceneModel = model
			cachedVisibleLayers = visible
			cachedPinnedAway = pinned
		}
	}

	fun displayedColliders(scene: Scene): List<SimCollider> =
		draftColliders?.takeIf { drag?.simId == scene.sim.id } ?: scene.sim.colliders

	fun placedColliders(scene: Scene, viewport: CanvasViewport): List<PlacedScreenCapsule> =
		displayedColliders(scene).mapIndexedNotNull { index, collider ->
			SimulationObstacleGeometry.place(index, collider, scene.geometry, viewport)
		}

	/** Why the tool has nothing to edit, for the status bar and options bar. */
	fun missing(): String? {
		val state = editor.state
		val model = state.previewModel ?: return tr("sim.noModel")
		val sim = activeSimulation() ?: return tr("sim.obstacle.noSimulation")
		val candidates = scene()?.candidates ?: SimulationObstacleGeometry.candidateMeshes(
			model = model,
			excludedTargets = sim.targets.toSet(),
			visibleLayerIds = state.effectiveVisibleLayerIds,
			pinnedAwayReferenceIds = state.pinnedAwayReferenceIds,
		)
		if (candidates.isEmpty() && sim.colliders.isEmpty()) return tr("sim.obstacle.noCandidateMesh")
		return null
	}

	// ── Hit testing ────────────────────────────────────────────────────────────

	fun hit(scene: Scene, pos: Offset, viewport: CanvasViewport): Part? {
		val placed = placedColliders(scene, viewport)
		if (placed.isEmpty()) return null
		val ordered = buildList {
			val sel = selectedIndex?.takeIf { it in displayedColliders(scene).indices }
			if (sel != null) placed.firstOrNull { it.index == sel }?.let(::add)
			placed.filter { it.index != sel }.reversed().forEach(::add)
		}

		// 1. Radius handles on selected obstacle first, then endpoints across all obstacles.
		for (capsule in ordered) {
			val showRadius = capsule.index == selectedIndex || hover?.index == capsule.index
			if (!showRadius) continue
			val hA = SimulationObstacleGeometry.radiusHandle(capsule, endB = false)
			if ((hA - pos).getDistance() <= HANDLE_REACH) return Part.RadiusA(capsule.index)
			if (!capsule.isCircle) {
				val hB = SimulationObstacleGeometry.radiusHandle(capsule, endB = true)
				if ((hB - pos).getDistance() <= HANDLE_REACH) return Part.RadiusB(capsule.index)
			}
		}

		for (capsule in ordered) {
			if (!capsule.isCircle && (capsule.screenB - pos).getDistance() <= ENDPOINT_REACH) {
				return Part.EndpointB(capsule.index)
			}
			if ((capsule.screenA - pos).getDistance() <= ENDPOINT_REACH) {
				return Part.EndpointA(capsule.index)
			}
		}

		// 2. Capsule interior or spine stroke.
		for (capsule in ordered) {
			val dist = SimulationObstacleGeometry.signedDistance(
				pos, capsule.screenA, capsule.screenRadiusA, capsule.screenB, capsule.screenRadiusB,
			)
			if (dist <= BODY_MARGIN) return Part.Body(capsule.index)
		}
		return null
	}

	fun hover(pos: Offset, viewport: CanvasViewport) {
		if (drag != null) return
		val scene = scene()
		if (scene == null) {
			if (hover != null || hoverCandidate != null) {
				hover = null
				hoverCandidate = null
				bumpLive()
			}
			return
		}
		val hitPart = hit(scene, pos, viewport)
		val nextCandidate = if (hitPart != null) null else {
			val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)
			val reachWorld = (CREATE_REACH_SCREEN / viewport.scale.toFloat()).coerceAtLeast(16f)
			SimulationObstacleGeometry.pickCandidateVertex(scene.candidates, scene.geometry, world.x, world.y, reachWorld)
		}
		if (hitPart != hover || nextCandidate != hoverCandidate) {
			hover = hitPart
			hoverCandidate = nextCandidate
			bumpLive()
		}
	}

	fun clearHover() {
		if (hover != null || hoverCandidate != null) {
			hover = null
			hoverCandidate = null
			bumpLive()
		}
	}

	// ── Gestures ───────────────────────────────────────────────────────────────

	fun press(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean): Boolean {
		val scene = scene() ?: run {
			editor.error = missing()
			return true
		}
		if (!editor.editable) return true
		editor.viewModel.selectedSimulationId = scene.sim.id
		val colliders = scene.sim.colliders
		val part = hit(scene, pos, viewport)
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)

		if (part != null) {
			if (alt) {
				val next = colliders.filterIndexed { i, _ -> i != part.index }
				selectedIndex = next.indices.lastOrNull()?.let { part.index.coerceAtMost(it) }
				hover = null
				bumpLive()
				editor.viewModel.putSimulationObstacles(scene.sim.id, next)
				return true
			}
			val orig = colliders.getOrNull(part.index) ?: return true
			val placedOrig = SimulationObstacleGeometry.place(part.index, orig, scene.geometry, viewport) ?: return true
			val origWorldA = placedOrig.worldA
			val origWorldB = placedOrig.worldB
			val prevSel = selectedIndex
			selectedIndex = part.index
			val splitCircle = part is Part.EndpointA && !orig.isCapsule && shift
			draftColliders = colliders
			drag = Drag(
				part = if (splitCircle) Part.EndpointB(part.index) else part,
				simId = scene.sim.id,
				scene = scene,
				initialColliders = colliders,
				previousSelected = prevSel,
				grabWorld = world,
				original = orig,
				origWorldA = origWorldA,
				origWorldB = origWorldB,
				creating = false,
				splitCircle = splitCircle,
			)
			hover = drag?.part
			hoverCandidate = null
			bumpLive()
			return true
		}

		// Press off any existing obstacle: start creating a new capsule on the non-target mesh under pointer.
		val reachWorld = (CREATE_REACH_SCREEN / viewport.scale.toFloat()).coerceAtLeast(16f)
		val candidate = SimulationObstacleGeometry.pickCandidateVertex(scene.candidates, scene.geometry, world.x, world.y, reachWorld)
		if (candidate == null) {
			if (SimulationObstacleGeometry.hitsTargetMesh(scene.puppet, scene.geometry, scene.sim.targets.toSet(), world.x, world.y)) {
				editor.error = tr("sim.obstacle.cannotAttachTarget")
			} else {
				selectedIndex = null
			}
			return true
		}

		val (meshId, vertexA) = candidate
		val positions = scene.geometry.worldPositions[DrawableId(meshId)] ?: return true
		val startWorld = Offset(positions[vertexA * 2], positions[vertexA * 2 + 1])
		val created = SimCollider(
			mesh = meshId,
			a = vertexA,
			b = vertexA,
			radius = SimulationObstacleGeometry.roundRadius(defaultRadius),
			radiusB = SimulationObstacleGeometry.roundRadius(defaultRadius),
			friction = defaultFriction.coerceIn(0f, 1f),
		)
		val newIndex = colliders.size
		val prevSel = selectedIndex
		draftColliders = colliders + created
		selectedIndex = newIndex
		drag = Drag(
			part = Part.EndpointB(newIndex),
			simId = scene.sim.id,
			scene = scene,
			initialColliders = colliders,
			previousSelected = prevSel,
			grabWorld = world,
			original = created,
			origWorldA = startWorld,
			origWorldB = startWorld,
			creating = true,
			splitCircle = false,
		)
		hover = Part.EndpointB(newIndex)
		hoverCandidate = null
		bumpLive()
		return true
	}

	fun move(pos: Offset, viewport: CanvasViewport, shift: Boolean) {
		val d = drag ?: return
		val currentList = draftColliders ?: return
		val index = d.part.index
		val current = currentList.getOrNull(index) ?: return
		val positions = d.scene.geometry.worldPositions[DrawableId(current.mesh)] ?: return
		val world = SimulationObstacleGeometry.screenToWorld(pos, viewport)

		val mesh = d.scene.puppet.drawables.firstOrNull { it.id.raw == current.mesh }?.mesh
		fun bindPoint(targetX: Float, targetY: Float, fallbackVertex: Int): Triple<Int, Float, Float> {
			val (nearest, dist) = SimulationObstacleGeometry.nearestVertex(positions, targetX, targetY)
				?: return Triple(fallbackVertex, 0f, 0f)
			val inside = mesh != null && SimulationObstacleGeometry.pointInMesh(positions, mesh.indices, targetX, targetY)
			// Inside the mesh (or within snap margin): snap cleanly to vertex with zero offset;
			// dragged outside an incomplete mesh: anchor to nearest boundary vertex + preserve exact outside extension!
			if (inside || dist <= 8f) return Triple(nearest, 0f, 0f)
			val vx = positions[nearest * 2]
			val vy = positions[nearest * 2 + 1]
			return Triple(nearest, targetX - vx, targetY - vy)
		}

		val updated = when (d.part) {
			is Part.EndpointA -> {
				val (vA, oxA, oyA) = bindPoint(world.x, world.y, current.a)
				if (!d.original.isCapsule && !shift) {
					current.copy(a = vA, b = vA, offsetAX = oxA, offsetAY = oyA, offsetBX = oxA, offsetBY = oyA)
				} else {
					current.copy(a = vA, offsetAX = oxA, offsetAY = oyA)
				}
			}
			is Part.EndpointB -> {
				val (vB, oxB, oyB) = bindPoint(world.x, world.y, current.b)
				current.copy(b = vB, offsetBX = oxB, offsetBY = oyB)
			}
			is Part.Body -> {
				val dx = world.x - d.grabWorld.x
				val dy = world.y - d.grabWorld.y
				val (vA, oxA, oyA) = bindPoint(d.origWorldA.x + dx, d.origWorldA.y + dy, current.a)
				if (!d.original.isCapsule) {
					current.copy(a = vA, b = vA, offsetAX = oxA, offsetAY = oyA, offsetBX = oxA, offsetBY = oyA)
				} else {
					val (vB, oxB, oyB) = bindPoint(d.origWorldB.x + dx, d.origWorldB.y + dy, current.b)
					current.copy(a = vA, b = vB, offsetAX = oxA, offsetAY = oyA, offsetBX = oxB, offsetBY = oyB)
				}
			}
			is Part.RadiusA -> {
				val placed = SimulationObstacleGeometry.place(index, current, d.scene.geometry, viewport)
				val ax = placed?.worldA?.x ?: positions[current.a * 2]
				val ay = placed?.worldA?.y ?: positions[current.a * 2 + 1]
				val r = SimulationObstacleGeometry.roundRadius(hypot(world.x - ax, world.y - ay))
				if (shift || !current.isCapsule) current.copy(radius = r, radiusB = r)
				else current.copy(radius = r)
			}
			is Part.RadiusB -> {
				val placed = SimulationObstacleGeometry.place(index, current, d.scene.geometry, viewport)
				val bx = placed?.worldB?.x ?: positions[current.b * 2]
				val by = placed?.worldB?.y ?: positions[current.b * 2 + 1]
				val r = SimulationObstacleGeometry.roundRadius(hypot(world.x - bx, world.y - by))
				if (shift || !current.isCapsule) current.copy(radius = r, radiusB = r)
				else current.copy(radiusB = r)
			}
		}

		if (updated != current) {
			draftColliders = currentList.toMutableList().also { it[index] = updated }
			d.changed = true
			bumpLive()
		}
	}

	fun release() {
		val d = drag ?: return
		val finalList = draftColliders
		drag = null
		draftColliders = null
		bumpLive()
		if (finalList != null && (d.creating || finalList != d.initialColliders)) {
			editor.viewModel.putSimulationObstacles(d.simId, finalList)
		}
	}

	/** Esc: cancels an in-progress drag with zero commit, or clears the obstacle selection. */
	fun cancel(): Boolean {
		val d = drag
		if (d != null) {
			drag = null
			draftColliders = null
			if (d.creating) selectedIndex = d.previousSelected
			hover = null
			bumpLive()
			return true
		}
		if (selectedIndex == null) return false
		selectedIndex = null
		return true
	}

	fun deleteSelection(): Boolean {
		if (!editor.editable) return false
		if (drag != null) {
			cancel()
			return true
		}
		val scene = scene() ?: return false
		val idx = selectedIndex?.takeIf { it in scene.sim.colliders.indices } ?: return false
		val next = scene.sim.colliders.filterIndexed { i, _ -> i != idx }
		selectedIndex = next.indices.lastOrNull()?.let { idx.coerceAtMost(it) }
		hover = null
		bumpLive()
		editor.viewModel.putSimulationObstacles(scene.sim.id, next)
		return true
	}

	fun cursorHand(): Boolean = drag != null || hover != null

	fun hint(): String {
		missing()?.let { return it }
		val scene = scene() ?: return tr("sim.obstacle.hint")
		val colliders = displayedColliders(scene)
		val part = drag?.part ?: hover
		if (part != null) {
			val collider = colliders.getOrNull(part.index)
			if (collider != null) {
				val meshName = scene.puppet.drawables.firstOrNull { it.id.raw == collider.mesh }?.name ?: collider.mesh
				return when (part) {
					is Part.RadiusA -> tr("sim.obstacle.hintRadius", meshName, String.format(Locale.US, "%.1f", collider.radius))
					is Part.RadiusB -> tr("sim.obstacle.hintRadius", meshName, String.format(Locale.US, "%.1f", collider.radiusB))
					is Part.EndpointA, is Part.EndpointB -> tr("sim.obstacle.hintEndpoint", meshName, collider.a, collider.b)
					is Part.Body -> tr("sim.obstacle.hintBody", meshName)
				}
			}
		}
		hoverCandidate?.let { (meshId, vertex) ->
			val meshName = scene.puppet.drawables.firstOrNull { it.id.raw == meshId }?.name ?: meshId
			return tr("sim.obstacle.hintCreate", meshName, vertex)
		}
		return tr("sim.obstacle.hint")
	}

	companion object {
		const val HANDLE_REACH = 10f
		const val ENDPOINT_REACH = 10f
		const val BODY_MARGIN = 6f
		const val CREATE_REACH_SCREEN = 36f
	}
}
