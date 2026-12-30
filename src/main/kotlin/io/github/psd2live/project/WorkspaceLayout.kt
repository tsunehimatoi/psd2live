package io.github.psd2live.project

import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.rig.model.Parameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/** A measured candidate remains separate from the authoritative [io.github.psd2live.document.asset.AssetPool] until preview or adoption. */
data class HdLayerCandidate(val svg: String, val source: String, val density: Float, val track: String = "pure_vector")

/**
 * The document's Layout state: user tags, generation staging, reference overlays/pins, drawing kit, and HD diagnostics.
 *
 * Image assets and layer-to-asset bindings no longer live here: all pixel/vector assets are owned exclusively by
 * [WorkspaceDocument.assets] (`AssetPool`) and referenced directly on each [io.github.psd2live.document.asset.SceneLayerRecord].
 */
data class WorkspaceLayout(
	/** The user's own tags per source layer: words outside the generator vocabulary ([io.github.psd2live.core.LayerTags]). */
	val layerTags: Map<String, Set<String>> = emptyMap(),
	val generation: WorkspaceGeneration = WorkspaceGeneration.Generated,
	/** The images laid over or under the canvas to place layers against, in drawing order; never layers, so never generated or exported. */
	val references: List<LayoutReference> = emptyList(),
	/** What every vector drawing shares: colour tokens, class rules and definitions ([DrawingKit]). */
	val drawingKit: DrawingKit? = null,
	/**
	 * Source layers kept as reference, by layer ID: they stay in the stack and on the canvas, but the generators never
	 * read them, so the rig and every export leave them out.
	 */
	val referenceLayerIds: Set<String> = emptySet(),
	/**
	 * Reference layers pinned to a keyform, by layer ID: parameter ID to value. A pinned layer shows only where every
	 * pinned parameter sits at its value ([ReferencePins]); an unpinned one shows at every pose.
	 */
	val referencePins: Map<String, List<PinPoint>> = emptyMap(),
	/** Last HD decision per layer, including raster fallbacks that never created a vector asset. */
	val hdReports: Map<String, JsonObject> = emptyMap(),
	val hdCandidates: Map<String, HdLayerCandidate> = emptyMap(),
) {
	val isEmpty: Boolean get() = this == Empty

	/** The first reference image: the one the reference queries and renders compare against. */
	val reference: LayoutReference? get() = references.firstOrNull()

	fun reference(id: String): LayoutReference? = references.firstOrNull { it.id == id }

	/** [layerTags] and per-layer metadata without layers no longer in [layerIds]. */
	fun retaining(layerIds: Set<String>): WorkspaceLayout = copy(
		layerTags = layerTags.filterKeys { it in layerIds },
		generation = generation.retaining(layerIds),
		hdReports = hdReports.filterKeys { it in layerIds },
		hdCandidates = hdCandidates.filterKeys { it in layerIds },
		referenceLayerIds = referenceLayerIds.filterTo(LinkedHashSet()) { it in layerIds },
		referencePins = referencePins.filterKeys { it in layerIds },
	)

	companion object {
		val Empty = WorkspaceLayout()
	}
}

/**
 * Where generation stands. A document is generated unless it was created empty for Layout and never generated
 * ([generated] false): its rig then is only the placement preview. After generation, layers placed since
 * ([pendingLayerIds]) and classification changes ([pendingClassifications]) wait for the next generation; the rig keeps
 * reading the classification the last one used ([WorkspaceDocument.layerOverrides]). [refreshLayerIds] are layers whose
 * image was replaced since, which the next generation may mesh again from their new pixels.
 */
data class WorkspaceGeneration(
	val generated: Boolean = true,
	val pendingLayerIds: Set<String> = emptySet(),
	val pendingClassifications: Map<String, LayerClassificationOverride> = emptyMap(),
	val refreshLayerIds: Set<String> = emptySet(),
) {
	/** Nothing waits for the next generation. */
	val settled: Boolean get() = generated && pendingLayerIds.isEmpty() && pendingClassifications.isEmpty()

	fun retaining(layerIds: Set<String>) = copy(
		pendingLayerIds = pendingLayerIds.filterTo(LinkedHashSet()) { it in layerIds },
		pendingClassifications = pendingClassifications.filterKeys { it in layerIds },
		refreshLayerIds = refreshLayerIds.filterTo(LinkedHashSet()) { it in layerIds },
	)

	companion object {
		val Generated = WorkspaceGeneration()
		val NotGenerated = WorkspaceGeneration(generated = false)
	}
}

/** One keyform a reference shows at: parameter ID to value. */
typealias PinPoint = Map<String, Float>

/**
 * Where pinned references show ([WorkspaceLayout.referencePins], [LayoutReference.pins]): at any of their keyform
 * points - a pose whose every parameter of the point lies within [TOLERANCE] of the parameter's range of the point's
 * value. No points shows them at every pose; a parameter the rig no longer has does not hide.
 */
object ReferencePins {
	/** The share of a parameter's range a pose may be off a pinned value and still show the layer. */
	const val TOLERANCE = 0.005f

	/** Whether pose [values] (parameter ID to value, a missing one at its default) of [parameters] sits on [point]. */
	fun at(point: PinPoint, parameters: Map<String, Parameter>, values: (String) -> Float?): Boolean = point.all { (id, value) ->
		val parameter = parameters[id] ?: return@all true
		val at = values(id) ?: parameter.default
		kotlin.math.abs(at - value) <= maxOf(1e-4f, (parameter.max - parameter.min) * TOLERANCE)
	}

	/** Whether a reference pinned to [points] shows at [values] of [parameters]: at one of them, or anywhere without any. */
	fun shows(points: List<PinPoint>?, parameters: Map<String, Parameter>, values: (String) -> Float?): Boolean =
		points.isNullOrEmpty() || points.any { at(it, parameters, values) }

	/** The references of [pins] that do not show at [values] of [parameters]. */
	fun hidden(pins: Map<String, List<PinPoint>>, parameters: List<Parameter>, values: (String) -> Float?): Set<String> {
		if (pins.isEmpty()) return emptySet()
		val byId = parameters.associateBy { it.id.raw }
		return pins.filterTo(LinkedHashMap()) { (_, points) -> !shows(points, byId, values) }.keys
	}

	/** A pin as an archive writes it: one point as the object it always was, several as an array of them. */
	fun encode(points: List<PinPoint>): JsonElement =
		if (points.size == 1) encodePoint(points.single()) else JsonArray(points.map(::encodePoint))

	private fun encodePoint(point: PinPoint) = JsonObject(point.toSortedMap().mapValues { JsonPrimitive(it.value) })

	fun decode(value: JsonElement): List<PinPoint> = when (value) {
		is JsonArray -> value.map { point -> point.jsonObject.mapValues { it.value.jsonPrimitive.float } }
		else -> listOf(value.jsonObject.mapValues { it.value.jsonPrimitive.float }).filter { it.isNotEmpty() }
	}
}

/**
 * A reference image: asset [materialId] shown over [rect] on the canvas, turned [rotation] degrees clockwise about
 * its centre, at [opacity], over the model or [under] it, to place and compare layers against. A [locked] one cannot
 * be moved on the canvas. It is view data in the document - saved and undone with it - but no layer: the other kind
 * of reference, a reference layer ([WorkspaceLayout.referenceLayerIds]), sits in the layer stack instead.
 */
data class LayoutReference(
	val materialId: String,
	val rect: LayerCanvasRect,
	val opacity: Float = 0.5f,
	val visible: Boolean = true,
	val id: String = FIRST_ID,
	val rotation: Float = 0f,
	val locked: Boolean = false,
	val under: Boolean = false,
	/** The keyform points it shows at, as a reference layer's [WorkspaceLayout.referencePins]: none shows it at every pose. */
	val pins: List<PinPoint> = emptyList(),
) {
	init {
		require(opacity in 0f..1f) { "Reference opacity is 0..1" }
		require(rotation.isFinite()) { "Reference rotation must be finite" }
	}

	companion object {
		/** The ID of a document's first reference image, which documents with a single one keep. */
		const val FIRST_ID = "reference"
	}
}

/**
 * What the vector drawings of one document share, so their parts read as one painting: [colors] named for
 * `var(--name)` in any drawing, [styles] class rules (`.line { stroke: var(--line) }`) and [defs] (gradients, filters)
 * every drawing can refer to. A drawing's own rules and definitions of the same name take precedence.
 */
data class DrawingKit(val colors: Map<String, String> = emptyMap(), val styles: String = "", val defs: String = "") {
	init {
		colors.forEach { (name, value) ->
			require(name.matches(NAME)) { "A kit colour name is letters, digits, - and _: $name" }
			require(value.matches(COLOR)) { "Kit colour $name must be #rgb or #rrggbb: $value" }
		}
	}
	val isEmpty: Boolean get() = colors.isEmpty() && styles.isBlank() && defs.isBlank()

	companion object {
		val NAME = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
		val COLOR = Regex("#([0-9A-Fa-f]{3}|[0-9A-Fa-f]{6})")
	}
}

/**
 * JSON form of [WorkspaceLayout], under top-level snapshot key [LAYOUT]. Written only when not empty.
 * Image assets are stored exclusively via [AssetPoolCodec] under `assets`.
 */
internal object WorkspaceLayoutCodec {
	const val LAYOUT = "layout"

	private fun encodeReference(reference: LayoutReference) = buildJsonObject {
		put("materialId", reference.materialId)
		putJsonArray("rect") { reference.rect.let { listOf(it.left, it.top, it.width, it.height) }.forEach { add(JsonPrimitive(it)) } }
		put("opacity", reference.opacity)
		if (!reference.visible) put("visible", false)
		if (reference.id != LayoutReference.FIRST_ID) put("id", reference.id)
		if (reference.rotation != 0f) put("rotation", reference.rotation)
		if (reference.locked) put("locked", true)
		if (reference.under) put("under", true)
		if (reference.pins.isNotEmpty()) put("pins", ReferencePins.encode(reference.pins))
	}

	private fun decodeReference(value: JsonObject): LayoutReference {
		val rect = value.getValue("rect").jsonArray.map { it.jsonPrimitive.float }
		val assetRef = value["assetId"]?.jsonPrimitive?.contentOrNull ?: value.getValue("materialId").jsonPrimitive.content
		return LayoutReference(
			materialId = assetRef,
			rect = LayerCanvasRect(rect[0], rect[1], rect[2], rect[3]),
			opacity = value["opacity"]?.jsonPrimitive?.float ?: 0.5f,
			visible = value["visible"]?.jsonPrimitive?.boolean ?: true,
			id = value["id"]?.jsonPrimitive?.content ?: LayoutReference.FIRST_ID,
			rotation = value["rotation"]?.jsonPrimitive?.float ?: 0f,
			locked = value["locked"]?.jsonPrimitive?.boolean ?: false,
			under = value["under"]?.jsonPrimitive?.boolean ?: false,
			pins = value["pins"]?.let(ReferencePins::decode).orEmpty(),
		)
	}

	fun encodeLayout(layout: WorkspaceLayout): JsonObject? {
		if (layout.isEmpty) return null
		return buildJsonObject {
			if (layout.layerTags.isNotEmpty()) putJsonObject("layerTags") {
				layout.layerTags.toSortedMap().forEach { (id, tags) -> putJsonArray(id) { tags.sorted().forEach { add(JsonPrimitive(it)) } } }
			}
			if (layout.hdReports.isNotEmpty()) put("hdReports", JsonObject(layout.hdReports.toSortedMap()))
			if (layout.hdCandidates.isNotEmpty()) putJsonObject("hdCandidates") {
				for ((id, item) in layout.hdCandidates.toSortedMap()) putJsonObject(id) {
					put("svg", item.svg); put("source", item.source); put("density", item.density)
					if (item.track != "pure_vector") put("track", item.track)
				}
			}
			val generation = layout.generation
			if (generation != WorkspaceGeneration.Generated) putJsonObject("generation") {
				put("generated", generation.generated)
				if (generation.pendingLayerIds.isNotEmpty()) putJsonArray("pendingLayerIds") { generation.pendingLayerIds.sorted().forEach { add(JsonPrimitive(it)) } }
				if (generation.pendingClassifications.isNotEmpty()) putJsonObject("pendingClassifications") {
					generation.pendingClassifications.toSortedMap().forEach { (id, value) -> put(id, encodeClassification(value)) }
				}
				if (generation.refreshLayerIds.isNotEmpty()) putJsonArray("refreshLayerIds") { generation.refreshLayerIds.sorted().forEach { add(JsonPrimitive(it)) } }
			}
			layout.references.singleOrNull()?.let { put("reference", encodeReference(it)) }
			if (layout.references.size > 1) putJsonArray("references") { layout.references.forEach { add(encodeReference(it)) } }
			layout.drawingKit?.let { kit -> putJsonObject("drawingKit") {
				if (kit.colors.isNotEmpty()) putJsonObject("colors") { kit.colors.toSortedMap().forEach { (name, value) -> put(name, value) } }
				if (kit.styles.isNotEmpty()) put("styles", kit.styles)
				if (kit.defs.isNotEmpty()) put("defs", kit.defs)
			} }
			if (layout.referenceLayerIds.isNotEmpty()) putJsonArray("referenceLayerIds") { layout.referenceLayerIds.sorted().forEach { add(JsonPrimitive(it)) } }
			if (layout.referencePins.isNotEmpty()) putJsonObject("referencePins") {
				layout.referencePins.toSortedMap().forEach { (id, points) -> put(id, ReferencePins.encode(points)) }
			}
		}
	}

	fun decode(layout: JsonObject?): WorkspaceLayout {
		if (layout == null) return WorkspaceLayout.Empty
		fun strings(value: JsonElement?) = value?.jsonArray?.mapTo(LinkedHashSet()) { it.jsonPrimitive.content }.orEmpty()
		val generation = layout["generation"]?.jsonObject?.let { value ->
			WorkspaceGeneration(
				generated = value.getValue("generated").jsonPrimitive.boolean,
				pendingLayerIds = strings(value["pendingLayerIds"]),
				pendingClassifications = value["pendingClassifications"]?.jsonObject?.mapValues { decodeClassification(it.value.jsonObject) }.orEmpty(),
				refreshLayerIds = strings(value["refreshLayerIds"]),
			)
		} ?: WorkspaceGeneration.Generated
		return WorkspaceLayout(
			layerTags = layout["layerTags"]?.jsonObject?.mapValues { strings(it.value) }.orEmpty(),
			generation = generation,
			references = layout["references"]?.jsonArray?.map { decodeReference(it.jsonObject) }
				?: listOfNotNull(layout["reference"]?.jsonObject?.let(::decodeReference)),
			drawingKit = layout["drawingKit"]?.jsonObject?.let { value ->
				DrawingKit(value["colors"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty(),
					value["styles"]?.jsonPrimitive?.content.orEmpty(), value["defs"]?.jsonPrimitive?.content.orEmpty())
			},
			referenceLayerIds = strings(layout["referenceLayerIds"]),
			hdReports = layout["hdReports"]?.jsonObject?.mapValues { it.value.jsonObject }.orEmpty(),
			hdCandidates = layout["hdCandidates"]?.jsonObject?.mapValues { (_, item) ->
				val value = item.jsonObject
				HdLayerCandidate(value.getValue("svg").jsonPrimitive.content, value.getValue("source").jsonPrimitive.content,
					value.getValue("density").jsonPrimitive.float, value["track"]?.jsonPrimitive?.content ?: "pure_vector")
			}.orEmpty(),
			referencePins = layout["referencePins"]?.jsonObject?.mapValues { ReferencePins.decode(it.value) }?.filterValues { it.isNotEmpty() }.orEmpty(),
		)
	}

	fun encodeClassification(value: LayerClassificationOverride) = buildJsonObject {
		put("type", value.type.name); put("tag", value.tag.name); put("side", value.side.name)
		put("parameter", value.parameter); put("switchId", value.switchId)
		value.role?.let { put("part", it.name) }
	}

	fun decodeClassification(value: JsonObject) = LayerClassificationOverride(
		LayerType.valueOf(value.getValue("type").jsonPrimitive.content), SemanticTag.valueOf(value.getValue("tag").jsonPrimitive.content),
		Side.valueOf(value.getValue("side").jsonPrimitive.content), value.getValue("parameter").jsonPrimitive.content,
		value.getValue("switchId").jsonPrimitive.int,
		value["part"]?.jsonPrimitive?.contentOrNull?.let { name -> PartRole.entries.firstOrNull { it.name == name } })

	/** The text a revision identity hashes for [layout]. Empty for an empty layout. */
	fun canonical(layout: WorkspaceLayout): String =
		encodeLayout(layout)?.let { "|layout:$it" }.orEmpty()
}
