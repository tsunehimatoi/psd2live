package io.github.psd2live.format.eval

import java.io.File
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class P2lRuntimeValidationTest {
	private fun lookupOf(symbols: Collection<String>): SymbolLookup {
		val present = symbols.toSet()
		return SymbolLookup { name ->
			if (name in present) Optional.of(MemorySegment.ofAddress(1L)) else Optional.empty()
		}
	}

	private fun abi(major: Int, minor: Int): Int = (major shl 16) or (minor and 0xffff)

	@Test
	fun rejectsMissingAbiSymbolWithoutCallingReader() {
		var readerCalled = false
		val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS.filter { it != "p2l_abi_version" })
		val valid = P2lRuntime.validateLookup(lookup) {
			readerCalled = true
			abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR)
		}
		assertFalse(valid)
		assertFalse(readerCalled)
	}

	@Test
	fun rejectsIncompatibleAbiVersions() {
		val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS)
		assertFalse(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR - 1, P2lRuntime.ABI_MINOR) })
		assertFalse(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR + 1, P2lRuntime.ABI_MINOR) })
		assertFalse(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR - 1) })
	}

	@Test
	fun rejectsLibraryMissingAnyRequiredSymbol() {
		val compatibleAbi = abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR)
		for (missing in listOf("p2l_rig_load", "p2l_part_composite", "p2l_sim_reset")) {
			val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS.filter { it != missing })
			assertFalse(
				P2lRuntime.validateLookup(lookup) { compatibleAbi },
				"Expected lookup missing $missing to be rejected",
			)
		}
	}

	@Test
	fun acceptsCompatibleAbiWithAllRequiredSymbols() {
		val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS)
		assertTrue(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR) })
		assertTrue(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR + 1) })
	}

	@Test
	fun loadReturnsNullForMissingOrInvalidLibrary() {
		assertNull(P2lRuntime.load(null))
		assertNull(P2lRuntime.load(File("definitely-missing-p2l-runtime.invalid")))
	}

	@Test
	fun abi17GpuRendererAndSceneEncoderRoundTripOverFfm() {
		val runtime = P2lRuntime.load() ?: run {
			assertFalse(System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1", "Native p2l_runtime required but missing")
			return
		}
		assertTrue(runtime.gpuSupported, "Expected ABI 1.7+ GPU support in compiled p2l_runtime")
		val abiMinor = runtime.abiVersion and 0xffff
		assertTrue(abiMinor >= 7, "Expected ABI minor >= 7, got $abiMinor")
		assertNull(runtime.probeSkikoMetal(0L))
		assertNull(runtime.probeSkikoD3d12(0L, 0L))

		runtime.createSoftwareGpu().use { gpu ->
			assertEquals(P2lRuntime.GPU_BACKEND_SOFTWARE, gpu.backend)
			assertTrue(gpu.adapterName.isNotBlank())

			// Upload a 4x4 straight-RGBA red texture, then overwrite the bottom-right 2x2 sub-rect with green.
			val red = ByteArray(4 * 4 * 4)
			for (i in 0 until 16) {
				red[i * 4] = 255.toByte()
				red[i * 4 + 3] = 255.toByte()
			}
			val texId = gpu.uploadTexture(red, 4, 4, format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT, mipmaps = true)
			assertTrue(texId > 0)
			val greenPatch = ByteArray(2 * 2 * 4)
			for (i in 0 until 4) {
				greenPatch[i * 4 + 1] = 255.toByte()
				greenPatch[i * 4 + 3] = 255.toByte()
			}
			assertTrue(gpu.updateTexture(texId, 2, 2, 2, 2, greenPatch, format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT))
			assertTrue(gpu.setTextureFiltering(texId, P2lRuntime.GPU_FILTER_NEAREST))

			// Initial mesh sync (positions + UVs + indices), followed by copy-on-write position-only update.
			val initialPos = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f)
			val movedPos = floatArrayOf(4f, 4f, 28f, 4f, 28f, 28f, 4f, 28f)
			val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
			val idx = intArrayOf(0, 1, 2, 0, 2, 3)
			assertTrue(gpu.syncMesh(1, initialPos, uvs, idx))
			assertTrue(gpu.syncMesh(1, movedPos, null, null))

			gpu.createTarget().use { target ->
				val info = assertNotNull(target.ensure(32, 32, samples = 1, scale = 1))
				assertTrue(info.capacityWidth >= 32 && info.capacityHeight >= 32)

				P2lRuntime.GpuSceneEncoder(initialWords = 64).use { enc ->
					enc.beginGroup(
						blendMode = 0,
						alphaMode = 0,
						flags = 0,
						opacity = 1f,
						multR = 1f, multG = 1f, multB = 1f,
						scrR = 0f, scrG = 0f, scrB = 0f,
					)
					enc.drawLeaf(
						meshId = 1,
						textureId = texId,
						blendMode = 0,
						alphaMode = 0,
						flags = P2lRuntime.GPU_LEAF_NEAREST_MAG,
						opacity = 1f,
						multR = 1f, multG = 1f, multB = 1f,
						scrR = 0f, scrG = 0f, scrB = 0f,
					)
					enc.endGroup()
					enc.fillBatch(0x800000FF.toInt(), listOf(floatArrayOf(0f, 0f, 4f, 0f, 4f, 4f, 0f, 4f)))
					enc.lineBatch(0xFFFFFFFF.toInt(), 2f, floatArrayOf(0f, 30f, 32f, 30f))
					enc.polylineBatch(0xFFFFFF00.toInt(), 2f, closed = false, floatArrayOf(2f, 2f, 6f, 2f, 6f, 6f))
					enc.pointBatch(0xFFFF00FF.toInt(), 0xFF000000.toInt(), 2.5f, 1f, floatArrayOf(30f, 2f))
					enc.textureQuad(
						textureId = texId,
						nearest = true,
						alpha = 1f,
						c0x = 0f, c0y = 24f,
						c1x = 8f, c1y = 24f,
						c2x = 0f, c2y = 32f,
						c3x = 8f, c3y = 32f,
						u0 = 0f, v0 = 0f,
						u1 = 1f, v1 = 1f,
					)

					assertTrue(gpu.drawCanvasScene(target, 32, 32, 1f, 0f, 1f, 0f, enc))
				}

				val pixels = assertNotNull(target.readPixels(32, 32))
				// Top-left quadrant of moved mesh (8, 8) samples red (255, 0, 0, 255).
				val tlIdx = (8 * 32 + 8) * 4
				assertEquals(255, pixels[tlIdx].toInt() and 0xff)
				assertEquals(0, pixels[tlIdx + 1].toInt() and 0xff)
				assertEquals(255, pixels[tlIdx + 3].toInt() and 0xff)

				// Bottom-right quadrant of moved mesh (22, 22) samples updated green patch (0, 255, 0, 255).
				val brIdx = (22 * 32 + 22) * 4
				assertEquals(0, pixels[brIdx].toInt() and 0xff)
				assertEquals(255, pixels[brIdx + 1].toInt() and 0xff)
				assertEquals(255, pixels[brIdx + 3].toInt() and 0xff)
			}

			gpu.freeMesh(1)
			gpu.freeTexture(texId)
		}
	}
}
