package io.github.psd2live.core.scene

import io.github.psd2live.core.AdaptiveMeshGenerator
import io.github.psd2live.core.DeformPathTools
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneDeformPathPoint
import io.github.psd2live.document.scene.SceneGluePair
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.document.transform
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.rig.edit.MeshTopologyEdit
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.edit.withMeshTopologyEdit
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.canvasToParentSpaceForRig
import io.github.psd2live.util.IdentityWeakCache
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin

/**
 * Direct Immediate-Mode mutations over [SceneState].
 *
 * Guarantees strict separation of concerns:
 * - Mesh vertex/topology edits mutate ONLY the target [ArtMeshNode] (never pixels, never sibling meshes sharing the same asset).
 * - Explicit mesh rebuild rebuilds ONLY the target [ArtMeshNode] from [AssetPool] and projects keyforms/weights/paths via barycentric binding.
 * - Deformer and keyform edits mutate ONLY deformers/keyforms with zero asset or UV side effects.
 */
internal object SceneMutations {
	private const val RIG_EXT_PREFIX = "rigir_ext:"

	private class CachedExtPuppet(val puppet: PuppetModel?)

	private val extPuppetCache = IdentityWeakCache<List<String>, CachedExtPuppet>()

	private fun extPuppet(scene: SceneState): PuppetModel? {
		val entries = scene.authoredVirtualBones
		if (entries.isEmpty()) return null
		return extPuppetCache.getOrPut(entries) {
			val raw = entries.firstOrNull { it.startsWith(RIG_EXT_PREFIX) }?.removePrefix(RIG_EXT_PREFIX)
			val puppet = raw?.let { RigIrMapper.fromIr(RigIrBinary.decode(Base64.getDecoder().decode(it))) }
			CachedExtPuppet(puppet)
		}.puppet
	}

	internal fun rotationHandleLength(scene: SceneState, deformerId: String): Float =
		(extPuppet(scene)?.deformers?.firstOrNull { it.id.raw == deformerId } as? Deformer.Rotation)?.handleLength ?: 100f

	internal fun hasRotationBlendShapes(scene: SceneState, deformerId: String): Boolean =
		(extPuppet(scene)?.deformers?.firstOrNull { it.id.raw == deformerId } as? Deformer.Rotation)?.blendShapes?.isNotEmpty() == true

	internal fun hasBoundRotationKeyforms(scene: SceneState, deformerId: String): Boolean =
		scene.keyforms.any {
			it.targetKind == SceneKeyformTargetKind.ROTATION &&
				it.targetId == deformerId &&
				it.coordinate.isNotEmpty() &&
				(it.originX != null || it.originY != null || it.angle != null || it.scale != null)
		}

	internal fun hasWarpBlendShapes(scene: SceneState, deformerId: String): Boolean =
		(extPuppet(scene)?.deformers?.firstOrNull { it.id.raw == deformerId } as? Deformer.Warp)?.blendShapes?.isNotEmpty() == true

	internal fun warpRestMatchesControlPoints(scene: SceneState, deformerId: String, node: WarpDeformerNode): Boolean {
		val entries = scene.keyforms.filter {
			it.targetKind == SceneKeyformTargetKind.WARP && it.targetId == deformerId && it.controlPoints != null
		}
		if (entries.isEmpty()) return true
		val defaults = scene.parameters.associate { it.id to it.default }
		val allAxes = entries.flatMapTo(HashSet()) { it.coordinate.keys }
		val restEntry = entries.firstOrNull {
			it.coordinate.keys == allAxes && isRestCoordinate(it.coordinate, defaults)
		} ?: return false
		return restEntry.controlPoints!!.contentEquals(node.controlPoints)
	}

	internal fun hasMeshDeformsAtRest(scene: SceneState, meshId: String): Boolean =
		extPuppet(scene)?.drawables?.firstOrNull { it.id.raw == meshId }?.blendShapes?.isNotEmpty() == true ||
			scene.keyforms.any {
				it.targetKind == SceneKeyformTargetKind.MESH && it.targetId == meshId && it.vertexDeltas != null
			}

	/**
	 * Directly updates vertex rest positions (and optional asset-pixel UVs) on [meshId] only.
	 * When [nextAssetUvs] is null and [preserveImage] is true, recomputes [ArtMeshNode.assetUvs] through
	 * the mesh's own position-to-UV affine map ([RigGeometryTools.uvAffine]) so dragged vertices keep
	 * sampling the same image texels (matching `DrawableMesh.movedBy`).
	 * Never touches [AssetPool] or sibling meshes referencing the same [io.github.psd2live.document.asset.AssetId].
	 */
	fun editMeshVertices(
		scene: SceneState,
		meshId: String,
		nextRestPositions: FloatArray,
		nextAssetUvs: FloatArray? = null,
		preserveImage: Boolean = false,
	): SceneState {
		val target = scene.requireMesh(meshId)
		require(nextRestPositions.size == target.restPositions.size) {
			"Vertex count mismatch on $meshId: expected ${target.restPositions.size}, got ${nextRestPositions.size}"
		}
		require(nextRestPositions.all(Float::isFinite)) { "Mesh restPositions must be finite" }
		val uvs = when {
			nextAssetUvs != null -> nextAssetUvs
			preserveImage -> {
				val phi = RigGeometryTools.uvAffine(target.restPositions, target.assetUvs)
				if (phi == null) {
					target.assetUvs
				} else {
					FloatArray(target.assetUvs.size).also { out ->
						var i = 0
						while (i + 1 < nextRestPositions.size) {
							val x = nextRestPositions[i]
							val y = nextRestPositions[i + 1]
							out[i] = phi[0] * x + phi[1] * y + phi[4]
							out[i + 1] = phi[2] * x + phi[3] * y + phi[5]
							i += 2
						}
					}
				}
			}
			else -> target.assetUvs
		}
		require(uvs.size == nextRestPositions.size) {
			"assetUvs length (${uvs.size}) must match restPositions (${nextRestPositions.size})"
		}
		require(uvs.all(Float::isFinite)) { "Mesh assetUvs must be finite" }
		return scene.updateMesh(meshId) {
			it.copy(restPositions = nextRestPositions.copyOf(), assetUvs = uvs.copyOf())
		}
	}

	/**
	 * Directly replaces topology (`restPositions`, `assetUvs`, `indices`) of [meshId] only, re-projecting
	 * existing mesh keyforms, vertex groups, deform paths, and glues onto the new vertices via barycentric binding.
	 */
	fun editMeshTopology(
		scene: SceneState,
		meshId: String,
		nextRestPositions: FloatArray,
		nextAssetUvs: FloatArray,
		nextIndices: IntArray,
	): SceneState {
		val old = scene.requireMesh(meshId)
		require(nextRestPositions.all(Float::isFinite)) { "Mesh restPositions must be finite" }
		require(nextAssetUvs.all(Float::isFinite)) { "Mesh assetUvs must be finite" }
		val vertexCount = nextRestPositions.size / 2
		require(nextIndices.all { it in 0 until vertexCount }) { "Triangle indices out of range for $meshId" }
		val updatedMesh = old.copy(
			restPositions = nextRestPositions.copyOf(),
			assetUvs = nextAssetUvs.copyOf(),
			indices = nextIndices.copyOf(),
		)
		return rebindMeshDependents(scene.putMesh(updatedMesh), old, updatedMesh)
	}

	/**
	 * Explicitly rebuilds ONLY [meshId]'s triangle mesh from its referenced asset in [assets].
	 * Sibling [ArtMeshNode]s referencing the same [io.github.psd2live.document.asset.AssetId] remain byte-exact untouched.
	 */
	fun rebuildMeshFromAsset(
		scene: SceneState,
		assets: AssetPool,
		meshId: String,
		layer: SourceLayer,
		settings: MeshSettings = MeshSettings(),
		alphaThreshold: Int = 10,
		coverAllAlpha: Boolean = false,
	): SceneState {
		val old = scene.requireMesh(meshId)
		val asset = assets.require(old.assetId)
		val raster = asset.raster
		val generated = AdaptiveMeshGenerator.generate(
			width = raster.width,
			height = raster.height,
			rgba = raster.rgba,
			alphaThreshold = alphaThreshold,
			settings = settings,
			coverAllAlpha = coverAllAlpha,
		) ?: throw IllegalArgumentException("Asset ${old.assetId.raw} has no visible pixels to mesh for $meshId")

		val space = LayerSpace.of(layer)
		val transform = layer.transform
		val assetUvs = generated.positions.copyOf()
		val canvasPositions = FloatArray(assetUvs.size)
		var i = 0
		while (i + 1 < assetUvs.size) {
			val fx = space.rasterToCanvasX(assetUvs[i])
			val fy = space.rasterToCanvasY(assetUvs[i + 1])
			if (transform.isIdentity) {
				canvasPositions[i] = fx
				canvasPositions[i + 1] = fy
			} else {
				canvasPositions[i] = transform.x(fx, fy)
				canvasPositions[i + 1] = transform.y(fx, fy)
			}
			i += 2
		}
		val restPositions = if (old.parentDeformerId == null) canvasPositions else {
			val puppet = SceneStateMapper.toPuppetModel(scene)
			canvasToParentSpaceForRig(puppet)(DrawableId(meshId), canvasPositions) ?: canvasPositions
		}
		return editMeshTopology(scene, meshId, restPositions, assetUvs, generated.indices)
	}

	/**
	 * Direct Immediate-Mode Warp control point edit with zero asset/mesh/UV side effects.
	 * Shifts every bound warp keyform cell by the rest displacement `(nextControlPoints - oldControlPoints)`
	 * so relative parameter deformations are preserved (matching `CanvasEdits` rest warp drag semantics).
	 */
	fun editWarpControlPoints(scene: SceneState, deformerId: String, nextControlPoints: FloatArray): SceneState {
		val oldNode = scene.requireDeformer(deformerId)
		require(oldNode is WarpDeformerNode) { "Deformer $deformerId is not a Warp deformer" }
		require(nextControlPoints.size == oldNode.controlPoints.size) {
			"Warp control point count mismatch on $deformerId"
		}
		require(nextControlPoints.all(Float::isFinite)) { "Warp control points must be finite" }
		val shift = FloatArray(nextControlPoints.size) { i -> nextControlPoints[i] - oldNode.controlPoints[i] }
		val updated = scene.updateDeformer(deformerId) { node ->
			(node as WarpDeformerNode).copy(controlPoints = nextControlPoints.copyOf())
		}
		val defaults = updated.parameters.associate { it.id to it.default }
		var keyformsChanged = false
		val nextKeyforms = updated.keyforms.map { entry ->
			val cp = entry.controlPoints
			if (entry.targetKind == SceneKeyformTargetKind.WARP &&
				entry.targetId == deformerId &&
				cp != null &&
				cp.size == shift.size
			) {
				keyformsChanged = true
				val shifted = if (isRestCoordinate(entry.coordinate, defaults) && cp.contentEquals(oldNode.controlPoints)) {
					nextControlPoints.copyOf()
				} else {
					FloatArray(cp.size) { i -> cp[i] + shift[i] }
				}
				entry.copy(controlPoints = shifted)
			} else entry
		}
		return if (keyformsChanged) updated.copy(keyforms = nextKeyforms) else updated
	}

	/**
	 * Direct Immediate-Mode Rotation edit from the 4-float canvas handle `[ox, oy, tx, ty]`, computing
	 * origin, continuous unwrapped angle, and scale with exact `CanvasEdits` parity.
	 */
	fun editRotationHandle(
		scene: SceneState,
		deformerId: String,
		points: FloatArray,
		keepScale: Boolean = false,
		handleLength: Float = rotationHandleLength(scene, deformerId),
	): SceneState {
		require(points.size == 4) { "Rotation handle requires 4 coordinates [ox, oy, tx, ty], got ${points.size}" }
		require(points.all(Float::isFinite)) { "Rotation handle points must be finite" }
		val node = scene.requireDeformer(deformerId)
		require(node is RotationDeformerNode) { "Deformer $deformerId is not a Rotation deformer" }
		val dx = points[2] - points[0]
		val dy = points[3] - points[1]
		val shownRadians = (node.angle + node.baseAngle) * PI.toFloat() / 180f
		val prevLen = hypot(cos(shownRadians) * handleLength * node.scale, sin(shownRadians) * handleLength * node.scale)
		val prevScale = (prevLen / handleLength).coerceAtLeast(1e-5f)
		val scale = if (keepScale) prevScale else (hypot(dx, dy) / handleLength).coerceAtLeast(1e-5f)
		require(scale > 1e-5f) { "Rotation scale must be positive" }
		val wrapped = atan2(dy, dx) * 180f / PI.toFloat() - node.baseAngle
		val reference = node.angle
		val angle = wrapped + 360f * round((reference - wrapped) / 360f)
		return editRotationPivot(
			scene = scene,
			deformerId = deformerId,
			originX = points[0],
			originY = points[1],
			angle = angle,
			scale = scale,
		)
	}

	/** Direct Immediate-Mode Rotation pivot edit with zero asset/mesh/UV side effects. */
	fun editRotationPivot(
		scene: SceneState,
		deformerId: String,
		originX: Float? = null,
		originY: Float? = null,
		angle: Float? = null,
		scale: Float? = null,
	): SceneState {
		val updated = scene.updateDeformer(deformerId) { node ->
			require(node is RotationDeformerNode) { "Deformer $deformerId is not a Rotation deformer" }
			originX?.let { require(it.isFinite()) { "originX must be finite" } }
			originY?.let { require(it.isFinite()) { "originY must be finite" } }
			angle?.let { require(it.isFinite()) { "angle must be finite" } }
			scale?.let { require(it.isFinite()) { "scale must be finite" } }
			node.copy(
				originX = originX ?: node.originX,
				originY = originY ?: node.originY,
				angle = angle ?: node.angle,
				scale = scale ?: node.scale,
			)
		}
		val defaults = updated.parameters.associate { it.id to it.default }
		var keyformsChanged = false
		val nextKeyforms = updated.keyforms.map { entry ->
			if (entry.targetKind == SceneKeyformTargetKind.ROTATION &&
				entry.targetId == deformerId &&
				(entry.originX != null || entry.originY != null || entry.angle != null || entry.scale != null) &&
				isRestCoordinate(entry.coordinate, defaults)
			) {
				keyformsChanged = true
				entry.copy(
					originX = originX ?: entry.originX,
					originY = originY ?: entry.originY,
					angle = angle ?: entry.angle,
					scale = scale ?: entry.scale,
				)
			} else entry
		}
		return if (keyformsChanged) updated.copy(keyforms = nextKeyforms) else updated
	}

	private fun isRestCoordinate(coordinate: Map<String, Float>, defaults: Map<String, Float>): Boolean =
		coordinate.isEmpty() || coordinate.all { (pid, value) -> abs(value - (defaults[pid] ?: 0f)) <= 1e-4f }

	/** Direct Immediate-Mode keyform upsert on [SceneState] with zero asset/mesh UV side effects. */
	fun setKeyform(scene: SceneState, entry: SceneKeyformEntry): SceneState {
		require(entry.coordinate.values.all(Float::isFinite)) { "Keyform coordinate values must be finite" }
		entry.vertexDeltas?.let { require(it.all(Float::isFinite)) { "Keyform vertexDeltas must be finite" } }
		entry.controlPoints?.let { require(it.all(Float::isFinite)) { "Keyform controlPoints must be finite" } }
		val idx = scene.keyforms.indexOfFirst {
			it.targetKind == entry.targetKind && it.targetId == entry.targetId && it.coordinate == entry.coordinate
		}
		val next = if (idx < 0) scene.keyforms + entry else scene.keyforms.toMutableList().also { it[idx] = entry }
		return scene.copy(keyforms = next)
	}

	/**
	 * Validates that [mesh] has matching finite vertex/UV pairs and in-range non-degenerate triangle indices.
	 */
	fun validateMesh(mesh: DrawableMesh) {
		val count = mesh.vertexCount
		require(count >= 3) { "Mesh must have at least 3 vertices" }
		require(mesh.positions.size == count * 2 && mesh.uvs.size == count * 2) { "Mesh vertex/UV count mismatch" }
		require(mesh.positions.all(Float::isFinite) && mesh.uvs.all(Float::isFinite)) { "Mesh coordinates must be finite" }
		require(mesh.indices.size >= 3 && mesh.indices.size % 3 == 0) { "Mesh indices must form triangles" }
		for (idx in mesh.indices) {
			require(idx in 0 until count) { "Mesh triangle index out of range: $idx" }
		}
	}

	/**
	 * Shared barycentric vertex-source binder used by [rebindMeshDependents] and spatial remesh
	 * resampling. Maps every vertex in [newPositions] to either an exact/nearest vertex in
	 * [oldPositions] or normalized barycentric coordinates inside an old triangle
	 * (with floating-point conditioning tolerance so vertices outside the silhouette fall back cleanly).
	 */
	fun bindVertexSources(
		oldPositions: FloatArray,
		oldIndices: IntArray,
		newPositions: FloatArray,
		checkpoint: () -> Unit = {},
	): List<VertexSource> {
		val oldCount = oldPositions.size / 2
		val newCount = newPositions.size / 2
		val coordinateScale = oldPositions.maxOfOrNull { abs(it) } ?: 1f
		fun nearestOld(x: Float, y: Float): Int {
			var best = 0
			var bestDist = Float.POSITIVE_INFINITY
			for (v in 0 until oldCount) {
				val dx = oldPositions[v * 2] - x
				val dy = oldPositions[v * 2 + 1] - y
				val dist = dx * dx + dy * dy
				if (dist < bestDist) {
					bestDist = dist
					best = v
				}
			}
			return best
		}
		return List(newCount) { vertex ->
			checkpoint()
			val x = newPositions[vertex * 2]
			val y = newPositions[vertex * 2 + 1]
			val nearest = if (vertex < oldCount && oldPositions[vertex * 2] == x && oldPositions[vertex * 2 + 1] == y) vertex
			else nearestOld(x, y)
			if (abs(oldPositions[nearest * 2] - x) <= 1e-6f && abs(oldPositions[nearest * 2 + 1] - y) <= 1e-6f) {
				VertexSource.FromOld(nearest)
			} else {
				val bound = DeformPathTools.bind(oldPositions, oldIndices, x, y)
				val ax = oldPositions[bound.a * 2]; val ay = oldPositions[bound.a * 2 + 1]
				val bx = oldPositions[bound.b * 2]; val by = oldPositions[bound.b * 2 + 1]
				val cx = oldPositions[bound.c * 2]; val cy = oldPositions[bound.c * 2 + 1]
				val det = abs((by - cy) * (ax - cx) + (cx - bx) * (ay - cy))
				val gradient = maxOf(
					hypot(by - cy, cx - bx),
					hypot(cy - ay, ax - cx),
					hypot(ay - by, bx - ax),
				) / det.coerceAtLeast(1e-30f)
				val weightTolerance = maxOf(1e-4f, 4f * Math.ulp(maxOf(1f, coordinateScale)) * gradient)
				if (minOf(bound.wa, bound.wb, bound.wc) < -weightTolerance) {
					VertexSource.FromOld(nearest)
				} else {
					val a = bound.wa.coerceAtLeast(0f)
					val b = bound.wb.coerceAtLeast(0f)
					val c = bound.wc.coerceAtLeast(0f)
					val total = a + b + c
					VertexSource.BarycentricOf(bound.a, bound.b, bound.c, a / total, b / total, c / total)
				}
			}
		}
	}

	/**
	 * The rig extensions of [scene] with the blend shapes and influences of [old] projected onto [updated]. Entries that
	 * no longer fit [old] stay behind, as they do whenever a rig is built from the scene.
	 */
	private fun rebindExtensions(scene: SceneState, old: ArtMeshNode, updated: ArtMeshNode, sources: List<VertexSource>): List<String> {
		val entries = scene.authoredVirtualBones
		val (extensions, virtualBones) = SceneStateMapper.decodeRigExtensions(entries) ?: return entries
		val id = DrawableId(old.id)
		val held = extensions.drawables.firstOrNull { it.id == id }
		if (held == null || held.blendShapes.isEmpty() && held.influences.isEmpty()) return entries
		val edit = MeshTopologyEdit(DrawableMesh(updated.restPositions, updated.assetUvs, updated.indices), sources)
		val rebound = SceneStateMapper.toPuppetModel(scene.putMesh(old)).withMeshTopologyEdit(id, edit)
		return SceneStateMapper.encodeRigExtensions(rebound, virtualBones)
	}

	/** Projects keyform deltas, vertex groups, deform paths, glues and rig extensions from [old] topology onto [updated] topology. */
	private fun rebindMeshDependents(scene: SceneState, old: ArtMeshNode, updated: ArtMeshNode): SceneState {
		if (old.vertexCount == 0 || old.indices.size < 3 || updated.vertexCount == 0 || updated.indices.size < 3) {
			return scene
		}
		val sources = bindVertexSources(old.restPositions, old.indices, updated.restPositions)
		val nextKeyforms = scene.keyforms.map { entry ->
			val oldDeltas = entry.vertexDeltas
			if (entry.targetKind != SceneKeyformTargetKind.MESH || entry.targetId != old.id ||
				oldDeltas == null || oldDeltas.size != old.restPositions.size
			) {
				entry
			} else {
				val projected = FloatArray(updated.restPositions.size)
				for (v in 0 until updated.vertexCount) {
					when (val s = sources[v]) {
						is VertexSource.FromOld -> {
							projected[v * 2] = oldDeltas[s.oldIndex * 2]
							projected[v * 2 + 1] = oldDeltas[s.oldIndex * 2 + 1]
						}
						is VertexSource.BarycentricOf -> {
							projected[v * 2] = oldDeltas[s.oldA * 2] * s.wa + oldDeltas[s.oldB * 2] * s.wb + oldDeltas[s.oldC * 2] * s.wc
							projected[v * 2 + 1] = oldDeltas[s.oldA * 2 + 1] * s.wa + oldDeltas[s.oldB * 2 + 1] * s.wb + oldDeltas[s.oldC * 2 + 1] * s.wc
						}
						is VertexSource.LerpOf -> {
							projected[v * 2] = oldDeltas[s.oldA * 2] * (1f - s.t) + oldDeltas[s.oldB * 2] * s.t
							projected[v * 2 + 1] = oldDeltas[s.oldA * 2 + 1] * (1f - s.t) + oldDeltas[s.oldB * 2 + 1] * s.t
						}
						is VertexSource.AverageOf -> {
							val inv = 1f / s.oldIndices.size.coerceAtLeast(1)
							var dx = 0f; var dy = 0f
							for (idx in s.oldIndices) { dx += oldDeltas[idx * 2]; dy += oldDeltas[idx * 2 + 1] }
							projected[v * 2] = dx * inv
							projected[v * 2 + 1] = dy * inv
						}
						is VertexSource.WeightedOf -> {
							var dx = 0f; var dy = 0f
							for (k in s.indices.indices) {
								val idx = s.indices[k]; val w = s.weights[k]
								dx += oldDeltas[idx * 2] * w; dy += oldDeltas[idx * 2 + 1] * w
							}
							projected[v * 2] = dx
							projected[v * 2 + 1] = dy
						}
					}
				}
				entry.copy(vertexDeltas = projected)
			}
		}
		val nextGroups = scene.vertexGroups.map { group ->
			if (group.meshId != old.id || group.weights.size != old.vertexCount) group
			else {
				val projected = FloatArray(updated.vertexCount) { v ->
					when (val s = sources[v]) {
						is VertexSource.FromOld -> group.weights[s.oldIndex].coerceIn(0f, 1f)
						is VertexSource.BarycentricOf ->
							(group.weights[s.oldA] * s.wa + group.weights[s.oldB] * s.wb + group.weights[s.oldC] * s.wc).coerceIn(0f, 1f)
						is VertexSource.LerpOf ->
							(group.weights[s.oldA] * (1f - s.t) + group.weights[s.oldB] * s.t).coerceIn(0f, 1f)
						is VertexSource.AverageOf -> {
							val avg = s.oldIndices.sumOf { group.weights[it].toDouble() } / s.oldIndices.size.coerceAtLeast(1)
							avg.toFloat().coerceIn(0f, 1f)
						}
						is VertexSource.WeightedOf -> {
							var sum = 0f
							for (k in s.indices.indices) sum += group.weights[s.indices[k]] * s.weights[k]
							sum.coerceIn(0f, 1f)
						}
					}
				}
				group.copy(weights = projected)
			}
		}
		val nextPaths = scene.deformPaths.map { path ->
			if (path.meshId != old.id) path
			else path.copy(
				points = path.points.map { pt ->
					val maxOld = old.vertexCount - 1
					val a = pt.a.coerceIn(0, maxOld)
					val b = pt.b.coerceIn(0, maxOld)
					val c = pt.c.coerceIn(0, maxOld)
					val px = old.restPositions[a * 2] * pt.wa + old.restPositions[b * 2] * pt.wb + old.restPositions[c * 2] * pt.wc
					val py = old.restPositions[a * 2 + 1] * pt.wa + old.restPositions[b * 2 + 1] * pt.wb + old.restPositions[c * 2 + 1] * pt.wc
					val rebound = DeformPathTools.bind(updated.restPositions, updated.indices, px, py, pt.corner)
					SceneDeformPathPoint(rebound.a, rebound.b, rebound.c, rebound.wa, rebound.wb, rebound.wc, rebound.corner)
				},
			)
		}
		fun nearestUpdatedVertex(oldIdx: Int): Int {
			val safeOld = oldIdx.coerceIn(0, old.vertexCount - 1)
			val ox = old.restPositions[safeOld * 2]
			val oy = old.restPositions[safeOld * 2 + 1]
			var best = 0
			var bestDist = Float.POSITIVE_INFINITY
			for (v in 0 until updated.vertexCount) {
				val dx = updated.restPositions[v * 2] - ox
				val dy = updated.restPositions[v * 2 + 1] - oy
				val d = dx * dx + dy * dy
				if (d < bestDist) {
					bestDist = d
					best = v
				}
			}
			return best
		}
		val nextGlues = scene.glues.map { glue ->
			if (glue.meshA != old.id && glue.meshB != old.id) glue
			else glue.copy(
				pairs = glue.pairs.map { pair ->
					SceneGluePair(
						indexA = if (glue.meshA == old.id) nearestUpdatedVertex(pair.indexA) else pair.indexA,
						indexB = if (glue.meshB == old.id) nearestUpdatedVertex(pair.indexB) else pair.indexB,
						weightA = pair.weightA,
						weightB = pair.weightB,
					)
				},
			)
		}
		return scene.copy(
			keyforms = nextKeyforms,
			vertexGroups = nextGroups,
			deformPaths = nextPaths,
			glues = nextGlues,
			authoredVirtualBones = rebindExtensions(scene, old, updated, sources),
		)
	}
}
