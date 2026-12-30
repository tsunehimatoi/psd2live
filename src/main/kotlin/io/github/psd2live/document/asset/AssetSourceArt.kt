package io.github.psd2live.document.asset

import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.WorkspaceSourceMetadata
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.art.SourceLayerKind

/**
 * Unified placement role for every visual layer instance on the canvas.
 * Consolidates model layers and reference layers/overlays under one single [AssetId] reference model.
 */
enum class SceneLayerRole {
	MODEL,
	REFERENCE_IN_STACK,
	REFERENCE_OVER,
	REFERENCE_UNDER,
}

/**
 * Zero-pixel scene layer instance pointing to a single [ImageAsset] inside [AssetPool].
 *
 * Duplicating a layer creates another [SceneLayerRecord] sharing the same [assetId] with zero pixel
 * duplication; mutating the referenced asset in [AssetPool] updates every referencing instance at once.
 */
data class SceneLayerRecord(
	val id: LayerId,
	val assetId: AssetId,
	val name: String,
	val groupPath: String = "",
	val kind: SourceLayerKind = SourceLayerKind.Raster,
	val visible: Boolean = true,
	val order: Int = 0,
	val bounds: LayerBounds,
	val opacity: Float = 1f,
	val clipped: Boolean = false,
	val blend: LayerBlend = LayerBlend.Normal,
	val channelMask: ChannelMask = ChannelMask.ALL,
	val rect: LayerCanvasRect? = null,
	val layerTransform: LayerTransform? = null,
	val idIsStable: Boolean = true,
	val derived: Boolean = false,
	val role: SceneLayerRole = SceneLayerRole.MODEL,
	val locked: Boolean = false,
) {
	init {
		require(rect == null || rect.within(bounds)) { "Layer rectangle must lie within its integer bounds" }
	}

	companion object {
		fun of(layer: SourceLayer, assetId: AssetId, role: SceneLayerRole = SceneLayerRole.MODEL): SceneLayerRecord {
			val meta = layer as? WorkspaceSourceMetadata
			return SceneLayerRecord(
				id = layer.id,
				assetId = assetId,
				name = layer.name,
				groupPath = layer.groupPath,
				kind = layer.kind,
				visible = layer.visible,
				order = layer.order,
				bounds = layer.bounds,
				opacity = layer.opacity,
				clipped = layer.clipped,
				blend = layer.blend,
				channelMask = layer.channelMask,
				rect = meta?.rect,
				layerTransform = meta?.layerTransform?.takeUnless { it.isIdentity },
				idIsStable = layer.idIsStable,
				derived = meta?.derived == true,
				role = role,
			)
		}
	}
}

/**
 * Live [SourceLayer] projection of a [SceneLayerRecord] bound to its authoritative [AssetPixelData] in [AssetPool].
 *
 * Holds NO separate pixel copy: [raster] reads directly from [pixels]. Structural equality compares [record]
 * and [pixels] identity/digest so unchanged assets stay O(1) equal while pixel edits invalidate immediately.
 */
class AssetBackedSourceLayer(
	val record: SceneLayerRecord,
	val pixels: AssetPixelData,
	override val sourceAssetId: String? = null,
	override val sourceSpatialReferenceId: String? = null,
) : SourceLayer, WorkspaceSourceMetadata {
	val assetId: AssetId get() = record.assetId

	override val id: LayerId get() = record.id
	override val name: String get() = record.name
	override val groupPath: String get() = record.groupPath
	override val kind: SourceLayerKind get() = record.kind
	override val visible: Boolean get() = record.visible
	override val idIsStable: Boolean get() = record.idIsStable
	override val order: Int get() = record.order
	override val bounds: LayerBounds get() = record.bounds
	override val opacity: Float get() = record.opacity
	override val clipped: Boolean get() = record.clipped
	override val blend: LayerBlend get() = record.blend
	override val channelMask: ChannelMask get() = record.channelMask
	override val raster: LayerRaster get() = pixels.decodeRaster()
	override val rasterWidth: Int get() = pixels.width
	override val rasterHeight: Int get() = pixels.height
	override val derived: Boolean get() = record.derived
	override val rect: LayerCanvasRect? get() = record.rect
	override val layerTransform: LayerTransform? get() = record.layerTransform

	override fun equals(other: Any?): Boolean =
		this === other || (other is AssetBackedSourceLayer && record == other.record && pixels.samePixelsAs(other.pixels))

	override fun hashCode(): Int = 31 * record.hashCode() + pixels.hashCode()

	override fun toString(): String = "AssetBackedSourceLayer(id=${record.id.raw}, assetId=${record.assetId.raw}, name=${record.name})"
}

/**
 * Live [SourceArt] backed directly by a single [AssetPool] and zero-pixel [SceneLayerRecord] list.
 *
 * Changing an asset's pixels in [assets] updates every referencing layer via [withAssets] in O(N_layers) pointer
 * binding with zero pixel copies and zero post-hoc pixel reconciliation.
 */
class AssetBackedSourceArt(
	override val widthPx: Int,
	override val heightPx: Int,
	val assets: AssetPool,
	val records: List<SceneLayerRecord>,
	override val groups: List<SourceGroup> = emptyList(),
	val spatialMetadataByLayerId: Map<String, Pair<String?, String?>> = emptyMap(),
) : SourceArt {
	override val layers: List<SourceLayer> by lazy(LazyThreadSafetyMode.PUBLICATION) {
		records.map { record ->
			val asset = assets.require(record.assetId)
			val spatial = spatialMetadataByLayerId[record.id.raw]
			AssetBackedSourceLayer(record, asset.pixels, spatial?.first, spatial?.second)
		}
	}

	fun withAssets(nextAssets: AssetPool): AssetBackedSourceArt =
		if (nextAssets === assets) this else AssetBackedSourceArt(widthPx, heightPx, nextAssets, records, groups, spatialMetadataByLayerId)

	fun withRecords(nextRecords: List<SceneLayerRecord>): AssetBackedSourceArt =
		if (nextRecords === records) this else AssetBackedSourceArt(widthPx, heightPx, assets, nextRecords, groups, spatialMetadataByLayerId)

	fun withGroups(nextGroups: List<SourceGroup>): AssetBackedSourceArt =
		if (nextGroups == groups) this else AssetBackedSourceArt(widthPx, heightPx, assets, records, nextGroups, spatialMetadataByLayerId)

	fun record(layerId: String): SceneLayerRecord? = records.firstOrNull { it.id.raw == layerId }

	fun assetIdOf(layerId: String): AssetId? = record(layerId)?.assetId

	fun layerAssetIds(): Map<String, AssetId> = records.associate { it.id.raw to it.assetId }

	fun withLayerAsset(layerId: String, nextAssetId: AssetId): AssetBackedSourceArt {
		assets.require(nextAssetId)
		return updateRecord(layerId) { it.copy(assetId = nextAssetId) }
	}

	fun withAppendedRecords(
		extra: List<SceneLayerRecord>,
		nextAssets: AssetPool = assets,
		nextGroups: List<SourceGroup> = groups,
		extraSpatial: Map<String, Pair<String?, String?>> = emptyMap(),
	): AssetBackedSourceArt = AssetBackedSourceArt(
		widthPx = widthPx,
		heightPx = heightPx,
		assets = nextAssets,
		records = records + extra,
		groups = nextGroups,
		spatialMetadataByLayerId = if (extraSpatial.isEmpty()) spatialMetadataByLayerId else spatialMetadataByLayerId + extraSpatial,
	)

	fun withNormalizedOrders(): AssetBackedSourceArt {
		val last = records.lastIndex
		val normalized = records.mapIndexed { idx, rec ->
			val ord = last - idx
			if (rec.order == ord) rec else rec.copy(order = ord)
		}
		return withRecords(normalized)
	}

	fun updateRecord(layerId: String, transform: (SceneLayerRecord) -> SceneLayerRecord): AssetBackedSourceArt {
		val idx = records.indexOfFirst { it.id.raw == layerId }
		if (idx < 0) return this
		val current = records[idx]
		val updated = transform(current)
		if (updated == current) return this
		val next = records.toMutableList()
		next[idx] = updated
		return AssetBackedSourceArt(widthPx, heightPx, assets, next, groups, spatialMetadataByLayerId)
	}

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is AssetBackedSourceArt) return false
		return widthPx == other.widthPx && heightPx == other.heightPx && groups == other.groups && layers == other.layers
	}

	override fun hashCode(): Int =
		31 * (31 * (31 * widthPx + heightPx) + groups.hashCode()) + layers.hashCode()
}

/**
 * Pure deterministic converter from any raw [SourceArt] (e.g. decoded PSD/CMO3/test fixture) into a
 * single-source [AssetPool] + [AssetBackedSourceArt] pair so zero pixels are ever duplicated between layers
 * and the asset library.
 */
object AssetPoolBuilder {
	fun ingest(
		source: SourceArt,
		existingPool: AssetPool = AssetPool.Empty,
		origin: AssetOrigin = AssetOrigin.PSD_LAYER,
		folderName: String? = null,
		sourceUri: String = "",
		referenceLayerIds: Set<String> = emptySet(),
		existingLayerAssetIds: Map<String, AssetId> = emptyMap(),
	): Pair<AssetPool, AssetBackedSourceArt> {
		if (source is AssetBackedSourceArt && existingPool == source.assets) {
			return source.assets to source
		}
		var pool = existingPool
		val takenIds = HashSet<String>().apply {
			pool.folders.mapTo(this) { it.id }
			pool.assets.mapTo(this) { it.id.raw }
		}
		fun freshId(stem: String): String {
			if (stem !in takenIds) {
				takenIds += stem
				return stem
			}
			var n = 2
			while ("${stem}_$n" in takenIds) n++
			return "${stem}_$n".also { takenIds += it }
		}
		fun ensureFolder(pathSegments: List<String>, rootOrigin: String): String? {
			var parent: String? = null
			for ((idx, seg) in pathSegments.withIndex()) {
				val clean = seg.trim().ifEmpty { "Folder" }
				val existing = pool.folders.firstOrNull { it.parentId == parent && it.name == clean }
				parent = if (existing != null) existing.id else {
					val fid = freshId("folder_" + AssetPixelDigests.sha256EncodedPng("${parent.orEmpty()}/$clean".encodeToByteArray()).take(12))
					pool = pool.putFolder(AssetFolder(fid, clean, parent, origin = if (idx == 0) rootOrigin else ""))
					fid
				}
			}
			return parent
		}

		val spatial = LinkedHashMap<String, Pair<String?, String?>>()
		val records = ArrayList<SceneLayerRecord>(source.layers.size)
		for (layer in source.layers) {
			val meta = layer as? WorkspaceSourceMetadata
			if (meta?.sourceAssetId != null || meta?.sourceSpatialReferenceId != null) {
				spatial[layer.id.raw] = meta.sourceAssetId to meta.sourceSpatialReferenceId
			}
			val prebound = (layer as? AssetBackedSourceLayer)?.assetId ?: existingLayerAssetIds[layer.id.raw]
			val existingAsset = prebound?.let(pool::asset)
			val assetId = if (existingAsset != null) {
				existingAsset.id
			} else if (layer.raster.width > 0 && layer.raster.height > 0) {
				val pixels = (layer as? AssetBackedSourceLayer)?.pixels ?: DirectRasterPixelData(layer.raster)
				val segments = buildList {
					folderName?.takeIf { it.isNotBlank() }?.let(::add)
					if (layer.groupPath.isNotBlank()) addAll(layer.groupPath.split('/').filter { it.isNotBlank() })
				}
				val folderId = if (segments.isEmpty()) null else ensureFolder(segments, sourceUri)
				val stem = "asset_" + AssetPixelDigests.sha256EncodedPng("${layer.id.raw}|${pixels.sha256}".encodeToByteArray()).take(16)
				val id = AssetId(freshId(stem))
				val placement = meta?.rect ?: LayerCanvasRect.of(layer.bounds)
				pool = pool.putAsset(
					ImageAsset(
						id = id,
						name = layer.name.ifBlank { layer.id.raw },
						folderId = folderId,
						kind = AssetKind.BITMAP,
						origin = origin,
						pixels = pixels,
						defaultPlacement = placement,
						placementWidth = source.widthPx,
						placementHeight = source.heightPx,
						sourceUri = if (sourceUri.isNotEmpty()) "$sourceUri#${layer.id.raw}" else layer.id.raw,
						opacity = layer.opacity,
						visible = layer.visible,
						defaultReference = layer.id.raw in referenceLayerIds,
					),
				)
				id
			} else {
				// Empty 0x0 placeholder layer (rare legacy synthetic input): represent with a 1x1 transparent sentinel asset.
				val emptyPixels = DirectRasterPixelData(LayerRaster(1, 1, ByteArray(4)))
				val existingEmpty = pool.findByContentHash(emptyPixels.sha256, AssetKind.BITMAP)
				if (existingEmpty != null) existingEmpty.id else {
					val id = AssetId(freshId("asset_empty"))
					pool = pool.putAsset(
						ImageAsset(
							id = id,
							name = layer.name.ifBlank { layer.id.raw },
							folderId = null,
							kind = AssetKind.BITMAP,
							origin = origin,
							pixels = emptyPixels,
						),
					)
					id
				}
			}
			val role = if (layer.id.raw in referenceLayerIds) SceneLayerRole.REFERENCE_IN_STACK else SceneLayerRole.MODEL
			records += SceneLayerRecord.of(layer, assetId, role)
		}
		return pool to AssetBackedSourceArt(source.widthPx, source.heightPx, pool, records, source.groups, spatial)
	}

	/**
	 * Rebinds an already-known [source] onto [pool] using exact [layerAssetIds] with zero hashing.
	 * Layers absent from [layerAssetIds] are ingested via [ingest].
	 */
	fun rebind(
		source: SourceArt,
		pool: AssetPool,
		layerAssetIds: Map<String, AssetId>,
		origin: AssetOrigin = AssetOrigin.USER_IMPORT,
		folderName: String? = null,
		sourceUri: String = "",
		referenceLayerIds: Set<String> = emptySet(),
	): Pair<AssetPool, AssetBackedSourceArt> {
		val allKnown = source.layers.all { layer ->
			val id = layerAssetIds[layer.id.raw] ?: (layer as? AssetBackedSourceLayer)?.assetId
			id != null && pool.asset(id) != null
		}
		if (!allKnown) {
			return ingest(source, pool, origin, folderName, sourceUri, referenceLayerIds, layerAssetIds)
		}
		val spatial = LinkedHashMap<String, Pair<String?, String?>>()
		val records = source.layers.map { layer ->
			val meta = layer as? WorkspaceSourceMetadata
			if (meta?.sourceAssetId != null || meta?.sourceSpatialReferenceId != null) {
				spatial[layer.id.raw] = meta.sourceAssetId to meta.sourceSpatialReferenceId
			}
			val assetId = requireNotNull(layerAssetIds[layer.id.raw] ?: (layer as? AssetBackedSourceLayer)?.assetId)
			val role = if (layer.id.raw in referenceLayerIds) SceneLayerRole.REFERENCE_IN_STACK else SceneLayerRole.MODEL
			SceneLayerRecord.of(layer, assetId, role)
		}
		return pool to AssetBackedSourceArt(source.widthPx, source.heightPx, pool, records, source.groups, spatial)
	}
}
