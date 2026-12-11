package io.github.psd2live.codec.psd

import io.github.psd2live.codec.FileKind
import io.github.psd2live.codec.art.ArtReader
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceLayer

/**
 * Pure-Kotlin PSD reader (desktop JVM and Android).
 *
 * EN: [PsdLayerRecords] walks the "Layer and Mask Information" section for each layer's metadata
 *     (bounds/opacity/clipping/blend/name/folder structure) and channel layout; [PsdRaster] decodes
 *     each layer's channel pixels to straight-alpha RGBA.  Both use only java.nio and java.util.zip,
 *     which Android ships (unlike javax.imageio, which is desktop-only) - so this lives in
 *     jvmAndroidMain and lights up tablets too.
 * JA: 純 Kotlin の PSD 読み込み。メタデータは [PsdLayerRecords]、ピクセルは [PsdRaster]。Android でも動作。
 *
 * Scope: read-only; 8/16-bit RGB(A) and Grayscale, Indexed-color, and 1-bit Bitmap.  CMYK, Lab,
 * Multichannel, Duotone, and 32-bit float are rejected with a clear error.
 *
 * @see <a href="https://docs.umamo.org/format/PSD.md">PSD.md</a>
 */
object PsdReader : ArtReader {
	override val kind: FileKind = FileKind.Psd

	// PSD: color modes we ingest (PSD.java COLOR_MODE_*); everything else is rejected up front.
	private const val MODE_BITMAP = 0
	private const val MODE_GRAYSCALE = 1
	private const val MODE_INDEXED = 2
	private const val MODE_RGB = 3

	/**
	 * True if [candidateBytes] starts with the PSD file signature.
	 *
	 * @param ByteArray candidateBytes Candidate file contents.
	 * @return Boolean Whether the leading bytes are the PSD magic.
	 */
	override fun matches(candidateBytes: ByteArray): Boolean = isPsd(candidateBytes)

	/**
	 * Decodes a `.psd` into the neutral [SourceArt] model: every layer with its placement, flags,
	 * and decoded RGBA pixels, ordered bottom-to-top.
	 *
	 * @param ByteArray bytes The complete `.psd` file.
	 * @return SourceArt the canvas size and the parsed layers.
	 */
	override fun read(bytes: ByteArray): SourceArt {
		val parse = PsdLayerRecords.parse(bytes)
		val header = parse.header
		psdCheckpoint()

		// Fail fast on color modes / depths the channel decoder does not handle, with a clear message
		// rather than producing garbled pixels (CMYK/Lab need ICC color management we deliberately omit).
		require(header.colorMode == MODE_BITMAP || header.colorMode == MODE_GRAYSCALE || header.colorMode == MODE_INDEXED || header.colorMode == MODE_RGB) {
			"PSD color mode ${header.colorMode} is not supported (only Bitmap/Grayscale/Indexed/RGB; CMYK/Lab/Multichannel/Duotone rejected)"
		}
		require(header.depth == 1 || header.depth == 8 || header.depth == 16) {
			"PSD ${header.depth}-bit depth is not supported (only 1/8/16; 32-bit float rejected)"
		}

		// Walk records top-to-bottom (the reverse of bottom-to-top PSD storage) so a folder's named
		// header - which sits at the top of its run - opens the group before its children, and the
		// hidden bounding divider at the bottom closes it. Real layers carry the current stack path;
		// folder markers are structural and are not emitted as drawable layers.
		val groups = ArrayList<SourceGroup>()
		val ids = PsdLayerIds(parse.records.mapNotNull { it.layerId })
		val warnings = parse.warnings.toMutableList()
		val folderStack = ArrayDeque<String>()
		val groupPaths = HashSet<String>()
		val groupSuffixes = HashMap<String, Int>()
		val layersTopToBottom = ArrayList<SourceLayer>()
		var emittedOrder = 0
		for (recordIndex in parse.records.indices.reversed()) {
			psdCheckpoint()
			val record = parse.records[recordIndex]
			when (record.dividerType) {
				1, 2 -> {
					// Folder header (open/closed): name the group and push it onto the path stack.
					val parentPath = folderStack.joinToString("/")
					val baseName = record.name.replace('/', '／').ifBlank { "Group" }
					fun pathOf(name: String) = if (parentPath.isEmpty()) name else "$parentPath/$name"
					var component = baseName
					var suffix = groupSuffixes[pathOf(baseName)] ?: 2
					while (!groupPaths.add(pathOf(component))) component = "$baseName (${suffix++})"
					groupSuffixes[pathOf(baseName)] = suffix
					val path = pathOf(component)
					if (component != record.name) warnings += "PSD group ${record.name} uses unique path $path."
					folderStack.addLast(component)
					groups +=
						PsdSourceGroup(
							path = path,
							name = record.name,
							visible = record.visible,
							opacity = record.opacity,
							clipped = record.clipped,
							blend = record.blend,
							passThrough = record.passThrough,
						)
				}

				3 -> {
					// Bounding divider ("</Layer group>"): closes the innermost open folder.
					if (folderStack.isNotEmpty()) {
						folderStack.removeLast()
					}
				}

				else -> {
					val hasLyid = record.layerId != null
					val id = record.layerId?.let { original ->
						val assigned = ids.allocate(original)
						if (assigned != original) {
							warnings += "Duplicate PSD layer ID lyid:$original at record $recordIndex (${record.name}); reassigned to lyid:$assigned."
						}
						LayerId("lyid:$assigned")
					} ?: LayerId("${record.name}#$recordIndex")
					layersTopToBottom +=
						PsdSourceLayer(
							// Stable identity: Photoshop's lyid (stable across rename/reorder) when present, else name+order. See docs/format/PSD.md.
							id = id,
							idIsStable = hasLyid,
							name = record.name,
							visible = record.visible,
							groupPath = folderStack.joinToString("/"),
							order = emittedOrder++, // top-most emitted layer = 0
							bounds = record.bounds,
							opacity = record.opacity,
							clipped = record.clipped,
							blend = record.blend,
							raster = try { PsdRaster.decodeLayer(bytes, header, parse.colorModeData, record) }
							catch (failure: IllegalArgumentException) {
								warnings += "PSD layer ${record.name} ($id) could not be decoded; kept as an empty layer: ${failure.message}"
								LayerRaster(0, 0, ByteArray(0))
							},
						)
				}
			}
		}
		if (parse.records.isEmpty() && parse.compositeOffset < bytes.size && parse.compositeOffset > 0) {
			layersTopToBottom += PsdSourceLayer(LayerId("psd:composite"), false, "Background", true, "", 0,
				LayerBounds(0, 0, header.width, header.height), 1f, false, LayerBlend.Normal,
				PsdRaster.decodeComposite(bytes, header, parse.colorModeData, parse.compositeOffset))
			warnings += "PSD has no editable layers; imported the merged image as one layer."
		}
		// The compositor and re-import expect layers bottom-to-top (painter's order), matching KRA.
		return PsdSourceArt(
			widthPx = header.width,
			heightPx = header.height,
			layers = layersTopToBottom.asReversed(),
			groups = groups,
			warnings = warnings,
		)
	}
}

internal fun psdCheckpoint() {
	if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("PSD import cancelled")
}

/**
 * True if [bytes] begins with the PSD file signature.
 *
 * @param ByteArray bytes Candidate file contents.
 * @return Boolean Whether the leading bytes are the PSD magic.
 */
private fun isPsd(bytes: ByteArray): Boolean {
	// PSD: File Header signature '8BPS' @ +0x00.
	val signature = byteArrayOf(0x38, 0x42, 0x50, 0x53) // "8BPS"
	if (bytes.size < signature.size) {
		return false
	}
	for (signatureIndex in signature.indices) {
		if (bytes[signatureIndex] != signature[signatureIndex]) {
			return false
		}
	}
	return true
}

/** Concrete [SourceLayer] backing a parsed PSD layer. */
private data class PsdSourceLayer(
	override val id: LayerId,
	override val idIsStable: Boolean,
	override val name: String,
	override val visible: Boolean,
	override val groupPath: String,
	override val order: Int,
	override val bounds: LayerBounds,
	override val opacity: Float,
	override val clipped: Boolean,
	override val blend: LayerBlend,
	override val raster: LayerRaster,
) : SourceLayer

/** Concrete [SourceGroup] backing a parsed PSD folder (a section-divider header layer). */
private data class PsdSourceGroup(
	override val path: String,
	override val name: String,
	override val visible: Boolean,
	override val opacity: Float,
	override val clipped: Boolean,
	override val blend: LayerBlend,
	override val passThrough: Boolean,
) : SourceGroup

/** Concrete [SourceArt] backing a parsed PSD document. */
private data class PsdSourceArt(
	override val warnings: List<String>,
	override val widthPx: Int,
	override val heightPx: Int,
	override val layers: List<SourceLayer>,
	override val groups: List<SourceGroup>,
) : SourceArt
