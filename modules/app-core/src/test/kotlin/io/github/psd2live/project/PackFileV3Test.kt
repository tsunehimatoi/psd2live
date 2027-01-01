/**
 * Verifies PackFileV3 Zstd/Deflate codecs, byte-shuffle float encoding, seekable
 * random reads, corruption detection, cache byte budgets, and path-grouped repacking.
 */
package io.github.psd2live.project

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.ZipFile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackFileV3Test {
	@TempDir
	lateinit var temp: Path

	@Test
	fun zstdNativeAndDeflateFallbackRoundTripCleanly() {
		val payload = ("psd2live-rig-vertices-".repeat(200) + "0123456789").encodeToByteArray()
		val (zstdCodec, zstdCompressed) = ZstdFrameCodec.compress(payload, ZstdFrameCodec.LEVEL_INCREMENTAL, forceDeflate = false)
		assertTrue(zstdCompressed.size < payload.size / 4, "Expected high compression ratio")
		assertContentEquals(payload, ZstdFrameCodec.decompress(zstdCodec, zstdCompressed, payload.size))

		val (deflateCodec, deflateCompressed) = ZstdFrameCodec.compress(payload, ZstdFrameCodec.LEVEL_INCREMENTAL, forceDeflate = true)
		assertEquals(PackFrameCodec.DEFLATE, deflateCodec)
		assertContentEquals(payload, ZstdFrameCodec.decompress(deflateCodec, deflateCompressed, payload.size))
	}

	@Test
	fun byteShuffleFloatCodecRoundTripsExactlyAndCompressesWellWithZstd() {
		val random = Random(42)
		val values = FloatArray(4096) { i ->
			when (i % 7) {
				0 -> -0.0f
				1 -> 0.0f
				else -> 100.0f + (random.nextFloat() - 0.5f) * 2.0f
			}
		}
		val shuffled = ByteShuffleFloatCodec.encodeFloatArray(values)
		val decoded = ByteShuffleFloatCodec.decodeFloatArray(shuffled)
		assertEquals(values.size, decoded.size)
		for (i in values.indices) {
			assertEquals(values[i].toRawBits(), decoded[i].toRawBits(), "Bit mismatch at index $i")
		}

		// Compare Zstd compression on raw interleaved floats vs byte-shuffled floats
		val rawInterleaved = ByteBuffer.allocate(values.size * 4).apply { values.forEach { putFloat(it) } }.array()
		val (_, rawComp) = ZstdFrameCodec.compress(rawInterleaved, ZstdFrameCodec.LEVEL_REPACK)
		val (_, shufComp) = ZstdFrameCodec.compress(shuffled, ZstdFrameCodec.LEVEL_REPACK)
		assertTrue(shufComp.size < rawComp.size, "Byte-shuffle should compress better: shuffled=${shufComp.size}, raw=${rawComp.size}")

		// JSON integration
		val jsonVal = buildJsonObject {
			put("label", "mesh")
			put("points", JsonArray(values.take(64).map { JsonPrimitive(it) }))
		}
		val (enc, bytes) = ByteShuffleFloatCodec.encodeJson(jsonVal, preferBinaryFloat = true)
		assertEquals(PackObjectEncoding.BINARY_FLOAT_JSON, enc)
		assertEquals(jsonVal, ByteShuffleFloatCodec.decodeJson(enc, bytes))
	}

	@Test
	fun seekableMultiFramePackfileSupportsRandomReadsAndDetectsCorruption() {
		val objects = (0 until 120).map { i ->
			val data = """{"kind":"rig-node","index":$i,"payload":"${"mesh-data-$i-".repeat(80)}"}""".encodeToByteArray()
			val hash = InMemoryV3ObjectStore.computeObjectHash(PackObjectType.BLOB, PackObjectEncoding.CANONICAL_JSON, data)
			PackObjectInput(hash, PackObjectType.BLOB, PackObjectEncoding.CANONICAL_JSON, data, pathKey = "rig/node", commitOrder = i)
		}

		// Force multiple frames (each ~16 KB uncompressed)
		val written = PackFileV3Writer.write(objects, compressionLevel = ZstdFrameCodec.LEVEL_INCREMENTAL, frameTargetBytes = 16 * 1024)
		assertEquals(objects.size, written.objectCount)
		assertTrue(written.compressedBytes < written.uncompressedBytes / 5, "Expected strong cross-object compression")

		PackFileV3Reader.fromBytes(written.packBytes, written.indexBytes).use { reader ->
			assertTrue(reader.frameCount >= 4, "Expected multiple seekable frames, got ${reader.frameCount}")
			// Random access reads across first, middle, and last objects
			for (idx in listOf(0, 17, 59, 93, 119)) {
				val expected = objects[idx]
				val found = reader.readObject(expected.hash)
				assertNotNull(found)
				assertEquals(expected.type, found.type)
				assertEquals(expected.encoding, found.encoding)
				assertContentEquals(expected.bytes, found.bytes)
			}
			assertNull(reader.readObject("0".repeat(64)))
		}

		// Tampering with pack bytes triggers frame CRC/decompress error
		val tamperedPack = written.packBytes.copyOf()
		tamperedPack[40] = (tamperedPack[40].toInt() xor 0xFF).toByte()
		assertFailsWith<Exception> {
			PackFileV3Reader.fromBytes(tamperedPack, written.indexBytes).use { reader ->
				objects.forEach { reader.readObject(it.hash) }
			}
		}

		// Tampering with index bytes triggers index checksum failure
		val tamperedIdx = written.indexBytes.copyOf()
		tamperedIdx[20] = (tamperedIdx[20].toInt() xor 0xFF).toByte()
		assertFailsWith<IllegalArgumentException> {
			PackFileV3Index.parse(tamperedIdx)
		}
	}

	@Test
	fun zipStoredEntryLocatorEnablesDirectFileChannelRandomReads() {
		val objects = (0 until 30).map { i ->
			val data = """{"step":$i,"text":"${"vertex-".repeat(120)}"}""".encodeToByteArray()
			val hash = InMemoryV3ObjectStore.computeObjectHash(PackObjectType.BLOB, PackObjectEncoding.CANONICAL_JSON, data)
			PackObjectInput(hash, PackObjectType.BLOB, PackObjectEncoding.CANONICAL_JSON, data, pathKey = "rig/v", commitOrder = i)
		}
		val written = PackFileV3Writer.write(objects, frameTargetBytes = 8 * 1024)
		val archive = temp.resolve("seekable.psd2live")
		ProjectFormatV3.writeStoredArchive(
			target = archive,
			projectId = "seek-test",
			entries = listOf(
				ProjectFormatV3.ArchiveSourceEntry.Bytes("objects/pack/pack-${written.packId}.p2lp", written.packBytes),
				ProjectFormatV3.ArchiveSourceEntry.Bytes("objects/pack/pack-${written.packId}.p2li", written.indexBytes),
			),
			requiredCapabilities = setOf(ProjectCapabilities.PACK_ZSTD_V1),
			optionalCapabilities = emptySet(),
			schemaRegistry = mapOf(ProjectSchemaRegistry.DOCUMENT to 1),
		)

		val offsets = ZipStoredEntryLocator.locateStoredEntries(archive)
		val packName = "objects/pack/pack-${written.packId}.p2lp"
		val idxName = "objects/pack/pack-${written.packId}.p2li"
		assertTrue(packName in offsets, "Expected STORED pack entry offset to be located")

		ZipFile(archive.toFile()).use { zip ->
			FileChannel.open(archive, StandardOpenOption.READ).use { ch ->
				PackFileV3Reader.fromZip(zip, ch, offsets, packName, idxName).use { reader ->
					for (obj in objects) {
						val read = requireNotNull(reader.readObject(obj.hash))
						assertContentEquals(obj.bytes, read.bytes)
					}
				}
			}
		}
	}

	@Test
	fun byteShuffleFloatCodecHandlesSpecialFloatsEmptyOddAndMalformedSizes() {
		// Special IEEE-754 bit patterns: NaN, +Inf, -Inf, -0f, +0f, subnormal, max
		val specials = floatArrayOf(
			Float.NaN,
			Float.POSITIVE_INFINITY,
			Float.NEGATIVE_INFINITY,
			-0.0f,
			0.0f,
			Float.MIN_VALUE,
			Float.MAX_VALUE,
			-Float.MAX_VALUE,
			1.5f,
		)
		for (sample in listOf(FloatArray(0), floatArrayOf(42.5f), floatArrayOf(-0.0f, Float.NaN, 1f), specials)) {
			val encoded = ByteShuffleFloatCodec.encodeFloatArray(sample)
			val decoded = ByteShuffleFloatCodec.decodeFloatArray(encoded)
			assertEquals(sample.size, decoded.size)
			for (i in sample.indices) {
				assertEquals(sample[i].toRawBits(), decoded[i].toRawBits(), "Bit mismatch for size=${sample.size} at $i")
			}
		}

		// Malformed count causing 32-bit int overflow (4 + 0x40000000 * 4 == 4) must be rejected
		val overflowBytes = ByteBuffer.allocate(4).putInt(0x40000000).array()
		assertFailsWith<IllegalArgumentException> {
			ByteShuffleFloatCodec.decodeFloatArray(overflowBytes)
		}

		// encodeJson with preferBinaryFloat=true falls back to CANONICAL_JSON cleanly when no long float array exists
		val smallJson = buildJsonObject {
			put("name", "no-floats")
			put("count", 3)
		}
		val (enc, bytes) = ByteShuffleFloatCodec.encodeJson(smallJson, preferBinaryFloat = true)
		assertEquals(PackObjectEncoding.CANONICAL_JSON, enc)
		assertEquals(smallJson, ByteShuffleFloatCodec.decodeJson(enc, bytes))
	}

	@Test
	fun frameCacheRespectsStrictByteBudgetWithoutDrift() {
		val objects = (0 until 80).map { i ->
			val data = """{"k":$i,"v":"${"abcde-$i-".repeat(250)}"}""".encodeToByteArray()
			val hash = InMemoryV3ObjectStore.computeObjectHash(PackObjectType.BLOB, PackObjectEncoding.CANONICAL_JSON, data)
			PackObjectInput(hash, PackObjectType.BLOB, PackObjectEncoding.CANONICAL_JSON, data, pathKey = "rig/k", commitOrder = i)
		}
		val written = PackFileV3Writer.write(objects, frameTargetBytes = 8 * 1024)
		val budget = 16L * 1024L
		PackFileV3Reader(
			PackFileV3Index.parse(written.indexBytes),
			ByteArrayRandomAccess(written.packBytes),
			maxCachedFrameBytes = budget,
		).use { reader ->
			assertTrue(reader.frameCount >= 6)
			repeat(3) {
				for (obj in objects) {
					val read = requireNotNull(reader.readObject(obj.hash))
					assertContentEquals(obj.bytes, read.bytes)
					assertTrue(reader.cachedFrameBytes <= budget, "Frame cache exceeded budget: ${reader.cachedFrameBytes} > $budget")
				}
			}
		}
	}

	@Test
	fun pathGroupedRepackCompressesConsecutiveVersionsBetterThanUnordered() {
		val random = Random(99)
		val baseA = FloatArray(1024) { it * 0.125f + random.nextFloat() * 0.01f }
		val baseB = FloatArray(1024) { -500f + it * 0.5f + random.nextFloat() * 0.01f }
		val grouped = ArrayList<PackObjectInput>()
		val ungrouped = ArrayList<PackObjectInput>()
		for (step in 0 until 20) {
			val arrA = FloatArray(baseA.size) { i -> baseA[i] + if (i == step) 0.5f else 0f }
			val arrB = FloatArray(baseB.size) { i -> baseB[i] + if (i == step) -0.5f else 0f }
			val bytesA = ByteShuffleFloatCodec.encodeFloatArray(arrA)
			val bytesB = ByteShuffleFloatCodec.encodeFloatArray(arrB)
			val hashA = InMemoryV3ObjectStore.computeObjectHash(PackObjectType.BLOB, PackObjectEncoding.RAW_BINARY, bytesA)
			val hashB = InMemoryV3ObjectStore.computeObjectHash(PackObjectType.BLOB, PackObjectEncoding.RAW_BINARY, bytesB)
			grouped += PackObjectInput(hashA, PackObjectType.BLOB, PackObjectEncoding.RAW_BINARY, bytesA, pathKey = "rig/a", commitOrder = step)
			grouped += PackObjectInput(hashB, PackObjectType.BLOB, PackObjectEncoding.RAW_BINARY, bytesB, pathKey = "rig/b", commitOrder = step)
			ungrouped += PackObjectInput(hashA, PackObjectType.BLOB, PackObjectEncoding.RAW_BINARY, bytesA, pathKey = "", commitOrder = step * 2)
			ungrouped += PackObjectInput(hashB, PackObjectType.BLOB, PackObjectEncoding.RAW_BINARY, bytesB, pathKey = "", commitOrder = step * 2 + 1)
		}
		val groupedPack = PackFileV3Writer.write(
			grouped,
			compressionLevel = ZstdFrameCodec.LEVEL_REPACK,
			frameTargetBytes = 24 * 1024,
		)
		val ungroupedPack = PackFileV3Writer.write(
			ungrouped,
			compressionLevel = ZstdFrameCodec.LEVEL_REPACK,
			frameTargetBytes = 24 * 1024,
		)
		assertTrue(
			groupedPack.compressedBytes < ungroupedPack.compressedBytes,
			"Path-grouped pack (${groupedPack.compressedBytes}B) should be smaller than ungrouped (${ungroupedPack.compressedBytes}B)",
		)
		assertTrue(
			groupedPack.compressedBytes < groupedPack.uncompressedBytes / 4,
			"Expected >4x compression ratio on consecutive float revisions: ${groupedPack.compressedBytes} / ${groupedPack.uncompressedBytes}",
		)
	}
}
