package io.github.psd2live.project

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MerkleAndPackFastPathTest {
	@Test
	fun fastAsciiJsonStringRoundTripsAndMatchesStandardEncoding() {
		val samples = listOf(
			"",
			"A",
			"UEsDBBQAAAAIA==+/0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz",
			"printable ascii !#$%&'()*+,-./:;<=>?@[]^_`{|}~",
		)
		for (text in samples) {
			val primitive = JsonPrimitive(text)
			val expectedBytes = primitive.toString().encodeToByteArray()
			val fastBytes = assertNotNull(ByteShuffleFloatCodec.encodeUnescapedAsciiJsonString(text))
			assertContentEquals(expectedBytes, fastBytes)

			val (encoding, encoded) = ByteShuffleFloatCodec.encodeJson(primitive, preferBinaryFloat = false)
			assertEquals(PackObjectEncoding.CANONICAL_JSON, encoding)
			assertContentEquals(expectedBytes, encoded)

			val fastDecoded = assertNotNull(ByteShuffleFloatCodec.decodeUnescapedAsciiJsonString(encoded))
			assertEquals(primitive, fastDecoded)
			assertEquals(primitive, ByteShuffleFloatCodec.decodeJson(encoding, encoded))
		}
	}

	@Test
	fun fastAsciiJsonStringFallsBackOnEscapesControlCharsAndUnicode() {
		val specialStrings = listOf(
			"has\"quote",
			"has\\backslash",
			"line1\nline2",
			"tab\there",
			"unicode-café-日本語",
		)
		for (text in specialStrings) {
			assertNull(ByteShuffleFloatCodec.encodeUnescapedAsciiJsonString(text))
			val primitive = JsonPrimitive(text)
			val (encoding, encoded) = ByteShuffleFloatCodec.encodeJson(primitive, preferBinaryFloat = false)
			assertEquals(PackObjectEncoding.CANONICAL_JSON, encoding)
			assertContentEquals(primitive.toString().encodeToByteArray(), encoded)
			assertNull(ByteShuffleFloatCodec.decodeUnescapedAsciiJsonString(encoded))
			assertEquals(primitive, ByteShuffleFloatCodec.decodeJson(encoding, encoded))
		}

		val objBytes = """{"k":"v"}""".encodeToByteArray()
		assertNull(ByteShuffleFloatCodec.decodeUnescapedAsciiJsonString(objBytes))
		assertEquals(Json.parseToJsonElement("""{"k":"v"}"""), ByteShuffleFloatCodec.decodeJson(PackObjectEncoding.CANONICAL_JSON, objBytes))
	}

	@Test
	fun merkleTreeAndPackFileV3StoreLargeImportedCmo3AsRawFrameLosslessly() {
		val rawArchive = ByteArray(240 * 1024)
		// Synthetic ZIP magic header followed by pseudorandom incompressible payload
		rawArchive[0] = 0x50; rawArchive[1] = 0x4B; rawArchive[2] = 0x03; rawArchive[3] = 0x04
		Random(42).nextBytes(rawArchive, 4, rawArchive.size)
		val base64 = Base64.getEncoder().encodeToString(rawArchive)
		assertTrue(base64.length > 256 * 1024)

		val snapshot = buildJsonObject {
			put("canvasWidth", 512)
			put("canvasHeight", 512)
			putJsonObject("rigEdits") {
				put("importedCmo3", base64)
				put("notes", "escaped \"quote\" & unicode café")
			}
		}

		val store = InMemoryV3ObjectStore()
		val writtenTree = MerkleTreeV3.writeSnapshot(snapshot, store, commitOrder = 0)
		val inputs = store.allInputs()
		val cmo3Obj = inputs.single { it.pathKey == "rig/importedCmo3" }
		assertTrue(PackFileV3Writer.isIncompressibleObject(cmo3Obj))

		// Pack only the large incompressible object at incremental level -> must emit RAW frame (0 Zstd/Deflate overhead)
		val rawOnlyPack = PackFileV3Writer.write(listOf(cmo3Obj), compressionLevel = ZstdFrameCodec.LEVEL_INCREMENTAL)
		assertFalse(rawOnlyPack.usesZstd)
		assertFalse(rawOnlyPack.usesDeflate)
		val firstFrameCodec = PackFrameCodec.fromCode(rawOnlyPack.packBytes[20])
		assertEquals(PackFrameCodec.RAW, firstFrameCodec)
		PackFileV3Reader.fromBytes(rawOnlyPack.packBytes, rawOnlyPack.indexBytes).use { reader ->
			val restored = assertNotNull(reader.readObject(cmo3Obj.hash))
			assertContentEquals(cmo3Obj.bytes, restored.bytes)
		}

		// Full snapshot packfile round-trip preserves exact JSON including large Base64 and escaped unicode
		val fullPack = PackFileV3Writer.write(inputs, compressionLevel = ZstdFrameCodec.LEVEL_INCREMENTAL)
		PackFileV3Reader.fromBytes(fullPack.packBytes, fullPack.indexBytes).use { reader ->
			val readStore = CompositeV3ObjectStore(packs = listOf(reader))
			val restoredSnapshot = MerkleTreeV3.readSnapshot(writtenTree.rootTreeHash, readStore)
			assertEquals(snapshot, restoredSnapshot)
		}

		// Large generic Base64 ZIP blob outside rig/importedCmo3 is also detected as incompressible
		val zipPrefixJson = ByteShuffleFloatCodec.encodeJson(JsonPrimitive(base64)).second
		val genericObj = PackObjectInput(
			hash = InMemoryV3ObjectStore.computeObjectHash(PackObjectType.BLOB, PackObjectEncoding.CANONICAL_JSON, zipPrefixJson),
			type = PackObjectType.BLOB,
			encoding = PackObjectEncoding.CANONICAL_JSON,
			bytes = zipPrefixJson,
			pathKey = "custom/blob",
		)
		assertTrue(PackFileV3Writer.isIncompressibleObject(genericObj))
		val repackPack = PackFileV3Writer.write(listOf(genericObj), compressionLevel = ZstdFrameCodec.LEVEL_REPACK)
		PackFileV3Reader.fromBytes(repackPack.packBytes, repackPack.indexBytes).use { reader ->
			assertContentEquals(genericObj.bytes, assertNotNull(reader.readObject(genericObj.hash)).bytes)
		}
	}
}
