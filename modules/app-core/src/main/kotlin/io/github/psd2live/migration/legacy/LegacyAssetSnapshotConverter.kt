/** One-shot converter upgrading legacy `materials` and `layerMaterials` snapshots to `assets` + `assetId`. */
package io.github.psd2live.migration.legacy

import io.github.psd2live.project.AssetPoolCodec
import io.github.psd2live.project.WorkspaceLayoutCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Authoritative one-shot legacy snapshot converter isolated in `io.github.psd2live.migration.legacy`.
 *
 * Upgrades pre-refactor snapshots (v1 / v2 / early v3) carrying duplicate pixel pools under `materials` and
 * external layer links under `layout.layerMaterials` into single-source `assets` + per-layer `assetId`.
 */
object LegacyAssetSnapshotConverter {
	const val LEGACY_MATERIALS = "materials"
	const val LEGACY_LAYER_MATERIALS = "layerMaterials"

	fun needsUpgrade(snapshot: JsonObject): Boolean {
		if (LEGACY_MATERIALS in snapshot) return true
		val layout = snapshot[WorkspaceLayoutCodec.LAYOUT] as? JsonObject
		return layout != null && LEGACY_LAYER_MATERIALS in layout
	}

	fun upgradeSnapshot(snapshot: JsonObject): JsonObject {
		if (!needsUpgrade(snapshot)) return snapshot
		val legacyMaterials = snapshot[LEGACY_MATERIALS] as? JsonObject
		val legacyLayout = snapshot[WorkspaceLayoutCodec.LAYOUT] as? JsonObject
		val legacyLinks = (legacyLayout?.get(LEGACY_LAYER_MATERIALS) as? JsonObject)
			?.mapValues { it.value.jsonPrimitive.content }
			.orEmpty()

		val cleanLayout = legacyLayout?.let { obj ->
			val filtered = obj.filterKeys { it != LEGACY_LAYER_MATERIALS }
			if (filtered.isEmpty()) null else JsonObject(filtered)
		}

		val existingAssets = snapshot[AssetPoolCodec.ASSETS] as? JsonObject
		val assetsJson: JsonObject? = existingAssets ?: legacyMaterials?.let { mat ->
			buildJsonObject {
				mat["folders"]?.let { put("folders", it) }
				putJsonArray("items") {
					for (elem in mat["items"]?.jsonArray.orEmpty()) {
						val item = elem.jsonObject
						val originUri = item["origin"]?.jsonPrimitive?.contentOrNull.orEmpty()
						val kind = item["kind"]?.jsonPrimitive?.contentOrNull ?: "BITMAP"
						val inferredOrigin = when {
							kind == "VECTOR" -> "HD_VECTOR"
							originUri.contains(".cmo3", ignoreCase = true) -> "CMO3_LAYER"
							originUri.contains(".psd", ignoreCase = true) -> "PSD_LAYER"
							else -> "USER_IMPORT"
						}
						add(buildJsonObject {
							for ((k, v) in item) {
								if (k == "origin") {
									put("origin", inferredOrigin)
									if (originUri.isNotEmpty()) put("originUri", originUri)
								} else {
									put(k, v)
								}
							}
							if ("origin" !in item) put("origin", inferredOrigin)
						})
					}
				}
			}
		}

		val knownAssetIds = assetsJson?.get("items")?.jsonArray
			?.mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
			?.toSet()
			.orEmpty()

		val upgradedLayers = (snapshot["layers"] as? JsonArray)?.map { elem ->
			val layer = elem.jsonObject
			val layerId = layer["id"]?.jsonPrimitive?.contentOrNull
			val linkedId = layerId?.let(legacyLinks::get)?.takeIf { it in knownAssetIds }
			if (linkedId == null || "assetId" in layer) layer
			else JsonObject(layer + ("assetId" to JsonPrimitive(linkedId)))
		}

		return buildJsonObject {
			for ((k, v) in snapshot) {
				when (k) {
					LEGACY_MATERIALS -> Unit
					WorkspaceLayoutCodec.LAYOUT -> cleanLayout?.let { put(k, it) }
					"layers" -> put(k, if (upgradedLayers != null) JsonArray(upgradedLayers) else v)
					else -> put(k, v)
				}
			}
			if (assetsJson != null && AssetPoolCodec.ASSETS !in snapshot) {
				put(AssetPoolCodec.ASSETS, assetsJson)
			}
		}
	}
}
