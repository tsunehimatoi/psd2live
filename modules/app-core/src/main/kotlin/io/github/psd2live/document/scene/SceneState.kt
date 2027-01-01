/** Authoritative immediate-mode scene graph data model for meshes, deformers, parts, parameters, and overlays. */
package io.github.psd2live.document.scene

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.format.compile.RigIrBinary
import java.util.Base64
import kotlin.math.cos
import kotlin.math.sin

/** Child reference inside a [PartNode] or [SceneState.rootChildren]. */
sealed interface SceneChildRef {
	val id: String

	data class PartRef(override val id: String) : SceneChildRef
	data class MeshRef(override val id: String) : SceneChildRef
}

/**
 * Immediate-Mode authoritative ArtMesh node.
 *
 * Stores geometry directly against its single [AssetPool] entry:
 * - [restPositions]: rest coordinates `[x0, y0, x1, y1, ...]` in the space of the parent deformer: 0..1 under a
 *   warp, canvas pixels without a parent. A project saved by an older `.cmo3` import has canvas pixels everywhere, and
 *   offsets that count from there.
 * - [assetUvs]: **asset pixel-space coordinates** `[u0, v0, u1, v1, ...]` in `[0..asset.width, 0..asset.height]`.
 *
 * Because [assetUvs] live in asset pixel space rather than atlas page space, repacking, resizing, rotating,
 * or moving tiles in `AtlasState` NEVER mutates any [ArtMeshNode].
 */
data class ArtMeshNode(
	val id: String,
	val name: String,
	val assetId: AssetId,
	val layerId: String? = null,
	val restPositions: FloatArray,
	val assetUvs: FloatArray,
	val indices: IntArray,
	val parentDeformerId: String? = null,
	val partId: String? = null,
	val drawOrder: Float = 500f,
	val opacity: Float = 1f,
	val maskedBy: List<String> = emptyList(),
	val invertMask: Boolean = false,
	val blendMode: String = "NORMAL",
	val visible: Boolean = true,
	val locked: Boolean = false,
	val userData: String = "",
	val meshingExplicit: Boolean = false,
	val meshingUserEdges: IntArray = IntArray(0),
	val meshingSupportEdges: IntArray = IntArray(0),
) {
	val vertexCount: Int get() = restPositions.size / 2
	val triangleCount: Int get() = indices.size / 3

	init {
		require(id.isNotBlank()) { "ArtMeshNode id must not be blank" }
		require(restPositions.size % 2 == 0) { "restPositions must be x/y pairs" }
		require(assetUvs.size == restPositions.size) { "assetUvs length (${assetUvs.size}) must match restPositions (${restPositions.size})" }
		require(indices.size % 3 == 0) { "indices must be triangles" }
	}

	/**
	 * Translates [assetUvs] by `(+dx, +dy)` asset pixels when the referenced asset's canvas expands on the
	 * left or top, keeping every vertex mapped to the exact same source pixel and canvas rest position.
	 */
	fun shiftedAssetUvs(dx: Float, dy: Float): ArtMeshNode {
		if (dx == 0f && dy == 0f) return this
		val shifted = FloatArray(assetUvs.size)
		var i = 0
		while (i + 1 < assetUvs.size) {
			shifted[i] = assetUvs[i] + dx
			shifted[i + 1] = assetUvs[i + 1] + dy
			i += 2
		}
		return copy(assetUvs = shifted)
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is ArtMeshNode) return false
		return id == other.id &&
			name == other.name &&
			assetId == other.assetId &&
			layerId == other.layerId &&
			restPositions.contentEquals(other.restPositions) &&
			assetUvs.contentEquals(other.assetUvs) &&
			indices.contentEquals(other.indices) &&
			parentDeformerId == other.parentDeformerId &&
			partId == other.partId &&
			drawOrder == other.drawOrder &&
			opacity == other.opacity &&
			maskedBy == other.maskedBy &&
			invertMask == other.invertMask &&
			blendMode == other.blendMode &&
			visible == other.visible &&
			locked == other.locked &&
			userData == other.userData &&
			meshingExplicit == other.meshingExplicit &&
			meshingUserEdges.contentEquals(other.meshingUserEdges) &&
			meshingSupportEdges.contentEquals(other.meshingSupportEdges)
	}

	override fun hashCode(): Int {
		var result = id.hashCode()
		result = 31 * result + name.hashCode()
		result = 31 * result + assetId.hashCode()
		result = 31 * result + (layerId?.hashCode() ?: 0)
		result = 31 * result + restPositions.contentHashCode()
		result = 31 * result + assetUvs.contentHashCode()
		result = 31 * result + indices.contentHashCode()
		result = 31 * result + (parentDeformerId?.hashCode() ?: 0)
		result = 31 * result + (partId?.hashCode() ?: 0)
		result = 31 * result + drawOrder.hashCode()
		result = 31 * result + opacity.hashCode()
		result = 31 * result + maskedBy.hashCode()
		result = 31 * result + invertMask.hashCode()
		result = 31 * result + blendMode.hashCode()
		result = 31 * result + visible.hashCode()
		result = 31 * result + locked.hashCode()
		result = 31 * result + userData.hashCode()
		result = 31 * result + meshingExplicit.hashCode()
		result = 31 * result + meshingUserEdges.contentHashCode()
		result = 31 * result + meshingSupportEdges.contentHashCode()
		return result
	}
}

/** Immediate-Mode authoritative deformer node (Warp lattice or Rotation pivot). */
sealed interface DeformerNode {
	val id: String
	val name: String
	val parentDeformerId: String?
	val partId: String?
	val opacity: Float
	val visible: Boolean
	val locked: Boolean

	fun withParent(nextParentId: String?): DeformerNode
	fun withPart(nextPartId: String?): DeformerNode
}

data class SceneBezierAnchor(
	val row: Int,
	val col: Int,
	val x: Float,
	val y: Float,
)

data class SceneBezierHandle(
	val row: Int,
	val col: Int,
	val dir: String,
	val x: Float,
	val y: Float,
)

data class SceneBezierControls(
	val rows: Int,
	val columns: Int,
	val anchors: List<SceneBezierAnchor>,
	val handles: List<SceneBezierHandle>,
	val residual: FloatArray,
	val basisFingerprint: String = "",
) {
	override fun equals(other: Any?): Boolean =
		this === other || (other is SceneBezierControls &&
			rows == other.rows && columns == other.columns &&
			anchors == other.anchors && handles == other.handles &&
			residual.contentEquals(other.residual) &&
			basisFingerprint == other.basisFingerprint)

	override fun hashCode(): Int {
		var r = rows
		r = 31 * r + columns
		r = 31 * r + anchors.hashCode()
		r = 31 * r + handles.hashCode()
		r = 31 * r + residual.contentHashCode()
		r = 31 * r + basisFingerprint.hashCode()
		return r
	}
}

data class WarpDeformerNode(
	override val id: String,
	override val name: String,
	override val parentDeformerId: String? = null,
	override val partId: String? = null,
	val rows: Int,
	val columns: Int,
	val controlPoints: FloatArray,
	override val opacity: Float = 1f,
	override val visible: Boolean = true,
	override val locked: Boolean = false,
	val isQuadTransform: Boolean = false,
	val bezierRows: Int = 2,
	val bezierColumns: Int = 2,
	val bezierControlsByKey: Map<String, SceneBezierControls> = emptyMap(),
) : DeformerNode {
	override fun withParent(nextParentId: String?): WarpDeformerNode = copy(parentDeformerId = nextParentId)
	override fun withPart(nextPartId: String?): WarpDeformerNode = copy(partId = nextPartId)

	override fun equals(other: Any?): Boolean =
		this === other || (other is WarpDeformerNode &&
			id == other.id && name == other.name && parentDeformerId == other.parentDeformerId &&
			partId == other.partId && rows == other.rows && columns == other.columns &&
			controlPoints.contentEquals(other.controlPoints) && opacity == other.opacity &&
			visible == other.visible && locked == other.locked && isQuadTransform == other.isQuadTransform &&
			bezierRows == other.bezierRows && bezierColumns == other.bezierColumns &&
			bezierControlsByKey == other.bezierControlsByKey)

	override fun hashCode(): Int {
		var r = id.hashCode()
		r = 31 * r + name.hashCode()
		r = 31 * r + (parentDeformerId?.hashCode() ?: 0)
		r = 31 * r + (partId?.hashCode() ?: 0)
		r = 31 * r + rows
		r = 31 * r + columns
		r = 31 * r + controlPoints.contentHashCode()
		r = 31 * r + opacity.hashCode()
		r = 31 * r + visible.hashCode()
		r = 31 * r + locked.hashCode()
		r = 31 * r + isQuadTransform.hashCode()
		r = 31 * r + bezierRows
		r = 31 * r + bezierColumns
		r = 31 * r + bezierControlsByKey.hashCode()
		return r
	}
}

data class RotationDeformerNode(
	override val id: String,
	override val name: String,
	override val parentDeformerId: String? = null,
	override val partId: String? = null,
	val originX: Float,
	val originY: Float,
	val angle: Float = 0f,
	val scale: Float = 1f,
	override val opacity: Float = 1f,
	override val visible: Boolean = true,
	override val locked: Boolean = false,
	val baseAngle: Float = 0f,
	val flipX: Boolean = false,
	val flipY: Boolean = false,
) : DeformerNode {
	val totalAngle: Float get() = baseAngle + angle

	override fun withParent(nextParentId: String?): RotationDeformerNode = copy(parentDeformerId = nextParentId)
	override fun withPart(nextPartId: String?): RotationDeformerNode = copy(partId = nextPartId)
}

data class PartNode(
	val id: String,
	val name: String,
	val parentPartId: String? = null,
	val children: List<SceneChildRef> = emptyList(),
	val visible: Boolean = true,
	val locked: Boolean = false,
)

data class SceneParameterNode(
	val id: String,
	val name: String,
	val min: Float,
	val max: Float,
	val default: Float,
	val repeat: Boolean = false,
	val kind: String = "NORMAL",
)

sealed interface SceneParameterTreeNode {
	data class ParamRef(val id: String) : SceneParameterTreeNode
	data class GroupNode(
		val id: String,
		val name: String,
		val initiallyOpen: Boolean = true,
		val children: List<SceneParameterTreeNode> = emptyList(),
		val labelColorKind: String? = null,
		val labelColorArgb: Int? = null,
	) : SceneParameterTreeNode
}

data class SceneParameterLink(
	val horizontal: String,
	val vertical: String,
)

enum class SceneKeyformTargetKind {
	MESH,
	WARP,
	ROTATION,
	PART,
	GLUE,
}

data class SceneKeyformEntry(
	val targetKind: SceneKeyformTargetKind,
	val targetId: String,
	val coordinate: Map<String, Float>,
	val vertexDeltas: FloatArray? = null,
	val controlPoints: FloatArray? = null,
	val originX: Float? = null,
	val originY: Float? = null,
	val angle: Float? = null,
	val scale: Float? = null,
	val opacity: Float? = null,
	val drawOrder: Float? = null,
	val multiplyColor: FloatArray? = null,
	val screenColor: FloatArray? = null,
	val glueIntensity: Float? = null,
	val flipX: Boolean? = null,
	val flipY: Boolean? = null,
) {
	override fun equals(other: Any?): Boolean =
		this === other || (other is SceneKeyformEntry &&
			targetKind == other.targetKind &&
			targetId == other.targetId &&
			coordinate == other.coordinate &&
			(vertexDeltas == null && other.vertexDeltas == null ||
				vertexDeltas != null && other.vertexDeltas != null && vertexDeltas.contentEquals(other.vertexDeltas)) &&
			(controlPoints == null && other.controlPoints == null ||
				controlPoints != null && other.controlPoints != null && controlPoints.contentEquals(other.controlPoints)) &&
			originX == other.originX && originY == other.originY &&
			angle == other.angle && scale == other.scale &&
			opacity == other.opacity && drawOrder == other.drawOrder &&
			(multiplyColor == null && other.multiplyColor == null ||
				multiplyColor != null && other.multiplyColor != null && multiplyColor.contentEquals(other.multiplyColor)) &&
			(screenColor == null && other.screenColor == null ||
				screenColor != null && other.screenColor != null && screenColor.contentEquals(other.screenColor)) &&
			glueIntensity == other.glueIntensity &&
			flipX == other.flipX && flipY == other.flipY)

	override fun hashCode(): Int {
		var r = targetKind.hashCode()
		r = 31 * r + targetId.hashCode()
		r = 31 * r + coordinate.hashCode()
		r = 31 * r + (vertexDeltas?.contentHashCode() ?: 0)
		r = 31 * r + (controlPoints?.contentHashCode() ?: 0)
		r = 31 * r + (originX?.hashCode() ?: 0)
		r = 31 * r + (originY?.hashCode() ?: 0)
		r = 31 * r + (angle?.hashCode() ?: 0)
		r = 31 * r + (scale?.hashCode() ?: 0)
		r = 31 * r + (opacity?.hashCode() ?: 0)
		r = 31 * r + (drawOrder?.hashCode() ?: 0)
		r = 31 * r + (multiplyColor?.contentHashCode() ?: 0)
		r = 31 * r + (screenColor?.contentHashCode() ?: 0)
		r = 31 * r + (glueIntensity?.hashCode() ?: 0)
		r = 31 * r + (flipX?.hashCode() ?: 0)
		r = 31 * r + (flipY?.hashCode() ?: 0)
		return r
	}
}

data class SceneGluePair(
	val indexA: Int,
	val indexB: Int,
	val weightA: Float,
	val weightB: Float,
)

data class SceneGlueNode(
	val id: String,
	val meshA: String,
	val meshB: String,
	val pairs: List<SceneGluePair>,
	val intensity: Float = 1f,
)

data class SceneDeformPathPoint(
	val a: Int,
	val b: Int,
	val c: Int,
	val wa: Float,
	val wb: Float,
	val wc: Float,
	val corner: Boolean = false,
)

data class SceneDeformPathNode(
	val id: String,
	val meshId: String,
	val points: List<SceneDeformPathPoint>,
	val width: Float = 50f,
	val hardness: Float = 50f,
	val closed: Boolean = false,
	val editLevel: Int = 2,
)

data class SceneVertexGroupNode(
	val name: String,
	val meshId: String,
	val kind: String,
	val weights: FloatArray,
) {
	override fun equals(other: Any?): Boolean =
		this === other || (other is SceneVertexGroupNode &&
			name == other.name && meshId == other.meshId && kind == other.kind && weights.contentEquals(other.weights))

	override fun hashCode(): Int {
		var r = name.hashCode()
		r = 31 * r + meshId.hashCode()
		r = 31 * r + kind.hashCode()
		r = 31 * r + weights.contentHashCode()
		return r
	}
}

/**
 * Lightweight canvas reference overlay node pointing directly to one [AssetId] in [io.github.psd2live.document.asset.AssetPool].
 */
data class SceneReferenceNode(
	val id: String = FIRST_ID,
	val assetId: AssetId,
	val rect: LayerCanvasRect,
	val opacity: Float = 0.5f,
	val visible: Boolean = true,
	val rotation: Float = 0f,
	val locked: Boolean = false,
	val under: Boolean = false,
	val pins: List<Map<String, Float>> = emptyList(),
) {
	init {
		require(id.isNotBlank()) { "SceneReferenceNode id must not be blank" }
		require(opacity in 0f..1f) { "Reference opacity must be in 0..1" }
		require(rotation.isFinite()) { "Reference rotation must be finite" }
	}

	companion object {
		/** The ID of a document's first reference image, which documents with a single one keep. */
		const val FIRST_ID = "reference"
	}
}

data class SceneParameterRole(
	val role: String,
	val parameters: List<String>,
)

/**
 * Single authoritative Immediate-Mode scene graph for all rigging entities: Parts, Deformers, ArtMeshes
 * (carrying asset-pixel-space [ArtMeshNode.assetUvs] decoupled from atlas pages), CanvasLayers, References,
 * Parameters, Keyforms, Glues, DeformPaths, VertexGroups, HitAreas, Motions, and Physics.
 */
data class SceneState(
	val canvasWidth: Int = 0,
	val canvasHeight: Int = 0,
	val worldOriginX: Float? = null,
	val worldOriginY: Float? = null,
	val pixelsPerUnit: Float? = null,
	val parts: List<PartNode> = emptyList(),
	val deformers: List<DeformerNode> = emptyList(),
	val meshes: List<ArtMeshNode> = emptyList(),
	val rootChildren: List<SceneChildRef> = emptyList(),
	val parameters: List<SceneParameterNode> = emptyList(),
	val keyforms: List<SceneKeyformEntry> = emptyList(),
	val glues: List<SceneGlueNode> = emptyList(),
	val deformPaths: List<SceneDeformPathNode> = emptyList(),
	val vertexGroups: List<SceneVertexGroupNode> = emptyList(),
	val layers: List<SceneLayerRecord> = emptyList(),
	val references: List<SceneReferenceNode> = emptyList(),
	val hitAreas: List<RigHitArea> = emptyList(),
	val motions: List<MotionClip> = emptyList(),
	val physics: List<RigPhysicsEdit> = emptyList(),
	val parameterTree: List<SceneParameterTreeNode> = emptyList(),
	val parameterLinks: List<SceneParameterLink> = emptyList(),
	val rootPartId: String? = null,
	val authoredParameterRoles: List<SceneParameterRole> = emptyList(),
	val authoredRestPose: Map<String, Float> = emptyMap(),
	val authoredVirtualBones: List<String> = emptyList(),
) {
	private val meshById: Map<String, ArtMeshNode> by lazy(LazyThreadSafetyMode.PUBLICATION) { meshes.associateBy { it.id } }
	private val deformerById: Map<String, DeformerNode> by lazy(LazyThreadSafetyMode.PUBLICATION) { deformers.associateBy { it.id } }
	private val partById: Map<String, PartNode> by lazy(LazyThreadSafetyMode.PUBLICATION) { parts.associateBy { it.id } }
	private val paramById: Map<String, SceneParameterNode> by lazy(LazyThreadSafetyMode.PUBLICATION) { parameters.associateBy { it.id } }
	private val layerById: Map<String, SceneLayerRecord> by lazy(LazyThreadSafetyMode.PUBLICATION) { layers.associateBy { it.id.raw } }
	private val referenceById: Map<String, SceneReferenceNode> by lazy(LazyThreadSafetyMode.PUBLICATION) { references.associateBy { it.id } }

	fun mesh(id: String): ArtMeshNode? = meshById[id]
	fun requireMesh(id: String): ArtMeshNode = meshById[id] ?: throw IllegalArgumentException("ArtMesh not found: $id")
	fun deformer(id: String): DeformerNode? = deformerById[id]
	fun requireDeformer(id: String): DeformerNode = deformerById[id] ?: throw IllegalArgumentException("Deformer not found: $id")
	fun part(id: String): PartNode? = partById[id]
	fun requirePart(id: String): PartNode = partById[id] ?: throw IllegalArgumentException("Part not found: $id")
	fun parameter(id: String): SceneParameterNode? = paramById[id]
	fun layer(id: String): SceneLayerRecord? = layerById[id]
	/** The first reference image: the one reference queries and renders compare against. */
	val reference: SceneReferenceNode? get() = references.firstOrNull()

	fun reference(id: String): SceneReferenceNode? = referenceById[id]

	fun meshesUsingAsset(assetId: AssetId): List<ArtMeshNode> = meshes.filter { it.assetId == assetId }

	/** All deformer IDs in the subtree rooted at [rootDeformerId] (including [rootDeformerId]). */
	fun deformerSubtreeIds(rootDeformerId: String): Set<String> {
		if (rootDeformerId !in deformerById) return emptySet()
		val childrenByParent = deformers.groupBy { it.parentDeformerId }
		val out = LinkedHashSet<String>()
		fun visit(id: String) {
			if (!out.add(id)) return
			childrenByParent[id]?.forEach { visit(it.id) }
		}
		visit(rootDeformerId)
		return out
	}

	/** All part IDs in the subtree rooted at [rootPartId] (including [rootPartId]). */
	fun partSubtreeIds(rootPartId: String): Set<String> {
		if (rootPartId !in partById) return emptySet()
		val out = LinkedHashSet<String>()
		fun visit(id: String) {
			if (!out.add(id)) return
			val part = partById[id] ?: return
			for (child in part.children) {
				if (child is SceneChildRef.PartRef) visit(child.id)
			}
		}
		visit(rootPartId)
		return out
	}

	fun putMesh(mesh: ArtMeshNode): SceneState {
		val idx = meshes.indexOfFirst { it.id == mesh.id }
		val next = if (idx < 0) meshes + mesh else meshes.toMutableList().also { it[idx] = mesh }
		return copy(meshes = next)
	}

	fun updateMesh(id: String, transform: (ArtMeshNode) -> ArtMeshNode): SceneState {
		val idx = meshes.indexOfFirst { it.id == id }
		if (idx < 0) throw IllegalArgumentException("ArtMesh not found: $id")
		val current = meshes[idx]
		val updated = transform(current)
		if (updated == current) return this
		val next = meshes.toMutableList()
		next[idx] = updated
		return copy(meshes = next)
	}

	fun updateDeformer(id: String, transform: (DeformerNode) -> DeformerNode): SceneState {
		val idx = deformers.indexOfFirst { it.id == id }
		if (idx < 0) throw IllegalArgumentException("Deformer not found: $id")
		val current = deformers[idx]
		val updated = transform(current)
		if (updated == current) return this
		val next = deformers.toMutableList()
		next[idx] = updated
		return copy(deformers = next)
	}

	/**
	 * Translates [ArtMeshNode.assetUvs] on every mesh referencing [assetId] by `(+dx, +dy)` and, when
	 * [clampWidth]/[clampHeight] are provided (asset shrink), clamps resulting UVs into `[0..clampWidth, 0..clampHeight]`
	 * so surviving pixels stay visually aligned while cropped vertices remain in bounds.
	 */
	fun remapAssetUvs(
		assetId: AssetId,
		dx: Float,
		dy: Float,
		clampWidth: Float? = null,
		clampHeight: Float? = null,
	): SceneState {
		if (dx == 0f && dy == 0f && clampWidth == null && clampHeight == null) return this
		var changed = false
		val nextMeshes = meshes.map { mesh ->
			if (mesh.assetId != assetId) mesh else {
				val src = mesh.assetUvs
				val dst = FloatArray(src.size)
				var meshChanged = false
				var i = 0
				while (i + 1 < src.size) {
					var u = src[i] + dx
					var v = src[i + 1] + dy
					if (clampWidth != null) u = u.coerceIn(0f, clampWidth)
					if (clampHeight != null) v = v.coerceIn(0f, clampHeight)
					dst[i] = u
					dst[i + 1] = v
					if (u != src[i] || v != src[i + 1]) meshChanged = true
					i += 2
				}
				if (meshChanged) {
					changed = true
					mesh.copy(assetUvs = dst)
				} else mesh
			}
		}
		return if (changed) copy(meshes = nextMeshes) else this
	}

	/**
	 * Updates [SceneReferenceNode.rect] for every reference overlay displaying [assetId] when the asset's
	 * pixel grid expands by `(padLeft, padTop, padRight, padBottom)` from `(oldWidth, oldHeight)`, preserving
	 * exact canvas alignment of existing pixels even when the reference overlay is rotated.
	 */
	fun shiftReferenceRects(
		assetId: AssetId,
		oldWidth: Int,
		oldHeight: Int,
		padLeft: Int,
		padTop: Int,
		padRight: Int,
		padBottom: Int,
	): SceneState {
		if (references.isEmpty() || (padLeft == 0 && padTop == 0 && padRight == 0 && padBottom == 0)) return this
		if (oldWidth <= 0 || oldHeight <= 0) return this
		var changed = false
		val nextRefs = references.map { ref ->
			if (ref.assetId != assetId) ref else {
				changed = true
				ref.copy(
					rect = expandCanvasRect(
						oldRect = ref.rect,
						oldWidth = oldWidth,
						oldHeight = oldHeight,
						padLeft = padLeft,
						padTop = padTop,
						padRight = padRight,
						padBottom = padBottom,
						rotationDeg = ref.rotation,
					),
				)
			}
		}
		return if (changed) copy(references = nextRefs) else this
	}

	/**
	 * True-deletes [meshIds] and cascades clean-up of dangling masks, glues, deform paths, vertex groups,
	 * keyforms, hitAreas, and Part/root child references. Leaves zero ghost IDs behind.
	 */
	fun removeMeshes(meshIds: Set<String>): SceneState {
		if (meshIds.isEmpty()) return this
		val (nextAuthoredVirtualBones, removedSliceIds) = pruneRigExtensionsForRemovedMeshes(authoredVirtualBones, meshIds)
		val allRemovedIds = if (removedSliceIds.isEmpty()) meshIds else meshIds + removedSliceIds
		val nextMeshes = meshes.filterNot { it.id in meshIds }.map { mesh ->
			val filteredMasks = mesh.maskedBy.filterNot { it in allRemovedIds }
			if (filteredMasks.size == mesh.maskedBy.size) mesh else mesh.copy(maskedBy = filteredMasks)
		}
		val nextParts = parts.map { part ->
			val filtered = part.children.filterNot { it is SceneChildRef.MeshRef && it.id in allRemovedIds }
			if (filtered.size == part.children.size) part else part.copy(children = filtered)
		}
		val nextRoot = rootChildren.filterNot { it is SceneChildRef.MeshRef && it.id in allRemovedIds }
		val removedGlueIds = glues.filter { it.meshA in meshIds || it.meshB in meshIds }.mapTo(HashSet()) { it.id }
		val nextKeyforms = keyforms.filterNot {
			(it.targetKind == SceneKeyformTargetKind.MESH && it.targetId in meshIds) ||
				(it.targetKind == SceneKeyformTargetKind.GLUE && it.targetId in removedGlueIds)
		}
		val nextGlues = glues.filterNot { it.meshA in meshIds || it.meshB in meshIds }
		val nextPaths = deformPaths.filterNot { it.meshId in meshIds }
		val nextGroups = vertexGroups.filterNot { it.meshId in meshIds }
		val nextHitAreas = RigHitAreaSpec.replaceMeshes(hitAreas, allRemovedIds.associateWith { emptyList() })
		return copy(
			parts = nextParts,
			meshes = nextMeshes,
			rootChildren = nextRoot,
			keyforms = nextKeyforms,
			glues = nextGlues,
			deformPaths = nextPaths,
			vertexGroups = nextGroups,
			hitAreas = nextHitAreas,
			authoredVirtualBones = nextAuthoredVirtualBones,
		)
	}

	private fun pruneRigExtensionsForRemovedMeshes(
		entries: List<String>,
		meshIds: Set<String>,
	): Pair<List<String>, Set<String>> {
		if (entries.isEmpty()) return entries to emptySet()
		val extPrefix = "rigir_ext:"
		val extIdx = entries.indexOfFirst { it.startsWith(extPrefix) }
		if (extIdx < 0) return entries to emptySet()
		val raw = entries[extIdx].removePrefix(extPrefix)
		val ir = runCatching { RigIrBinary.decode(Base64.getDecoder().decode(raw)) }.getOrNull()
			?: return entries to emptySet()
		val removedSliceIds = ir.surfaceSlices
			.filter { it.meshId in meshIds || it.id in meshIds }
			.mapTo(LinkedHashSet()) { it.id }
		val allRemoved = if (removedSliceIds.isEmpty()) meshIds else meshIds + removedSliceIds
		var changed = removedSliceIds.isNotEmpty()
		val nextSlices = ir.surfaceSlices
			.filterNot { it.id in allRemoved }
			.map { slice ->
				val nextMasks = slice.maskedBy.filterNot { it in allRemoved }
				val nextTex = slice.textureSource?.takeUnless { it in allRemoved }
				if (nextMasks.size == slice.maskedBy.size && nextTex == slice.textureSource) slice
				else {
					changed = true
					slice.copy(maskedBy = nextMasks, textureSource = nextTex)
				}
			}
		val nextExtMeshes = ir.meshes
			.filterNot { it.id in meshIds }
			.map { m ->
				val nextTex = m.textureSource?.takeUnless { it in meshIds }
				if (nextTex == m.textureSource) m
				else {
					changed = true
					m.copy(textureSource = nextTex)
				}
			}
		if (nextExtMeshes.size != ir.meshes.size) changed = true
		if (!changed) return entries to removedSliceIds
		val nextIr = ir.copy(meshes = nextExtMeshes, surfaceSlices = nextSlices)
		val hasParamKeys = nextIr.parameters.any { it.keys != null }
		val isEmptyExt = nextIr.advanced.virtualBones.isEmpty() &&
			nextIr.bones.isEmpty() &&
			nextIr.surfaceSlices.isEmpty() &&
			!hasParamKeys &&
			nextIr.authoring.landmarks == null &&
			!nextIr.authoring.rendersFromSourceLayers &&
			nextIr.parts.isEmpty() &&
			nextIr.deformers.isEmpty() &&
			nextIr.meshes.isEmpty()
		val nextEntries = if (isEmptyExt) {
			entries.filterIndexed { i, _ -> i != extIdx }
		} else {
			val encoded = extPrefix + Base64.getEncoder().encodeToString(RigIrBinary.encode(nextIr))
			entries.toMutableList().also { it[extIdx] = encoded }
		}
		return nextEntries to removedSliceIds
	}

	companion object {
		val Empty = SceneState()

		/**
		 * Computes the expanded canvas rectangle for a layer or rotated reference overlay when its backing
		 * asset grows from `(oldWidth, oldHeight)` by `(padLeft, padTop, padRight, padBottom)` pixels,
		 * keeping every original pixel locked to its exact canvas coordinates.
		 */
		fun expandCanvasRect(
			oldRect: LayerCanvasRect,
			oldWidth: Int,
			oldHeight: Int,
			padLeft: Int,
			padTop: Int,
			padRight: Int,
			padBottom: Int,
			rotationDeg: Float = 0f,
		): LayerCanvasRect {
			val ux = oldRect.width / oldWidth.toFloat()
			val uy = oldRect.height / oldHeight.toFloat()
			val newW = (oldWidth + padLeft + padRight).coerceAtLeast(1) * ux
			val newH = (oldHeight + padTop + padBottom).coerceAtLeast(1) * uy
			if (rotationDeg == 0f) {
				return LayerCanvasRect(
					left = oldRect.left - padLeft * ux,
					top = oldRect.top - padTop * uy,
					width = newW,
					height = newH,
				)
			}
			val localDcX = (padRight - padLeft) * 0.5f * ux
			val localDcY = (padBottom - padTop) * 0.5f * uy
			val rad = Math.toRadians(rotationDeg.toDouble())
			val c = cos(rad).toFloat()
			val s = sin(rad).toFloat()
			val worldDcX = localDcX * c - localDcY * s
			val worldDcY = localDcX * s + localDcY * c
			val oldCx = oldRect.left + oldRect.width * 0.5f
			val oldCy = oldRect.top + oldRect.height * 0.5f
			val newCx = oldCx + worldDcX
			val newCy = oldCy + worldDcY
			return LayerCanvasRect(
				left = newCx - newW * 0.5f,
				top = newCy - newH * 0.5f,
				width = newW,
				height = newH,
			)
		}
	}
}
