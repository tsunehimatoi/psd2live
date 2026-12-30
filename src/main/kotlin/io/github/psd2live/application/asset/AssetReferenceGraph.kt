package io.github.psd2live.application.asset

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.project.WorkspaceDocument

/** All active scene/rig references pointing to one [ImageAsset] in [AssetPool]. */
internal data class AssetUsages(
	val assetId: AssetId,
	val layerIds: List<String>,
	val referenceIds: List<String>,
	val drawableIds: List<String>,
	val hdDerivedAssetIds: List<AssetId> = emptyList(),
	val unlayeredDrawableIds: List<String> = emptyList(),
	val modifierDerived: Boolean = false,
	val distinctInstanceCount: Int = defaultInstanceCount(layerIds, referenceIds, drawableIds, hdDerivedAssetIds, unlayeredDrawableIds),
) {
	/**
	 * Exact count of distinct references to [assetId] without double-counting a 1:1 `CanvasLayer` + its own
	 * `ArtMesh`. Includes layers, unlayered ArtMeshes, reference overlays, and HD-derived assets referencing
	 * this asset via `hdOriginalAssetId`.
	 */
	val totalCount: Int get() = distinctInstanceCount
	val isUsed: Boolean get() = totalCount > 0
	val isShared: Boolean get() = totalCount > 1

	companion object {
		fun defaultInstanceCount(
			layerIds: List<String>,
			referenceIds: List<String>,
			drawableIds: List<String>,
			hdDerivedAssetIds: List<AssetId>,
			unlayeredDrawableIds: List<String>,
		): Int {
			val pairedCount = (drawableIds.size - unlayeredDrawableIds.size).coerceAtLeast(0)
			val layerOrPaired = maxOf(layerIds.size, pairedCount)
			return layerOrPaired + unlayeredDrawableIds.size + referenceIds.size + hdDerivedAssetIds.size
		}
	}
}

/**
 * Live bidirectional reference graph derived directly from the single authoritative [WorkspaceDocument]
 * (plus optional evaluated [RigPreviewModel] and/or authoritative [SceneState]).
 *
 * Holds zero persisted state of its own: every reference count, sharing check, unused-asset purge,
 * and deletion blocker query reads the exact current document & scene truth:
 * - Tracks `SceneLayerRecord` / `SourceLayer`, `LayoutReference` / `SceneReferenceNode`, `SceneState.meshes`,
 *   `RigPreviewModel.rig.puppet.drawables`, `ImageAsset.hdOriginalAssetId`, and read-only `MODIFIER_DERIVED`.
 * - Never double-counts a 1:1 CanvasLayer + its own ArtMesh.
 * - Never marks unlayered ArtMeshes, Reference Images, HD originals, or `MODIFIER_DERIVED` assets as unused.
 */
internal class AssetReferenceGraph(
	val pool: AssetPool,
	private val assetByLayer: Map<String, AssetId>,
	private val layersByAsset: Map<AssetId, List<String>>,
	private val referencesByAsset: Map<AssetId, List<String>>,
	private val drawablesByAsset: Map<AssetId, List<String>>,
	private val assetByDrawable: Map<String, AssetId>,
	private val hdDerivedByAsset: Map<AssetId, List<AssetId>>,
	private val unlayeredDrawablesByAsset: Map<AssetId, List<String>>,
	private val distinctCountByAsset: Map<AssetId, Int>,
) {
	fun assetOfLayer(layerId: String): AssetId? = assetByLayer[layerId]
	fun assetOfDrawable(drawableId: String): AssetId? = assetByDrawable[drawableId]

	fun layersUsing(assetId: AssetId): List<String> = layersByAsset[assetId].orEmpty()
	fun referencesUsing(assetId: AssetId): List<String> = referencesByAsset[assetId].orEmpty()
	fun drawablesUsing(assetId: AssetId): List<String> = drawablesByAsset[assetId].orEmpty()
	fun hdDerivedUsing(assetId: AssetId): List<AssetId> = hdDerivedByAsset[assetId].orEmpty()

	fun usagesOf(assetId: AssetId): AssetUsages {
		val layers = layersUsing(assetId)
		val refs = referencesUsing(assetId)
		val drawables = drawablesUsing(assetId)
		val hdDerived = hdDerivedUsing(assetId)
		val unlayered = unlayeredDrawablesByAsset[assetId].orEmpty()
		val count = distinctCountByAsset[assetId] ?: 0
		val isModifierDerived = pool.asset(assetId)?.origin == AssetOrigin.MODIFIER_DERIVED
		return AssetUsages(
			assetId = assetId,
			layerIds = layers,
			referenceIds = refs,
			drawableIds = drawables,
			hdDerivedAssetIds = hdDerived,
			unlayeredDrawableIds = unlayered,
			modifierDerived = isModifierDerived,
			distinctInstanceCount = count,
		)
	}

	fun refCount(assetId: AssetId): Int = usagesOf(assetId).totalCount
	fun isUsed(assetId: AssetId): Boolean = usagesOf(assetId).isUsed
	fun isShared(assetId: AssetId): Boolean = usagesOf(assetId).isShared

	/** All user/imported assets in [pool] currently referenced by zero layers, references, meshes, or HD derived assets. */
	fun unusedAssets(): List<ImageAsset> =
		pool.assets.filter { it.origin != AssetOrigin.MODIFIER_DERIVED && !isUsed(it.id) }

	/** Returns the subset of [assetIds] still actively referenced, mapped to their full [AssetUsages]. */
	fun deletionBlockers(assetIds: Set<AssetId>): Map<AssetId, AssetUsages> =
		assetIds.mapNotNull { id -> usagesOf(id).takeIf { it.isUsed }?.let { id to it } }.toMap()

	companion object {
		fun build(
			document: WorkspaceDocument,
			model: RigPreviewModel? = null,
			scene: SceneState? = document.scene,
		): AssetReferenceGraph {
			val pool = document.assets
			val presentLayers = document.source.layers
			val assetByLayer = LinkedHashMap<String, AssetId>()
			val layersMut = LinkedHashMap<AssetId, LinkedHashSet<String>>()
			for (layer in presentLayers) {
				val assetId = document.assetIdOfLayer(layer.id.raw) ?: continue
				if (pool.asset(assetId) == null) continue
				assetByLayer[layer.id.raw] = assetId
				layersMut.getOrPut(assetId) { LinkedHashSet() }.add(layer.id.raw)
			}
			if (scene != null) {
				for (rec in scene.layers) {
					if (rec.id.raw in assetByLayer) continue
					if (pool.asset(rec.assetId) == null) continue
					assetByLayer[rec.id.raw] = rec.assetId
					layersMut.getOrPut(rec.assetId) { LinkedHashSet() }.add(rec.id.raw)
				}
			}

			val refsMut = LinkedHashMap<AssetId, LinkedHashSet<String>>()
			for (ref in document.layout.references) {
				val assetId = AssetId(ref.materialId)
				if (pool.asset(assetId) != null) {
					refsMut.getOrPut(assetId) { LinkedHashSet() }.add(ref.id)
				}
			}
			if (scene != null) {
				for (ref in scene.references) {
					if (pool.asset(ref.assetId) != null) {
						refsMut.getOrPut(ref.assetId) { LinkedHashSet() }.add(ref.id)
					}
				}
			}

			val drawablesMut = LinkedHashMap<AssetId, LinkedHashSet<String>>()
			val assetByDrawable = LinkedHashMap<String, AssetId>()
			val layerByDrawable = LinkedHashMap<String, String?>()

			// Authoritative SceneState.meshes first (captures both layered and unlayered ArtMeshes directly by assetId!).
			if (scene != null) {
				for (mesh in scene.meshes) {
					if (pool.asset(mesh.assetId) == null) continue
					assetByDrawable[mesh.id] = mesh.assetId
					layerByDrawable[mesh.id] = mesh.layerId
					drawablesMut.getOrPut(mesh.assetId) { LinkedHashSet() }.add(mesh.id)
				}
			}

			// Optional evaluated RigPreviewModel drawables (for callers that do not yet pass SceneState).
			if (model != null) {
				for (drawable in model.rig.puppet.drawables) {
					val did = drawable.id.raw
					if (did in assetByDrawable) continue
					val layerId = model.rig.layerIdByDrawableId[did] ?: continue
					val assetId = assetByLayer[layerId] ?: continue
					assetByDrawable[did] = assetId
					layerByDrawable[did] = layerId
					drawablesMut.getOrPut(assetId) { LinkedHashSet() }.add(did)
				}
			}

			// Track HD original asset references (`hdOriginalAssetId`) so original rasters stay alive while derived assets exist.
			val hdDerivedMut = LinkedHashMap<AssetId, LinkedHashSet<AssetId>>()
			for (asset in pool.assets) {
				val originalId = asset.hdOriginalAssetId ?: continue
				if (originalId != asset.id && pool.asset(originalId) != null) {
					hdDerivedMut.getOrPut(originalId) { LinkedHashSet() }.add(asset.id)
				}
			}

			val allReferencedAssets = LinkedHashSet<AssetId>().apply {
				addAll(layersMut.keys)
				addAll(refsMut.keys)
				addAll(drawablesMut.keys)
				addAll(hdDerivedMut.keys)
			}

			val unlayeredMut = LinkedHashMap<AssetId, List<String>>()
			val distinctCount = LinkedHashMap<AssetId, Int>()
			for (aid in allReferencedAssets) {
				val layers = layersMut[aid].orEmpty()
				val refs = refsMut[aid].orEmpty()
				val drawables = drawablesMut[aid].orEmpty()
				val hdDerived = hdDerivedMut[aid].orEmpty()

				val pairedCountByLayer = HashMap<String, Int>()
				val unlayered = ArrayList<String>()
				for (did in drawables) {
					val ownerLayer = layerByDrawable[did]
					if (ownerLayer != null && ownerLayer in layers) {
						pairedCountByLayer[ownerLayer] = (pairedCountByLayer[ownerLayer] ?: 0) + 1
					} else {
						unlayered += did
					}
				}
				if (unlayered.isNotEmpty()) unlayeredMut[aid] = unlayered.sorted()
				val layerInstances = layers.sumOf { lid -> maxOf(1, pairedCountByLayer[lid] ?: 0) }
				distinctCount[aid] = layerInstances + unlayered.size + refs.size + hdDerived.size
			}

			return AssetReferenceGraph(
				pool = pool,
				assetByLayer = assetByLayer,
				layersByAsset = layersMut.mapValues { it.value.sorted() },
				referencesByAsset = refsMut.mapValues { it.value.sorted() },
				drawablesByAsset = drawablesMut.mapValues { it.value.sorted() },
				assetByDrawable = assetByDrawable,
				hdDerivedByAsset = hdDerivedMut.mapValues { it.value.sortedBy(AssetId::raw) },
				unlayeredDrawablesByAsset = unlayeredMut,
				distinctCountByAsset = distinctCount,
			)
		}
	}
}
