/** Fingerprinting, reload planning, texture decoding, and in-memory bundle encoding for live preview. */
package io.github.psd2live.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * What a runtime bundle's assets hash to, with the texture pages its manifest lists in page order.
 * Two bundles whose non-texture assets hash alike share a moc, physics and motions, so the live model
 * can keep them and only swap the pages that differ.
 */
class CubismBundleFingerprint private constructor(
	val manifestPath: String,
	/** Content hash of every asset by path. */
	val assetHashes: Map<String, String>,
	/** Asset paths of the manifest's texture pages, by page index. */
	val texturePaths: List<String>,
	/** The asset byte arrays that were hashed, so an unchanged array is not hashed again. */
	private val hashedArrays: Map<String, Pair<ByteArray, String>>,
) {
	fun textureHash(page: Int): String? = texturePaths.getOrNull(page)?.let(assetHashes::get)

	companion object {
		fun of(bundle: CubismRuntimeBundle, previous: CubismBundleFingerprint? = null): CubismBundleFingerprint {
			val hashed = LinkedHashMap<String, Pair<ByteArray, String>>(bundle.assets.size)
			for (asset in bundle.assets) {
				val known = previous?.hashedArrays?.get(asset.path)
				hashed[asset.path] = if (known != null && known.first === asset.bytes) known else asset.bytes to sha256(asset.bytes)
			}
			val manifest = bundle.assets.first { it.path == bundle.manifestPath }.bytes.decodeToString()
			return CubismBundleFingerprint(
				manifestPath = bundle.manifestPath,
				assetHashes = hashed.mapValues { it.value.second },
				texturePaths = cubismManifestTexturePaths(bundle.manifestPath, manifest),
				hashedArrays = hashed,
			)
		}

		private fun sha256(bytes: ByteArray): String {
			val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
			return digest.joinToString("") { "%02x".format(it) }
		}
	}
}

/** How the live native model follows a new runtime bundle. */
sealed interface CubismPreviewReload {
	/** Same bytes: keep the model as it is. */
	data object Unchanged : CubismPreviewReload

	/** Only these texture pages changed: upload them into the live models. */
	data class Textures(val pages: List<Int>) : CubismPreviewReload

	/** The moc, physics, motions or page layout changed: rebuild each live model from memory in place. */
	data object Recreate : CubismPreviewReload

	/** Nothing live to update, or a native library without the in-memory entry points: load from scratch. */
	data object Full : CubismPreviewReload
}

fun planCubismPreviewReload(
	previous: CubismBundleFingerprint?,
	next: CubismBundleFingerprint,
	memoryModels: Boolean,
	textureReplace: Boolean,
): CubismPreviewReload {
	// Without in-memory models the previous file-based reload stays exactly as it was.
	if (previous == null || !memoryModels) return CubismPreviewReload.Full
	if (previous.assetHashes == next.assetHashes && previous.manifestPath == next.manifestPath) {
		return CubismPreviewReload.Unchanged
	}
	val sameLayout = previous.manifestPath == next.manifestPath &&
		previous.texturePaths == next.texturePaths &&
		previous.assetHashes.keys == next.assetHashes.keys
	val textures = next.texturePaths.toSet()
	val otherAssetsSame = sameLayout && next.assetHashes.all { (path, hash) -> path in textures || previous.assetHashes[path] == hash }
	if (!otherAssetsSame || !textureReplace) return CubismPreviewReload.Recreate
	val pages = next.texturePaths.indices.filter { previous.textureHash(it) != next.textureHash(it) }
	return if (pages.isEmpty()) CubismPreviewReload.Unchanged else CubismPreviewReload.Textures(pages)
}

/** Texture asset paths of a model3 manifest, resolved against the manifest's directory, by page index. */
fun cubismManifestTexturePaths(manifestPath: String, manifest: String): List<String> {
	val textures = runCatching {
		kotlinx.serialization.json.Json.parseToJsonElement(manifest).jsonObject["FileReferences"]?.jsonObject?.get("Textures") as? JsonArray
	}.getOrNull() ?: return emptyList()
	val home = manifestPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
	return textures.map { home + normalizeBundlePath(it.jsonPrimitive.content) }
}

private fun normalizeBundlePath(path: String): String {
	var result = path.replace('\\', '/')
	while (result.startsWith("./")) result = result.removePrefix("./")
	return result
}

/**
 * Minimal 1x1 transparent PNG used as a placeholder in [encodeCubismPreviewBundle] when real texture pages
 * will be uploaded directly as raw RGBA via `Live2D_ReplaceTexture`, avoiding single-threaded `stb_image`
 * PNG decoding on the EDT inside `Live2D_CreateModelFromMemory`.
 */
val CUBISM_STUB_TEXTURE_PNG: ByteArray by lazy {
	val out = java.io.ByteArrayOutputStream(96)
	val img = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB)
	javax.imageio.ImageIO.write(img, "png", out)
	out.toByteArray()
}

/** Straight-alpha RGBA texture pixels ready for `Live2D_ReplaceTexture(..., width, height)`. */
class PreparedRgbaTexture(
	val width: Int,
	val height: Int,
	val rgba: ByteArray,
)

/** Converts [image] into packed straight-alpha RGBA bytes matching `stbi_load_from_memory(..., STBI_rgb_alpha)`. */
fun decodeRgbaTexture(image: java.awt.image.BufferedImage): PreparedRgbaTexture {
	val width = image.width
	val height = image.height
	val pixelCount = width * height
	val argb = if (image.type == java.awt.image.BufferedImage.TYPE_INT_ARGB) {
		(image.raster.dataBuffer as? java.awt.image.DataBufferInt)?.data?.takeIf { it.size == pixelCount }
			?: image.getRGB(0, 0, width, height, null, 0, width)
	} else {
		image.getRGB(0, 0, width, height, null, 0, width)
	}
	val rgba = ByteArray(pixelCount * 4)
	fun convertRange(start: Int, end: Int) {
		var dst = start * 4
		for (i in start until end) {
			val c = argb[i]
			rgba[dst] = (c ushr 16).toByte()
			rgba[dst + 1] = (c ushr 8).toByte()
			rgba[dst + 2] = c.toByte()
			rgba[dst + 3] = (c ushr 24).toByte()
			dst += 4
		}
	}
	if (pixelCount >= 262_144) {
		val stripe = 65_536
		val stripes = (pixelCount + stripe - 1) / stripe
		java.util.stream.IntStream.range(0, stripes).parallel().forEach { s ->
			val start = s * stripe
			convertRange(start, minOf(start + stripe, pixelCount))
		}
	} else {
		convertRange(0, pixelCount)
	}
	return PreparedRgbaTexture(width, height, rgba)
}

/** Decodes PNG bytes off the EDT into straight-alpha RGBA; null if the bytes cannot be decoded. */
fun decodeRgbaTexture(pngBytes: ByteArray): PreparedRgbaTexture? {
	val fast = runCatching { io.github.psd2live.codec.image.PngCodec.read(pngBytes) }.getOrNull()
	if (fast != null) return PreparedRgbaTexture(fast.width, fast.height, fast.rgba)
	val image = runCatching { javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(pngBytes)) }.getOrNull() ?: return null
	return decodeRgbaTexture(image)
}

/**
 * The native renderer's in-memory transport (`Live2D_CreateModelFromMemory`): every byte of [bundle]
 * behind a small little-endian envelope, so no preview reload writes a temporary directory.
 * Paths in [stubTextures] are replaced with [CUBISM_STUB_TEXTURE_PNG] so the real pages can be uploaded
 * via `Live2D_ReplaceTexture` without decoding multi-megapixel PNGs on the EDT.
 */
fun encodeCubismPreviewBundle(bundle: CubismRuntimeBundle, stubTextures: Set<String> = emptySet()): ByteArray {
	val magic = "QDPREVIEW".encodeToByteArray()
	val manifest = bundle.manifestPath.encodeToByteArray()
	val paths = bundle.assets.map { it.path.encodeToByteArray() }
	val payloads = if (stubTextures.isEmpty()) bundle.assets.map { it.bytes }
	else bundle.assets.map { if (it.path in stubTextures) CUBISM_STUB_TEXTURE_PNG else it.bytes }
	var size = magic.size.toLong() + 12 + manifest.size
	for (index in bundle.assets.indices) size += 12L + paths[index].size + payloads[index].size
	require(size <= Int.MAX_VALUE - 8) { "Cubism preview bundle is too large to pass in memory" }
	val buffer = ByteBuffer.allocate(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
	buffer.put(magic)
	buffer.putInt(1)
	buffer.putInt(manifest.size)
	buffer.putInt(bundle.assets.size)
	buffer.put(manifest)
	for (index in bundle.assets.indices) {
		buffer.putInt(paths[index].size)
		buffer.putLong(payloads[index].size.toLong())
		buffer.put(paths[index])
		buffer.put(payloads[index])
	}
	return buffer.array()
}

private val STORED_ZIP_EPOCH: LocalDateTime = LocalDateTime.of(1980, 1, 1, 0, 0)

/**
 * Standard in-memory Stored (uncompressed, `method = 0`) `.zip` container for `p2l_runtime`'s Cubism Host Layer.
 * Zero deflate overhead, valid CRC32 on every entry, and fixed DOS timestamps so identical bundles yield
 * bit-for-bit identical SHA-256 digests across reloads.
 * Paths in [stubTextures] are replaced with [CUBISM_STUB_TEXTURE_PNG] so the GPU renderer supplies pages directly.
 */
fun encodeCubismStoredZipBundle(bundle: CubismRuntimeBundle, stubTextures: Set<String> = emptySet()): ByteArray {
	val normalizedStubs = if (stubTextures.isEmpty()) emptySet() else stubTextures.mapTo(HashSet(stubTextures.size * 2)) {
		normalizeBundlePath(it).trimStart('/')
	}
	var estimatedBytes = 256L
	for (asset in bundle.assets) {
		val norm = normalizeBundlePath(asset.path).trimStart('/')
		val payload = if (asset.path in stubTextures || norm in normalizedStubs) CUBISM_STUB_TEXTURE_PNG else asset.bytes
		estimatedBytes += 96L + norm.length * 2L + payload.size
	}
	require(estimatedBytes <= Int.MAX_VALUE - 8) { "Cubism preview bundle is too large to pass in memory" }
	val out = ByteArrayOutputStream(estimatedBytes.toInt())
	val crc = CRC32()
	val writtenPaths = HashSet<String>(bundle.assets.size * 2)
	ZipOutputStream(out, Charsets.UTF_8).use { zos ->
		zos.setMethod(ZipOutputStream.STORED)
		for (asset in bundle.assets) {
			val entryName = normalizeBundlePath(asset.path).trimStart('/')
			if (entryName.isEmpty() || !writtenPaths.add(entryName)) continue
			val payload = if (asset.path in stubTextures || entryName in normalizedStubs) CUBISM_STUB_TEXTURE_PNG else asset.bytes
			crc.reset()
			crc.update(payload)
			val entry = ZipEntry(entryName).apply {
				method = ZipEntry.STORED
				size = payload.size.toLong()
				compressedSize = payload.size.toLong()
				this.crc = crc.value
				timeLocal = STORED_ZIP_EPOCH
			}
			zos.putNextEntry(entry)
			if (payload.isNotEmpty()) zos.write(payload)
			zos.closeEntry()
		}
	}
	return out.toByteArray()
}

/** MOC3 preserves parameter order but may shorten and disambiguate their IDs to fit its 64-byte records. */
fun cubismWrittenParameterIds(bundle: CubismRuntimeBundle,
                                      parameters: List<io.github.psd2live.rig.model.ParameterId>): Map<io.github.psd2live.rig.model.ParameterId, String> {
    if (parameters.isEmpty()) return emptyMap()
    val manifest = io.github.psd2live.targets.cubism.moc3.format.Moc3.readModel3(bundle.assets.single { it.path == bundle.manifestPath }.bytes.decodeToString())
    val directory = bundle.manifestPath.substringBeforeLast('/', "")
    val path = listOf(directory, manifest.fileReferences.moc).filter { it.isNotEmpty() }.joinToString("/")
    val bytes = bundle.assets.single { it.path == path }.bytes
    val written = io.github.psd2live.targets.cubism.moc3.format.moc.MocCodec.read(bytes).parameters()
    require(written.size == parameters.size) { "Cubism parameter layout differs from the preview model" }
    return parameters.zip(written).associate { (id, parameter) -> id to parameter.id }
}

/** Resolves canonical model drawable IDs to the written IDs stored inside the Cubism `.moc3` binary. */
fun cubismWrittenDrawableIds(
    bundle: CubismRuntimeBundle,
    drawables: List<io.github.psd2live.rig.model.Drawable>,
): Map<String, String> {
    if (drawables.isEmpty()) return emptyMap()
    val manifest = io.github.psd2live.targets.cubism.moc3.format.Moc3.readModel3(
        bundle.assets.single { it.path == bundle.manifestPath }.bytes.decodeToString(),
    )
    val directory = bundle.manifestPath.substringBeforeLast('/', "")
    val path = listOf(directory, manifest.fileReferences.moc).filter { it.isNotEmpty() }.joinToString("/")
    val bytes = bundle.assets.single { it.path == path }.bytes
    val written = io.github.psd2live.targets.cubism.moc3.format.moc.MocCodec.read(bytes).drawables()
    if (written.isEmpty()) return emptyMap()
    val meshDrawables = drawables.filter { it.mesh != null }
    if (written.size == meshDrawables.size) {
        return buildMap(written.size) {
            for (i in written.indices) {
                val raw = meshDrawables[i].id.raw
                val w = written[i].id
                if (raw != w) put(raw, w)
            }
        }
    }
    return emptyMap()
}
