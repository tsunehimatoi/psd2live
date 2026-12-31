package io.github.psd2live.core.atlas

import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPixelData
import io.github.psd2live.document.asset.AssetPixelDigests
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.scene.ArtMeshNode
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * One extracted UV island ready for geometric packing and parallel page baking.
 *
 * - For [AtlasIslandKind.NORMAL], holds the tight crop `[sourceX..sourceX+sourceWidth, sourceY..sourceY+sourceHeight]`
 *   inside [raster], the exact ArtMesh triangle support (`localUvs`, `localIndices`) in crop-local pixels
 *   (preserving internal hollow holes!), and its support hull points for OBB angle selection.
 * - For [AtlasIslandKind.EMPTY_COLLAPSED], represents all empty / fully transparent meshes collapsed to `1x1`.
 * - For [AtlasIslandKind.SOLID_COLLAPSED], represents all uniform same-RGBA solid-color meshes merged onto a single
 *   `(1 + 2 * safetyMarginPx)^2` swatch (`collapsedRgba`).
 */
internal data class UvIsland(
	val id: String,
	val assetId: AssetId,
	val meshIds: List<String>,
	val raster: LayerRaster,
	val sourceX: Int,
	val sourceY: Int,
	val sourceWidth: Int,
	val sourceHeight: Int,
	/** Crop-local vertex positions `[u0, v0, ...]` of all triangles belonging to this island (empty for full-rect). */
	val localUvs: FloatArray,
	/** Triangle indices into [localUvs] (empty for full-rect). */
	val localIndices: IntArray,
	/** Support points `[x0, y0, ...]` in crop-local pixels used for Rotating Calipers OBB angle selection. */
	val hullPoints: FloatArray,
	val kind: AtlasIslandKind,
	val collapsedRgba: Int = 0,
	val density: Float = 1f,
	val locked: Boolean = false,
	val hasHollowInterior: Boolean = false,
	val shaped: Boolean = true,
	/** Backing [AssetPixelData] so [AtlasPageBaker] reuses its cached SHA-256 without double-hashing. */
	val pixelData: AssetPixelData? = null,
	/**
	 * Orders equally large islands during packing: the [id] this island has without copies of its own meshes. A
	 * see-through copy that becomes an ordinary mesh renames the island and must not move it.
	 */
	val packingId: String = id,
) {
	/** Lazy cryptographic pixel digest (never computed during geometry-only `solve()`). */
	val pixelSha256: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
		when (kind) {
			AtlasIslandKind.EMPTY_COLLAPSED -> "empty"
			AtlasIslandKind.SOLID_COLLAPSED -> "solid:%08x".format(collapsedRgba)
			AtlasIslandKind.NORMAL -> pixelData?.sha256
				?: AssetPixelDigests.sha256Rgba(raster.width, raster.height, raster.rgba)
		}
	}

	/** Lazy cryptographic digest of crop-local triangle UVs and topology for exact dirty-page cache keys. */
	val topologySha256: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
		if (localUvs.isEmpty() && localIndices.isEmpty()) {
			"rect"
		} else {
			val md = MessageDigest.getInstance("SHA-256")
			val buf = ByteBuffer.allocate(8 + localUvs.size * 4 + localIndices.size * 4)
			buf.putInt(localUvs.size)
			buf.putInt(localIndices.size)
			for (v in localUvs) buf.putInt(v.toRawBits())
			for (idx in localIndices) buf.putInt(idx)
			md.update(buf.array())
			HexFormat.of().formatHex(md.digest())
		}
	}
}

/**
 * ArtMesh-first UV island extractor with:
 * 1. Shared-region deduplication across multiple ArtMeshes referencing the same [AssetId], with stable
 *    cluster IDs in `MANUAL` mode even when sibling meshes are added or deleted.
 * 2. Blender-style empty-UV (`1x1`) and shared uniform solid-color (`(1 + 2*margin)^2`) compression that
 *    strictly preserves transparent silhouettes (never misclassifying flat-colored silhouettes as `SOLID`).
 * 3. Hollow-preserving triangle rasterization (never fills interior holes of O-rings/frames!).
 */
internal object UvIslandExtractor {
	/**
	 * Extracts deduplicated, compressed [UvIsland]s directly from [meshes] + [assets].
	 * Multiple ArtMeshes referencing identical/overlapping regions of the same [AssetId] share ONE island.
	 */
	fun extractFromMeshes(
		assets: AssetPool,
		meshes: List<ArtMeshNode>,
		config: AtlasPackConfig,
		overrides: Map<String, AtlasIslandOverride> = emptyMap(),
		existingPlacements: Map<String, AtlasIslandPlacement> = emptyMap(),
		cache: AtlasBuildCache? = null,
		checkCancelled: () -> Unit = {},
	): List<UvIsland> {
		if (meshes.isEmpty()) return emptyList()
		checkAtlasCancelled(checkCancelled)

		// Parallelize per-mesh color uniformity inspection for large scenes while preserving exact order.
		val uniformities: Array<Uniformity?> = if (config.compressUniformRegions) {
			val stream = IntStream.range(0, meshes.size).mapToObj { idx ->
				checkAtlasCancelled(checkCancelled)
				val mesh = meshes[idx]
				val asset = assets.asset(mesh.assetId)
				if (asset == null || mesh.indices.size < 3) {
					Uniformity(UniformState.EMPTY)
				} else {
					val token = AtlasInputSignature.pixelToken(asset.pixels)
					val cached = cache?.lookupUniformity(mesh, token)
					if (cached != null) {
						Uniformity(UniformState.entries[cached.first], cached.second)
					} else {
						val computed = inspectMeshColorUniformity(mesh, asset.raster)
						cache?.storeUniformity(mesh, token, computed.state.ordinal, computed.rgba)
						computed
					}
				}
			}
			val list = (if (meshes.size >= 32) stream.parallel() else stream).toList()
			Array(list.size) { list[it] }
		} else {
			arrayOfNulls(meshes.size)
		}

		val emptyMeshIds = ArrayList<String>()
		val solidBuckets = LinkedHashMap<Int, MutableList<ArtMeshNode>>()
		val normalByAsset = LinkedHashMap<AssetId, MutableList<ArtMeshNode>>()

		val existingSolidRgbaByMesh = if (existingPlacements.isEmpty()) emptyMap() else buildMap {
			for (p in existingPlacements.values) if (p.kind == AtlasIslandKind.SOLID_COLLAPSED) for (mid in p.meshIds) put(mid, p.collapsedRgba)
		}
		val swatchSide = 1 + 2 * config.safetyMarginPx; val swatchArea = swatchSide.toLong() * swatchSide
		for (idx in meshes.indices) {
			val mesh = meshes[idx]; val asset = assets.asset(mesh.assetId)
			if (asset == null || mesh.indices.size < 3) {
				if (config.compressUniformRegions) { emptyMeshIds += mesh.id; continue }
			}
			if (asset == null) continue
			if (config.compressUniformRegions) {
				val uniformity = uniformities[idx]!!
				val existingSolid = existingSolidRgbaByMesh[mesh.id]
				if (existingSolid != null && uniformity.state == UniformState.SOLID && uniformity.rgba == existingSolid) {
					solidBuckets.getOrPut(existingSolid) { ArrayList() }.add(mesh)
					continue
				}
				when (uniformity.state) {
					UniformState.EMPTY -> {
						emptyMeshIds += mesh.id
						continue
					}
					UniformState.SOLID -> {
						val b = meshClusterBounds(listOf(mesh), asset.raster.width, asset.raster.height)
						val area = (b[2] - b[0]).toLong().coerceAtLeast(1L) * (b[3] - b[1]).toLong().coerceAtLeast(1L)
						if (area > swatchArea) {
							solidBuckets.getOrPut(uniformity.rgba) { ArrayList() }.add(mesh)
							continue
						}
					}
					UniformState.VARIED -> Unit
				}
			}
			normalByAsset.getOrPut(mesh.assetId) { ArrayList() }.add(mesh)
		}

		val out = ArrayList<UvIsland>()

		// 1. Emit merged empty-UV 1x1 collapsed island (if any empty/transparent meshes exist).
		if (emptyMeshIds.isNotEmpty()) {
			out += UvIsland(
				id = "collapsed:empty", assetId = AssetId("collapsed:empty"), meshIds = emptyMeshIds.sorted(),
				raster = LayerRaster(1, 1, ByteArray(4)), sourceX = 0, sourceY = 0, sourceWidth = 1, sourceHeight = 1,
				localUvs = FloatArray(0), localIndices = IntArray(0),
				hullPoints = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
				kind = AtlasIslandKind.EMPTY_COLLAPSED,
			)
		}

		// 2. Emit merged solid-color collapsed swatches (1 swatch per distinct RGBA across all solid ArtMeshes!).
		for ((rgbaInt, group) in solidBuckets) {
			val rgbaBytes = ByteArray(swatchSide * swatchSide * 4)
			val r = ((rgbaInt ushr 24) and 0xFF).toByte(); val g = ((rgbaInt ushr 16) and 0xFF).toByte()
			val b = ((rgbaInt ushr 8) and 0xFF).toByte(); val a = (rgbaInt and 0xFF).toByte()
			for (i in 0 until swatchSide * swatchSide) {
				val o = i * 4
				rgbaBytes[o] = r; rgbaBytes[o + 1] = g; rgbaBytes[o + 2] = b; rgbaBytes[o + 3] = a
			}
			val islandId = "collapsed:solid:%08x".format(rgbaInt)
			val s = swatchSide.toFloat()
			val isShaped = group.all { overrides[it.id]?.shaped ?: overrides[it.layerId]?.shaped ?: overrides[islandId]?.shaped ?: true }
			val isLocked = group.any {
				overrides[it.id]?.locked == true || (it.layerId != null && overrides[it.layerId]?.locked == true)
			} || overrides[islandId]?.locked == true
			out += UvIsland(
				id = islandId, assetId = group.first().assetId,
				meshIds = group.map { it.id }.sorted(), raster = LayerRaster(swatchSide, swatchSide, rgbaBytes),
				sourceX = 0, sourceY = 0, sourceWidth = swatchSide, sourceHeight = swatchSide,
				localUvs = FloatArray(0), localIndices = IntArray(0),
				hullPoints = floatArrayOf(0f, 0f, s, 0f, s, s, 0f, s),
				kind = AtlasIslandKind.SOLID_COLLAPSED, collapsedRgba = rgbaInt,
				locked = isLocked,
				shaped = isShaped,
			)
		}

		// Index existing NORMAL placements by assetId for stable MANUAL ID/crop preservation across sibling edits.
		val existingByAsset: Map<AssetId, List<AtlasIslandPlacement>> = if (existingPlacements.isEmpty()) {
			emptyMap()
		} else {
			existingPlacements.values
				.filter { it.kind == AtlasIslandKind.NORMAL }
				.groupBy { it.assetId }
		}
		val claimedExistingIds = HashSet<String>()
		val usedIslandIds = HashSet<String>()

		// 3. Emit normal textured islands: group overlapping UV regions on the same AssetId into a single shared island.
		for ((assetId, assetMeshes) in normalByAsset) {
			checkAtlasCancelled(checkCancelled)
			val asset = assets.require(assetId)
			val raster = asset.raster
			val assetExisting = existingByAsset[assetId].orEmpty()
			val existingIdByMesh = if (assetExisting.size > 1) buildMap {
				for (p in assetExisting) for (mid in p.meshIds) put(mid, p.islandId)
			} else emptyMap()
			val rawClusters = UvIslandGeometry.clusterOverlappingMeshes(assetMeshes, raster.width, raster.height)
			val clusters = if (existingIdByMesh.isEmpty()) rawClusters else rawClusters.flatMap { cluster ->
				val distinctIds = cluster.mapNotNull { existingIdByMesh[it.id] }.distinct()
				if (distinctIds.size <= 1) listOf(cluster)
				else cluster.groupBy { existingIdByMesh[it.id] ?: distinctIds.first() }.values.toList()
			}

			for (cluster in clusters) {
				val bounds = meshClusterBounds(cluster, raster.width, raster.height)
				var sx = bounds[0]
				var sy = bounds[1]
				var sw = (bounds[2] - sx).coerceAtLeast(1)
				var sh = (bounds[3] - sy).coerceAtLeast(1)

				val meshIds = cluster.map { it.id }.sorted()
				val meshIdSet = meshIds.toHashSet()

				// In MANUAL mode, preserve the existing islandId (and crop when it encloses the surviving cluster)
				// so adding/deleting a sibling mesh on the same asset never renames or moves surviving islands!
				val matchedExisting = matchExistingPlacement(
					assetExisting = assetExisting,
					meshIdSet = meshIdSet,
					bounds = bounds,
					rasterWidth = raster.width,
					rasterHeight = raster.height,
					claimedIds = claimedExistingIds,
				)
				fun nameFor(meshes: List<ArtMeshNode>): String = when {
					meshes.size == 1 -> meshes.single().id
					clusters.size == 1 -> "asset:${assetId.raw}"
					else -> "asset:${assetId.raw}:${meshes.minOf { it.id }}"
				}
				val islandId = if (matchedExisting != null) {
					claimedExistingIds += matchedExisting.islandId
					// Adopt existing crop when it encloses the surviving cluster so stored placement dimensions stay exact.
					if (bounds[0] >= matchedExisting.sourceX &&
						bounds[1] >= matchedExisting.sourceY &&
						bounds[2] <= matchedExisting.sourceX + matchedExisting.sourceWidth &&
						bounds[3] <= matchedExisting.sourceY + matchedExisting.sourceHeight &&
						matchedExisting.sourceX >= 0 &&
						matchedExisting.sourceY >= 0 &&
						matchedExisting.sourceX + matchedExisting.sourceWidth <= raster.width &&
						matchedExisting.sourceY + matchedExisting.sourceHeight <= raster.height
					) {
						sx = matchedExisting.sourceX
						sy = matchedExisting.sourceY
						sw = matchedExisting.sourceWidth.coerceAtLeast(1)
						sh = matchedExisting.sourceHeight.coerceAtLeast(1)
					}
					matchedExisting.islandId
				} else {
					uniqueIslandId(nameFor(cluster), usedIslandIds)
				}
				usedIslandIds += islandId
				// Copies follow their source in the scene, so the first mesh with a footprint is the original.
				val packingId = if (matchedExisting != null) islandId else nameFor(cluster.filterIndexed { index, mesh ->
					cluster.subList(0, index).none { it.hasFootprintOf(mesh) }
				})

				val defaultShaped = matchedExisting?.shaped ?: true
				val isShaped = cluster.all { overrides[it.id]?.shaped ?: overrides[it.layerId]?.shaped ?: overrides[islandId]?.shaped ?: defaultShaped }
				val localUvs = if (isShaped) FloatArray(cluster.sumOf { it.vertexCount } * 2) else FloatArray(0)
				val localIndices = if (isShaped) IntArray(cluster.sumOf { it.indices.size }) else IntArray(0)
				if (isShaped) {
					var vOffset = 0; var iOffset = 0
					for (mesh in cluster) {
						val vc = mesh.vertexCount
						for (v in 0 until vc) { localUvs[(vOffset + v) * 2] = mesh.assetUvs[v * 2] - sx; localUvs[(vOffset + v) * 2 + 1] = mesh.assetUvs[v * 2 + 1] - sy }
						for (idx in mesh.indices) localIndices[iOffset++] = idx + vOffset
						vOffset += vc
					}
				}
				val maxDensity = cluster.maxOf { overrides[it.id]?.density ?: it.layerId?.let { lid -> overrides[lid]?.density } ?: overrides[islandId]?.density ?: 1f }
				val locked = cluster.any {
					overrides[it.id]?.locked == true || (it.layerId != null && overrides[it.layerId]?.locked == true) || overrides[islandId]?.locked == true
				}
				val hasHole = isShaped && config.allowHollowNesting && localIndices.size >= 18 &&
					UvIslandGeometry.detectHollowInTriangles(localUvs, localIndices, sw, sh, config.cellSizePx)
				out += UvIsland(
					id = islandId, assetId = assetId, meshIds = meshIds, raster = raster,
					sourceX = sx, sourceY = sy, sourceWidth = sw, sourceHeight = sh,
					localUvs = localUvs, localIndices = localIndices,
					hullPoints = if (isShaped) localUvs else floatArrayOf(0f, 0f, sw.toFloat(), 0f, sw.toFloat(), sh.toFloat(), 0f, sh.toFloat()),
					kind = AtlasIslandKind.NORMAL, density = maxDensity, locked = locked,
					hasHollowInterior = hasHole, shaped = isShaped, pixelData = asset.pixels, packingId = packingId,
				)
			}
		}

		return out
	}

	private fun ArtMeshNode.hasFootprintOf(other: ArtMeshNode): Boolean =
		indices.contentEquals(other.indices) && assetUvs.contentEquals(other.assetUvs)

	private fun matchExistingPlacement(
		assetExisting: List<AtlasIslandPlacement>,
		meshIdSet: Set<String>,
		bounds: IntArray,
		rasterWidth: Int,
		rasterHeight: Int,
		claimedIds: Set<String>,
	): AtlasIslandPlacement? {
		if (assetExisting.isEmpty()) return null
		var best: AtlasIslandPlacement? = null
		var bestOverlap = 0
		var bestCropFits = false
		for (prev in assetExisting) {
			if (prev.islandId in claimedIds) continue
			var overlap = 0
			for (mid in prev.meshIds) {
				if (mid in meshIdSet) overlap++
			}
			if (overlap == 0 && prev.islandId in meshIdSet) overlap = 1
			if (overlap == 0) continue
			val cropFits = bounds[0] >= prev.sourceX &&
				bounds[1] >= prev.sourceY &&
				bounds[2] <= prev.sourceX + prev.sourceWidth &&
				bounds[3] <= prev.sourceY + prev.sourceHeight &&
				prev.sourceX >= 0 &&
				prev.sourceY >= 0 &&
				prev.sourceX + prev.sourceWidth <= rasterWidth &&
				prev.sourceY + prev.sourceHeight <= rasterHeight
			val better = best == null ||
				(cropFits && !bestCropFits) ||
				(cropFits == bestCropFits && overlap > bestOverlap) ||
				(cropFits == bestCropFits && overlap == bestOverlap && prev.islandId < best.islandId)
			if (better) {
				best = prev
				bestOverlap = overlap
				bestCropFits = cropFits
			}
		}
		return best
	}

	private fun uniqueIslandId(baseId: String, used: Set<String>): String {
		if (baseId !in used) return baseId
		var suffix = 2
		while ("$baseId#$suffix" in used) suffix++
		return "$baseId#$suffix"
	}

	/**
	 * Extracts islands directly from raw `(id, raster)` entries (when no ArtMesh geometry is provided, e.g.
	 * layer-level packing before meshing). Still applies empty/solid collapse & tight alpha cropping!
	 */
	fun extractFromRasters(
		entries: List<Pair<String, LayerRaster>>,
		config: AtlasPackConfig,
		overrides: Map<String, AtlasIslandOverride> = emptyMap(),
		existingPlacements: Map<String, AtlasIslandPlacement> = emptyMap(),
		checkCancelled: () -> Unit = {},
	): List<UvIsland> {
		val assets = AssetPool(
			assets = entries.map { (id, raster) ->
				ImageAsset(
					id = AssetId(id),
					name = id,
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.PSD_LAYER,
					pixels = DirectRasterPixelData(raster),
				)
			},
		)
		val meshes = entries.map { (id, raster) ->
			val w = raster.width.toFloat()
			val h = raster.height.toFloat()
			ArtMeshNode(
				id = id,
				name = id,
				assetId = AssetId(id),
				layerId = id,
				restPositions = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h),
				assetUvs = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h),
				indices = intArrayOf(0, 1, 2, 0, 2, 3),
			)
		}
		return extractFromMeshes(assets, meshes, config, overrides, existingPlacements, cache = null, checkCancelled = checkCancelled)
	}

	private enum class UniformState { EMPTY, SOLID, VARIED }
	private class Uniformity(val state: UniformState, val rgba: Int = 0)

	/**
	 * Classifies pixels inside [mesh]'s triangles:
	 * - [UniformState.EMPTY]: all covered pixels have `alpha == 0` (or zero pixel centers covered).
	 * - [UniformState.SOLID]: ALL covered pixels have identical RGBA with `alpha > 0` (zero transparent pixels!).
	 * - [UniformState.VARIED]: any two covered pixels differ (including mixed transparent + opaque silhouettes).
	 */
	private fun inspectMeshColorUniformity(mesh: ArtMeshNode, raster: LayerRaster): Uniformity {
		val w = raster.width
		val h = raster.height
		val rgba = raster.rgba
		if (w <= 0 || h <= 0 || mesh.indices.size < 3 || rgba.size < w * h * 4) {
			return Uniformity(UniformState.EMPTY)
		}
		val uvs = mesh.assetUvs
		val uvSize = uvs.size

		var anyPixel = false
		var firstRgba = 0
		var t = 0
		while (t + 2 < mesh.indices.size) {
			val ia = mesh.indices[t] * 2
			val ib = mesh.indices[t + 1] * 2
			val ic = mesh.indices[t + 2] * 2
			t += 3
			if (ia < 0 || ia + 1 >= uvSize || ib < 0 || ib + 1 >= uvSize || ic < 0 || ic + 1 >= uvSize) continue
			val ax = uvs[ia]; val ay = uvs[ia + 1]
			val bx = uvs[ib]; val by = uvs[ib + 1]
			val cx = uvs[ic]; val cy = uvs[ic + 1]
			val denom = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
			if (abs(denom) < 1e-6f) continue
			val invDenom = 1f / denom
			val x0 = floor(min(ax, min(bx, cx))).toInt().coerceIn(0, w - 1)
			val x1 = ceil(max(ax, max(bx, cx))).toInt().coerceIn(0, w - 1)
			val y0 = floor(min(ay, min(by, cy))).toInt().coerceIn(0, h - 1)
			val y1 = ceil(max(ay, max(by, cy))).toInt().coerceIn(0, h - 1)
			for (y in y0..y1) {
				val py = y + 0.5f
				val row = y * w
				for (x in x0..x1) {
					val px = x + 0.5f
					val w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) * invDenom
					val w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) * invDenom
					val w2 = 1f - w0 - w1
					if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue
					val o = (row + x) * 4
					val a = rgba[o + 3].toInt() and 0xFF
					// Transparent pixels (a == 0) are canonicalized to 0 (NOT skipped!) so silhouettes with
					// transparent + opaque flat-colored pixels immediately classify as VARIED.
					val packed = if (a == 0) {
						0
					} else {
						((rgba[o].toInt() and 0xFF) shl 24) or
							((rgba[o + 1].toInt() and 0xFF) shl 16) or
							((rgba[o + 2].toInt() and 0xFF) shl 8) or a
					}
					if (!anyPixel) {
						anyPixel = true
						firstRgba = packed
					} else if (packed != firstRgba) {
						return Uniformity(UniformState.VARIED)
					}
				}
			}
		}
		if (!anyPixel || firstRgba == 0) return Uniformity(UniformState.EMPTY)
		return Uniformity(UniformState.SOLID, firstRgba)
	}

	private fun meshBounds(mesh: ArtMeshNode, w: Int, h: Int): IntArray {
		var minX = w; var minY = h; var maxX = 0; var maxY = 0
		var i = 0
		while (i + 1 < mesh.assetUvs.size) {
			val u = mesh.assetUvs[i]; val v = mesh.assetUvs[i + 1]
			minX = min(minX, floor(u).toInt())
			minY = min(minY, floor(v).toInt())
			maxX = max(maxX, ceil(u).toInt())
			maxY = max(maxY, ceil(v).toInt())
			i += 2
		}
		val lx = minX.coerceIn(0, (w - 1).coerceAtLeast(0))
		val ly = minY.coerceIn(0, (h - 1).coerceAtLeast(0))
		val rx = maxX.coerceIn(lx + 1, w.coerceAtLeast(1))
		val ry = maxY.coerceIn(ly + 1, h.coerceAtLeast(1))
		return intArrayOf(lx, ly, rx, ry)
	}

	private fun meshClusterBounds(cluster: List<ArtMeshNode>, w: Int, h: Int): IntArray {
		var minX = w; var minY = h; var maxX = 0; var maxY = 0
		for (m in cluster) {
			val b = meshBounds(m, w, h)
			minX = min(minX, b[0]); minY = min(minY, b[1])
			maxX = max(maxX, b[2]); maxY = max(maxY, b[3])
		}
		return intArrayOf(minX, minY, maxX, maxY)
	}
}
