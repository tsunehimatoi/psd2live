/** Portable JSON and PNG codec for serializing unified clipboard snapshots across projects. */
package io.github.psd2live.application.clipboard

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneStateCodec
import io.github.psd2live.project.AssetPoolCodec
import io.github.psd2live.project.CrossProjectClipboard
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Portable JSON + PNG codec for [UnifiedClipboardSnapshot], persisting all 8 object types cleanly
 * through [CrossProjectClipboard] for both same-project Cut/Paste and cross-project Copy/Cut/Paste.
 */
object UnifiedClipboardCodec {
	const val FORMAT_VERSION = 2

	fun encode(snapshot: UnifiedClipboardSnapshot): Pair<JsonObject, Map<String, ByteArray>> {
		val rasters = LinkedHashMap<String, ByteArray>()
		fun storePng(bytes: ByteArray): String {
			val key = CrossProjectClipboard.sanitizeKey("png_${rasters.size}_${bytes.size}")
			rasters[key] = bytes
			return key
		}
		fun storeRaster(raster: LayerRaster): String {
			val pngBytes = PngCodec.write(RasterImage(raster.width, raster.height, raster.rgba))
			return storePng(pngBytes)
		}

		val sceneSubgraph = SceneState(
			parts = snapshot.parts,
			deformers = snapshot.deformers,
			meshes = snapshot.meshes,
			layers = snapshot.layers,
			parameters = snapshot.parameters,
			keyforms = snapshot.keyforms,
			glues = snapshot.glues,
			deformPaths = snapshot.deformPaths,
			vertexGroups = snapshot.vertexGroups,
		)
		val explicitPool = AssetPool(snapshot.folders, snapshot.explicitAssets)
		val embeddedPool = AssetPool(emptyList(), snapshot.embeddedAssets.values.toList())
		val embeddedParamScene = SceneState(parameters = snapshot.embeddedParameters.values.toList())

		val manifest = buildJsonObject {
			put("format", "unified_clipboard")
			put("version", FORMAT_VERSION)
			snapshot.sourceProjectId?.let { put("sourceProjectId", it) }
			put("isCut", snapshot.isCut)
			putJsonArray("selections") {
				for (sel in snapshot.selections) addJsonObject {
					when (sel) {
						is ClipboardSelection.Mesh -> { put("kind", "mesh"); put("id", sel.meshId) }
						is ClipboardSelection.Deformer -> { put("kind", "deformer"); put("id", sel.deformerId) }
						is ClipboardSelection.Part -> { put("kind", "part"); put("id", sel.partId) }
						is ClipboardSelection.CanvasLayer -> { put("kind", "layer"); put("id", sel.layerId) }
						is ClipboardSelection.Reference -> { put("kind", "reference"); put("id", sel.referenceId) }
						is ClipboardSelection.Asset -> { put("kind", "asset"); put("id", sel.assetId.raw) }
						is ClipboardSelection.AssetFolder -> { put("kind", "folder"); put("id", sel.folderId) }
						is ClipboardSelection.Parameter -> { put("kind", "parameter"); put("id", sel.parameterId) }
					}
				}
			}
			put("scene", SceneStateCodec.encode(sceneSubgraph))
			if (snapshot.references.isNotEmpty()) putJsonArray("references") {
				for (ref in snapshot.references) addJsonObject {
					put("id", ref.id)
					put("assetId", ref.assetId.raw)
					putJsonObject("rect") {
						put("left", ref.rect.left)
						put("top", ref.rect.top)
						put("width", ref.rect.width)
						put("height", ref.rect.height)
					}
					if (ref.rotation != 0f) put("rotation", ref.rotation)
					put("opacity", ref.opacity)
					put("under", ref.under)
					put("visible", ref.visible)
					if (ref.locked) put("locked", true)
					if (ref.pins.isNotEmpty()) putJsonArray("pins") {
						for (pin in ref.pins) add(JsonObject(pin.mapValues { JsonPrimitive(it.value) }))
					}
				}
			}
			AssetPoolCodec.encode(explicitPool, rgbaRef = ::storeRaster, pngRef = ::storePng)?.let {
				put("explicitAssets", it)
			}
			AssetPoolCodec.encode(embeddedPool, rgbaRef = ::storeRaster, pngRef = ::storePng)?.let {
				put("embeddedAssets", it)
			}
			if (snapshot.embeddedParameters.isNotEmpty()) {
				put("embeddedParameters", SceneStateCodec.encode(embeddedParamScene))
			}
		}
		return manifest to rasters
	}

	fun decode(manifest: JsonObject, rasters: Map<String, ByteArray>): UnifiedClipboardSnapshot? {
		if (manifest["format"]?.jsonPrimitive?.contentOrNull != "unified_clipboard") return null
		val pngDecoder: (ByteArray) -> LayerRaster = { bytes ->
			val img = PngCodec.read(bytes)
			LayerRaster(img.width, img.height, img.rgba)
		}
		fun loadRaster(key: String, @Suppress("UNUSED_PARAMETER") w: Int, @Suppress("UNUSED_PARAMETER") h: Int): ByteArray {
			val bytes = rasters[key] ?: rasters[CrossProjectClipboard.sanitizeKey(key)]
				?: throw IllegalArgumentException("Missing clipboard raster blob: $key")
			return PngCodec.read(bytes).rgba
		}
		fun loadPng(key: String): ByteArray =
			rasters[key] ?: rasters[CrossProjectClipboard.sanitizeKey(key)]
				?: throw IllegalArgumentException("Missing clipboard PNG blob: $key")

		val sourceProjectId = manifest["sourceProjectId"]?.jsonPrimitive?.contentOrNull
		val isCut = manifest["isCut"]?.jsonPrimitive?.booleanOrNull ?: false
		val selections = manifest["selections"]?.jsonArray.orEmpty().mapNotNull { el ->
			val obj = el.jsonObject
			val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
			when (obj["kind"]?.jsonPrimitive?.contentOrNull) {
				"mesh" -> ClipboardSelection.Mesh(id)
				"deformer" -> ClipboardSelection.Deformer(id)
				"part" -> ClipboardSelection.Part(id)
				"layer" -> ClipboardSelection.CanvasLayer(id)
				"reference" -> ClipboardSelection.Reference(id)
				"asset" -> ClipboardSelection.Asset(AssetId(id))
				"folder" -> ClipboardSelection.AssetFolder(id)
				"parameter" -> ClipboardSelection.Parameter(id)
				else -> null
			}
		}
		val scene = SceneStateCodec.decode(manifest["scene"]?.jsonObject)
		val references = manifest["references"]?.jsonArray?.map { el ->
			val obj = el.jsonObject
			val r = obj.getValue("rect").jsonObject
			val pins = obj["pins"]?.jsonArray.orEmpty().map { p ->
				p.jsonObject.mapValues { (_, v) -> v.jsonPrimitive.float }
			}
			val assetRef = obj["assetId"]?.jsonPrimitive?.contentOrNull
				?: obj.getValue("materialId").jsonPrimitive.content
			SceneReferenceNode(
				id = obj.getValue("id").jsonPrimitive.content,
				assetId = AssetId(assetRef),
				rect = LayerCanvasRect(
					r.getValue("left").jsonPrimitive.float,
					r.getValue("top").jsonPrimitive.float,
					r.getValue("width").jsonPrimitive.float,
					r.getValue("height").jsonPrimitive.float,
				),
				rotation = obj["rotation"]?.jsonPrimitive?.floatOrNull ?: 0f,
				opacity = obj["opacity"]?.jsonPrimitive?.floatOrNull ?: 1f,
				under = obj["under"]?.jsonPrimitive?.booleanOrNull ?: false,
				visible = obj["visible"]?.jsonPrimitive?.booleanOrNull ?: true,
				locked = obj["locked"]?.jsonPrimitive?.booleanOrNull ?: false,
				pins = pins,
			)
		} ?: scene.references
		val explicitPool = AssetPoolCodec.decode(
			value = manifest["explicitAssets"]?.jsonObject,
			rasterOf = ::loadRaster,
			pngOf = ::loadPng,
			pngDecoder = pngDecoder,
		)
		val embeddedPool = AssetPoolCodec.decode(
			value = manifest["embeddedAssets"]?.jsonObject,
			rasterOf = ::loadRaster,
			pngOf = ::loadPng,
			pngDecoder = pngDecoder,
		)
		val embeddedParams = SceneStateCodec.decode(manifest["embeddedParameters"]?.jsonObject)
			.parameters.associateBy { it.id }

		return UnifiedClipboardSnapshot(
			sourceProjectId = sourceProjectId,
			isCut = isCut,
			selections = selections,
			parts = scene.parts,
			deformers = scene.deformers,
			meshes = scene.meshes,
			layers = scene.layers,
			references = references,
			parameters = scene.parameters,
			keyforms = scene.keyforms,
			glues = scene.glues,
			deformPaths = scene.deformPaths,
			vertexGroups = scene.vertexGroups,
			folders = explicitPool.folders,
			explicitAssets = explicitPool.assets,
			embeddedAssets = embeddedPool.assets.associateBy { it.id },
			embeddedParameters = embeddedParams,
		)
	}
}
