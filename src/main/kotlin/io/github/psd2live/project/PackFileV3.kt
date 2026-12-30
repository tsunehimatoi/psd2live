package io.github.psd2live.project

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdCompressCtx
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.lang.ref.SoftReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Zstd Seekable framed packfile (`.p2lp`) + sorted 256-bucket fan-out index (`.p2li`),
 * with pure-JVM Deflate fallback and IEEE-754 Byte-Shuffle float encoding.
 */
internal enum class PackObjectType(val code: Byte) {
	COMMIT(1),
	TREE(2),
	BLOB(3),
	JOURNAL_CHUNK(4),
	BAKE(5);

	companion object {
		fun fromCode(code: Byte): PackObjectType = entries.firstOrNull { it.code == code }
			?: throw IllegalArgumentException("Unknown pack object type: $code")
	}
}

internal enum class PackObjectEncoding(val code: Byte) {
	CANONICAL_JSON(1),
	BINARY_FLOAT_JSON(2),
	RAW_BINARY(3),
	REF_DELTA(4);

	companion object {
		fun fromCode(code: Byte): PackObjectEncoding = entries.firstOrNull { it.code == code }
			?: throw IllegalArgumentException("Unknown pack object encoding: $code")
	}
}

internal enum class PackFrameCodec(val code: Byte) {
	RAW(0),
	ZSTD(1),
	DEFLATE(2);

	companion object {
		fun fromCode(code: Byte): PackFrameCodec = entries.firstOrNull { it.code == code }
			?: throw IllegalArgumentException("Unknown pack frame codec: $code")
	}
}

/** Zstd compression with clean automatic fallback to pure-JVM Deflate if native JNI fails to load. */
internal object ZstdFrameCodec {
	const val LEVEL_INCREMENTAL = 3
	const val LEVEL_REPACK = 9

	val isZstdAvailable: Boolean by lazy {
		runCatching {
			val probe = "psd2live-zstd-probe-0123456789".encodeToByteArray()
			val compressed = Zstd.compress(probe, LEVEL_INCREMENTAL)
			val restored = Zstd.decompress(compressed, probe.size)
			restored.contentEquals(probe)
		}.getOrDefault(false)
	}

	fun compress(bytes: ByteArray, level: Int = LEVEL_INCREMENTAL, forceDeflate: Boolean = false): Pair<PackFrameCodec, ByteArray> {
		if (bytes.isEmpty()) return PackFrameCodec.RAW to bytes
		val effectiveLevel = if (level < LEVEL_REPACK && bytes.size >= 512 * 1024) 1 else level
		if (!forceDeflate && isZstdAvailable) {
			val compressed = runCatching {
				if (effectiveLevel >= LEVEL_REPACK && bytes.size >= 256 * 1024) {
					ZstdCompressCtx().use { ctx ->
						ctx.setLevel(effectiveLevel)
						ctx.setLong(22)
						ctx.compress(bytes)
					}
				} else {
					Zstd.compress(bytes, effectiveLevel)
				}
			}.getOrNull()
			if (compressed != null) {
				return if (compressed.size < bytes.size) PackFrameCodec.ZSTD to compressed else PackFrameCodec.RAW to bytes
			}
		}
		val deflated = deflate(
			bytes,
			when {
				effectiveLevel >= LEVEL_REPACK -> Deflater.BEST_COMPRESSION
				effectiveLevel <= 1 -> Deflater.BEST_SPEED
				else -> Deflater.DEFAULT_COMPRESSION
			},
		)
		return if (deflated.size < bytes.size) PackFrameCodec.DEFLATE to deflated else PackFrameCodec.RAW to bytes
	}

	fun decompress(codec: PackFrameCodec, compressed: ByteArray, uncompressedLength: Int): ByteArray =
		decompress(codec, compressed, 0, compressed.size, uncompressedLength)

	fun decompress(
		codec: PackFrameCodec,
		src: ByteArray,
		offset: Int,
		length: Int,
		uncompressedLength: Int,
	): ByteArray = when (codec) {
		PackFrameCodec.RAW -> {
			require(length == uncompressedLength) { "RAW frame length mismatch" }
			if (offset == 0 && length == src.size) src else src.copyOfRange(offset, offset + length)
		}
		PackFrameCodec.ZSTD -> {
			require(isZstdAvailable) { "Zstd native library is unavailable to decode ZSTD frame" }
			val out = ByteArray(uncompressedLength)
			val actual = Zstd.decompressByteArray(out, 0, uncompressedLength, src, offset, length)
			require(!Zstd.isError(actual) && actual == uncompressedLength.toLong()) {
				"ZSTD frame decompression failed: expected $uncompressedLength, got $actual"
			}
			out
		}
		PackFrameCodec.DEFLATE -> {
			val out = inflate(src, offset, length, uncompressedLength)
			require(out.size == uncompressedLength) { "DEFLATE frame length mismatch" }
			out
		}
	}

	private fun deflate(bytes: ByteArray, level: Int): ByteArray {
		val deflater = Deflater(level, true)
		try {
			deflater.setInput(bytes)
			deflater.finish()
			val out = ByteArrayOutputStream(bytes.size / 2 + 64)
			val buf = ByteArray(16384)
			while (!deflater.finished()) {
				val n = deflater.deflate(buf)
				if (n > 0) out.write(buf, 0, n)
			}
			return out.toByteArray()
		} finally {
			deflater.end()
		}
	}

	private fun inflate(src: ByteArray, srcOffset: Int, srcLength: Int, expectedLength: Int): ByteArray {
		val inflater = Inflater(true)
		try {
			inflater.setInput(src, srcOffset, srcLength)
			val out = ByteArray(expectedLength)
			var offset = 0
			while (!inflater.finished() && offset < expectedLength) {
				val n = inflater.inflate(out, offset, expectedLength - offset)
				if (n == 0) {
					if (inflater.needsInput()) break
				}
				offset += n
			}
			require(offset == expectedLength) { "Truncated DEFLATE frame: expected $expectedLength, got $offset" }
			return out
		} finally {
			inflater.end()
		}
	}
}

/**
 * Byte-Shuffle IEEE-754 float32 plane codec + JSON integration (via [PackedJson]).
 * Transposing the 4 bytes of each float groups exponent bytes together, giving Zstd 2x-3x better compression.
 */
internal object ByteShuffleFloatCodec {
	private val json = Json { ignoreUnknownKeys = true }

	fun encodeFloatArray(values: FloatArray): ByteArray {
		val out = ByteArray(4 + values.size * 4)
		ByteBuffer.wrap(out, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(values.size)
		var pos = 4
		for (shift in intArrayOf(24, 16, 8, 0)) {
			for (v in values) {
				out[pos++] = (v.toRawBits() ushr shift).toByte()
			}
		}
		return out
	}

	fun decodeFloatArray(bytes: ByteArray): FloatArray {
		require(bytes.size >= 4) { "Truncated byte-shuffled float array" }
		val count = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
		require(count >= 0 && 4L + count.toLong() * 4L == bytes.size.toLong()) { "Invalid byte-shuffled float array length" }
		val bits = IntArray(count)
		var pos = 4
		for (shift in intArrayOf(24, 16, 8, 0)) {
			for (i in 0 until count) {
				bits[i] = bits[i] or ((bytes[pos++].toInt() and 0xFF) shl shift)
			}
		}
		return FloatArray(count) { Float.fromBits(bits[it]) }
	}

	fun encodeJson(value: JsonElement, preferBinaryFloat: Boolean = false): Pair<PackObjectEncoding, ByteArray> {
		if (!preferBinaryFloat && value is JsonPrimitive && value.isString) {
			encodeUnescapedAsciiJsonString(value.content)?.let {
				return PackObjectEncoding.CANONICAL_JSON to it
			}
		}
		if (preferBinaryFloat) {
			val packed = PackedJson.encode(value)
			// Check if PackedJson actually extracted float arrays (flag byte == 0 and arrayCount > 0)
			val textLen = ByteBuffer.wrap(packed, 6, 4).int
			val arrayCount = ByteBuffer.wrap(packed, 10 + textLen, 4).int
			if (arrayCount > 0) {
				return PackObjectEncoding.BINARY_FLOAT_JSON to packed
			}
			// Reuse the UTF-8 JSON bytes already encoded inside PackedJson instead of re-serializing.
			return PackObjectEncoding.CANONICAL_JSON to packed.copyOfRange(10, 10 + textLen)
		}
		return PackObjectEncoding.CANONICAL_JSON to value.toString().encodeToByteArray()
	}

	fun decodeJson(encoding: PackObjectEncoding, bytes: ByteArray): JsonElement = when (encoding) {
		PackObjectEncoding.CANONICAL_JSON -> {
			decodeUnescapedAsciiJsonString(bytes) ?: json.parseToJsonElement(bytes.decodeToString())
		}
		PackObjectEncoding.BINARY_FLOAT_JSON -> PackedJson.decode(bytes)
		else -> throw IllegalArgumentException("Expected JSON object encoding, got $encoding")
	}

	/**
	 * Fast-path JSON encoder for pure printable ASCII strings requiring no escapes (such as Base64 blobs).
	 * Produces byte-for-byte identical output to `JsonPrimitive(content).toString().encodeToByteArray()`
	 * without char-by-char `StringBuilder` escaping or intermediate UTF-8 transcoding.
	 */
	internal fun encodeUnescapedAsciiJsonString(content: String): ByteArray? {
		val n = content.length
		val out = ByteArray(n + 2)
		out[0] = '"'.code.toByte()
		var i = 0
		while (i < n) {
			val c = content[i].code
			if (c < 0x20 || c > 0x7E || c == 0x22 || c == 0x5C) return null
			out[i + 1] = c.toByte()
			i++
		}
		out[n + 1] = '"'.code.toByte()
		return out
	}

	/**
	 * Fast-path JSON decoder for single unescaped printable ASCII JSON string blobs.
	 * Falls back to full `Json.parseToJsonElement` on any escape, quote, control byte, or non-ASCII byte.
	 */
	internal fun decodeUnescapedAsciiJsonString(bytes: ByteArray): JsonPrimitive? {
		val n = bytes.size
		if (n < 2 || bytes[0] != '"'.code.toByte() || bytes[n - 1] != '"'.code.toByte()) return null
		val end = n - 1
		var i = 1
		while (i < end) {
			val b = bytes[i].toInt() and 0xFF
			if (b < 0x20 || b > 0x7E || b == 0x22 || b == 0x5C) return null
			i++
		}
		return JsonPrimitive(String(bytes, 1, n - 2, Charsets.ISO_8859_1))
	}
}

internal data class V3Object(
	val hash: String,
	val type: PackObjectType,
	val encoding: PackObjectEncoding,
	val bytes: ByteArray,
) {
	override fun equals(other: Any?): Boolean =
		other is V3Object && hash == other.hash && type == other.type && encoding == other.encoding && bytes.contentEquals(other.bytes)

	override fun hashCode(): Int = hash.hashCode()
}

internal data class PackObjectInput(
	val hash: String,
	val type: PackObjectType,
	val encoding: PackObjectEncoding,
	val bytes: ByteArray,
	val pathKey: String = "",
	val commitOrder: Int = 0,
)

internal data class PackWriteResult(
	val packId: String,
	val packBytes: ByteArray,
	val indexBytes: ByteArray,
	val objectCount: Int,
	val uncompressedBytes: Long,
	val compressedBytes: Long,
	val usesZstd: Boolean,
	val usesDeflate: Boolean,
)

internal object PackFileV3 {
	val PACK_MAGIC = "P2LP".encodeToByteArray()
	val INDEX_MAGIC = "P2LI".encodeToByteArray()
	const val FORMAT_VERSION: Short = 1
	const val DEFAULT_FRAME_TARGET_BYTES = 512 * 1024
	const val REPACK_FRAME_TARGET_BYTES = 2 * 1024 * 1024

	private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

	internal fun threadLocalSha256(): MessageDigest = sha256Local.get().apply { reset() }

	fun sha256Hex(bytes: ByteArray): String =
		HexFormat.of().formatHex(sha256Bytes(bytes))

	fun sha256Bytes(bytes: ByteArray): ByteArray =
		sha256Local.get().apply { reset() }.digest(bytes)

	fun sha256Bytes(bytes: ByteArray, offset: Int, length: Int): ByteArray =
		sha256Local.get().apply { reset(); update(bytes, offset, length) }.digest()

	fun hexToBytes(hex: String): ByteArray {
		require(hex.length == 64) { "Expected 64-char SHA-256 hex, got length ${hex.length}" }
		return HexFormat.of().parseHex(hex)
	}

	fun crc32(bytes: ByteArray): Int {
		val crc = CRC32()
		crc.update(bytes)
		return crc.value.toInt()
	}
}

/**
 * Writes a Seekable Zstd `.p2lp` packfile and its sorted 256-bucket fan-out `.p2li` index.
 * Objects are sorted by `(type, pathKey, commitOrder, hash)` so consecutive versions of the same
 * subtree land in the same Zstd frame and share compression context.
 */
internal object PackFileV3Writer {
	private data class IndexRecord(
		val hashHex: String,
		val hashBytes: ByteArray,
		val frameIndex: Int,
		val offsetInFrame: Int,
		val recordLen: Int,
		val type: PackObjectType,
		val encoding: PackObjectEncoding,
	)

	private data class FrameMeta(
		val fileOffset: Long,
		val compressedSize: Int,
		val uncompressedSize: Int,
	)

	private val BASE64_ZIP_PREFIX = "UEsDB".encodeToByteArray()
	private val BASE64_CAFF_PREFIX = "Q0FG".encodeToByteArray()
	private val BASE64_PNG_PREFIX = "iVBOR".encodeToByteArray()
	private const val INCOMPRESSIBLE_MIN_BYTES = 256 * 1024

	private fun matchesPrefix(bytes: ByteArray, offset: Int, prefix: ByteArray): Boolean {
		if (offset + prefix.size > bytes.size) return false
		for (i in prefix.indices) {
			if (bytes[offset + i] != prefix[i]) return false
		}
		return true
	}

	internal fun isIncompressibleObject(obj: PackObjectInput): Boolean {
		val b = obj.bytes
		if (b.size < INCOMPRESSIBLE_MIN_BYTES) return false
		if (obj.bytes.size >= 4 && obj.bytes[0] == 0x50.toByte() && obj.bytes[1] == 0x4B.toByte()) return true
		if (b[0] == '"'.code.toByte()) {
			if (matchesPrefix(b, 1, BASE64_ZIP_PREFIX) ||
				matchesPrefix(b, 1, BASE64_CAFF_PREFIX) ||
				matchesPrefix(b, 1, BASE64_PNG_PREFIX)
			) {
				return true
			}
		}
		return false
	}

	fun write(
		objects: Collection<PackObjectInput>,
		compressionLevel: Int = ZstdFrameCodec.LEVEL_INCREMENTAL,
		frameTargetBytes: Int = PackFileV3.DEFAULT_FRAME_TARGET_BYTES,
		forceDeflate: Boolean = false,
	): PackWriteResult {
		// Deduplicate by hash, then sort by (type, pathKey, commitOrder, hash) for optimal cross-object compression.
		val unique = LinkedHashMap<String, PackObjectInput>(objects.size)
		for (obj in objects) unique.putIfAbsent(obj.hash, obj)
		val sorted = unique.values.sortedWith(
			compareBy<PackObjectInput>({ it.type.code }, { it.pathKey }, { it.commitOrder }, { it.hash })
		)

		var usesZstd = false
		var usesDeflate = false
		class PendingFrame(val raw: ByteArray, val skipCompression: Boolean)
		class CompressedFrame(val rawSize: Int, val crc: Int, val codec: PackFrameCodec, val data: ByteArray)

		val pendingFrames = ArrayList<PendingFrame>()
		val allCompressedFrames = ArrayList<CompressedFrame>()
		val frameBatchSize = minOf(Runtime.getRuntime().availableProcessors().coerceAtLeast(1), 8)
		val indexRecords = ArrayList<IndexRecord>(sorted.size)
		val frameBuf = ByteArrayOutputStream(minOf(frameTargetBytes, 65_536))
		val recHeaderBytes = ByteArray(6)
		val recHeaderBuf = ByteBuffer.wrap(recHeaderBytes).order(ByteOrder.BIG_ENDIAN)
		var totalUncompressed = 0L

		fun compressOne(pf: PendingFrame): CompressedFrame {
			val raw = pf.raw
			val crc = PackFileV3.crc32(raw)
			if (pf.skipCompression) {
				return CompressedFrame(raw.size, crc, PackFrameCodec.RAW, raw)
			}
			val (codec, compressed) = ZstdFrameCodec.compress(raw, compressionLevel, forceDeflate)
			return CompressedFrame(raw.size, crc, codec, compressed)
		}
		fun drainPendingFrames() {
			if (pendingFrames.isEmpty()) return
			val compressedFrames = if (pendingFrames.size > 1) {
				pendingFrames.parallelStream().map(::compressOne).toList()
			} else {
				pendingFrames.map(::compressOne)
			}
			pendingFrames.clear()
			for (cf in compressedFrames) {
				when (cf.codec) {
					PackFrameCodec.ZSTD -> usesZstd = true
					PackFrameCodec.DEFLATE -> usesDeflate = true
					PackFrameCodec.RAW -> Unit
				}
				allCompressedFrames += cf
			}
		}
		fun enqueueFrame(raw: ByteArray, skipCompression: Boolean) {
			totalUncompressed += raw.size
			pendingFrames += PendingFrame(raw, skipCompression)
			if (pendingFrames.size >= frameBatchSize) drainPendingFrames()
		}
		fun flushFrameBuf() {
			if (frameBuf.size() == 0) return
			val raw = frameBuf.toByteArray()
			frameBuf.reset()
			enqueueFrame(raw, skipCompression = false)
		}

		val allowRawSkip = compressionLevel < ZstdFrameCodec.LEVEL_REPACK && !forceDeflate
		for (obj in sorted) {
			val recordSize = 6 + obj.bytes.size
			val skipComp = allowRawSkip && isIncompressibleObject(obj)
			if (skipComp || recordSize >= frameTargetBytes) {
				// Emit dedicated single-object frame with one exact allocation (avoids ByteArrayOutputStream doubling).
				flushFrameBuf()
				val frameIndex = allCompressedFrames.size + pendingFrames.size
				val raw = ByteArray(recordSize)
				raw[0] = obj.type.code
				raw[1] = obj.encoding.code
				val len = obj.bytes.size
				raw[2] = (len ushr 24).toByte()
				raw[3] = (len ushr 16).toByte()
				raw[4] = (len ushr 8).toByte()
				raw[5] = len.toByte()
				System.arraycopy(obj.bytes, 0, raw, 6, len)
				enqueueFrame(raw, skipCompression = skipComp)
				indexRecords += IndexRecord(
					hashHex = obj.hash,
					hashBytes = PackFileV3.hexToBytes(obj.hash),
					frameIndex = frameIndex,
					offsetInFrame = 0,
					recordLen = recordSize,
					type = obj.type,
					encoding = obj.encoding,
				)
				continue
			}
			if (frameBuf.size() > 0 && frameBuf.size() + recordSize > frameTargetBytes) {
				flushFrameBuf()
			}
			val frameIndex = allCompressedFrames.size + pendingFrames.size
			val offsetInFrame = frameBuf.size()
			recHeaderBuf.clear()
			recHeaderBuf.put(obj.type.code)
			recHeaderBuf.put(obj.encoding.code)
			recHeaderBuf.putInt(obj.bytes.size)
			frameBuf.write(recHeaderBytes)
			frameBuf.write(obj.bytes)
			indexRecords += IndexRecord(
				hashHex = obj.hash,
				hashBytes = PackFileV3.hexToBytes(obj.hash),
				frameIndex = frameIndex,
				offsetInFrame = offsetInFrame,
				recordLen = recordSize,
				type = obj.type,
				encoding = obj.encoding,
			)
		}
		flushFrameBuf()
		drainPendingFrames()

		// Assemble packfile in one exact allocation (eliminates ByteArrayOutputStream doubling and final copy).
		var payloadBytesTotal = 20L
		for (cf in allCompressedFrames) {
			payloadBytesTotal += 13L + cf.data.size.toLong()
		}
		val frameTableOffset = payloadBytesTotal
		val totalPackSize = Math.toIntExact(frameTableOffset + allCompressedFrames.size.toLong() * 16L + 16L)
		val packBytes = ByteArray(totalPackSize)
		val packBuf = ByteBuffer.wrap(packBytes).order(ByteOrder.BIG_ENDIAN)
		// Header: magic(4) + version(2) + flags(2) + frameCount(4) + frameTableOffset(8)
		packBuf.put(PackFileV3.PACK_MAGIC)
		packBuf.putShort(PackFileV3.FORMAT_VERSION)
		packBuf.putShort(0)
		packBuf.putInt(allCompressedFrames.size)
		packBuf.putLong(frameTableOffset)

		val frames = ArrayList<FrameMeta>(allCompressedFrames.size)
		var cursor = 20
		for (cf in allCompressedFrames) {
			val frameOffset = cursor.toLong()
			packBuf.position(cursor)
			packBuf.put(cf.codec.code)
			packBuf.putInt(cf.rawSize)
			packBuf.putInt(cf.data.size)
			packBuf.putInt(cf.crc)
			cursor += 13
			System.arraycopy(cf.data, 0, packBytes, cursor, cf.data.size)
			cursor += cf.data.size
			frames += FrameMeta(frameOffset, 13 + cf.data.size, cf.rawSize)
		}
		packBuf.position(cursor)
		for (frame in frames) {
			packBuf.putLong(frame.fileOffset)
			packBuf.putInt(frame.compressedSize)
			packBuf.putInt(frame.uncompressedSize)
		}
		// Footer: frameTableOffset(8) + frameCount(4) + magic(4)
		packBuf.putLong(frameTableOffset)
		packBuf.putInt(frames.size)
		packBuf.put(PackFileV3.PACK_MAGIC)

		val packShaBytes = PackFileV3.sha256Bytes(packBytes)
		val packId = HexFormat.of().formatHex(packShaBytes).take(16)

		// Build sorted `.p2li` index
		indexRecords.sortBy { it.hashHex }
		val fanout = IntArray(256)
		for (rec in indexRecords) {
			val firstByte = rec.hashBytes[0].toInt() and 0xFF
			fanout[firstByte]++
		}
		for (i in 1 until 256) fanout[i] += fanout[i - 1]

		val indexBodySize = 12 + 256 * 4 + indexRecords.size * 32 + indexRecords.size * 16 + 32
		val indexBuf = ByteBuffer.allocate(indexBodySize + 32).order(ByteOrder.BIG_ENDIAN)
		indexBuf.put(PackFileV3.INDEX_MAGIC)
		indexBuf.putShort(PackFileV3.FORMAT_VERSION)
		indexBuf.putShort(0)
		indexBuf.putInt(indexRecords.size)
		for (count in fanout) indexBuf.putInt(count)
		for (rec in indexRecords) indexBuf.put(rec.hashBytes)
		for (rec in indexRecords) {
			indexBuf.putInt(rec.frameIndex)
			indexBuf.putInt(rec.offsetInFrame)
			indexBuf.putInt(rec.recordLen)
			indexBuf.put(rec.type.code)
			indexBuf.put(rec.encoding.code)
			indexBuf.putShort(0)
		}
		indexBuf.put(packShaBytes)
		val indexArray = indexBuf.array()
		val indexChecksum = PackFileV3.sha256Bytes(indexArray, 0, indexBodySize)
		System.arraycopy(indexChecksum, 0, indexArray, indexBodySize, 32)

		return PackWriteResult(
			packId = packId,
			packBytes = packBytes,
			indexBytes = indexArray,
			objectCount = indexRecords.size,
			uncompressedBytes = totalUncompressed,
			compressedBytes = packBytes.size.toLong(),
			usesZstd = usesZstd,
			usesDeflate = usesDeflate,
		)
	}
}

internal data class PackIndexEntry(
	val hash: String,
	val frameIndex: Int,
	val offsetInFrame: Int,
	val recordLen: Int,
	val type: PackObjectType,
	val encoding: PackObjectEncoding,
)

/** Parsed `.p2li` index supporting O(1) fan-out bucket lookup + O(log(N/256)) binary search. */
internal class PackFileV3Index private constructor(
	val entryCount: Int,
	private val fanout: IntArray,
	private val hashes: ByteArray,
	private val meta: ByteArray,
	val packChecksumHex: String,
) {
	fun find(hashHex: String): PackIndexEntry? {
		if (hashHex.length != 64 || entryCount == 0) return null
		val target = runCatching { PackFileV3.hexToBytes(hashHex) }.getOrNull() ?: return null
		val bucket = target[0].toInt() and 0xFF
		var lo = if (bucket == 0) 0 else fanout[bucket - 1]
		var hi = fanout[bucket] - 1
		while (lo <= hi) {
			val mid = (lo + hi) ushr 1
			val cmp = compareHash(mid, target)
			when {
				cmp < 0 -> lo = mid + 1
				cmp > 0 -> hi = mid - 1
				else -> return entryAt(mid, hashHex)
			}
		}
		return null
	}

	fun allHashes(): List<String> {
		val hex = HexFormat.of()
		return List(entryCount) { i -> hex.formatHex(hashes, i * 32, (i + 1) * 32) }
	}

	private fun compareHash(index: Int, target: ByteArray): Int {
		val base = index * 32
		for (i in 0 until 32) {
			val a = hashes[base + i].toInt() and 0xFF
			val b = target[i].toInt() and 0xFF
			if (a != b) return a - b
		}
		return 0
	}

	private fun entryAt(index: Int, hashHex: String): PackIndexEntry {
		val buf = ByteBuffer.wrap(meta, index * 16, 16).order(ByteOrder.BIG_ENDIAN)
		val frameIndex = buf.int
		val offsetInFrame = buf.int
		val recordLen = buf.int
		val type = PackObjectType.fromCode(buf.get())
		val encoding = PackObjectEncoding.fromCode(buf.get())
		return PackIndexEntry(hashHex, frameIndex, offsetInFrame, recordLen, type, encoding)
	}

	companion object {
		fun parse(bytes: ByteArray): PackFileV3Index {
			val minSize = 12 + 256 * 4 + 64
			require(bytes.size >= minSize) { "Truncated pack index" }
			val bodySize = bytes.size - 32
			val actualSha = PackFileV3.sha256Bytes(bytes, 0, bodySize)
			var shaMatches = true
			for (i in 0 until 32) {
				if (actualSha[i] != bytes[bodySize + i]) {
					shaMatches = false
					break
				}
			}
			require(shaMatches) { "Pack index checksum mismatch" }

			val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
			val magic = ByteArray(4).also(buf::get)
			require(magic.contentEquals(PackFileV3.INDEX_MAGIC)) { "Invalid pack index magic" }
			val version = buf.short
			require(version == PackFileV3.FORMAT_VERSION) { "Unsupported pack index version: $version" }
			buf.short // flags
			val count = buf.int
			require(count >= 0) { "Negative pack index entry count" }
			val expectedSize = 12L + 256L * 4L + count.toLong() * 48L + 64L
			require(bytes.size.toLong() == expectedSize) { "Pack index size mismatch" }

			val fanout = IntArray(256) { buf.int }
			val hashes = ByteArray(count * 32).also(buf::get)
			val meta = ByteArray(count * 16).also(buf::get)
			val packSha = ByteArray(32).also(buf::get)
			return PackFileV3Index(count, fanout, hashes, meta, HexFormat.of().formatHex(packSha))
		}
	}
}

/** Random-access byte source for reading seekable packfile frames without loading the entire file. */
internal interface RandomAccessData : AutoCloseable {
	val size: Long
	fun readRange(offset: Long, length: Int): ByteArray
	override fun close() {}
}

internal class ByteArrayRandomAccess(private val data: ByteArray) : RandomAccessData {
	override val size: Long get() = data.size.toLong()
	override fun readRange(offset: Long, length: Int): ByteArray {
		require(offset >= 0 && offset + length <= data.size) { "Range out of bounds" }
		return data.copyOfRange(offset.toInt(), offset.toInt() + length)
	}
}

internal class FileSliceRandomAccess(
	private val channel: FileChannel,
	private val baseOffset: Long,
	override val size: Long,
	private val closeChannel: Boolean = false,
) : RandomAccessData {
	override fun readRange(offset: Long, length: Int): ByteArray {
		require(offset >= 0 && offset + length <= size) { "Range out of bounds: $offset+$length > $size" }
		val out = ByteArray(length)
		val buf = ByteBuffer.wrap(out)
		var pos = baseOffset + offset
		while (buf.hasRemaining()) {
			val n = channel.read(buf, pos)
			if (n < 0) throw IllegalStateException("Unexpected EOF reading packfile slice")
			pos += n
		}
		return out
	}

	override fun close() {
		if (closeChannel) channel.close()
	}
}

/**
 * Metadata for a `STORED` ZIP entry parsed from the Central Directory.
 */
internal data class StoredZipEntryMeta(
	val localOffset: Long,
	val size: Long,
	val crc: Long,
)

/**
 * Lazy index of `STORED` ZIP entries built from a single sequential Central Directory read.
 * Avoids N random local-header `pread` syscalls on archive open; resolves each entry's exact
 * `(dataOffset, size)` on first access and caches it lock-free in a [java.util.concurrent.ConcurrentHashMap].
 */
internal class ZipStoredEntryIndex(
	private val channel: FileChannel,
	private val localHeaders: Map<String, StoredZipEntryMeta>,
) {
	private val resolved = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()
	internal val entryNames: Set<String> get() = localHeaders.keys

	/** Returns the Central Directory metadata for [entryName], or null if not a `STORED` entry. */
	fun meta(entryName: String): StoredZipEntryMeta? = localHeaders[entryName]

	/** Returns `(dataOffset, size)` for [entryName], or null if it is not a `STORED` entry. */
	fun locate(entryName: String): Pair<Long, Long>? {
		resolved[entryName]?.let { return it }
		val entryMeta = localHeaders[entryName] ?: return null
		val localOffset = entryMeta.localOffset
		val uncompSize = entryMeta.size
		val localHdr = ByteArray(30)
		ZipStoredEntryLocator.readFully(channel, localOffset, localHdr)
		val lh = ByteBuffer.wrap(localHdr).order(ByteOrder.LITTLE_ENDIAN)
		if (lh.int != 0x04034b50) return null
		lh.position(26)
		val lNameLen = lh.short.toInt() and 0xFFFF
		val lExtraLen = lh.short.toInt() and 0xFFFF
		val pair = (localOffset + 30L + lNameLen + lExtraLen) to uncompSize
		resolved.putIfAbsent(entryName, pair)
		return pair
	}

	/** Lock-free exact-size read of a `STORED` entry via positional `FileChannel.read` (`pread`). */
	fun readBytes(entryName: String): ByteArray? {
		val (dataOffset, size) = locate(entryName) ?: return null
		if (size > Int.MAX_VALUE.toLong()) return null
		val out = ByteArray(size.toInt())
		ZipStoredEntryLocator.readFully(channel, dataOffset, out)
		return out
	}
}

/**
 * Locates the exact byte offset of a `STORED` ZIP entry's payload inside a `.psd2live` file so
 * [PackFileV3Reader] can seek directly to individual Zstd frames in O(1) without extracting the ZIP.
 */
internal object ZipStoredEntryLocator {
	/**
	 * Returns `(dataOffset, size)` for a STORED entry, or null if the entry is compressed or cannot be located.
	 * Parses the ZIP central directory directly to obtain the exact local header offset.
	 */
	fun locateStoredEntries(file: Path): Map<String, Pair<Long, Long>> =
		FileChannel.open(file, StandardOpenOption.READ).use(::locateStoredEntries)

	fun locateStoredEntries(ch: FileChannel): Map<String, Pair<Long, Long>> {
		val index = buildIndex(ch)
		val result = HashMap<String, Pair<Long, Long>>()
		for (name in index.entryNames) {
			index.locate(name)?.let { result[name] = it }
		}
		return result
	}

	fun buildIndex(ch: FileChannel): ZipStoredEntryIndex =
		ZipStoredEntryIndex(ch, parseCentralDirectoryStored(ch))

	private fun parseCentralDirectoryStored(ch: FileChannel): Map<String, StoredZipEntryMeta> {
		val result = HashMap<String, StoredZipEntryMeta>()
		val fileSize = ch.size()
		if (fileSize < 22) return emptyMap()
		// Locate End of Central Directory (EOCD)
		val searchLen = minOf(fileSize, 65535L + 22L).toInt()
		val tailBuf = ByteArray(searchLen)
		readFully(ch, fileSize - searchLen, tailBuf)
		var eocdRel = -1
		for (i in searchLen - 22 downTo 0) {
			if (tailBuf[i] == 0x50.toByte() && tailBuf[i + 1] == 0x4b.toByte() &&
				tailBuf[i + 2] == 0x05.toByte() && tailBuf[i + 3] == 0x06.toByte()
			) {
				eocdRel = i
				break
			}
		}
		if (eocdRel < 0) return emptyMap()
		val eocd = ByteBuffer.wrap(tailBuf, eocdRel, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
		eocd.position(10)
		var entryCount = eocd.short.toLong() and 0xFFFFL
		var cdSize = eocd.int.toLong() and 0xFFFFFFFFL
		var cdOffset = eocd.int.toLong() and 0xFFFFFFFFL

		// Check for ZIP64 EOCD locator right before EOCD
		if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || entryCount == 0xFFFFL) {
			val eocdPos = fileSize - searchLen + eocdRel
			if (eocdPos >= 20) {
				val loc = ByteArray(20)
				readFully(ch, eocdPos - 20, loc)
				val locBuf = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
				if (locBuf.int == 0x07064b50) {
					locBuf.int // disk
					val z64Offset = locBuf.long
					val z64 = ByteArray(56)
					readFully(ch, z64Offset, z64)
					val z64Buf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
					if (z64Buf.int == 0x06064b50) {
						z64Buf.position(32)
						entryCount = z64Buf.long
						cdSize = z64Buf.long
						cdOffset = z64Buf.long
					}
				}
			}
		}

		if (cdSize <= 0 || cdSize > 128L * 1024 * 1024 || cdOffset + cdSize > fileSize) return emptyMap()
		val cdBytes = ByteArray(cdSize.toInt())
		readFully(ch, cdOffset, cdBytes)
		val cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
		while (cd.remaining() >= 46) {
			if (cd.int != 0x02014b50) break
			cd.position(cd.position() + 6)
			val method = cd.short.toInt() and 0xFFFF
			cd.position(cd.position() + 4)
			val crc = cd.int.toLong() and 0xFFFFFFFFL
			val compSize32 = cd.int.toLong() and 0xFFFFFFFFL
			val uncompSize32 = cd.int.toLong() and 0xFFFFFFFFL
			val nameLen = cd.short.toInt() and 0xFFFF
			val extraLen = cd.short.toInt() and 0xFFFF
			val commentLen = cd.short.toInt() and 0xFFFF
			cd.position(cd.position() + 8)
			val localOffset32 = cd.int.toLong() and 0xFFFFFFFFL

			val nameBytes = ByteArray(nameLen).also(cd::get)
			val extraBytes = ByteArray(extraLen).also(cd::get)
			cd.position(cd.position() + commentLen)

			if (method != ZipEntry.STORED) continue

			var uncompSize = uncompSize32
			var localOffset = localOffset32
			if (uncompSize32 == 0xFFFFFFFFL || compSize32 == 0xFFFFFFFFL || localOffset32 == 0xFFFFFFFFL) {
				val eb = ByteBuffer.wrap(extraBytes).order(ByteOrder.LITTLE_ENDIAN)
				while (eb.remaining() >= 4) {
					val tag = eb.short.toInt() and 0xFFFF
					val sz = eb.short.toInt() and 0xFFFF
					if (tag == 1 && eb.remaining() >= sz) {
						val end = eb.position() + sz
						if (uncompSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) uncompSize = eb.long
						if (compSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) eb.long
						if (localOffset32 == 0xFFFFFFFFL && eb.remaining() >= 8) localOffset = eb.long
						eb.position(end)
					} else {
						eb.position((eb.position() + sz).coerceAtMost(eb.limit()))
					}
				}
			}
			result[nameBytes.decodeToString()] = StoredZipEntryMeta(localOffset, uncompSize, crc)
		}
		return result
	}

	internal fun readFully(ch: FileChannel, offset: Long, dst: ByteArray) {
		val buf = ByteBuffer.wrap(dst)
		var pos = offset
		while (buf.hasRemaining()) {
			val n = ch.read(buf, pos)
			if (n < 0) throw IllegalStateException("Unexpected EOF reading ZIP structure")
			pos += n
		}
	}
}

/**
 * Random-access reader for a single `.p2lp` + `.p2li` pair with a bounded SoftReference/LRU frame cache.
 */
internal class PackFileV3Reader(
	val index: PackFileV3Index,
	private val data: RandomAccessData,
	private val maxCachedFrameBytes: Long = 64L * 1024 * 1024,
) : AutoCloseable {
	private data class FrameSpan(val offset: Long, val compressedSize: Int, val uncompressedSize: Int)
	private class CachedFrame(val ref: SoftReference<ByteArray>, val size: Int)

	private val frames: List<FrameSpan>
	private val frameCache = LinkedHashMap<Int, CachedFrame>(32, 0.75f, true)
	private var cachedBytes = 0L

	init {
		require(data.size >= 36) { "Truncated packfile" }
		val footer = ByteBuffer.wrap(data.readRange(data.size - 16, 16)).order(ByteOrder.BIG_ENDIAN)
		val tableOffset = footer.long
		val frameCount = footer.int
		val magic = ByteArray(4).also(footer::get)
		require(magic.contentEquals(PackFileV3.PACK_MAGIC)) { "Invalid packfile footer magic" }
		require(frameCount >= 0 && tableOffset >= 20 && tableOffset + frameCount.toLong() * 16 + 16 == data.size) {
			"Corrupt packfile frame table"
		}
		val tableBytes = data.readRange(tableOffset, frameCount * 16)
		val tb = ByteBuffer.wrap(tableBytes).order(ByteOrder.BIG_ENDIAN)
		frames = List(frameCount) {
			FrameSpan(tb.long, tb.int, tb.int)
		}
	}

	val frameCount: Int get() = frames.size
	internal val cachedFrameBytes: Long get() = synchronized(frameCache) { cachedBytes }

	fun has(hash: String): Boolean = index.find(hash) != null

	fun readObject(hash: String): V3Object? {
		val entry = index.find(hash) ?: return null
		val frame = loadFrame(entry.frameIndex)
		require(entry.offsetInFrame >= 0 && entry.recordLen >= 6 && entry.offsetInFrame.toLong() + entry.recordLen.toLong() <= frame.size.toLong()) {
			"Corrupt pack index offset for $hash"
		}
		val hdr = ByteBuffer.wrap(frame, entry.offsetInFrame, 6).order(ByteOrder.BIG_ENDIAN)
		val type = PackObjectType.fromCode(hdr.get())
		val encoding = PackObjectEncoding.fromCode(hdr.get())
		val payloadLen = hdr.int
		require(type == entry.type && encoding == entry.encoding && payloadLen >= 0 && payloadLen.toLong() + 6L == entry.recordLen.toLong()) {
			"Pack record header mismatch for $hash"
		}
		val payload = frame.copyOfRange(entry.offsetInFrame + 6, entry.offsetInFrame + 6 + payloadLen)
		return V3Object(hash, type, encoding, payload)
	}

	private fun loadFrame(frameIndex: Int): ByteArray {
		synchronized(frameCache) {
			val cached = frameCache[frameIndex]
			if (cached != null) {
				val bytes = cached.ref.get()
				if (bytes != null) return bytes
				frameCache.remove(frameIndex)
				cachedBytes = (cachedBytes - cached.size).coerceAtLeast(0L)
			}
		}
		val span = frames[frameIndex]
		val rawFrame = data.readRange(span.offset, span.compressedSize)
		require(rawFrame.size >= 13) { "Truncated pack frame header at frame $frameIndex" }
		val hdr = ByteBuffer.wrap(rawFrame, 0, 13).order(ByteOrder.BIG_ENDIAN)
		val codec = PackFrameCodec.fromCode(hdr.get())
		val uncompressedLen = hdr.int
		val compressedLen = hdr.int
		val expectedCrc = hdr.int
		require(uncompressedLen >= 0 && compressedLen >= 0 && uncompressedLen == span.uncompressedSize && compressedLen.toLong() + 13L == span.compressedSize.toLong()) {
			"Corrupt pack frame header at frame $frameIndex"
		}
		val uncompressed = ZstdFrameCodec.decompress(codec, rawFrame, 13, compressedLen, uncompressedLen)
		require(PackFileV3.crc32(uncompressed) == expectedCrc) {
			"Pack frame CRC32 mismatch at frame $frameIndex"
		}
		if (uncompressed.size.toLong() <= maxCachedFrameBytes) {
			synchronized(frameCache) {
				frameCache.remove(frameIndex)?.let { prev ->
					cachedBytes = (cachedBytes - prev.size).coerceAtLeast(0L)
				}
				frameCache[frameIndex] = CachedFrame(SoftReference(uncompressed), uncompressed.size)
				cachedBytes += uncompressed.size
				val iter = frameCache.entries.iterator()
				while (iter.hasNext()) {
					val eldest = iter.next()
					val cleared = eldest.value.ref.get() == null
					if (cleared || (cachedBytes > maxCachedFrameBytes && eldest.key != frameIndex)) {
						cachedBytes = (cachedBytes - eldest.value.size).coerceAtLeast(0L)
						iter.remove()
					} else if (cachedBytes <= maxCachedFrameBytes) {
						break
					}
				}
			}
		}
		return uncompressed
	}

	override fun close() {
		synchronized(frameCache) { frameCache.clear(); cachedBytes = 0L }
		data.close()
	}

	companion object {
		fun fromBytes(packBytes: ByteArray, indexBytes: ByteArray): PackFileV3Reader =
			PackFileV3Reader(PackFileV3Index.parse(indexBytes), ByteArrayRandomAccess(packBytes))

		fun fromZip(zip: ZipFile, channel: FileChannel?, storedOffsets: Map<String, Pair<Long, Long>>, packEntryName: String, indexEntryName: String): PackFileV3Reader {
			val idxEntry = requireNotNull(zip.getEntry(indexEntryName)) { "Missing pack index: $indexEntryName" }
			val index = PackFileV3Index.parse(zip.getInputStream(idxEntry).use { it.readBytes() })
			val stored = storedOffsets[packEntryName]
			val source: RandomAccessData = if (channel != null && stored != null) {
				FileSliceRandomAccess(channel, stored.first, stored.second, closeChannel = false)
			} else {
				val packEntry = requireNotNull(zip.getEntry(packEntryName)) { "Missing packfile: $packEntryName" }
				ByteArrayRandomAccess(zip.getInputStream(packEntry).use { it.readBytes() })
			}
			return PackFileV3Reader(index, source)
		}

		fun fromZip(zip: ZipFile, channel: FileChannel?, storedIndex: ZipStoredEntryIndex?, packEntryName: String, indexEntryName: String): PackFileV3Reader {
			val idxBytes = storedIndex?.readBytes(indexEntryName) ?: run {
				val idxEntry = requireNotNull(zip.getEntry(indexEntryName)) { "Missing pack index: $indexEntryName" }
				zip.getInputStream(idxEntry).use { it.readBytes() }
			}
			val index = PackFileV3Index.parse(idxBytes)
			val stored = storedIndex?.locate(packEntryName)
			val source: RandomAccessData = if (channel != null && stored != null) {
				FileSliceRandomAccess(channel, stored.first, stored.second, closeChannel = false)
			} else {
				val packEntry = requireNotNull(zip.getEntry(packEntryName)) { "Missing packfile: $packEntryName" }
				ByteArrayRandomAccess(zip.getInputStream(packEntry).use { it.readBytes() })
			}
			return PackFileV3Reader(index, source)
		}
	}
}
