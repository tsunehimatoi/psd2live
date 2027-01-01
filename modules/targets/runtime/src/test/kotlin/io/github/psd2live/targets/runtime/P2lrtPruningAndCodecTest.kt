/**
 * Verifies .p2lrt chunk pruning, sparse zero-delta offset omission, and F16/UNORM16 compact float encoding.
 */
package io.github.psd2live.targets.runtime

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class P2lrtPruningAndCodecTest {
	private fun quad(x0: Float = 0f, y0: Float = 0f, size: Float = 100f) = MeshGeometry(
		positions = Floats.values(x0, y0, x0 + size, y0, x0 + size, y0 + size, x0, y0 + size),
		uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
		indices = Ints.values(0, 1, 2, 0, 2, 3),
	)

	@Test fun gatesMcolAndWallUnderAdvancedOption() {
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = emptyList(),
			meshes = listOf(Mesh("face", "Face", null, geometry = quad(), offsets = null)),
			renderRoot = RenderGroup(null, 500, listOf(RenderMesh("face"))),
			advanced = AdvancedIR(
				meshColliders = listOf(MeshColliderIR(mesh = "face")),
				wallColliders = listOf(WallColliderIR(id = "wall", mesh = "face", points = Floats.values(0f, 0f, 10f, 0f))),
			),
		)

		val withAdv = readChunks(P2lrt.write(ir, P2lrt.Options(advanced = true)))
		val withoutAdv = readChunks(P2lrt.write(ir, P2lrt.Options(advanced = false)))
		assertTrue("MCOL" in withAdv, "MCOL should be emitted when advanced=true")
		assertTrue("WALL" in withAdv, "WALL should be emitted when advanced=true")
		assertFalse("MCOL" in withoutAdv, "MCOL must be omitted when advanced=false")
		assertFalse("WALL" in withoutAdv, "WALL must be omitted when advanced=false")
	}

	@Test fun skipsEmptyCextRoleAndPguiRecordsAndChunks() {
		val pLive = Parameter("ParamLive", "Live", -1f, 1f, 0f)
		val partLive = Part("PartLive", "Live", listOf(ChildRef.MeshRef("m")))
		val irAllEmpty = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = listOf(pLive),
			parameterRoles = listOf(ParameterRole("EyeBlink", listOf("ParamMissing"))),
			parameterTree = listOf(
				ParameterNode.Group("g_outer", "Outer", true, listOf(
					ParameterNode.Group("g_inner", "Inner", true, listOf(ParameterNode.Param("ParamMissing"))),
				)),
			),
			parts = listOf(partLive),
			rootChildren = listOf(ChildRef.PartRef("PartLive")),
			meshes = listOf(Mesh("m", "M", null, geometry = quad(), offsets = null)),
			renderRoot = RenderGroup(null, 500, listOf(RenderMesh("m"))),
			clips = listOf(
				Clip(
					id = "c_empty_ext", name = "EmptyExt", group = "Idle", file = "c", duration = 1f, fps = 30f, loop = false,
					curves = listOf(Curve("ParamMissing", 0f, 0f, emptyList(), fadeIn = 0.2f)),
					targetCurves = listOf(TargetCurve(CurveTarget.PartOpacity("PartPruned"), 0f, 1f, emptyList())),
				),
			),
		)
		val emptyChunks = readChunks(P2lrt.write(irAllEmpty))
		assertFalse("CEXT" in emptyChunks, "CEXT must be omitted when all clip extras filter out")
		assertFalse("ROLE" in emptyChunks, "ROLE must be omitted when all roles filter out")
		assertFalse("PGUI" in emptyChunks, "PGUI must be omitted when all parameter groups prune empty")

		// Now add one valid entry alongside pruned ones and verify counts in emitted chunks.
		val irMixed = irAllEmpty.copy(
			parameterRoles = listOf(
				ParameterRole("EmptyRole", listOf("ParamMissing")),
				ParameterRole("EyeBlink", listOf("ParamMissing", "ParamLive")),
			),
			parameterTree = listOf(
				ParameterNode.Group("g_empty", "Empty", true, listOf(ParameterNode.Param("ParamMissing"))),
				ParameterNode.Group("g_valid", "Valid", true, listOf(ParameterNode.Param("ParamMissing"), ParameterNode.Param("ParamLive"))),
			),
			clips = irAllEmpty.clips + Clip(
				id = "c_valid_ext", name = "ValidExt", group = "Idle", file = "c2", duration = 1f, fps = 30f, loop = false,
				curves = listOf(Curve("ParamLive", 0f, 0f, emptyList(), fadeIn = 0.25f)),
			),
		)
		val mixedBytes = P2lrt.write(irMixed)
		val mixedChunks = readChunks(mixedBytes)
		assertEquals(1, ByteBuffer.wrap(mixedChunks.getValue("CEXT")).order(ByteOrder.LITTLE_ENDIAN).getInt(0))
		assertEquals(1, ByteBuffer.wrap(mixedChunks.getValue("ROLE")).order(ByteOrder.LITTLE_ENDIAN).getInt(0))
		val pguiBuf = ByteBuffer.wrap(mixedChunks.getValue("PGUI")).order(ByteOrder.LITTLE_ENDIAN)
		assertEquals(0, pguiBuf.getInt(0)) // snaps
		assertEquals(0, pguiBuf.getInt(4)) // joysticks
		assertEquals(2, pguiBuf.getInt(8)) // 1 group + 1 param (empty group dropped)

		P2lRuntime.load()?.load(mixedBytes)?.use { rig ->
			rig.evaluate()
		}
	}

	@Test fun omitsZeroDeltaMeshOffsetCellsWhilePreservingGridInRangeAndParity() {
		val pX = Parameter("PX", "PX", -1f, 1f, 0f)
		val pY = Parameter("PY", "PY", -1f, 1f, 0f)
		val zeroDeltas = MeshOffsets(Floats.wrap(FloatArray(8)))
		val movedDeltas = MeshOffsets(Floats.values(10f, -4f, 12f, -4f, 12f, 6f, 10f, 6f))
		val sparseGrid = KeyGrid(
			axes = listOf(KeyAxis("PX", Floats.values(-1f, 0f, 1f)), KeyAxis("PY", Floats.values(-1f, 0f, 1f))),
			cells = buildList {
				for (xi in 0..2) {
					for (yi in 0..2) {
						val form = if (xi == 2 && yi == 2) movedDeltas else zeroDeltas
						add(KeyCell(Ints.values(xi, yi), form))
					}
				}
			},
		)
		// Visibility-gating mesh whose offsets are all-zero on [0.5, 1.0]: must remain inactive at PX=0.0, active at PX=0.75.
		val gatedGrid = KeyGrid(
			axes = listOf(KeyAxis("PX", Floats.values(0.5f, 1f))),
			cells = listOf(
				KeyCell(Ints.values(0), zeroDeltas),
				KeyCell(Ints.values(1), zeroDeltas),
			),
		)
		val warp = Deformer.Warp(
			id = "w0", name = "W0", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
			lattice = KeyGrid(
				axes = listOf(KeyAxis("PX", Floats.values(-1f, 1f))),
				cells = listOf(
					KeyCell(Ints.values(0), LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
					KeyCell(Ints.values(1), LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pX, pY),
			deformers = listOf(warp),
			meshes = listOf(
				Mesh("m_sparse", "Sparse", null, geometry = quad(), offsets = sparseGrid),
				Mesh("m_gated", "Gated", null, geometry = quad(), offsets = gatedGrid),
			),
		).withDerivedRenderRoot()

		val denseRef = RigIR(
			canvas = ir.canvas,
			parameters = ir.parameters,
			deformers = ir.deformers,
			meshes = listOf(
				Mesh(
					"m_sparse", "Sparse", null, geometry = quad(),
					offsets = sparseGrid.copy(cells = sparseGrid.cells.map { it.copy(form = movedDeltas) }),
				),
				Mesh("m_gated", "Gated", null, geometry = quad(), offsets = gatedGrid),
			),
		).withDerivedRenderRoot()

		val sparseBytes = P2lrt.write(ir)
		val denseBytes = P2lrt.write(denseRef)
		assertTrue(sparseBytes.size < denseBytes.size, "Sparse zero-delta mesh (${sparseBytes.size}) should be smaller than dense (${denseBytes.size})")

		// Inspect MESH chunk binary layout directly so JVM-only test runs verify sparse cell counts & sentinel preservation.
		val meshChunk = readChunks(sparseBytes).getValue("MESH")
		val meshReader = ChunkReader(meshChunk)
		assertEquals(2, meshReader.u32()) // 2 meshes
		val m0 = meshReader.readMeshSummary()
		val m1 = meshReader.readMeshSummary()
		assertEquals(2, m0.offsetAxisCount)
		assertEquals(1, m0.offsetCellCount, "Expected 8 zero-delta cells dropped, leaving 1 non-zero cell")
		assertEquals(8, m0.offsetCellDeltaLengths.single())
		assertEquals(1, m1.offsetAxisCount, "Expected visibility-gating axis preserved")
		assertEquals(1, m1.offsetCellCount, "Expected 1 empty-delta sentinel cell for Grid::new")
		assertEquals(0, m1.offsetCellDeltaLengths.single(), "Sentinel cell must have 0-length deltas")

		val runtime = P2lRuntime.load() ?: return
		runtime.load(sparseBytes).use { rig ->
			for ((x, y) in listOf(-1f to -1f, 0f to 0f, 0.5f to 0.5f, 1f to 1f, 0.75f to 0f)) {
				rig.set(mapOf("PX" to x, "PY" to y))
				rig.evaluate()
				val expected = IrDeformationEvaluator.evaluate(ir, mapOf("PX" to x, "PY" to y))
				val expectedVerts = expected.worldPositions.getValue("m_sparse")
				val actualVerts = rig.vertices(0)
				assertEquals(expectedVerts.size, actualVerts.size)
				for (i in 0 until expectedVerts.size / 2) {
					assertTrue(abs(actualVerts[i * 2] - expectedVerts[i * 2]) < 1e-4f)
					assertTrue(abs(actualVerts[i * 2 + 1] - (-expectedVerts[i * 2 + 1])) < 1e-4f)
				}
				val expectedGatedOpacity = if (x >= 0.5f - 1e-4f) 1f else 0f
				assertEquals(expectedGatedOpacity, rig.opacity(1), "grid_in_range visibility gating mismatch at PX=$x")
			}
		}
	}

	@Test fun encodesF16AndUnorm16CompactFloatsWithAutomaticF32Fallback() {
		val p = Parameter("P", "P", 0f, 1f, 0f)
		val warp = Deformer.Warp(
			id = "w0", name = "W0", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
			lattice = KeyGrid(
				axes = listOf(KeyAxis("P", Floats.values(0f, 1f))),
				cells = listOf(
					KeyCell(Ints.values(0), LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
					KeyCell(Ints.values(1), LatticePoints(Floats.values(10f, 5f, 110f, 5f, 10f, 105f, 110f, 105f))),
				),
			),
		)
		val inRangeMesh = Mesh(
			id = "m_compact", name = "Compact", parent = "w0",
			geometry = MeshGeometry(
				positions = Floats.values(0.1f, 0.2f, 0.9f, 0.2f, 0.9f, 0.8f, 0.1f, 0.8f),
				uvs = Floats.values(0f, 0f, 0.5f, 0f, 1f, 1f, 0f, 0.75f),
				indices = Ints.values(0, 1, 2, 0, 2, 3),
			),
			offsets = KeyGrid(
				axes = listOf(KeyAxis("P", Floats.values(0f, 1f))),
				cells = listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(0.05f, -0.05f, 0.05f, -0.05f, 0.05f, 0.05f, -0.05f, 0.05f))),
				),
			),
		)
		// Out-of-range positions (> 65504f) and out-of-range UVs (> 1f) must fall back to F32 safely.
		val fallbackMesh = Mesh(
			id = "m_fallback", name = "Fallback", parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 70000f, 0f, 70000f, 10f),
				uvs = Floats.values(-0.25f, 0f, 1.5f, 0f, 1.5f, 1f),
				indices = Ints.values(0, 1, 2),
			),
			offsets = null,
		)
		val slice = SurfaceSlice(
			id = "s0", name = "Slice", meshId = "m_compact",
			indices = Ints.values(0, 1, 2),
			uvs = Floats.values(0f, 0f, 0.5f, 0f, 1f, 1f, 0f, 0.75f),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(p),
			deformers = listOf(warp),
			meshes = listOf(inRangeMesh, fallbackMesh),
			surfaceSlices = listOf(slice),
		).withDerivedRenderRoot()

		val f32Bytes = P2lrt.write(ir, P2lrt.Options(compactFloats = false))
		val compactBytes = P2lrt.write(ir, P2lrt.Options(compactFloats = true))
		val f32Chunks = readChunks(f32Bytes)
		val compactChunks = readChunks(compactBytes)

		assertTrue(compactChunks.getValue("MESH").size < f32Chunks.getValue("MESH").size, "Compact MESH should shrink")
		assertTrue(compactChunks.getValue("DEFM").size < f32Chunks.getValue("DEFM").size, "Compact DEFM should shrink")
		assertTrue(compactChunks.getValue("SLCE").size < f32Chunks.getValue("SLCE").size, "Compact SLCE should shrink")

		// Verify exact array codecs and decoded values in JVM matching runtime/src/container.rs::f16_to_f32 and rig.rs unorm16.
		val f32MeshReader = ChunkReader(f32Chunks.getValue("MESH"))
		assertEquals(2, f32MeshReader.u32())
		val f32M0 = f32MeshReader.readMeshSummary()
		val f32M1 = f32MeshReader.readMeshSummary()
		assertEquals(0, f32M0.posCodec); assertEquals(0, f32M0.uvCodec)
		assertEquals(0, f32M1.posCodec); assertEquals(0, f32M1.uvCodec)

		val cmpMeshReader = ChunkReader(compactChunks.getValue("MESH"))
		assertEquals(2, cmpMeshReader.u32())
		val cmpM0 = cmpMeshReader.readMeshSummary()
		val cmpM1 = cmpMeshReader.readMeshSummary()
		assertEquals(1, cmpM0.posCodec, "In-range mesh positions should use F16 (codec=1)")
		assertEquals(2, cmpM0.uvCodec, "In-range mesh UVs should use UNORM16 (codec=2)")
		assertEquals(listOf(1), cmpM0.offsetCellCodecs, "In-range mesh offset deltas should use F16 (codec=1)")
		assertEquals(0, cmpM1.posCodec, "Out-of-range positions (>65504) must fall back to F32 (codec=0)")
		assertEquals(0, cmpM1.uvCodec, "Out-of-range UVs outside [0,1] must fall back to F32 (codec=0)")
		for (i in f32M0.positions.indices) {
			assertTrue(abs(f32M0.positions[i] - cmpM0.positions[i]) < 1e-3f)
		}
		for (i in f32M0.uvs.indices) {
			assertTrue(abs(f32M0.uvs[i] - cmpM0.uvs[i]) < 1e-4f)
		}
		for (i in f32M1.positions.indices) {
			assertEquals(f32M1.positions[i], cmpM1.positions[i])
		}

		// Verify P2lrtTarget flag forwarding.
		assertTrue(P2lrtTarget.settings.any { it.key == "compact_floats" })
		val exported = mutableMapOf<String, ByteArray>()
		Compiler.export(P2lrtTarget, ir, ExportOptions("rig", settings = mapOf("compact_floats" to "true"))) { path, b ->
			exported[path] = b
		}
		assertEquals(compactBytes.size, exported.getValue("rig.p2lrt").size)

		// Verify native runtime decodes F16, UNORM16, and F32 fallback identically within f16 precision.
		val runtime = P2lRuntime.load() ?: return
		runtime.load(f32Bytes).use { f32Rig ->
			runtime.load(compactBytes).use { compactRig ->
				for (pv in listOf(0f, 0.5f, 1f)) {
					f32Rig.set(mapOf("P" to pv))
					compactRig.set(mapOf("P" to pv))
					f32Rig.evaluate()
					compactRig.evaluate()
					val vRef = f32Rig.vertices(0)
					val vCmp = compactRig.vertices(0)
					assertEquals(vRef.size, vCmp.size)
					for (i in vRef.indices) {
						assertTrue(abs(vRef[i] - vCmp[i]) < 0.25f, "Compact mesh vertex mismatch at P=$pv i=$i: ${vRef[i]} vs ${vCmp[i]}")
					}
					val fbRef = f32Rig.vertices(1)
					val fbCmp = compactRig.vertices(1)
					for (i in fbRef.indices) {
						assertEquals(fbRef[i], fbCmp[i], "Out-of-range F32 fallback vertex must be bit-exact")
					}
				}
			}
		}
	}

	private fun readChunks(bytes: ByteArray): Map<String, ByteArray> {
		val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		val chunkCount = buf.getInt(16)
		val chunks = LinkedHashMap<String, ByteArray>()
		var offset = 32
		repeat(chunkCount) {
			val tag = String(bytes, offset, 4, Charsets.US_ASCII)
			val dataOffset = buf.getLong(offset + 8).toInt()
			val dataLen = buf.getLong(offset + 16).toInt()
			chunks[tag] = bytes.copyOfRange(dataOffset, dataOffset + dataLen)
			offset += 40
		}
		return chunks
	}

	private data class MeshSummary(
		val posCodec: Int,
		val uvCodec: Int,
		val positions: FloatArray,
		val uvs: FloatArray,
		val offsetAxisCount: Int,
		val offsetCellCount: Int,
		val offsetCellCodecs: List<Int>,
		val offsetCellDeltaLengths: List<Int>,
	)

	private class ChunkReader(private val bytes: ByteArray) {
		private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		private var at = 0

		fun u8(): Int = bytes[at++].toInt() and 0xFF
		fun u16(): Int { val v = buf.getShort(at).toInt() and 0xFFFF; at += 2; return v }
		fun u32(): Int { val v = buf.getInt(at); at += 4; return v }
		fun f32(): Float { val v = buf.getFloat(at); at += 4; return v }

		private fun arrayHeader(): Pair<Int, Int> {
			while (at % 4 != 0) { assertEquals(0, u8(), "Non-zero array padding") }
			val codec = u8()
			at += 3
			val count = u32()
			return codec to count
		}

		fun floats(): Pair<Int, FloatArray> {
			val (codec, n) = arrayHeader()
			val out = FloatArray(n) {
				when (codec) {
					0 -> f32()
					1 -> f16ToF32(u16())
					2 -> u16().toFloat() / 65535f
					else -> error("Unexpected float codec $codec")
				}
			}
			return codec to out
		}

		fun skipIndices() {
			val (codec, n) = arrayHeader()
			at += n * if (codec == 16) 2 else 4
		}

		fun readMeshSummary(): MeshSummary {
			u32(); u32(); u32() // id, name, parent
			u8(); u8() // blend, alphaBlend
			val maskCount = u32()
			at += maskCount * 4
			val flags = u8()
			u32() // page
			var posCodec = -1; var uvCodec = -1
			var positions = FloatArray(0); var uvs = FloatArray(0)
			if (flags and 8 != 0) {
				val p = floats(); posCodec = p.first; positions = p.second
				val u = floats(); uvCodec = u.first; uvs = u.second
				skipIndices()
			}
			val axisCount = u16()
			var cellCount = 0
			val cellCodecs = mutableListOf<Int>()
			val cellLengths = mutableListOf<Int>()
			if (axisCount != 0xFFFF) {
				repeat(axisCount) { u32(); floats() }
				cellCount = u32()
				repeat(cellCount) {
					at += axisCount * 2
					val (c, arr) = floats()
					cellCodecs += c
					cellLengths += arr.size
				}
			}
			// channels
			val chCount = u8()
			require(chCount == 0)
			at += 4 + 4 + 12 + 12 // drawOrder, opacity, multiply, screen
			val shapeCount = u16()
			require(shapeCount == 0)
			return MeshSummary(posCodec, uvCodec, positions, uvs, if (axisCount == 0xFFFF) -1 else axisCount, cellCount, cellCodecs, cellLengths)
		}

		/** Exact mirror of runtime/src/container.rs::f16_to_f32 for JVM verification. */
		private fun f16ToF32(h: Int): Float {
			val sign = (h and 0x8000) shl 16
			val exponent = (h ushr 10) and 0x1F
			val mantissa = h and 0x3FF
			val bits = when {
				exponent == 0 && mantissa == 0 -> sign
				exponent == 0 -> {
					var e = 113
					var m = mantissa
					while (m and 0x400 == 0) { m = m shl 1; e -= 1 }
					sign or (e shl 23) or ((m and 0x3FF) shl 13)
				}
				exponent == 0x1F -> sign or 0x7F80_0000 or (mantissa shl 13)
				else -> sign or ((exponent + 112) shl 23) or (mantissa shl 13)
			}
			return Float.fromBits(bits)
		}
	}
}
