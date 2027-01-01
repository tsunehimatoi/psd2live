/** Deterministic JSON codec for [AtlasState] layout configuration, overrides, and packed plans. */
package io.github.psd2live.project

import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasLockConflict
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.atlas.AtlasState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Deterministic JSON codec for [AtlasState] in Project Format v3.
 *
 * Persists pure geometric layout state (`mode`, `config`, `overrides`, `plan` with `rotatedOffsetX/Y`)
 * with zero raster footprints.
 */
object AtlasStateCodec {
	const val ATLAS = "atlas"
	const val FORMAT_VERSION = 1

	private val DEFAULT_STATE = AtlasState()

	fun encode(state: AtlasState): JsonObject? {
		if (state == DEFAULT_STATE) return null
		val nonDefaultOverrides = state.overrides.filterValues { !it.isDefault }
		return buildJsonObject {
			put("version", FORMAT_VERSION)
			put("mode", state.mode.name)
			put("config", encodeConfig(state.config))
			if (nonDefaultOverrides.isNotEmpty()) {
				putJsonObject("overrides") {
					nonDefaultOverrides.toSortedMap().forEach { (id, ov) ->
						putJsonObject(id) {
							if (ov.density != 1f) put("density", ov.density)
							if (ov.locked) put("locked", true)
							ov.shaped?.let { put("shaped", it) }
						}
					}
				}
			}
			state.plan?.let { put("plan", encodePlan(it)) }
		}
	}

	fun decode(value: JsonObject?): AtlasState {
		if (value == null) return DEFAULT_STATE
		val mode = value["mode"]?.jsonPrimitive?.contentOrNull
			?.let { raw -> AtlasMode.entries.firstOrNull { it.name == raw } }
			?: AtlasMode.AUTO
		val config = decodeConfig(value["config"]?.jsonObject)
		val overrides = (value["overrides"] as? JsonObject)?.mapValues { (_, element) ->
			val obj = element.jsonObject
			AtlasIslandOverride(
				density = obj["density"]?.jsonPrimitive?.float ?: 1f,
				locked = obj["locked"]?.jsonPrimitive?.boolean ?: false,
				shaped = obj["shaped"]?.jsonPrimitive?.boolean,
			)
		}.orEmpty()
		val plan = value["plan"]?.jsonObject?.let(::decodePlan)
		return AtlasState(
			mode = mode,
			config = config,
			overrides = overrides,
			plan = plan,
		)
	}

	fun canonical(state: AtlasState): String {
		val encoded = encode(state) ?: return ""
		return "|atlas:$encoded"
	}

	private fun encodeConfig(config: AtlasPackConfig): JsonObject = buildJsonObject {
		put("pageSize", config.pageSize)
		put("maxPages", config.maxPages)
		put("safetyMarginPx", config.safetyMarginPx)
		put("bleedEdgeColors", config.bleedEdgeColors)
		put("rotationMode", config.rotationMode.name)
		put("compressUniformRegions", config.compressUniformRegions)
		put("allowHollowNesting", config.allowHollowNesting)
		put("shrinkTailPage", config.shrinkTailPage)
		put("cellSizePx", config.cellSizePx)
	}

	private fun decodeConfig(obj: JsonObject?): AtlasPackConfig {
		if (obj == null) return AtlasPackConfig()
		val rotationMode = obj["rotationMode"]?.jsonPrimitive?.contentOrNull
			?.let { raw -> AtlasRotationMode.entries.firstOrNull { it.name == raw } }
			?: AtlasRotationMode.ORTHOGONAL_90
		return AtlasPackConfig(
			pageSize = obj["pageSize"]?.jsonPrimitive?.int ?: 4096,
			maxPages = obj["maxPages"]?.jsonPrimitive?.int ?: 8,
			safetyMarginPx = obj["safetyMarginPx"]?.jsonPrimitive?.int ?: AtlasPackConfig.DEFAULT_SAFETY_MARGIN_PX,
			bleedEdgeColors = obj["bleedEdgeColors"]?.jsonPrimitive?.boolean ?: true,
			rotationMode = rotationMode,
			compressUniformRegions = obj["compressUniformRegions"]?.jsonPrimitive?.boolean ?: true,
			allowHollowNesting = obj["allowHollowNesting"]?.jsonPrimitive?.boolean ?: true,
			shrinkTailPage = obj["shrinkTailPage"]?.jsonPrimitive?.boolean ?: true,
			cellSizePx = obj["cellSizePx"]?.jsonPrimitive?.int ?: AtlasPackConfig.DEFAULT_CELL_SIZE_PX,
		)
	}

	private fun encodePlan(plan: AtlasLayoutPlan): JsonObject = buildJsonObject {
		put("mode", plan.mode.name)
		put("config", encodeConfig(plan.config))
		put("fit", plan.fit)
		putJsonArray("pages") {
			for (page in plan.pages) {
				addJsonObject {
					put("index", page.index)
					put("width", page.width)
					put("height", page.height)
				}
			}
		}
		putJsonObject("placements") {
			plan.placements.forEach { (id, p) ->
				putJsonObject(id) {
					put("islandId", p.islandId)
					put("assetId", p.assetId.raw)
					putJsonArray("meshIds") { p.meshIds.forEach { add(JsonPrimitive(it)) } }
					put("page", p.page)
					put("x", p.x)
					put("y", p.y)
					put("width", p.width)
					put("height", p.height)
					put("sourceX", p.sourceX)
					put("sourceY", p.sourceY)
					put("sourceWidth", p.sourceWidth)
					put("sourceHeight", p.sourceHeight)
					put("scaleX", p.scaleX)
					put("scaleY", p.scaleY)
					if (p.rotationDeg != 0f) put("rotationDeg", p.rotationDeg)
					if (p.kind != AtlasIslandKind.NORMAL) put("kind", p.kind.name)
					if (p.collapsedRgba != 0) put("collapsedRgba", p.collapsedRgba)
					if (p.safetyMarginPx != AtlasPackConfig.DEFAULT_SAFETY_MARGIN_PX) put("safetyMarginPx", p.safetyMarginPx)
					if (p.rotatedOffsetX != 0f) put("rotatedOffsetX", p.rotatedOffsetX)
					if (p.rotatedOffsetY != 0f) put("rotatedOffsetY", p.rotatedOffsetY)
					if (!p.shaped) put("shaped", false)
				}
			}
		}
		if (plan.notices.isNotEmpty()) {
			putJsonArray("notices") { plan.notices.forEach { add(JsonPrimitive(it)) } }
		}
		if (plan.lockedConflicts.isNotEmpty()) {
			putJsonArray("lockedConflicts") {
				for (c in plan.lockedConflicts) {
					addJsonObject {
						put("islandId", c.islandId)
						put("reason", c.reason)
					}
				}
			}
		}
	}

	private fun decodePlan(obj: JsonObject): AtlasLayoutPlan {
		val mode = obj["mode"]?.jsonPrimitive?.contentOrNull
			?.let { raw -> AtlasMode.entries.firstOrNull { it.name == raw } }
			?: AtlasMode.AUTO
		val config = decodeConfig(obj["config"]?.jsonObject)
		val fit = obj["fit"]?.jsonPrimitive?.float ?: 1f
		val pages = obj["pages"]?.jsonArray.orEmpty().map { element ->
			val page = element.jsonObject
			AtlasPageSpec(
				index = page.getValue("index").jsonPrimitive.int,
				width = page.getValue("width").jsonPrimitive.int,
				height = page.getValue("height").jsonPrimitive.int,
			)
		}
		val placements = LinkedHashMap<String, AtlasIslandPlacement>()
		(obj["placements"] as? JsonObject)?.forEach { (key, element) ->
			val p = element.jsonObject
			val kind = p["kind"]?.jsonPrimitive?.contentOrNull
				?.let { raw -> AtlasIslandKind.entries.firstOrNull { it.name == raw } }
				?: AtlasIslandKind.NORMAL
			placements[key] = AtlasIslandPlacement(
				islandId = p["islandId"]?.jsonPrimitive?.contentOrNull ?: key,
				assetId = AssetId(p.getValue("assetId").jsonPrimitive.content),
				meshIds = p["meshIds"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
				page = p.getValue("page").jsonPrimitive.int,
				x = p.getValue("x").jsonPrimitive.int,
				y = p.getValue("y").jsonPrimitive.int,
				width = p.getValue("width").jsonPrimitive.int,
				height = p.getValue("height").jsonPrimitive.int,
				sourceX = p.getValue("sourceX").jsonPrimitive.int,
				sourceY = p.getValue("sourceY").jsonPrimitive.int,
				sourceWidth = p.getValue("sourceWidth").jsonPrimitive.int,
				sourceHeight = p.getValue("sourceHeight").jsonPrimitive.int,
				scaleX = p.getValue("scaleX").jsonPrimitive.float,
				scaleY = p.getValue("scaleY").jsonPrimitive.float,
				rotationDeg = p["rotationDeg"]?.jsonPrimitive?.float ?: 0f,
				kind = kind,
				collapsedRgba = p["collapsedRgba"]?.jsonPrimitive?.int ?: 0,
				safetyMarginPx = p["safetyMarginPx"]?.jsonPrimitive?.int ?: AtlasPackConfig.DEFAULT_SAFETY_MARGIN_PX,
				rotatedOffsetX = p["rotatedOffsetX"]?.jsonPrimitive?.float ?: 0f,
				rotatedOffsetY = p["rotatedOffsetY"]?.jsonPrimitive?.float ?: 0f,
				shaped = p["shaped"]?.jsonPrimitive?.boolean ?: true,
			)
		}
		val notices = obj["notices"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
		val lockedConflicts = obj["lockedConflicts"]?.jsonArray.orEmpty().map { element ->
			val c = element.jsonObject
			AtlasLockConflict(
				islandId = c.getValue("islandId").jsonPrimitive.content,
				reason = c.getValue("reason").jsonPrimitive.content,
			)
		}
		return AtlasLayoutPlan(
			mode = mode,
			config = config,
			fit = fit,
			pages = pages,
			placements = placements,
			notices = notices,
			lockedConflicts = lockedConflicts,
		)
	}
}
