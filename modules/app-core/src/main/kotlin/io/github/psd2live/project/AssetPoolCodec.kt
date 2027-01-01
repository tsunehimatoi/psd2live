/** Canonical JSON and content-addressed raster codec for persisting and decoding [AssetPool]. */
package io.github.psd2live.project

import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPixelData
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Canonical JSON + content-addressed raster codec for [AssetPool].
 *
 * Persists every image asset once under `assets` (or reads legacy `materials` snapshots during explicit migration).
 * Supports both straight RGBA blobs (`rgbaBlob`) and lazily decoded PNG blobs (`pngBlob`).
 */
object AssetPoolCodec {
	const val ASSETS = "assets"

	fun encode(
		pool: AssetPool,
		rgbaRef: (LayerRaster) -> String,
		pngRef: ((ByteArray) -> String)? = null,
		encodedPngRef: ((EncodedPngPixelData) -> String)? = null,
		computeCanonicalSha256: Boolean = false,
		includeCanonicalSha256: Boolean = true,
	): JsonObject? {
		if (pool.isEmpty) return null
		return buildJsonObject {
			putJsonArray("folders") {
				for (folder in pool.folders) {
					addJsonObject {
						put("id", folder.id)
						put("name", folder.name)
						folder.parentId?.let { put("parentId", it) }
						if (folder.tags.isNotEmpty()) putJsonArray("tags") {
							folder.tags.sorted().forEach { add(JsonPrimitive(it)) }
						}
						if (folder.origin.isNotEmpty()) put("origin", folder.origin)
						if (folder.systemReadOnly) put("systemReadOnly", true)
					}
				}
			}
			putJsonArray("items") {
				for (asset in pool.assets) {
					addJsonObject {
						put("id", asset.id.raw)
						put("name", asset.name)
						asset.folderId?.let { put("folderId", it) }
						put("kind", asset.kind.name)
						put("origin", asset.origin.name)
						put("rasterWidth", asset.pixels.width)
						put("rasterHeight", asset.pixels.height)
						val encodedPng = asset.pixels.encodedPngOrNull()
						if (encodedPng != null && pngRef != null) {
							val ref = if (asset.pixels is EncodedPngPixelData && encodedPngRef != null) {
								encodedPngRef(asset.pixels)
							} else pngRef(encodedPng)
							put("pngBlob", ref)
							if (includeCanonicalSha256) {
								val canonical = asset.pixels.canonicalSha256OrNull ?: if (computeCanonicalSha256) {
									val img = io.github.psd2live.codec.image.PngCodec.read(encodedPng)
									io.github.psd2live.document.asset.AssetPixelDigests.sha256Rgba(img.width, img.height, img.rgba)
								} else null
								canonical?.let { put("canonicalSha256", it) }
							}
						} else {
							put("rgbaBlob", rgbaRef(asset.pixels.decodeRaster()))
						}
						asset.hdOriginal?.let { original ->
							putJsonObject("hdOriginal") {
								put("rgbaBlob", rgbaRef(original.decodeRaster()))
								put("rasterWidth", original.width)
								put("rasterHeight", original.height)
								asset.hdOriginalAssetId?.let { put("material", it.raw) }
							}
						}
						asset.defaultPlacement?.let { rect ->
							putJsonArray("placement") {
								listOf(rect.left, rect.top, rect.width, rect.height).forEach { add(JsonPrimitive(it)) }
							}
						}
						if (asset.placementWidth > 0 && asset.placementHeight > 0) {
							putJsonArray("placementCanvas") {
								add(JsonPrimitive(asset.placementWidth))
								add(JsonPrimitive(asset.placementHeight))
							}
						}
						asset.svg?.let { put("svg", it) }
						if (asset.tags.isNotEmpty()) putJsonArray("tags") {
							asset.tags.sorted().forEach { add(JsonPrimitive(it)) }
						}
						if (asset.sourceUri.isNotEmpty()) put("originUri", asset.sourceUri)
						if (asset.opacity != 1f) put("opacity", asset.opacity)
						if (!asset.visible) put("visible", false)
						if (asset.defaultReference) put("reference", true)
					}
				}
			}
		}
	}

	fun decode(
		value: JsonObject?,
		rasterOf: (hash: String, width: Int, height: Int) -> ByteArray,
		pngOf: ((hash: String) -> ByteArray)? = null,
		pngDecoder: ((ByteArray) -> LayerRaster)? = null,
	): AssetPool {
		if (value == null) return AssetPool.Empty
		fun strings(element: JsonElement?): Set<String> =
			element?.jsonArray?.mapTo(LinkedHashSet()) { it.jsonPrimitive.content }.orEmpty()

		val folders = value["folders"]?.jsonArray.orEmpty().map { element ->
			val folder = element.jsonObject
			AssetFolder(
				id = folder.getValue("id").jsonPrimitive.content,
				name = folder.getValue("name").jsonPrimitive.content,
				parentId = folder["parentId"]?.jsonPrimitive?.contentOrNull,
				tags = strings(folder["tags"]),
				origin = folder["origin"]?.jsonPrimitive?.contentOrNull.orEmpty(),
				systemReadOnly = folder["systemReadOnly"]?.jsonPrimitive?.boolean ?: false,
			)
		}
		val assets = value["items"]?.jsonArray.orEmpty().map { element ->
			val item = element.jsonObject
			val width = item.getValue("rasterWidth").jsonPrimitive.int
			val height = item.getValue("rasterHeight").jsonPrimitive.int
			val pngHash = item["pngBlob"]?.jsonPrimitive?.contentOrNull
			val canonicalSha256 = item["canonicalSha256"]?.jsonPrimitive?.contentOrNull
			val pixels: AssetPixelData = if (pngHash != null && pngOf != null && pngDecoder != null) {
				EncodedPngPixelData(pngOf(pngHash), pngDecoder, canonicalSha256 = canonicalSha256)
			} else {
				val hash = item.getValue("rgbaBlob").jsonPrimitive.content
				DirectRasterPixelData(LayerRaster(width, height, rasterOf(hash, width, height)))
			}
			val kind = runCatching { AssetKind.valueOf(item.getValue("kind").jsonPrimitive.content) }
				.getOrDefault(AssetKind.BITMAP)
			val origin = item["origin"]?.jsonPrimitive?.contentOrNull
				?.let { raw -> AssetOrigin.entries.firstOrNull { it.name == raw } }
				?: if (kind == AssetKind.VECTOR) AssetOrigin.HD_VECTOR else AssetOrigin.USER_IMPORT
			val sourceUri = item["originUri"]?.jsonPrimitive?.contentOrNull
				?: item["origin"]?.jsonPrimitive?.contentOrNull?.takeIf { raw -> AssetOrigin.entries.none { it.name == raw } }
				?: ""
			val hdObj = item["hdOriginal"]?.jsonObject
			val hdOriginal = hdObj?.let { original ->
				val w = original.getValue("rasterWidth").jsonPrimitive.int
				val h = original.getValue("rasterHeight").jsonPrimitive.int
				DirectRasterPixelData(LayerRaster(w, h, rasterOf(original.getValue("rgbaBlob").jsonPrimitive.content, w, h)))
			}
			ImageAsset(
				id = AssetId(item.getValue("id").jsonPrimitive.content),
				name = item.getValue("name").jsonPrimitive.content,
				folderId = item["folderId"]?.jsonPrimitive?.contentOrNull,
				kind = kind,
				origin = origin,
				pixels = pixels,
				svg = item["svg"]?.jsonPrimitive?.contentOrNull,
				hdOriginal = hdOriginal,
				hdOriginalAssetId = hdObj?.get("material")?.jsonPrimitive?.contentOrNull?.let(::AssetId),
				defaultPlacement = item["placement"]?.jsonArray?.map { it.jsonPrimitive.float }
					?.let { LayerCanvasRect(it[0], it[1], it[2], it[3]) },
				placementWidth = item["placementCanvas"]?.jsonArray?.get(0)?.jsonPrimitive?.int ?: 0,
				placementHeight = item["placementCanvas"]?.jsonArray?.get(1)?.jsonPrimitive?.int ?: 0,
				tags = strings(item["tags"]),
				sourceUri = sourceUri,
				opacity = item["opacity"]?.jsonPrimitive?.float ?: 1f,
				visible = item["visible"]?.jsonPrimitive?.boolean ?: true,
				defaultReference = item["reference"]?.jsonPrimitive?.boolean ?: false,
			)
		}
		return AssetPool(folders, assets)
	}

	/** Lists all `(hash, width, height)` RGBA raster references inside an encoded [AssetPool] JSON object. */
	fun rasterRefs(value: JsonObject?): List<Triple<String, Int, Int>> = buildList {
		for (element in value?.get("items")?.jsonArray.orEmpty()) {
			val item = element as? JsonObject ?: continue
			for (raster in listOfNotNull(item, item["hdOriginal"] as? JsonObject)) {
				val hash = raster["rgbaBlob"]?.jsonPrimitive?.contentOrNull ?: continue
				val w = raster["rasterWidth"]?.jsonPrimitive?.intOrNull ?: continue
				val h = raster["rasterHeight"]?.jsonPrimitive?.intOrNull ?: continue
				add(Triple(hash, w, h))
			}
		}
	}

	/** Canonical text hash representation of [pool] for revision identity computation (zero eager PNG decode/rehash). */
	fun canonical(pool: AssetPool): String {
		if (pool.isEmpty) return ""
		val encoded = encode(
			pool = pool,
			rgbaRef = { "${it.width}x${it.height}:${WorkspaceRevisions.rasterDigest(it.rgba)}" },
			pngRef = { WorkspaceRevisions.sha256(it) },
			encodedPngRef = { it.pngSha256 },
			computeCanonicalSha256 = false,
			includeCanonicalSha256 = false,
		) ?: return ""
		return "|assets:$encoded"
	}

	/** Lists all PNG blob hashes referenced by `pngBlob` entries inside an encoded [AssetPool] JSON object. */
	fun pngRefs(value: JsonObject?): List<String> = buildList {
		for (element in value?.get("items")?.jsonArray.orEmpty()) {
			val item = element as? JsonObject ?: continue
			item["pngBlob"]?.jsonPrimitive?.contentOrNull?.let(::add)
		}
	}
}
