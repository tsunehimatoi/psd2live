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
}
