/** Verifies p2l_runtime symbol/ABI validation and ABI 1.7 GPU renderer FFM round-tripping. */
package io.github.psd2live.format.eval

import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertContentEquals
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
		assertTrue(runtime.meshOpacitySupported, "Expected ABI 1.10+ per-mesh host opacity support in compiled p2l_runtime")
		val abiMinor = runtime.abiVersion and 0xffff
		assertTrue(abiMinor >= 10, "Expected ABI minor >= 10, got $abiMinor")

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

	@Test
	fun abi110OverridesLookupsAndExpressionStateOverFfm() {
		val runtime = P2lRuntime.load() ?: run {
			assertFalse(System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1", "Native p2l_runtime required but missing")
			return
		}
		assertTrue(runtime.meshDrawOrderSupported, "Expected ABI 1.10+ per-mesh host draw-order support in compiled p2l_runtime")
		assertEquals(1, P2lRuntime.OVERRIDE_PARAMETERS)
		assertEquals(2, P2lRuntime.OVERRIDE_OPACITY)
		assertEquals(4, P2lRuntime.OVERRIDE_COLORS)
		assertEquals(8, P2lRuntime.OVERRIDE_DRAW_ORDER)
		assertEquals(16, P2lRuntime.OVERRIDE_TOUCH)
		assertEquals(31, P2lRuntime.OVERRIDE_ALL)

		runtime.load(minimalV1Rig()).use { rig ->
			// ID-to-index lookups.
			assertEquals(0, rig.meshIndex("Mesh0"))
			assertEquals(1, rig.meshIndex("Mesh1"))
			assertEquals(-1, rig.meshIndex("NoSuchMesh"))
			assertEquals(0, rig.partIndex("Part0"))
			assertEquals(-1, rig.partIndex("NoSuchPart"))
			assertEquals(0, rig.clipIndex("Clip0"))
			assertEquals(-1, rig.clipIndex("NoSuchClip"))
			assertEquals(-1, rig.boneIndex("NoSuchBone"))
			assertEquals(-1, rig.expressionIndex("NoSuchExpression"))
			assertEquals(-1, rig.hitAreaIndex("NoSuchHitArea"))
			assertEquals(-1, rig.surfaceIndex("NoSuchSurface"))

			// Unset host color readbacks return false.
			val mult = FloatArray(3)
			val scr = FloatArray(3)
			assertFalse(rig.meshHostColors(0, mult, scr))
			assertFalse(rig.partHostColors(0, mult, scr))
			assertFalse(rig.meshHostColors(99, mult, scr))
			assertFalse(rig.partHostColors(99, mult, scr))

			// Expression state readbacks when empty/out of range.
			assertTrue(rig.expressionWeight(0).isNaN())
			assertEquals(0, rig.expressionPriority(0))

			// Draw-order override, NaN clear, and render-order reordering.
			assertTrue(rig.meshHostDrawOrder(0).isNaN())
			assertTrue(rig.meshHostDrawOrder(99).isNaN())
			assertFalse(rig.setMeshDrawOrder(99, 500f))
			rig.evaluate()
			assertContentEquals(intArrayOf(0, 1), rig.renderOrder())
			assertEquals(100f, rig.drawOrder(0))

			assertTrue(rig.setMeshDrawOrder(0, 500f))
			assertEquals(500f, rig.meshHostDrawOrder(0))
			rig.evaluate()
			assertEquals(500f, rig.drawOrder(0))
			assertContentEquals(intArrayOf(1, 0), rig.renderOrder())

			assertTrue(rig.setMeshDrawOrder(0, Float.NaN))
			assertTrue(rig.meshHostDrawOrder(0).isNaN())
			rig.evaluate()
			assertEquals(100f, rig.drawOrder(0))
			assertContentEquals(intArrayOf(0, 1), rig.renderOrder())

			// Selective clearOverrides bitmask.
			assertTrue(rig.setMeshOpacity(0, 0.25f))
			assertTrue(rig.setMeshDrawOrder(0, 500f))
			rig.clearOverrides(P2lRuntime.OVERRIDE_DRAW_ORDER)
			assertTrue(rig.meshHostDrawOrder(0).isNaN())
			assertEquals(0.25f, rig.meshHostOpacity(0))
			rig.clearOverrides(P2lRuntime.OVERRIDE_ALL)
			assertEquals(1f, rig.meshHostOpacity(0))

			// resetParameters restores default value (0.25f).
			rig.values = floatArrayOf(0.9f)
			assertEquals(0.9f, rig.values[0])
			rig.resetParameters()
			assertEquals(0.25f, rig.values[0])
		}
	}

	private fun minimalV1Rig(): ByteArray {
		val buf = ByteArrayOutputStream()
		val tmp = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
		fun u8(v: Int) = buf.write(v)
		fun u16(v: Int) { tmp.clear(); tmp.putShort(v.toShort()); buf.write(tmp.array(), 0, 2) }
		fun u32(v: Int) { tmp.clear(); tmp.putInt(v); buf.write(tmp.array(), 0, 4) }
		fun f32(v: Float) { tmp.clear(); tmp.putFloat(v); buf.write(tmp.array(), 0, 4) }
		fun str(s: String) { val b = s.encodeToByteArray(); u32(b.size); buf.write(b) }
		fun composite(opacity: Float = 1f) {
			u8(0); u8(0); u32(0); u32(0); u8(0); f32(opacity)
			f32(1f); f32(1f); f32(1f); f32(0f); f32(0f); f32(0f)
		}
		fun mesh(id: String, drawOrder: Float) {
			str(id); str(id); u32(-1); u8(0); u8(0); u32(0); u8(4 or 8); u32(-1)
			u32(6); floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f).forEach(::f32)
			u32(6); floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f).forEach(::f32)
			u32(3); u32(2); u32(1); u32(0)
			u16(0xFFFF); u8(0)
			f32(drawOrder); f32(1f)
			f32(1f); f32(1f); f32(1f); f32(0f); f32(0f); f32(0f)
			u16(0)
		}

		// Header: magic + version 1
		"P2LRT\u0000\u0000\u0000".forEach { u8(it.code) }; u32(1)
		// Canvas
		f32(100f); f32(100f); f32(0f); f32(0f); f32(-1f)
		// 1 parameter ("ParamA", min=0, max=1, default=0.25)
		u32(1); str("ParamA"); str("ParamA"); f32(0f); f32(1f); f32(0.25f); u8(0)
		// 0 deformers
		u32(0)
		// 1 part ("Part0") containing Mesh0 & Mesh1
		u32(1); str("Part0"); str("Part0"); u8(1); u8(0); u32(0)
		u32(2); u8(1); u32(0); u8(1); u32(1)
		u8(0); composite(); u16(0)
		// 2 meshes
		u32(2); mesh("Mesh0", 100f); mesh("Mesh1", 200f)
		// 0 glues
		u32(0)
		// Render root group (2 leaf meshes)
		u32(-1); u32(0); u8(0); u8(0)
		u32(2); u8(1); u32(0); u8(1); u32(1)
		// 0 textures, 0 physics groups
		u32(0); f32(0f); u32(0)
		// 1 clip ("Clip0")
		u32(1); str("Clip0"); str("Clip0"); str("Idle"); f32(1f); f32(30f); u8(0); f32(-1f); f32(-1f); u32(0)
		// 0 roles
		u32(0)
		return buf.toByteArray()
	}
}
