package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import java.awt.image.BufferedImage
import java.nio.file.Path


data class LayerSemantic(
	val tag: SemanticTag,
	val side: Side = Side.NONE,
	val variant: Int? = null,
	val normalizedName: String,
	val confidence: Float,
	val type: LayerType = LayerType.PRESET,
	val parameter: String = "",
	val switchId: Int = 0,
	/** What the layer is within its part - a highlight, a shadow, a lower lash ([PartRole]); null when it is the part itself. */
	val role: PartRole? = null,
)

data class ClassifiedLayer(
	val source: SourceLayer,
	val semantic: LayerSemantic,
	val bounds: Bounds,
	val centroidX: Float,
	val centroidY: Float,
	val opaquePixels: Int,
	/** For frozen binding geometry, the current art whose raster supplies atlas coordinates. */
	val bindingTexture: SourceLayer? = null,
)


data class RigAnchors(
	val character: Bounds,
	val face: Bounds,
	val body: Bounds,
	val faceCenterX: Float,
	val faceCenterY: Float,
	val chinX: Float,
	val chinY: Float,
	val shoulderY: Float,
	val hipY: Float,
)


/** One file from the MOC3 family consumed by the official Cubism runtime preview. */
data class CubismRuntimeAsset(val path: String, val bytes: ByteArray)

/**
 * The exact runtime family prepared for export.  [encodePreviewBundle] only adds a small transport
 * envelope; every embedded byte is the same byte later written to the output directory.
 */
class CubismRuntimeBundle private constructor(private val content: Lazy<Content>) {
	private data class Content(val manifestPath: String, val assets: List<CubismRuntimeAsset>) {
		init {
			require(manifestPath.isNotBlank()) { "Cubism preview manifest path is blank" }
			require(assets.any { it.path == manifestPath }) { "Cubism preview manifest is missing: $manifestPath" }
		}
	}
	constructor(manifestPath: String, assets: List<CubismRuntimeAsset>) : this(lazyOf(Content(manifestPath, assets)))
	val manifestPath: String get() = content.value.manifestPath
	val assets: List<CubismRuntimeAsset> get() = content.value.assets
	fun copy(manifestPath: String = this.manifestPath, assets: List<CubismRuntimeAsset> = this.assets) = CubismRuntimeBundle(manifestPath, assets)
	operator fun component1() = manifestPath
	operator fun component2() = assets
	override fun equals(other: Any?) = this === other || other is CubismRuntimeBundle && content.value == other.content.value
	override fun hashCode() = content.value.hashCode()
	override fun toString() = "CubismRuntimeBundle(manifestPath=$manifestPath, assets=$assets)"
	internal fun materialize() { content.value }
	internal val isMaterialized: Boolean get() = content.isInitialized()
	companion object {
		/** Intermediate candidates need geometry, not exported bytes. Materialize the final candidate on its worker. */
		internal fun deferred(build: () -> CubismRuntimeBundle) = CubismRuntimeBundle(lazy { build().content.value })
	}
}


/**
 * Where one layer's raster sits on an atlas page. [x], [y], [width] and [height] are texture pixels
 * on page [page]; [scaleX] and [scaleY] are texture pixels per raster pixel of the layer, so an upright
 * tile maps raster point `(rx, ry)` to page pixel `(x + rx * scaleX, y + ry * scaleY)`. A tile turned by
 * [rotation] turns that rectangle about its centre ([toPage]); [x]..[x] + [width] is then the upright
 * rectangle, not the cells it covers.
 *
 * Placements live only in memory: the atlas is repacked from the source art on every rebuild, and
 * exports convert them to the engine's own placement.
 */
data class AtlasPlacement(
	val page: Int,
	val x: Int,
	val y: Int,
	val width: Int,
	val height: Int,
	/** Texture pixels per layer raster pixel, horizontally. */
	val scaleX: Float = 1f,
	/** Texture pixels per layer raster pixel, vertically. */
	val scaleY: Float = 1f,
	/** Degrees the tile turns about its centre, counter-clockwise as Umamo's placements count them (y down). */
	val rotation: Float = 0f,
) {
	/** Page pixel of raster point ([rx], [ry]). */
	fun toPage(rx: Float, ry: Float): FloatArray = TileTurn.toPage(x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat(), rotation,
		rx * scaleX, ry * scaleY)

	/** Raster point of page pixel ([px], [py]). */
	fun toRaster(px: Float, py: Float): FloatArray = TileTurn.toTile(x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat(), rotation, px, py)
		.also { it[0] /= scaleX; it[1] /= scaleY }
}

/**
 * The turn of a tile about its centre, shared by placements, the atlas view and the page compositor: a tile
 * whose upright rectangle is ([x], [y], [width], [height]) shows tile point (tx, ty) - texture pixels from its
 * upright top left - at page pixel `centre + R(rotation) * ((tx, ty) - size / 2)`, with R as Umamo turns
 * (`x' = cos x - sin y`, `y' = sin x + cos y`, y down).
 */
object TileTurn {
	fun toPage(x: Float, y: Float, width: Float, height: Float, rotation: Float, tx: Float, ty: Float): FloatArray {
		val cx = x + width / 2f; val cy = y + height / 2f
		if (rotation == 0f) return floatArrayOf(x + tx, y + ty)
		val r = Math.toRadians(rotation.toDouble()); val c = kotlin.math.cos(r).toFloat(); val s = kotlin.math.sin(r).toFloat()
		val dx = tx - width / 2f; val dy = ty - height / 2f
		return floatArrayOf(cx + c * dx - s * dy, cy + s * dx + c * dy)
	}

	fun toTile(x: Float, y: Float, width: Float, height: Float, rotation: Float, px: Float, py: Float): FloatArray {
		if (rotation == 0f) return floatArrayOf(px - x, py - y)
		val cx = x + width / 2f; val cy = y + height / 2f
		val r = Math.toRadians(rotation.toDouble()); val c = kotlin.math.cos(r).toFloat(); val s = kotlin.math.sin(r).toFloat()
		val dx = px - cx; val dy = py - cy
		return floatArrayOf(c * dx + s * dy + width / 2f, -s * dx + c * dy + height / 2f)
	}

	/** The four page corners of the turned rectangle, top left, top right, bottom right, bottom left (x, y each). */
	fun corners(x: Float, y: Float, width: Float, height: Float, rotation: Float): FloatArray {
		val out = FloatArray(8)
		for ((k, corner) in listOf(0f to 0f, width to 0f, width to height, 0f to height).withIndex()) {
			val p = toPage(x, y, width, height, rotation, corner.first, corner.second)
			out[k * 2] = p[0]; out[k * 2 + 1] = p[1]
		}
		return out
	}

	/** The page box (left, top, right, bottom) the turned rectangle covers. */
	fun bounds(x: Float, y: Float, width: Float, height: Float, rotation: Float): FloatArray {
		if (rotation == 0f) return floatArrayOf(x, y, x + width, y + height)
		val c = corners(x, y, width, height, rotation)
		return floatArrayOf(minOf(c[0], c[2], c[4], c[6]), minOf(c[1], c[3], c[5], c[7]), maxOf(c[0], c[2], c[4], c[6]), maxOf(c[1], c[3], c[5], c[7]))
	}
}

/**
 * One atlas page: its pixels and two lazily made PNG encodings of them. [png] is the canonical encoding
 * every export writes; [previewPng] encodes the same pixels in independently compressed row strips, so a
 * page that differs from [base] only in some rows re-encodes just those ([AtlasPagePng]). The image must
 * not be modified once the page exists. Equality is identity, as the encodings are memoized on it.
 */
class AtlasPage private constructor(
	private val eagerImage: BufferedImage?,
	private val encoded: ByteArray?,
	val width: Int,
	val height: Int,
	@Volatile private var base: AtlasPage?,
	@Volatile private var dirtyRows: java.util.BitSet?,
	/** What [AtlasLayout] composed this page from, or null for a page made otherwise. */
	internal val recipe: AtlasLayout.Recipe? = null,
) {
	/** A page whose canonical encoding is already known, as an imported model's pages are. */
	constructor(image: BufferedImage, png: ByteArray) : this(image, png, image.width, image.height, null, null)

	/** A page encoded on first use. */
	constructor(image: BufferedImage) : this(image, null, image.width, image.height, null, null)

	private val decodedImage: Lazy<BufferedImage>? = if (eagerImage != null) null else lazy {
		val raster = io.github.psd2live.codec.image.PngCodec.read(requireNotNull(encoded))
		PreviewRenderer.rasterImage(raster.width, raster.height, raster.rgba)
	}

	/** Decoded pixels; pages constructed from encoded PNG bytes decode on first access. */
	val image: BufferedImage get() = eagerImage ?: decodedImage!!.value
	internal val hasDecodedImage: Boolean get() = eagerImage != null || decodedImage?.isInitialized() == true

	/** The canonical PNG (ImageIO), byte for byte what exports have always written. */
	private val canonicalEncoding = lazy { encoded ?: AtlasPagePng.canonical(image) }
	val png: ByteArray by canonicalEncoding
	internal val hasCanonicalPng: Boolean get() = encoded != null || canonicalEncoding.isInitialized()

	private val stripEncoding = lazy {
		val reused = base?.takeIf { it.width == width && it.height == height }?.strips
		AtlasPagePng.strips(image, reused, dirtyRows).also {
			// Strips are all a derived page needs from its base: drop it, or every page would keep its history alive.
			base = null; dirtyRows = null
		}
	}

	internal val strips: AtlasPagePng.Strips by stripEncoding

	/** The same pixels as a quickly made, strip-wise PNG for the editor's runtime bundle. */
	private val previewEncoding = lazy { encoded ?: AtlasPagePng.assemble(width, height, strips) }
	val previewPng: ByteArray by previewEncoding

	/** True when [bytes] is already one of this page's live PNG encodings, without forcing lazy encoding. */
	internal fun matchesEncodedPng(bytes: ByteArray): Boolean =
		bytes === encoded ||
			(canonicalEncoding.isInitialized() && bytes === canonicalEncoding.value) ||
			(previewEncoding.isInitialized() && bytes === previewEncoding.value)

	/** This page with [previewPng] as its PNG, for the preview bundle. One instance per page, so bytes keep their identity. */
	internal val forPreview: AtlasPage by lazy { if (encoded != null) this else AtlasPage(image, previewPng, width, height, null, null) }

	companion object {
		/**
		 * A page backed by already-encoded PNG bytes whose [width] and [height] are read from the PNG IHDR
		 * without decoding pixels until [image] is accessed.
		 */
		internal fun fromEncodedPng(png: ByteArray): AtlasPage {
			val dims = pngDimensions(png)
			if (dims != null) return AtlasPage(null, png, dims.first, dims.second, null, null)
			val raster = io.github.psd2live.codec.image.PngCodec.read(png)
			return AtlasPage(PreviewRenderer.rasterImage(raster.width, raster.height, raster.rgba), png)
		}

		private fun pngDimensions(png: ByteArray): Pair<Int, Int>? {
			if (png.size < 24) return null
			if (png[0] != 0x89.toByte() || png[1] != 0x50.toByte() || png[2] != 0x4E.toByte() || png[3] != 0x47.toByte() ||
				png[4] != 0x0D.toByte() || png[5] != 0x0A.toByte() || png[6] != 0x1A.toByte() || png[7] != 0x0A.toByte()
			) return null
			val ihdrLen = ((png[8].toInt() and 0xFF) shl 24) or ((png[9].toInt() and 0xFF) shl 16) or
				((png[10].toInt() and 0xFF) shl 8) or (png[11].toInt() and 0xFF)
			if (ihdrLen < 13 || png[12] != 'I'.code.toByte() || png[13] != 'H'.code.toByte() ||
				png[14] != 'D'.code.toByte() || png[15] != 'R'.code.toByte()
			) return null
			val w = ((png[16].toInt() and 0xFF) shl 24) or ((png[17].toInt() and 0xFF) shl 16) or
				((png[18].toInt() and 0xFF) shl 8) or (png[19].toInt() and 0xFF)
			val h = ((png[20].toInt() and 0xFF) shl 24) or ((png[21].toInt() and 0xFF) shl 16) or
				((png[22].toInt() and 0xFF) shl 8) or (png[23].toInt() and 0xFF)
			return if (w > 0 && h > 0) w to h else null
		}

		/**
		 * A page composed from [recipe] whose pixels equal [base]'s outside [dirtyRows]: its preview encoding
		 * reuses [base]'s strips there, if [base] has encoded them (a base that never needed them is not kept).
		 * [dirtyRows] must cover every row whose pixels differ.
		 */
		internal fun composed(image: BufferedImage, recipe: AtlasLayout.Recipe, base: AtlasPage?, dirtyRows: java.util.BitSet?): AtlasPage {
			val reusable = base?.takeIf { it.stripEncoding.isInitialized() && dirtyRows != null }
			return AtlasPage(image, null, image.width, image.height, reusable, dirtyRows.takeIf { reusable != null }, recipe)
		}
	}
}

data class PackedAtlas(
	val pages: List<AtlasPage>,
	val placementByLayerId: Map<String, AtlasPlacement>,
	/** The common scale of every unlocked tile ([AtlasLayout]): 1 unless the budget forced the textures smaller. */
	val fit: Float = 1f,
	/** Why the layout departs from the request: a fit below 1, locks or pins that did not fit, pages beyond the budget. Logged only. */
	val notices: List<String> = emptyList(),
	/** The mesh footprints the stored arrangement gave tiles; a tile without one owns its whole rectangle. */
	val footprints: Map<String, io.github.psd2live.document.TextureFootprint> = emptyMap(),
	/** Whether the layout is a stored arrangement rather than the automatic one. */
	val arranged: Boolean = false,
) {
	/** These pages with their preview encodings, for the editor's runtime bundle. */
	internal fun forPreview(): PackedAtlas = copy(pages = pages.map { it.forPreview })
}

class PipelineAnalysis private constructor(
	val source: SourceArt,
	val layers: List<ClassifiedLayer>,
	val anchors: RigAnchors,
	val warnings: List<String>,
	private val previewLazy: Lazy<BufferedImage>,
	val calibration: PipelineAnalysis? = null,
) {
	constructor(
		source: SourceArt,
		layers: List<ClassifiedLayer>,
		anchors: RigAnchors,
		warnings: List<String>,
		preview: BufferedImage,
		calibration: PipelineAnalysis? = null,
	) : this(source, layers, anchors, warnings, lazyOf(preview), calibration)

	/** Lazily composited preview image; computed on demand when requested by guide/import UI. */
	val preview: BufferedImage get() = previewLazy.value
	internal val isPreviewMaterialized: Boolean get() = previewLazy.isInitialized()

	fun copy(
		source: SourceArt = this.source,
		layers: List<ClassifiedLayer> = this.layers,
		anchors: RigAnchors = this.anchors,
		warnings: List<String> = this.warnings,
		preview: BufferedImage? = null,
		calibration: PipelineAnalysis? = this.calibration,
	): PipelineAnalysis = PipelineAnalysis(
		source = source,
		layers = layers,
		anchors = anchors,
		warnings = warnings,
		previewLazy = if (preview != null) lazyOf(preview) else this.previewLazy,
		calibration = calibration,
	)

	internal fun copyLazyPreview(
		source: SourceArt = this.source,
		layers: List<ClassifiedLayer> = this.layers,
		anchors: RigAnchors = this.anchors,
		warnings: List<String> = this.warnings,
		previewLazy: Lazy<BufferedImage> = this.previewLazy,
		calibration: PipelineAnalysis? = this.calibration,
	): PipelineAnalysis = PipelineAnalysis(source, layers, anchors, warnings, previewLazy, calibration)

	internal fun sharePreviewLazy(): Lazy<BufferedImage> = previewLazy

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is PipelineAnalysis) return false
		return source == other.source &&
			layers == other.layers &&
			anchors == other.anchors &&
			warnings == other.warnings &&
			calibration == other.calibration
	}

	override fun hashCode(): Int {
		var result = source.hashCode()
		result = 31 * result + layers.hashCode()
		result = 31 * result + anchors.hashCode()
		result = 31 * result + warnings.hashCode()
		result = 31 * result + (calibration?.hashCode() ?: 0)
		return result
	}

	override fun toString(): String =
		"PipelineAnalysis(source=$source, layers=$layers, anchors=$anchors, warnings=$warnings, calibration=$calibration)"

	companion object {
		internal fun lazyPreview(
			source: SourceArt,
			layers: List<ClassifiedLayer>,
			anchors: RigAnchors,
			warnings: List<String>,
			calibration: PipelineAnalysis? = null,
			preview: () -> BufferedImage,
		): PipelineAnalysis = PipelineAnalysis(
			source = source,
			layers = layers,
			anchors = anchors,
			warnings = warnings,
			previewLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED, preview),
			calibration = calibration,
		)
	}
}

/** The exact atlas and rig shown by the workbench before export. */
data class RigPreviewModel(
	val analysis: PipelineAnalysis,
	val atlas: PackedAtlas,
	val rig: BuiltRig,
	val config: PipelineConfig,
	val runtimeBundle: CubismRuntimeBundle,
	/** Where [baseRig] and [authored] come from: one is known, the other derived on first use. */
	val sources: PreviewRigSources = PreviewRigSources.of(rig),
	/**
	 * The atlas [baseRig] is bound to when it is not [atlas]: the generation packs deleted layers (after a
	 * deferred deletion) and superseded ones (the originals of a split) too, while [atlas] packs only the layers
	 * the model shows ([RigLayerDeletion.compact]).
	 */
	val generationAtlas: PackedAtlas? = null,
	/**
	 * The reference layers this model shows as bare quads: the artwork pass skips them and the canvas draws their
	 * pixels on their own, under or over the model.
	 */
	val referenceLayerIds: Set<String> = emptySet(),
    internal val modifierAuthorAtlas: PackedAtlas? = null,
    internal val modifierAuthorAnalysis: PipelineAnalysis? = null,
) {
    /** Transient, immutable evaluation snapshot installed before publication; never document state. */
    internal var modifierEvaluation: io.github.psd2live.core.modifier.RigModifierEvaluationCache.Snapshot? = null
    /** A releasable service handle, never part of the immutable evaluated model. */
    internal var modifierBuildOwner: ModifierBuildCacheOwner? = null
    internal var modifierBaseSnapshot: io.github.psd2live.core.modifier.ModifierBaseSnapshot? = null
    internal fun retainModifierCachesFrom(previous: RigPreviewModel): RigPreviewModel = apply {
        modifierEvaluation = previous.modifierEvaluation
        modifierBuildOwner = previous.modifierBuildOwner
        modifierBaseSnapshot = previous.modifierBaseSnapshot
    }
	/**
	 * The generated rig the document's edits replay onto. A model built from a stored authored rig generates it only
	 * when something asks for it.
	 */
	val baseRig: BuiltRig get() = sources.base

	/**
	 * [BuiltRig.layerIdByDrawableId] keyed by the IDs base generation gives the meshes: the journal's ID conversions
	 * ([RigIdConversion]) rename them again where they replay, so what pins a mesh's ID for a regeneration names it
	 * as it was before them.
	 */
	val stableLayerIdByDrawableId: Map<String, String> get() {
		val back = config.rigEdits.idRenames.of("mesh").entries.associate { (from, to) -> to to from }
		return if (back.isEmpty()) rig.ownLayerIdByDrawableId else rig.ownLayerIdByDrawableId.mapKeys { (id, _) -> back[id] ?: id }
	}

	/** The authored state of [config]'s edits ([AuthoredRig]): stored, or replayed from [baseRig]. */
	internal val authored: AuthoredRig get() = sources.authored(config.rigEdits)

	/**
	 * The authored rig of [overlay] - [config]'s edits with entries appended or rewritten, or its swings and simulations
	 * changed - bound to [authored]'s atlas, without generating the base: [authored] with the added entries
	 * ([RigEditOverlay.appendedTo]), else the journal's checkpoint and the entries after it
	 * ([RigEditOverlay.authoredFromCheckpoint]). Null when neither gives it: a document without a checkpoint, or one whose
	 * entries after it need the base.
	 */
	internal fun authoredWithoutBase(overlay: RigEditOverlay): AuthoredRig? {
		val authored = authored
		overlay.appendedTo(config.rigEdits, authored)?.let { return it }
		val (stored, _) = overlay.authoredFromCheckpoint() ?: return null
		return stored.reboundTo(authored.rig.puppet.atlas, authored.rig.puppet.sources)
	}

	/** [authoredWithoutBase]'s puppet, else [overlay] replayed on [baseRig]. */
	internal fun authoredPuppet(overlay: RigEditOverlay): io.github.psd2live.rig.model.PuppetModel =
		authoredWithoutBase(overlay)?.rig?.puppet ?: overlay.replayAuthored(baseRig.puppet, primitiveSkinsOf(overlay)).model

	private fun primitiveSkinsOf(overlay: RigEditOverlay): PrimitiveSkins =
		if (overlay.authoringJournal.none(ArtPrimitiveJournal::isRecord)) PrimitiveSkins.None else baseRig.primitiveSkins

	/**
	 * The split parts [baseRig] holds for the journal's `art_primitive` records ([BuiltRig.primitiveSkins]); none, without
	 * generating the base, when the journal has no such record.
	 */
	internal val primitiveSkins: PrimitiveSkins
		get() = if (config.rigEdits.authoringJournal.none(ArtPrimitiveJournal::isRecord)) PrimitiveSkins.None else baseRig.primitiveSkins

	/** True only when this exact preview bundle contains an active Cubism physics sidecar. */
	val hasRuntimePhysics: Boolean
		get() = runtimeBundle.assets.any { it.path.endsWith(".physics3.json", ignoreCase = true) }
}

data class ExportedFile(val path: Path, val bytes: Long)

data class PipelineResult(
	val analysis: PipelineAnalysis,
	val exportedFiles: List<ExportedFile>,
	val warnings: List<String>,
	val previewModel: RigPreviewModel,
)

fun interface ProgressListener {
	fun update(stage: String, fraction: Double)
}

/**
 * The base and authored rigs of one preview. A rig built by generation knows its base and replays the authored state
 * from it (the replay checkpoints make that a lookup); a rig built from a stored authored state knows that state for
 * [storedOverlay] and generates its base only on demand.
 */
class PreviewRigSources private constructor(
	private val baseSource: Lazy<BuiltRig>,
	private val storedOverlay: RigEditOverlay?,
	private val stored: AuthoredRig?,
	/** What binding the base reads of its atlas ([PSD2LivePipeline.materializedPreview]); null when not known. */
	val bindingKey: String?,
) {
	val base: BuiltRig by baseSource

	/** Whether [base] is already at hand, so asking for it costs nothing. */
	val baseKnown: Boolean get() = baseSource.isInitialized()

	@Volatile private var replayed: Pair<RigEditOverlay, AuthoredRig>? = null

	internal fun authored(overlay: RigEditOverlay): AuthoredRig {
		if (stored != null && (overlay === storedOverlay || overlay == storedOverlay)) return stored
		replayed?.let { (key, value) -> if (key === overlay || key == overlay) return value }
		return base.authoredRig(overlay).also { replayed = overlay to it }
	}

	companion object {
		fun of(base: BuiltRig, bindingKey: String? = null) = PreviewRigSources(lazyOf(base), null, null, bindingKey)

		/** [authored] is [overlay]'s authored state; [base] generates the rig it came from when asked. */
		internal fun materialized(overlay: RigEditOverlay, authored: AuthoredRig, bindingKey: String?, base: () -> BuiltRig) =
			PreviewRigSources(lazy(base), overlay, authored, bindingKey)
	}
}
