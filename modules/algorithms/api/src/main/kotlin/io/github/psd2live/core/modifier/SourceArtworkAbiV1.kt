/** Frozen Host ABI v1 constants and pure-data snapshots for read-only source artwork views. */
package io.github.psd2live.core.modifier

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Frozen Host ABI v1 constants and helpers for read-only source artwork snapshots.
 *
 * All types in this file are pure data and strictly additive-only within `abiVersion == 1`:
 * host-internal types (`SourceArt`, `ClassifiedLayer`, `PipelineAnalysis`, etc.) never cross
 * the plugin boundary.
 */
object SourceArtworkAbiV1 {
    const val ABI_VERSION: Int = 1
    const val SCHEMA: String = "source_artwork/1"
    const val CONTEXT_KEY: String = "source_artwork_v1"

    internal val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
}

/**
 * Axis-aligned layer bounds on the source canvas, in pixels (top-left origin, Y down).
 */
@Serializable
data class SourceLayerBoundsV1(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    init {
        require(left.isFinite() && top.isFinite() && width.isFinite() && height.isFinite()) {
            "SourceLayerBoundsV1 coordinates must be finite"
        }
        require(width >= 0f && height >= 0f) {
            "SourceLayerBoundsV1 dimensions must be non-negative"
        }
    }

    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

/**
 * Pure-data snapshot of a single source artwork layer exposed through the frozen Host ABI v1.
 */
@Serializable
data class SourceLayerSnapshotV1(
    val layerId: String,
    val name: String,
    val bounds: SourceLayerBoundsV1,
    val semanticTags: List<String> = emptyList(),
    val parentId: String? = null,
    val opacity: Float = 1f,
    val visible: Boolean = true,
    val anchorX: Float = 0f,
    val anchorY: Float = 0f,
) {
    init {
        require(layerId.isNotBlank() && layerId.length <= 256 && layerId.none(Char::isISOControl)) {
            "Invalid source layerId"
        }
        require(name.length <= 1024 && name.none(Char::isISOControl)) {
            "Invalid source layer name"
        }
        require(parentId == null || (parentId.isNotBlank() && parentId.length <= 1024 && parentId.none(Char::isISOControl))) {
            "Invalid source layer parentId"
        }
        require(opacity.isFinite() && opacity in 0f..1f) {
            "Source layer opacity must be in [0, 1]: $opacity"
        }
        require(anchorX.isFinite() && anchorY.isFinite()) {
            "Source layer anchor coordinates must be finite"
        }
        require(semanticTags.size <= 64 && semanticTags.all { it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl) }) {
            "Invalid source layer semanticTags"
        }
    }
}

/**
 * Frozen Host ABI v1 read-only view of the document's source artwork.
 *
 * Additive-only contract: fields may only be appended with defaults in future v1.x revisions;
 * existing field names, types, and semantics are frozen for `abiVersion == 1`.
 */
@Serializable
data class SourceArtworkViewV1(
    val abiVersion: Int = SourceArtworkAbiV1.ABI_VERSION,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val layers: List<SourceLayerSnapshotV1> = emptyList(),
) {
    init {
        require(abiVersion == SourceArtworkAbiV1.ABI_VERSION) {
            "Unsupported SourceArtworkViewV1 abiVersion: $abiVersion"
        }
        require(canvasWidth >= 0 && canvasHeight >= 0) {
            "SourceArtworkViewV1 canvas dimensions must be non-negative"
        }
        require(layers.size <= 10_000) {
            "SourceArtworkViewV1 exceeds maximum layer count"
        }
        require(layers.map { it.layerId }.distinct().size == layers.size) {
            "Duplicate layerId in SourceArtworkViewV1"
        }
    }

    fun layerById(layerId: String): SourceLayerSnapshotV1? = layers.firstOrNull { it.layerId == layerId }

    fun layersByTag(tag: String): List<SourceLayerSnapshotV1> = layers.filter { tag in it.semanticTags }

    fun toJson(): JsonObject = SourceArtworkAbiV1.json.encodeToJsonElement(serializer(), this).jsonObject

    fun toContext(): ModifierAlgorithmContext = ModifierAlgorithmContext(
        values = buildJsonObject {
            put("schema", SourceArtworkAbiV1.SCHEMA)
            put(SourceArtworkAbiV1.CONTEXT_KEY, toJson())
        },
    )

    fun attachTo(context: ModifierAlgorithmContext): ModifierAlgorithmContext = ModifierAlgorithmContext(
        values = JsonObject(context.values + (SourceArtworkAbiV1.CONTEXT_KEY to toJson())),
        resources = context.resources,
        upstream = context.upstream,
    )

    companion object {
        fun fromJson(json: JsonObject): SourceArtworkViewV1 =
            SourceArtworkAbiV1.json.decodeFromJsonElement(serializer(), json)

        fun fromJsonString(text: String): SourceArtworkViewV1 =
            SourceArtworkAbiV1.json.decodeFromString(serializer(), text)

        fun toJsonString(view: SourceArtworkViewV1): String =
            SourceArtworkAbiV1.json.encodeToString(serializer(), view)

        /**
         * Extracts a [SourceArtworkViewV1] from a [ModifierAlgorithmContext] if present, supporting
         * both standalone `source_artwork/1` contexts and attached `source_artwork_v1` entries.
         */
        fun fromContext(context: ModifierAlgorithmContext): SourceArtworkViewV1? {
            val attached = context.values[SourceArtworkAbiV1.CONTEXT_KEY]?.jsonObject
            if (attached != null) return fromJson(attached)
            val schema = context.values["schema"]?.jsonPrimitive?.contentOrNull
            if (schema == SourceArtworkAbiV1.SCHEMA) {
                return fromJson(
                    JsonObject(context.values.filterKeys { it != "schema" }),
                )
            }
            return null
        }
    }
}
