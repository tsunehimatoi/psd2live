/**
 * Pure geometry helpers for tapered capsule simulation obstacles, hit-testing, snapping, and mesh picking.
 */
package io.github.psd2live.ui.simulation

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PuppetModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

/**
 * Pure geometry for capsule simulation obstacles ([SimCollider]): world-to-screen mapping, exact tapered
 * capsule contours, signed distance hit-testing, vertex snapping, and mesh picking.
 */
internal object SimulationObstacleGeometry {
	const val MIN_RADIUS = 1f
	const val MAX_RADIUS = 1000f
	const val DEFAULT_RADIUS = 24f

	/** Screen-space projection of one collider at the evaluated rig pose. */
	data class PlacedScreenCapsule(
		val index: Int,
		val collider: SimCollider,
		val anchorWorldA: Offset,
		val anchorWorldB: Offset,
		val worldA: Offset,
		val worldB: Offset,
		val screenAnchorA: Offset,
		val screenAnchorB: Offset,
		val screenA: Offset,
		val screenB: Offset,
		val screenRadiusA: Float,
		val screenRadiusB: Float,
	) {
		val isCircle: Boolean
			get() = !collider.isCapsule || hypot(worldB.x - worldA.x, worldB.y - worldA.y) <= 1e-3f
		val isExtendedA: Boolean get() = collider.offsetAX != 0f || collider.offsetAY != 0f
		val isExtendedB: Boolean get() = collider.offsetBX != 0f || collider.offsetBY != 0f
	}

	/** Exact outer boundary of a tapered capsule (two circles connected by common outer tangents). */
	sealed interface CapsuleContour {
		data class Circle(val center: Offset, val radius: Float) : CapsuleContour
		data class Tapered(
			val centerA: Offset,
			val radiusA: Float,
			val centerB: Offset,
			val radiusB: Float,
			/** Tangent points on circle A (left/right looking from A to B in screen coordinates). */
			val aLeft: Offset,
			val aRight: Offset,
			/** Tangent points on circle B (left/right looking from A to B in screen coordinates). */
			val bLeft: Offset,
			val bRight: Offset,
			/** Arc angles in degrees for Compose `Path.arcTo` (clockwise in screen Y-down space). */
			val arcAStartDeg: Float,
			val arcASweepDeg: Float,
			val arcBStartDeg: Float,
			val arcBSweepDeg: Float,
		) : CapsuleContour
	}

	fun worldToScreen(wx: Float, wy: Float, viewport: CanvasViewport): Offset =
		Offset(viewport.x(wx).toFloat(), viewport.yFromWorld(wy).toFloat())

	fun screenToWorld(pos: Offset, viewport: CanvasViewport): Offset =
		Offset(viewport.canvasX(pos.x), -viewport.canvasY(pos.y))

	fun screenRadius(worldRadius: Float, viewport: CanvasViewport): Float =
		(worldRadius * viewport.scale.toFloat()).coerceAtLeast(1f)

	fun roundRadius(radius: Float): Float =
		(round(radius.coerceIn(MIN_RADIUS, MAX_RADIUS) * 2f) / 2f).coerceIn(MIN_RADIUS, MAX_RADIUS)

	/** Projects [collider] using [geometry]'s evaluated world positions (including extended offsets); null if absent. */
	fun place(index: Int, collider: SimCollider, geometry: RigDeformedGeometry, viewport: CanvasViewport, restPositions: FloatArray? = null): PlacedScreenCapsule? {
		val positions = geometry.worldPositions[DrawableId(collider.mesh)] ?: return null
		if (max(collider.a, collider.b) * 2 + 1 >= positions.size) return null
		val anchorAx = positions[collider.a * 2]
		val anchorAy = positions[collider.a * 2 + 1]
		val anchorBx = positions[collider.b * 2]
		val anchorBy = positions[collider.b * 2 + 1]
		var ax = anchorAx
		var ay = anchorAy
		var bx = anchorBx
		var by = anchorBy
		if (collider.offsetAX != 0f || collider.offsetAY != 0f || collider.offsetBX != 0f || collider.offsetBY != 0f) {
			val (cosT, sinT) = io.github.psd2live.core.sim.SimScene.meshFrameRotation(restPositions, positions, collider.a, collider.b)
			ax += collider.offsetAX * cosT - collider.offsetAY * sinT
			ay += collider.offsetAX * sinT + collider.offsetAY * cosT
			bx += collider.offsetBX * cosT - collider.offsetBY * sinT
			by += collider.offsetBX * sinT + collider.offsetBY * cosT
		}
		return PlacedScreenCapsule(
			index = index,
			collider = collider,
			anchorWorldA = Offset(anchorAx, anchorAy),
			anchorWorldB = Offset(anchorBx, anchorBy),
			worldA = Offset(ax, ay),
			worldB = Offset(bx, by),
			screenAnchorA = worldToScreen(anchorAx, anchorAy, viewport),
			screenAnchorB = worldToScreen(anchorBx, anchorBy, viewport),
			screenA = worldToScreen(ax, ay, viewport),
			screenB = worldToScreen(bx, by, viewport),
			screenRadiusA = screenRadius(collider.radius, viewport),
			screenRadiusB = screenRadius(collider.radiusB, viewport),
		)
	}

	/**
	 * Exact outer contour of two circles `(a, rA)` and `(b, rB)` in screen space (Y-down).
	 * When one circle encloses the other (or centers coincide), collapses cleanly to the enclosing circle.
	 */
	fun contour(a: Offset, rA: Float, b: Offset, rB: Float): CapsuleContour {
		val dx = b.x - a.x
		val dy = b.y - a.y
		val dist = hypot(dx, dy)
		val radiusA = rA.coerceAtLeast(0.5f)
		val radiusB = rB.coerceAtLeast(0.5f)
		if (dist <= abs(radiusA - radiusB) + 1e-3f) {
			return if (radiusA >= radiusB) CapsuleContour.Circle(a, radiusA) else CapsuleContour.Circle(b, radiusB)
		}
		val baseAngle = atan2(dy, dx)
		val cosBeta = ((radiusA - radiusB) / dist).coerceIn(-1f, 1f)
		val beta = acos(cosBeta)
		val leftAngle = baseAngle - beta
		val rightAngle = baseAngle + beta

		val aLeft = Offset(a.x + cos(leftAngle) * radiusA, a.y + sin(leftAngle) * radiusA)
		val aRight = Offset(a.x + cos(rightAngle) * radiusA, a.y + sin(rightAngle) * radiusA)
		val bLeft = Offset(b.x + cos(leftAngle) * radiusB, b.y + sin(leftAngle) * radiusB)
		val bRight = Offset(b.x + cos(rightAngle) * radiusB, b.y + sin(rightAngle) * radiusB)

		// Clockwise sweep in screen coordinates (Y-down):
		// On circle B: from bLeft (leftAngle) clockwise across the tip (+baseAngle) to bRight (rightAngle) -> sweep = +2*beta.
		// On circle A: from aRight (rightAngle) clockwise across the tail (baseAngle + PI) to aLeft (leftAngle) -> sweep = 360 - 2*beta.
		val toDeg = (180.0 / PI).toFloat()
		val leftDeg = leftAngle * toDeg
		val rightDeg = rightAngle * toDeg
		val sweepB = (2f * beta * toDeg).coerceIn(0f, 360f)
		val sweepA = (360f - sweepB).coerceIn(0f, 360f)
		return CapsuleContour.Tapered(
			centerA = a,
			radiusA = radiusA,
			centerB = b,
			radiusB = radiusB,
			aLeft = aLeft,
			aRight = aRight,
			bLeft = bLeft,
			bRight = bRight,
			arcAStartDeg = rightDeg,
			arcASweepDeg = sweepA,
			arcBStartDeg = leftDeg,
			arcBSweepDeg = sweepB,
		)
	}

	/** Signed distance from screen point [p] to the capsule boundary (<= 0 when inside). */
	fun signedDistance(p: Offset, a: Offset, rA: Float, b: Offset, rB: Float): Float {
		val ex = b.x - a.x
		val ey = b.y - a.y
		val len2 = ex * ex + ey * ey
		val t = if (len2 > 1e-6f) (((p.x - a.x) * ex + (p.y - a.y) * ey) / len2).coerceIn(0f, 1f) else 0f
		val cx = a.x + ex * t
		val cy = a.y + ey * t
		val r = rA + (rB - rA) * t
		return hypot(p.x - cx, p.y - cy) - r
	}

	/**
	 * Position of the interactive radius handle on screen for endpoint A (`endB = false`) or B (`endB = true`).
	 * Lies on the outer rim perpendicular to `A -> B` (or to the right when `A == B`).
	 */
	fun radiusHandle(placed: PlacedScreenCapsule, endB: Boolean): Offset {
		val center = if (endB) placed.screenB else placed.screenA
		val radius = if (endB) placed.screenRadiusB else placed.screenRadiusA
		val dx = placed.screenB.x - placed.screenA.x
		val dy = placed.screenB.y - placed.screenA.y
		val dist = hypot(dx, dy)
		val (nx, ny) = if (dist > 1e-3f) (-dy / dist) to (dx / dist) else 1f to 0f
		return Offset(center.x + nx * radius, center.y + ny * radius)
	}

	/** Nearest vertex index and world distance to `(wx, wy)` in flat `[x0, y0, ...]` world positions. */
	fun nearestVertex(positions: FloatArray, wx: Float, wy: Float): Pair<Int, Float>? {
		val count = positions.size / 2
		if (count <= 0) return null
		var bestIdx = 0
		var bestDist2 = Float.POSITIVE_INFINITY
		for (i in 0 until count) {
			val dx = positions[i * 2] - wx
			val dy = positions[i * 2 + 1] - wy
			val d2 = dx * dx + dy * dy
			if (d2 < bestDist2) {
				bestDist2 = d2
				bestIdx = i
			}
		}
		return bestIdx to kotlin.math.sqrt(bestDist2)
	}

	/** True when world point `(wx, wy)` lies inside any triangle of the mesh. */
	fun pointInMesh(positions: FloatArray, indices: IntArray, wx: Float, wy: Float): Boolean {
		var t = 0
		while (t + 2 < indices.size) {
			val ia = indices[t] * 2
			val ib = indices[t + 1] * 2
			val ic = indices[t + 2] * 2
			if (ia + 1 < positions.size && ib + 1 < positions.size && ic + 1 < positions.size) {
				val ax = positions[ia]; val ay = positions[ia + 1]
				val bx = positions[ib]; val by = positions[ib + 1]
				val cx = positions[ic]; val cy = positions[ic + 1]
				val v0x = cx - ax; val v0y = cy - ay
				val v1x = bx - ax; val v1y = by - ay
				val v2x = wx - ax; val v2y = wy - ay
				val dot00 = v0x * v0x + v0y * v0y
				val dot01 = v0x * v1x + v0y * v1y
				val dot02 = v0x * v2x + v0y * v2y
				val dot11 = v1x * v1x + v1y * v1y
				val dot12 = v1x * v2x + v1y * v2y
				val denom = dot00 * dot11 - dot01 * dot01
				if (abs(denom) > 1e-8f) {
					val inv = 1f / denom
					val u = (dot11 * dot02 - dot01 * dot12) * inv
					val v = (dot00 * dot12 - dot01 * dot02) * inv
					if (u >= -1e-4f && v >= -1e-4f && u + v <= 1.0001f) return true
				}
			}
			t += 3
		}
		return false
	}

	/**
	 * All non-target drawables that can carry a collider, filtered to visible layers when [visibleLayerIds] is given.
	 */
	fun candidateMeshes(
		model: RigPreviewModel,
		excludedTargets: Set<String>,
		visibleLayerIds: Set<String>? = null,
		pinnedAwayReferenceIds: Set<String> = emptySet(),
	): List<Drawable> {
		val puppet = model.rig.puppet
		return puppet.drawables.filter { drawable ->
			val mesh = drawable.mesh ?: return@filter false
			if (mesh.vertexCount <= 0) return@filter false
			if (drawable.id.raw in excludedTargets) return@filter false
			val layerId = model.rig.layerOf(drawable.id.raw)
			if (layerId != null && layerId in model.referenceLayerIds) return@filter false
			if (layerId != null && layerId in pinnedAwayReferenceIds) return@filter false
			if (visibleLayerIds != null) {
				if (layerId != null) layerId in visibleLayerIds else drawable.isVisible
			} else {
				drawable.isVisible
			}
		}
	}

	/**
	 * Picks the best non-target mesh and vertex under `(wx, wy)`:
	 * 1. Front-most candidate mesh whose triangulated silhouette contains `(wx, wy)` (highest drawOrder).
	 * 2. Otherwise the candidate mesh with the closest vertex within [maxWorldReach].
	 */
	fun pickCandidateVertex(
		candidates: List<Drawable>,
		geometry: RigDeformedGeometry,
		wx: Float,
		wy: Float,
		maxWorldReach: Float,
	): Pair<String, Int>? {
		var hitMesh: String? = null
		var hitVertex = 0
		var hitOrder = Float.NEGATIVE_INFINITY
		for (drawable in candidates) {
			val mesh = drawable.mesh ?: continue
			val positions = geometry.worldPositions[drawable.id] ?: continue
			if (!pointInMesh(positions, mesh.indices, wx, wy)) continue
			val order = geometry.drawOrder[drawable.id] ?: drawable.drawOrder
			if (order >= hitOrder) {
				val nearest = nearestVertex(positions, wx, wy) ?: continue
				hitOrder = order
				hitMesh = drawable.id.raw
				hitVertex = nearest.first
			}
		}
		if (hitMesh != null) return hitMesh to hitVertex

		var bestMesh: String? = null
		var bestVertex = 0
		var bestDist = maxWorldReach
		for (drawable in candidates) {
			val positions = geometry.worldPositions[drawable.id] ?: continue
			val (vertex, dist) = nearestVertex(positions, wx, wy) ?: continue
			if (dist <= bestDist) {
				bestDist = dist
				bestMesh = drawable.id.raw
				bestVertex = vertex
			}
		}
		return bestMesh?.let { it to bestVertex }
	}

	/** True when `(wx, wy)` lands inside one of the simulated target meshes. */
	fun hitsTargetMesh(puppet: PuppetModel, geometry: RigDeformedGeometry, targets: Set<String>, wx: Float, wy: Float): Boolean {
		for (drawable in puppet.drawables) {
			if (drawable.id.raw !in targets) continue
			val mesh = drawable.mesh ?: continue
			val positions = geometry.worldPositions[drawable.id] ?: continue
			if (pointInMesh(positions, mesh.indices, wx, wy)) return true
		}
		return false
	}

	/**
	 * Creates a well-proportioned default capsule on [meshId] spanning its major axis inside the mesh,
	 * useful for "+ Add obstacle" in the simulation panel.
	 */
	fun defaultColliderForMesh(meshId: String, positions: FloatArray, defaultRadius: Float = DEFAULT_RADIUS): SimCollider {
		val count = positions.size / 2
		if (count <= 1) return SimCollider(meshId, 0, 0, roundRadius(defaultRadius))
		var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
		var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
		var cx = 0f; var cy = 0f
		for (i in 0 until count) {
			val x = positions[i * 2]; val y = positions[i * 2 + 1]
			minX = min(minX, x); maxX = max(maxX, x)
			minY = min(minY, y); maxY = max(maxY, y)
			cx += x; cy += y
		}
		cx /= count; cy /= count
		val width = (maxX - minX).coerceAtLeast(1f)
		val height = (maxY - minY).coerceAtLeast(1f)
		val horizontal = width >= height
		val aTargetX = if (horizontal) cx - width * 0.22f else cx
		val aTargetY = if (horizontal) cy else cy + height * 0.22f
		val bTargetX = if (horizontal) cx + width * 0.22f else cx
		val bTargetY = if (horizontal) cy else cy - height * 0.22f
		val a = nearestVertex(positions, aTargetX, aTargetY)?.first ?: 0
		val b = nearestVertex(positions, bTargetX, bTargetY)?.first ?: a
		val minor = min(width, height)
		val radius = roundRadius((minor * 0.28f).coerceIn(10f, 80f))
		return SimCollider(meshId, a, b, radius, radius, 0f)
	}

	/**
	 * Re-binds [collider] onto [targetMeshId], snapping endpoints A and B to the closest vertices on the new mesh
	 * relative to their current world positions (or falling back to a default span if the old mesh is unavailable).
	 */
	fun rebindColliderToMesh(
		collider: SimCollider,
		targetMeshId: String,
		geometry: RigDeformedGeometry,
	): SimCollider {
		val targetPositions = geometry.worldPositions[DrawableId(targetMeshId)]
			?: return collider.copy(mesh = targetMeshId, a = 0, b = 0)
		val sourcePositions = geometry.worldPositions[DrawableId(collider.mesh)]
		if (sourcePositions == null || max(collider.a, collider.b) * 2 + 1 >= sourcePositions.size) {
			val fresh = defaultColliderForMesh(targetMeshId, targetPositions, collider.radius)
			return collider.copy(mesh = targetMeshId, a = fresh.a, b = fresh.b)
		}
		val ax = sourcePositions[collider.a * 2]; val ay = sourcePositions[collider.a * 2 + 1]
		val bx = sourcePositions[collider.b * 2]; val by = sourcePositions[collider.b * 2 + 1]
		val newA = nearestVertex(targetPositions, ax, ay)?.first ?: 0
		val newB = if (collider.a == collider.b) newA else nearestVertex(targetPositions, bx, by)?.first ?: newA
		return collider.copy(mesh = targetMeshId, a = newA, b = newB)
	}
}
