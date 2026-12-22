package io.github.psd2live.targets.runtime

import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.compile.render.IrColors
import io.github.psd2live.format.compile.render.SoftwareRasterizer
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.model.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies triangle winding consistency between `RigIR`'s on-disk Cubism/mesher convention
 * (`(b - a) × (c - a) > 0` in canvas pixels, y down), [SoftwareRasterizer], and `.p2lrt`
 * runtime winding (`(b - a) × (c - a) < 0`, GPU CCW front faces, matching `Live2DCubismCore`'s
 * load-time triangle reversal).
 */
class P2lrtWindingParityTest {
	private fun solidPage(): TexturePage {
		val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
		for (y in 0 until 4) for (x in 0 until 4) image.setRGB(x, y, 0xFF3399EE.toInt())
		val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
		return TexturePage(4, 4, Bytes.of(bytes))
	}

	/**
	 * A quad at `[x0, x1] × [y0, y1]` in canvas space (y down).
	 * Vertices: 0=(x0,y0), 1=(x1,y0), 2=(x0,y1), 3=(x1,y1).
	 * Triangle `(0, 1, 2)` has `(b - a) × (c - a) = (x1 - x0)(y1 - y0) > 0` (RigIR front-facing);
	 * `(0, 2, 1)` has negative area (RigIR back-facing).
	 */
	private fun quadMesh(id: String, x0: Float, y0: Float, x1: Float, y1: Float, frontFacing: Boolean, culling: Boolean): Mesh =
		Mesh(
			id = id,
			name = id,
			parent = null,
			culling = culling,
			drawOrder = 500f,
			page = 0,
			geometry = MeshGeometry(
				positions = Floats.values(x0, y0, x1, y0, x0, y1, x1, y1),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
				indices = if (frontFacing) Ints.values(0, 1, 2, 1, 3, 2) else Ints.values(0, 2, 1, 1, 2, 3),
			),
			offsets = null,
		)

	@Test
	fun frontFacingCulledRigIrMeshDrawsInBothSoftwareRasterizerAndP2lrtRuntime() {
		val front = quadMesh("front", 2f, 2f, 14f, 14f, frontFacing = true, culling = true)
		val back = quadMesh("back", 18f, 2f, 30f, 14f, frontFacing = false, culling = true)
		val slice = SurfaceSlice(
			id = "front_slice",
			name = "front_slice",
			meshId = "front",
			indices = Ints.values(0, 1, 2, 1, 3, 2),
			culling = true,
			drawOrder = 510f,
			page = 0,
		)
		val ir = RigIR(
			canvas = Canvas(32f, 16f),
			parameters = emptyList(),
			meshes = listOf(front, back),
			surfaceSlices = listOf(slice),
			renderRoot = RenderGroup(null, 500, listOf(RenderMesh("front"), RenderMesh("back"), RenderMesh("front_slice"))),
			textures = Textures(pages = listOf(solidPage())),
		)

		val pose = PoseGeometry(
			positions = mapOf(
				"front" to front.geometry!!.positions.toArray(),
				"back" to back.geometry!!.positions.toArray(),
			),
			opacity = mapOf("front" to 1f, "back" to 1f, "front_slice" to 1f),
			drawOrder = mapOf("front" to 500f, "back" to 500f, "front_slice" to 510f),
		)
		val ref = SoftwareRasterizer(ir).render(pose, IrColors(ir).at(emptyMap()), FrameSpec(0f, 0f, 32f, 16f, 32, 16)).argb
		// Front-facing culled quad center (8, 8) must draw; back-facing culled quad center (24, 8) must be culled.
		assertEquals(0xFF3399EE.toInt(), ref[8 * 32 + 8], "RigIR front-facing culled mesh must render in SoftwareRasterizer")
		assertEquals(0, ref[8 * 32 + 24], "RigIR back-facing culled mesh must be culled in SoftwareRasterizer")

		val runtime = P2lRuntime.load() ?: return
		val lookup = SymbolLookup.libraryLookup(nativeRuntimeLibrary().toPath(), Arena.global())
		val linker = Linker.nativeLinker()
		val rigLoad = linker.downcallHandle(
			lookup.find("p2l_rig_load").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),
		)
		val rigFree = linker.downcallHandle(lookup.find("p2l_rig_free").orElseThrow(), FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
		val meshIndicesFn = linker.downcallHandle(
			lookup.find("p2l_mesh_indices").orElseThrow(),
			FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
		)

		for (version in listOf(1, 2)) {
			val versionIr = if (version == 1) {
				ir.copy(
					surfaceSlices = emptyList(),
					renderRoot = RenderGroup(null, 500, listOf(RenderMesh("front"), RenderMesh("back"))),
				)
			} else {
				ir
			}
			val bytes = P2lrt.write(versionIr, P2lrt.Options(version = version, advanced = false))
			// Check exact reversed triangle winding (a, b, c) -> (c, b, a) via C ABI.
			Arena.ofConfined().use { arena ->
				val data = arena.allocateFrom(ValueLayout.JAVA_BYTE, *bytes)
				val err = arena.allocate(256)
				val handle = rigLoad.invokeExact(data, bytes.size.toLong(), err, 256L) as MemorySegment
				assertTrue(handle != MemorySegment.NULL, "p2l_rig_load failed for v$version")
				try {
					val countOut = arena.allocate(ValueLayout.JAVA_INT)
					val ptr0 = meshIndicesFn.invokeExact(handle, 0, countOut) as MemorySegment
					val count0 = countOut.get(ValueLayout.JAVA_INT, 0)
					val idx0 = ptr0.reinterpret(count0.toLong() * 4L).toArray(ValueLayout.JAVA_INT)
					assertContentEquals(intArrayOf(2, 1, 0, 2, 3, 1), idx0, "v$version mesh 0 indices must reverse each triangle to GPU CCW")

					if (version == 2) {
						val ptrSlice = meshIndicesFn.invokeExact(handle, 2, countOut) as MemorySegment
						val countSlice = countOut.get(ValueLayout.JAVA_INT, 0)
						val idxSlice = ptrSlice.reinterpret(countSlice.toLong() * 4L).toArray(ValueLayout.JAVA_INT)
						assertContentEquals(intArrayOf(2, 1, 0, 2, 3, 1), idxSlice, "v2 surface slice indices must reverse each triangle to GPU CCW")
					}
				} finally {
					rigFree.invokeExact(handle)
				}
			}

			// Check rendered pixels match SoftwareRasterizer.
			runtime.load(bytes).use { rig ->
				rig.evaluate()
				val rgba = ByteArray(32 * 16 * 4)
				assertTrue(rig.render(rgba, 32, 16, straight = true))
				val frontOff = (8 * 32 + 8) * 4
				val backOff = (8 * 32 + 24) * 4
				assertEquals(0x33, rgba[frontOff].toInt() and 0xFF, "v$version front-facing culled mesh red channel")
				assertEquals(0x99, rgba[frontOff + 1].toInt() and 0xFF, "v$version front-facing culled mesh green channel")
				assertEquals(0xEE, rgba[frontOff + 2].toInt() and 0xFF, "v$version front-facing culled mesh blue channel")
				assertEquals(0xFF, rgba[frontOff + 3].toInt() and 0xFF, "v$version front-facing culled mesh alpha channel")
				assertEquals(0, rgba[backOff + 3].toInt() and 0xFF, "v$version back-facing culled mesh must be culled")
			}
		}
	}
}
