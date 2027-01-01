/** Pure-Kotlin PSD reader producing SourceArt layers, groups, and optional streaming prefix reads. */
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

	private const val MIN_STREAMING_PREFIX_SAVINGS = 1024L * 1024L
	private const val MAX_PREFIX_ARRAY_SIZE = Int.MAX_VALUE - 8L

	/**
	 * Reads a `.psd` file from [path], avoiding reading the trailing merged composite image into heap
	 * whenever editable layers are present.
	 */
	fun read(path: java.nio.file.Path): SourceArt {
		psdCheckpoint()
		val fileSize = java.nio.file.Files.size(path)
		if (fileSize > MIN_STREAMING_PREFIX_SAVINGS) {
			val prefixBytes = readLayerSectionPrefix(path)
			if (prefixBytes != null) {
				require(matches(prefixBytes)) { "Invalid PSD file" }
				val parse = PsdLayerRecords.parse(prefixBytes)
				if (parse.records.isNotEmpty()) {
					return decodeParsed(prefixBytes, parse)
				}
			}
		}
		val bytes = try {
			java.nio.file.Files.readAllBytes(path)
		} catch (_: java.nio.channels.ClosedByInterruptException) {
			Thread.currentThread().interrupt()
			throw java.util.concurrent.CancellationException("PSD import cancelled")
		}
		require(matches(bytes)) { "Invalid PSD file" }
		return read(bytes)
	}

	/**
	 * Reads only the PSD header, color mode, image resources, and Layer and Mask Information section
	 * (skipping the trailing merged composite image, which can be 100–150+ MB on large PSDs).
	 * Returns null when the file is flattened, the layer section exceeds JVM array bounds, or
	 * composite savings are small (and the full file still fits in a ByteArray) so the caller falls
	 * back to a full read.
	 */
	fun readLayerSectionPrefix(path: java.nio.file.Path): ByteArray? {
		try {
			java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ).use { ch ->
				val fileSize = ch.size()
				if (fileSize <= MIN_STREAMING_PREFIX_SAVINGS) return null
				val headerBuf = java.nio.ByteBuffer.allocate(30)
				var read = 0
				while (read < 30) {
					val n = ch.read(headerBuf)
					if (n < 0) return null
					read += n
				}
				headerBuf.flip()
				if (headerBuf.get(0) != 0x38.toByte() || headerBuf.get(1) != 0x42.toByte() ||
					headerBuf.get(2) != 0x50.toByte() || headerBuf.get(3) != 0x53.toByte()) return null
				val version = headerBuf.getShort(4).toInt() and 0xFFFF
				if (version != 1) return null
				val colorModeLen = headerBuf.getInt(26).toLong() and 0xFFFFFFFFL
				var pos = 30L + colorModeLen
				if (pos + 4L > fileSize) return null
				val lenBuf = java.nio.ByteBuffer.allocate(4)
				fun readU32At(offset: Long): Long {
					lenBuf.clear()
					var off = offset
					while (lenBuf.hasRemaining()) {
						val n = ch.read(lenBuf, off)
						if (n < 0) return -1L
						off += n
					}
					lenBuf.flip()
					return lenBuf.getInt(0).toLong() and 0xFFFFFFFFL
				}
				val imageResLen = readU32At(pos)
				if (imageResLen < 0) return null
				pos += 4L + imageResLen
				if (pos + 4L > fileSize) return null
				val layerAndMaskLen = readU32At(pos)
				if (layerAndMaskLen <= 0L) return null
				val sectionEnd = pos + 4L + layerAndMaskLen
				if (sectionEnd > fileSize || sectionEnd > MAX_PREFIX_ARRAY_SIZE) return null
				if (fileSize <= MAX_PREFIX_ARRAY_SIZE && fileSize - sectionEnd < MIN_STREAMING_PREFIX_SAVINGS) return null
				val out = ByteArray(sectionEnd.toInt())
				val dst = java.nio.ByteBuffer.wrap(out)
				var off = 0L
				while (dst.hasRemaining()) {
					psdCheckpoint()
					val n = ch.read(dst, off)
					if (n < 0) return null
					off += n
				}
				return out
			}
		} catch (_: java.nio.channels.ClosedByInterruptException) {
			Thread.currentThread().interrupt()
			throw java.util.concurrent.CancellationException("PSD import cancelled")
		}
	}

	/**
	 * Decodes a `.psd` into the neutral [SourceArt] model: every layer with its placement, flags,
	 * and decoded RGBA pixels, ordered bottom-to-top.
	 *
	 * @param ByteArray bytes The complete `.psd` file.
	 * @return SourceArt the canvas size and the parsed layers.
	 */
	override fun read(bytes: ByteArray): SourceArt {
		val parse = PsdLayerRecords.parse(bytes)
		return decodeParsed(bytes, parse)
	}

	private fun decodeParsed(bytes: ByteArray, parse: PsdParse): SourceArt {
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
		class LayerSpec(
			val id: LayerId,
			val idIsStable: Boolean,
			val groupPath: String,
			val order: Int,
			val record: PsdLayerRecord,
		)
		val groups = ArrayList<SourceGroup>()
		val ids = PsdLayerIds(parse.records.mapNotNull { it.layerId })
		val warnings = parse.warnings.toMutableList()
		val folderStack = ArrayDeque<String>()
		val groupPaths = HashSet<String>()
		val groupSuffixes = HashMap<String, Int>()
		val specs = ArrayList<LayerSpec>(parse.records.size)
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
					specs += LayerSpec(id, hasLyid, folderStack.joinToString("/"), emittedOrder++, record)
				}
			}
		}

		val decodedLayers = arrayOfNulls<SourceLayer>(specs.size)
		val decodeWarnings = arrayOfNulls<String>(specs.size)
		val caller = Thread.currentThread()
		fun decodeOne(index: Int) {
			psdCheckpoint(caller)
			val spec = specs[index]
			val record = spec.record
			val raster = try {
				PsdRaster.decodeLayer(bytes, header, parse.colorModeData, record, caller)
			} catch (failure: IllegalArgumentException) {
				decodeWarnings[index] = "PSD layer ${record.name} (${spec.id}) could not be decoded; kept as an empty layer: ${failure.message}"
				LayerRaster(0, 0, ByteArray(0))
			}
			decodedLayers[index] = PsdSourceLayer(
				// Stable identity: Photoshop's lyid (stable across rename/reorder) when present, else name+order. See docs/format/PSD.md.
				id = spec.id,
				idIsStable = spec.idIsStable,
				name = record.name,
				visible = record.visible,
				groupPath = spec.groupPath,
				order = spec.order, // top-most emitted layer = 0
				bounds = record.bounds,
				opacity = record.opacity,
				clipped = record.clipped,
				blend = record.blend,
				raster = raster,
			)
		}
		if (specs.size >= 8) {
			java.util.stream.IntStream.range(0, specs.size).parallel().forEach(::decodeOne)
		} else {
			for (i in specs.indices) decodeOne(i)
		}
		psdCheckpoint()
		val layersTopToBottom = ArrayList<SourceLayer>(specs.size)
		for (i in specs.indices) {
			decodeWarnings[i]?.let(warnings::add)
			layersTopToBottom += requireNotNull(decodedLayers[i])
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

fun psdCheckpoint(caller: Thread = Thread.currentThread()) {
	if (caller.isInterrupted || (caller !== Thread.currentThread() && Thread.currentThread().isInterrupted)) {
		throw java.util.concurrent.CancellationException("PSD import cancelled")
	}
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
