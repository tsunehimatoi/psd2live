package io.github.psd2live.document.art

import kotlin.jvm.JvmInline

/**
 * Stable identity of a source-art layer, format-agnostic.
 *
 * `@JvmInline value class` wraps a String with zero runtime overhead (the compiler erases it
 * to a bare String where it can) while making the type distinct - you can't accidentally pass a
 * raw layer name where a layer id is expected.
 *
 * ソースレイヤーの安定 ID。value class で型安全かつゼロコスト。
 */
@JvmInline
value class LayerId(val raw: String)

/**
 * Position and size of a layer on the source canvas, in pixels, with a top-left origin (the
 * image/PSD convention). The renderer flips Y when mapping to GL's bottom-left origin.
 * `AlphaAnalysis.opaqueBounds` reuses this shape raster-locally, with left/top relative to the
 * raster's own origin instead of the canvas.
 */
data class LayerBounds(
	val left: Int,
	val top: Int,
	val width: Int,
	val height: Int,
) {
	/** The rectangle's area in pixels; zero for an empty one. */
	val area: Long get() = if (width <= 0 || height <= 0) 0L else width.toLong() * height.toLong()

	/**
	 * How much of the union of this rectangle and [other] both cover: 1 for the same rectangle, 0 for
	 * disjoint ones - the overlap measure a layer matcher scores a candidate's placement on.
	 *
	 * @param other The other rectangle.
	 * @return The intersection over the union, 0 when either rectangle is empty.
	 */
	fun intersectionOverUnion(other: LayerBounds): Float {
		if (area == 0L || other.area == 0L) {
			return 0f
		}
		val overlapWidth = minOf(left + width, other.left + other.width) - maxOf(left, other.left)
		val overlapHeight = minOf(top + height, other.top + other.height) - maxOf(top, other.top)
		if (overlapWidth <= 0 || overlapHeight <= 0) {
			return 0f
		}
		val intersection = overlapWidth.toLong() * overlapHeight.toLong()
		return intersection.toFloat() / (area + other.area - intersection).toFloat()
	}
}

/**
 * How a layer composites onto what's beneath it - the full PSD/Clip Studio/Krita blend-mode set.
 *
 * Source art (PSD, CLIP, KRA) shares essentially the same blend-mode vocabulary, so the neutral
 * model carries it verbatim rather than collapsing it. A renderer that only supports a subset
 * (Cubism drawables are Normal/Add/Multiply) maps the rest down at draw time - that is a render
 * concern, not a reason to discard the source's intent here. Defaults to [Normal] (source-over).
 * CSP-specific names noted: [GlowDodge] and [AddGlow] are CSP's clamped Color-Dodge/Add variants;
 * [Luminosity] is CSP's "Brightness".
 */
enum class LayerBlend {
	Normal,
	Darken,
	Multiply,
	ColorBurn,
	LinearBurn,
	Subtract,
	DarkerColor,
	Lighten,
	Screen,
	ColorDodge,
	GlowDodge,
	Add,
	AddGlow,
	LighterColor,
	Overlay,
	SoftLight,
	HardLight,
	VividLight,
	LinearLight,
	PinLight,
	HardMix,
	Difference,
	Exclusion,
	Hue,
	Saturation,
	Color,
	Luminosity,
	Divide,
}

/**
 * What kind of source layer this is - chiefly, whether it carries ingestible raster pixels.
 *
 * A raster-ingesting consumer cares most about [Raster] (has decodable pixels) versus everything
 * else (no stored raster). The non-raster kinds are still surfaced so a consumer can report or
 * skip them knowingly rather than treating them as empty raster layers: [Text] and [Vector] are
 * object layers whose content is regenerated from object data on load (no persisted raster);
 * [Adjustment] is a procedural correction/filter layer; [Fill] is a paper/solid-fill layer.
 */
enum class SourceLayerKind {
	Raster,
	Text,
	Vector,
	Adjustment,
	Fill,
	Unknown,
}

/**
 * Which of the four output channels a layer writes when composited; a disabled channel passes
 * through from the content below instead of being written by this layer. Defaults to all enabled,
 * since most sources do not expose per-channel masking.
 */
data class ChannelMask(
	val red: Boolean,
	val green: Boolean,
	val blue: Boolean,
	val alpha: Boolean,
) {
	companion object {
		/** All channels enabled - the default when a source exposes no per-channel masking. */
		val ALL: ChannelMask = ChannelMask(red = true, green = true, blue = true, alpha = true)
	}
}

/**
 * Decoded pixels for one layer: RGBA8888, straight (non-premultiplied) alpha, row-major from
 * the top, sized to the layer's cropped [bounds][SourceLayer.bounds] (not the full canvas).
 *
 * A plain class, not a `data class`: it wraps a large [rgba] buffer for which generated structural
 * equals/hashCode would be a footgun (a deep array compare on every call). Identity equality is the
 * right default here.
 */
class LayerRaster(
	val width: Int,
	val height: Int,
	val rgba: ByteArray,
)

/**
 * Whether every pixel of this raster is fully transparent - a layer the artist erased to nothing, as
 * opposed to one that merely fell under an import's alpha threshold.
 */
fun LayerRaster.isFullyTransparent(): Boolean {
	var offset = 3
	while (offset < rgba.size) {
		if (rgba[offset].toInt() != 0) {
			return false
		}
		offset += 4
	}
	return true
}

/**
 * One layer of ingested source art, neutral across formats. [id] is the re-import join key;
 * [groupPath] is the slash-joined group hierarchy used as the PSD fallback key when [id] is weak.
 */
interface SourceLayer {
	val id: LayerId
	val name: String
	val groupPath: String
	val kind: SourceLayerKind get() = SourceLayerKind.Raster
	val visible: Boolean get() = true
	val idIsStable: Boolean get() = true
	val order: Int
	val bounds: LayerBounds
	val opacity: Float
	val clipped: Boolean
	val blend: LayerBlend
	val channelMask: ChannelMask get() = ChannelMask.ALL
	val raster: LayerRaster
	/** Pixel width of [raster] without forcing lazy PNG decoding when metadata is already known. */
	val rasterWidth: Int get() = raster.width
	/** Pixel height of [raster] without forcing lazy PNG decoding when metadata is already known. */
	val rasterHeight: Int get() = raster.height
}

/**
 * A folder/group in the source-art hierarchy, identified by its slash-joined [path] (the same path
 * the enclosed [SourceLayer]s carry in [SourceLayer.groupPath]).
 */
interface SourceGroup {
	val path: String
	val name: String
	val visible: Boolean
	val opacity: Float
	val clipped: Boolean
	val blend: LayerBlend
	val passThrough: Boolean
}

/**
 * A parsed source-art document: an ordered set of [SourceLayer]s, the [SourceGroup]s describing the
 * folders that enclose them (keyed by path), plus the document pixel bounds.
 */
interface SourceArt {
	val warnings: List<String> get() = emptyList()
	val layers: List<SourceLayer>
	val groups: List<SourceGroup> get() = emptyList()
	val widthPx: Int
	val heightPx: Int
}

/**
 * Effective on-screen visibility of [layer]: its own eye toggle folded together with every ancestor
 * folder's.
 */
fun SourceArt.isEffectivelyVisible(layer: SourceLayer): Boolean {
	if (!layer.visible) {
		return false
	}
	if (groups.isEmpty() || layer.groupPath.isEmpty()) {
		return true
	}
	val groupByPath = groups.associateBy { group -> group.path }
	var ancestorPath = layer.groupPath
	while (ancestorPath.isNotEmpty()) {
		val ancestor = groupByPath[ancestorPath]
		if (ancestor != null && !ancestor.visible) {
			return false
		}
		val lastSlash = ancestorPath.lastIndexOf('/')
		ancestorPath = if (lastSlash < 0) "" else ancestorPath.substring(0, lastSlash)
	}
	return true
}
