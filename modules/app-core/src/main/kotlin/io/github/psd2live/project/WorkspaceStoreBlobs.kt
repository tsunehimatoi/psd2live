/**
 * Content-addressed raster/PNG blob persistence, parallel decoding, and pixel extraction
 * helpers for [WorkspaceStore].
 */
package io.github.psd2live.project

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.RasterDigest
import io.github.psd2live.document.art.RasterImage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.awt.image.ComponentColorModel
import java.awt.image.DataBufferByte
import java.awt.image.DataBufferInt
import java.awt.image.PixelInterleavedSampleModel
import java.awt.image.SinglePixelPackedSampleModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

internal fun WorkspaceStore.rasterFileName(hash: String, width: Int, height: Int) = "${fileKey(hash)}-${width}x${height}.png"

private fun WorkspaceStore.pngFileName(hash: String) = "${fileKey(hash)}.raw.png"

internal fun persistRasterImpl(store: WorkspaceStore, project: Path, rgba: ByteArray, width: Int, height: Int): String {
	require(width >= 0 && height >= 0) { "Raster dimensions must not be negative" }
	require(rgba.size == Math.multiplyExact(Math.multiplyExact(width, height), 4)) { "Raster dimensions do not match pixel data" }
	val hash = WorkspaceRevisions.rasterDigest(rgba)
	// PNG cannot represent an empty PSD layer. Keep its dimensions in the document and its empty
	// pixels in the existing raw blob format, which also survives staging and v2 archive packing.
	if (rgba.isEmpty()) {
		val path = project.resolve("blobs/${store.fileKey(hash)}.rgba.gz")
		if (!store.isStored(path)) {
			val bytes = ByteArrayOutputStream().use { out ->
				GZIPOutputStream(out).use { it.write(rgba) }; out.toByteArray()
			}
			writeImmutableBlob(path, bytes)
			store.stored.add(path)
		}
		return hash
	}
	val name = store.rasterFileName(hash, width, height)
	val path = project.resolve("blobs/$name")
	if (store.isStored(path)) return hash
	val existing = store.rasterSource?.projectRoot(project.fileName.toString())?.resolve("blobs/$name")
	if (existing != null && linkRaster(existing, path)) { store.stored.add(path); return hash }
	val bytes = PngCodec.write(
		RasterImage(width, height, rgba),
		compressionLevel = Deflater.BEST_SPEED,
	)
	writeImmutableBlob(path, bytes)
	store.stored.add(path)
	return hash
}

internal fun persistPngImpl(store: WorkspaceStore, project: Path, pngBytes: ByteArray): String {
	val hash = WorkspaceRevisions.sha256(pngBytes)
	val name = store.pngFileName(hash)
	val path = project.resolve("blobs/$name")
	if (store.isStored(path)) return hash
	val existing = store.rasterSource?.projectRoot(project.fileName.toString())?.resolve("blobs/$name")
	if (existing != null && linkRaster(existing, path)) { store.stored.add(path); return hash }
	writeImmutableBlob(path, pngBytes)
	store.stored.add(path)
	return hash
}

private fun writeImmutableBlob(path: Path, bytes: ByteArray) {
	if (Files.isRegularFile(path)) {
		require(Files.readAllBytes(path).contentEquals(bytes)) { "Immutable workspace record changed: ${path.fileName}" }
		return
	}
	Files.createDirectories(path.parent)
	val temporary = path.parent.resolve(".${path.fileName}.${UUID.randomUUID()}.tmp")
	try {
		Files.write(temporary, bytes, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
		try {
			Files.createLink(path, temporary)
			return
		} catch (_: FileAlreadyExistsException) {
		} catch (_: UnsupportedOperationException) {
		} catch (_: java.nio.file.FileSystemException) {
		}
		if (Files.exists(path)) {
			require(Files.mismatch(temporary, path) == -1L) { "Immutable file content changed: ${path.fileName}" }
			return
		}
		try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE) }
		catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, path) }
	} finally {
		Files.deleteIfExists(temporary)
	}
}

internal fun loadPngImpl(store: WorkspaceStore, project: Path, hash: String): ByteArray {
	val name = store.pngFileName(hash)
	val file = project.resolve("blobs/$name")
	val bytes = when {
		Files.isRegularFile(file) -> Files.readAllBytes(file)
		else -> store.v3Session?.readStoredOrEntryBytes("assets/$name")
	} ?: throw IllegalStateException("Stored PNG asset blob is missing: $hash")
	require(store.sha256(bytes) == hash) { "Stored PNG asset hash mismatch: $hash" }
	return bytes
}

/**
 * Gives [target] the immutable raster file [source] when there is one: a hard link, or where links are not
 * possible a copy that keeps its attributes, so the archive writer knows the file's digest
 * ([ProjectArchive.Digests]). False when [source] is missing; true when [target] exists already.
 */
internal fun linkRaster(source: Path, target: Path): Boolean {
	if (Files.isRegularFile(target)) return true
	if (!Files.isRegularFile(source)) return false
	Files.createDirectories(target.parent)
	try { Files.createLink(target, source) }
	catch (_: FileAlreadyExistsException) {}
	catch (_: Exception) {
		val temporary = target.resolveSibling(".${target.fileName}.${UUID.randomUUID()}.tmp")
		try {
			ProjectArchive.copyKeepingTime(source, temporary)
			try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE) }
			catch (_: FileAlreadyExistsException) {}
			catch (_: AtomicMoveNotSupportedException) { if (!Files.exists(target)) Files.move(temporary, target) }
		} finally { Files.deleteIfExists(temporary) }
	}
	return true
}

internal fun loadRasterImpl(store: WorkspaceStore, project: Path, hash: String, width: Int, height: Int): ByteArray {
	require(width >= 0 && height >= 0) { "Stored raster dimensions must not be negative" }
	val expected = Math.multiplyExact(Math.multiplyExact(width, height), 4)
	val pngName = "${store.fileKey(hash)}-${width}x${height}.png"
	val png = project.resolve("blobs/$pngName")
	val pngBytes: ByteArray? = when {
		Files.isRegularFile(png) -> Files.readAllBytes(png)
		else -> store.v3Session?.readStoredOrEntryBytes("assets/$pngName")
	}
	if (pngBytes != null) {
		// The store's own RGBA PNGs decode directly with L1-cache streaming SHA-256; anything else falls back to ImageIO.
		val md = PackFileV3.threadLocalSha256()
		PngRgbaDecoder.decodeWithDigest(pngBytes, width, height, md)?.let { bytes ->
			if (HexFormat.of().formatHex(md.digest()) == hash) return verifiedRaster(bytes, hash)
		}
		val image = ImageIO.read(MemoryCacheImageInputStream(ByteArrayInputStream(pngBytes))) ?: error("Invalid PNG: $hash")
		require(image.width == width && image.height == height) { "Raster dimensions mismatch" }
		val bytes = rgbaOfImpl(image)
		require(store.sha256(bytes) == hash) { "Stored raster hash mismatch: $hash" }
		return verifiedRaster(bytes, hash)
	}
	val gzName = "${store.fileKey(hash)}.rgba.gz"
	val file = project.resolve("blobs/$gzName")
	val gzBytes: ByteArray? = when {
		Files.isRegularFile(file) -> Files.readAllBytes(file)
		else -> store.v3Session?.readStoredOrEntryBytes("assets/$gzName")
	}
	require(gzBytes != null) { "Stored raster blob is missing: $hash" }
	val rgba = GZIPInputStream(ByteArrayInputStream(gzBytes)).use { input -> input.readNBytes(expected + 1) }
	require(rgba.size == expected) { "Stored raster length mismatch for $hash" }
	require(store.sha256(rgba) == hash) { "Stored raster hash mismatch for $hash" }
	return verifiedRaster(rgba, hash)
}

/**
 * Every distinct raster the [snapshots]' sources name, by digest, decoded on several threads: each blob is an
 * independent immutable file. Threads are bounded by the cores and by the heap the decodes hold at once (a
 * file's bytes and its pixels). The first failure, in snapshot order, is thrown.
 */
internal fun loadRastersImpl(
	store: WorkspaceStore,
	project: Path,
	snapshots: Collection<JsonObject>,
	loaded: Set<String> = emptySet(),
): Map<String, ByteArray> {
	class Blob(val hash: String, val width: Int, val height: Int)
	val blobs = LinkedHashMap<String, Blob>()
	for (snapshot in snapshots) for ((hash, width, height) in rasterRefs(snapshot)) if (hash !in loaded && hash !in blobs) blobs[hash] = Blob(hash, width, height)
	if (blobs.isEmpty()) return emptyMap()
	val largest = blobs.values.maxOf { it.width.toLong() * it.height * 4 }
	val threads = minOf(Runtime.getRuntime().availableProcessors().toLong(), 16L, blobs.size.toLong(),
		Runtime.getRuntime().maxMemory() / 3 / maxOf(1L, largest * 2)).toInt().coerceAtLeast(1)
	if (threads == 1) return blobs.mapValues { (_, blob) -> store.loadRaster(project, blob.hash, blob.width, blob.height) }
	// Schedule largest rasters first (LPT) so one huge upscaled layer doesn't trail at the end on a single core.
	val orderedBlobs = blobs.values.sortedByDescending { it.width.toLong() * it.height }
	val pool = Executors.newFixedThreadPool(threads) { task -> Thread(task, "psd2live-raster-load").apply { isDaemon = true } }
	try {
		val futures = LinkedHashMap<String, Future<ByteArray>>(orderedBlobs.size)
		for (blob in orderedBlobs) {
			futures[blob.hash] = pool.submit<ByteArray> { store.loadRaster(project, blob.hash, blob.width, blob.height) }
		}
		return blobs.keys.associateWith { hash ->
			val future = futures.getValue(hash)
			try { future.get() } catch (failure: ExecutionException) {
				futures.values.forEach { it.cancel(true) }
				throw failure.cause ?: failure
			} catch (interrupted: InterruptedException) {
				futures.values.forEach { it.cancel(true) }
				Thread.currentThread().interrupt()
				throw interrupted
			}
		}
	} finally {
		pool.shutdownNow()
	}
}

/** The raster digest is the SHA-256 just checked: the revision and rig-stage memos take it instead of hashing again. */
private fun verifiedRaster(rgba: ByteArray, hash: String): ByteArray {
	WorkspaceRevisions.seedRasterDigest(rgba, hash)
	RasterDigest.seed(rgba, hash)
	return rgba
}

/** The rasters (digest, width, height) [snapshot]'s source art and asset pool name. */
private fun rasterRefs(snapshot: JsonObject): List<Triple<String, Int, Int>> = buildList {
	for (element in snapshot.optionalArray("layers")) {
		val layer = element as? JsonObject ?: continue
		val hash = layer.optionalString("rgbaBlob") ?: continue
		val width = layer["rasterWidth"]?.jsonPrimitive?.intOrNull ?: continue
		val height = layer["rasterHeight"]?.jsonPrimitive?.intOrNull ?: continue
		add(Triple(hash, width, height))
	}
	addAll(AssetPoolCodec.rasterRefs(snapshot[AssetPoolCodec.ASSETS] as? JsonObject))
}

internal fun rasterFilesImpl(snapshot: JsonObject): Set<String> = buildSet {
	for ((hash, width, height) in rasterRefs(snapshot)) {
		val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
		add(if (width <= 0 || height <= 0) "$key.rgba.gz" else "$key-${width}x${height}.png")
	}
	for (pngHash in AssetPoolCodec.pngRefs(snapshot[AssetPoolCodec.ASSETS] as? JsonObject)) {
		val key = WorkspaceRevisions.sha256(pngHash.encodeToByteArray())
		add("$key.raw.png")
	}
}

internal fun rgbaOfImpl(image: BufferedImage): ByteArray {
	val width = image.width
	val height = image.height
	val out = ByteArray(Math.multiplyExact(Math.multiplyExact(width, height), 4))
	if (copyInterleaved(image, out) || copyIntArgb(image, out)) return out
	val rows = maxOf(1, 65536 / maxOf(1, width))
	val argb = IntArray(width * minOf(rows, height))
	var y = 0
	while (y < height) {
		val count = minOf(rows, height - y)
		image.getRGB(0, y, width, count, argb, 0, width)
		var o = y * width * 4
		for (i in 0 until width * count) {
			val pixel = argb[i]
			out[o] = (pixel ushr 16).toByte(); out[o + 1] = (pixel ushr 8).toByte()
			out[o + 2] = pixel.toByte(); out[o + 3] = (pixel ushr 24).toByte()
			o += 4
		}
		y += count
	}
	return out
}

/** An 8-bit sRGB RGB or non-premultiplied RGBA image with one interleaved byte buffer, copied into [out]. */
private fun copyInterleaved(image: BufferedImage, out: ByteArray): Boolean {
	val model = image.colorModel as? ComponentColorModel ?: return false
	val raster = image.raster
	val sample = raster.sampleModel as? PixelInterleavedSampleModel ?: return false
	val buffer = raster.dataBuffer as? DataBufferByte ?: return false
	val bands = sample.numBands
	val alpha = model.hasAlpha()
	if (!model.colorSpace.isCS_sRGB || model.isAlphaPremultiplied || bands != (if (alpha) 4 else 3) ||
		model.componentSize.any { it != 8 } || buffer.numBanks != 1 || raster.parent != null ||
		raster.sampleModelTranslateX != 0 || raster.sampleModelTranslateY != 0) return false
	val stride = sample.scanlineStride
	val step = sample.pixelStride
	val offsets = sample.bandOffsets
	val base = buffer.offset
	val data = buffer.data
	val r = offsets[0]; val g = offsets[1]; val b = offsets[2]; val a = if (alpha) offsets[3] else -1
	var o = 0
	for (y in 0 until image.height) {
		var i = base + y * stride
		for (x in 0 until image.width) {
			out[o] = data[i + r]; out[o + 1] = data[i + g]; out[o + 2] = data[i + b]
			out[o + 3] = if (a >= 0) data[i + a] else -1
			o += 4; i += step
		}
	}
	return true
}

/** A `TYPE_INT_ARGB` image with one int buffer, copied into [out]. */
private fun copyIntArgb(image: BufferedImage, out: ByteArray): Boolean {
	if (image.type != BufferedImage.TYPE_INT_ARGB) return false
	val raster = image.raster
	val sample = raster.sampleModel as? SinglePixelPackedSampleModel ?: return false
	val buffer = raster.dataBuffer as? DataBufferInt ?: return false
	if (buffer.numBanks != 1 || raster.parent != null || raster.sampleModelTranslateX != 0 || raster.sampleModelTranslateY != 0) return false
	val data = buffer.data
	var o = 0
	for (y in 0 until image.height) {
		var i = buffer.offset + y * sample.scanlineStride
		for (x in 0 until image.width) {
			val pixel = data[i++]
			out[o] = (pixel ushr 16).toByte(); out[o + 1] = (pixel ushr 8).toByte()
			out[o + 2] = pixel.toByte(); out[o + 3] = (pixel ushr 24).toByte()
			o += 4
		}
	}
	return true
}
