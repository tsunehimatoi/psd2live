package io.github.psd2live.project

import com.github.luben.zstd.Zstd
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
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
		if (!forceDeflate && isZstdAvailable) {
			val compressed = runCatching { Zstd.compress(bytes, level) }.getOrNull()
			if (compressed != null) {
				return if (compressed.size < bytes.size) PackFrameCodec.ZSTD to compressed else PackFrameCodec.RAW to bytes
			}
		}
		val deflated = deflate(bytes, if (level >= LEVEL_REPACK) Deflater.BEST_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
		return if (deflated.size < bytes.size) PackFrameCodec.DEFLATE to deflated else PackFrameCodec.RAW to bytes
	}

	fun decompress(codec: PackFrameCodec, compressed: ByteArray, uncompressedLength: Int): ByteArray = when (codec) {
		PackFrameCodec.RAW -> {
			require(compressed.size == uncompressedLength) { "RAW frame length mismatch" }
			compressed
		}
		PackFrameCodec.ZSTD -> {
			require(isZstdAvailable) { "Zstd native library is unavailable to decode ZSTD frame" }
			val out = Zstd.decompress(compressed, uncompressedLength)
			require(out.size == uncompressedLength) { "ZSTD frame length mismatch" }
			out
		}
		PackFrameCodec.DEFLATE -> {
			val out = inflate(compressed, uncompressedLength)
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

	private fun inflate(bytes: ByteArray, expectedLength: Int): ByteArray {
		val inflater = Inflater(true)
		try {
			inflater.setInput(bytes)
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
		require(count >= 0 && bytes.size == 4 + count * 4) { "Invalid byte-shuffled float array length" }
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
		if (preferBinaryFloat) {
			val packed = PackedJson.encode(value)
			// Check if PackedJson actually extracted float arrays (flag byte == 0 and arrayCount > 0)
			val textLen = ByteBuffer.wrap(packed, 6, 4).int
			val arrayCount = ByteBuffer.wrap(packed, 10 + textLen, 4).int
			if (arrayCount > 0) {
				return PackObjectEncoding.BINARY_FLOAT_JSON to packed
			}
		}
		return PackObjectEncoding.CANONICAL_JSON to value.toString().encodeToByteArray()
	}

	fun decodeJson(encoding: PackObjectEncoding, bytes: ByteArray): JsonElement = when (encoding) {
		PackObjectEncoding.CANONICAL_JSON -> json.parseToJsonElement(bytes.decodeToString())
		PackObjectEncoding.BINARY_FLOAT_JSON -> PackedJson.decode(bytes)
		else -> throw IllegalArgumentException("Expected JSON object encoding, got $encoding")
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

	fun sha256Hex(bytes: ByteArray): String =
		HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

	fun sha256Bytes(bytes: ByteArray): ByteArray =
		MessageDigest.getInstance("SHA-256").digest(bytes)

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

		val packOut = ByteArrayOutputStream()
		// Reserve 20-byte header: magic(4) + version(2) + flags(2) + frameCount(4) + frameTableOffset(8)
		packOut.write(ByteArray(20))

		val frames = ArrayList<FrameMeta>()
		val indexRecords = ArrayList<IndexRecord>(sorted.size)
		val frameBuf = ByteArrayOutputStream()
		var totalUncompressed = 0L
		var usesZstd = false
		var usesDeflate = false

		fun flushFrame() {
			if (frameBuf.size() == 0) return
			val raw = frameBuf.toByteArray()
			frameBuf.reset()
			totalUncompressed += raw.size
			val (codec, compressed) = ZstdFrameCodec.compress(raw, compressionLevel, forceDeflate)
			when (codec) {
				PackFrameCodec.ZSTD -> usesZstd = true
				PackFrameCodec.DEFLATE -> usesDeflate = true
				PackFrameCodec.RAW -> Unit
			}
			val frameOffset = packOut.size().toLong()
			val frameHeader = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
				.put(codec.code)
				.putInt(raw.size)
				.putInt(compressed.size)
				.putInt(PackFileV3.crc32(raw))
				.array()
			packOut.write(frameHeader)
			packOut.write(compressed)
			frames += FrameMeta(frameOffset, 13 + compressed.size, raw.size)
		}

		for (obj in sorted) {
			val recordSize = 6 + obj.bytes.size
			if (frameBuf.size() > 0 && frameBuf.size() + recordSize > frameTargetBytes) {
				flushFrame()
			}
			val frameIndex = frames.size
			val offsetInFrame = frameBuf.size()
			val recHeader = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
				.put(obj.type.code)
				.put(obj.encoding.code)
				.putInt(obj.bytes.size)
				.array()
			frameBuf.write(recHeader)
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
		flushFrame()

		val frameTableOffset = packOut.size().toLong()
		val tableBuf = ByteBuffer.allocate(frames.size * 16 + 16).order(ByteOrder.BIG_ENDIAN)
		for (frame in frames) {
			tableBuf.putLong(frame.fileOffset)
			tableBuf.putInt(frame.compressedSize)
			tableBuf.putInt(frame.uncompressedSize)
		}
		// Footer: frameTableOffset(8) + frameCount(4) + magic(4)
		tableBuf.putLong(frameTableOffset)
		tableBuf.putInt(frames.size)
		tableBuf.put(PackFileV3.PACK_MAGIC)
		packOut.write(tableBuf.array())

		val packBytes = packOut.toByteArray()
		// Patch header
		ByteBuffer.wrap(packBytes, 0, 20).order(ByteOrder.BIG_ENDIAN)
			.put(PackFileV3.PACK_MAGIC)
			.putShort(PackFileV3.FORMAT_VERSION)
			.putShort(0)
			.putInt(frames.size)
			.putLong(frameTableOffset)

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
		val indexChecksum = PackFileV3.sha256Bytes(indexArray.copyOfRange(0, indexBodySize))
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
			val expectedSha = bytes.copyOfRange(bodySize, bytes.size)
			val actualSha = PackFileV3.sha256Bytes(bytes.copyOfRange(0, bodySize))
			require(actualSha.contentEquals(expectedSha)) { "Pack index checksum mismatch" }

			val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
			val magic = ByteArray(4).also(buf::get)
			require(magic.contentEquals(PackFileV3.INDEX_MAGIC)) { "Invalid pack index magic" }
			val version = buf.short
			require(version == PackFileV3.FORMAT_VERSION) { "Unsupported pack index version: $version" }
			buf.short // flags
			val count = buf.int
			require(count >= 0) { "Negative pack index entry count" }
			val expectedSize = 12 + 256 * 4 + count * 32 + count * 16 + 64
			require(bytes.size == expectedSize) { "Pack index size mismatch" }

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
 * Locates the exact byte offset of a `STORED` ZIP entry's payload inside a `.psd2live` file so
 * [PackFileV3Reader] can seek directly to individual Zstd frames in O(1) without extracting the ZIP.
 */
internal object ZipStoredEntryLocator {
	/**
	 * Returns `(dataOffset, size)` for a STORED entry, or null if the entry is compressed or cannot be located.
	 * Parses the ZIP central directory directly to obtain the exact local header offset.
	 */
	fun locateStoredEntries(file: Path): Map<String, Pair<Long, Long>> {
		val result = HashMap<String, Pair<Long, Long>>()
		FileChannel.open(file, StandardOpenOption.READ).use { ch ->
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
			val localHdr = ByteArray(30)
			while (cd.remaining() >= 46) {
				if (cd.int != 0x02014b50) break
				cd.position(cd.position() + 6)
				val method = cd.short.toInt() and 0xFFFF
				cd.position(cd.position() + 8)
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
				readFully(ch, localOffset, localHdr)
				val lh = ByteBuffer.wrap(localHdr).order(ByteOrder.LITTLE_ENDIAN)
				if (lh.int != 0x04034b50) continue
				lh.position(26)
				val lNameLen = lh.short.toInt() and 0xFFFF
				val lExtraLen = lh.short.toInt() and 0xFFFF
				val dataOffset = localOffset + 30L + lNameLen + lExtraLen
				result[nameBytes.decodeToString()] = dataOffset to uncompSize
			}
		}
		return result
	}

	private fun readFully(ch: FileChannel, offset: Long, dst: ByteArray) {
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

	private val frames: List<FrameSpan>
	private val frameCache = LinkedHashMap<Int, SoftReference<ByteArray>>(32, 0.75f, true)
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

	fun has(hash: String): Boolean = index.find(hash) != null

	fun readObject(hash: String): V3Object? {
		val entry = index.find(hash) ?: return null
		val frame = loadFrame(entry.frameIndex)
		require(entry.offsetInFrame >= 0 && entry.offsetInFrame + entry.recordLen <= frame.size) {
			"Corrupt pack index offset for $hash"
		}
		val hdr = ByteBuffer.wrap(frame, entry.offsetInFrame, 6).order(ByteOrder.BIG_ENDIAN)
		val type = PackObjectType.fromCode(hdr.get())
		val encoding = PackObjectEncoding.fromCode(hdr.get())
		val payloadLen = hdr.int
		require(type == entry.type && encoding == entry.encoding && payloadLen + 6 == entry.recordLen) {
			"Pack record header mismatch for $hash"
		}
		val payload = frame.copyOfRange(entry.offsetInFrame + 6, entry.offsetInFrame + 6 + payloadLen)
		return V3Object(hash, type, encoding, payload)
	}

	private fun loadFrame(frameIndex: Int): ByteArray {
		synchronized(frameCache) {
			frameCache[frameIndex]?.get()?.let { return it }
		}
		val span = frames[frameIndex]
		val rawFrame = data.readRange(span.offset, span.compressedSize)
		val hdr = ByteBuffer.wrap(rawFrame, 0, 13).order(ByteOrder.BIG_ENDIAN)
		val codec = PackFrameCodec.fromCode(hdr.get())
		val uncompressedLen = hdr.int
		val compressedLen = hdr.int
		val expectedCrc = hdr.int
		require(uncompressedLen == span.uncompressedSize && compressedLen + 13 == span.compressedSize) {
			"Corrupt pack frame header at frame $frameIndex"
		}
		val compressed = rawFrame.copyOfRange(13, 13 + compressedLen)
		val uncompressed = ZstdFrameCodec.decompress(codec, compressed, uncompressedLen)
		require(PackFileV3.crc32(uncompressed) == expectedCrc) {
			"Pack frame CRC32 mismatch at frame $frameIndex"
		}
		synchronized(frameCache) {
			frameCache[frameIndex] = SoftReference(uncompressed)
			cachedBytes += uncompressed.size
			val iter = frameCache.entries.iterator()
			while (cachedBytes > maxCachedFrameBytes && iter.hasNext()) {
				val eldest = iter.next()
				val bytes = eldest.value.get()
				if (bytes != null) cachedBytes -= bytes.size
				iter.remove()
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
	}
}
