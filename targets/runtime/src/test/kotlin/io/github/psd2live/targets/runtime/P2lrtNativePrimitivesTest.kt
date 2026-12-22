package io.github.psd2live.targets.runtime

import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class P2lrtNativePrimitivesTest {

	@Test
	fun standardModeWritesNativeBoneInflSlcePhysV3WithZeroGlueOrSkinAndMatchesKotlinEval() {
		val pAngle = Parameter("Angle", "Angle", -90f, 90f, 0f)
		val pGate = Parameter("Gate", "Gate", 0f, 1f, 1f)
		val bone0 = Bone("B0", "Root", restX = 0f, restY = 0f, restAngle = 0f, length = 50f)
		val bone1 = Bone(
			id = "B1",
			name = "Elbow",
			parent = "B0",
			restX = 50f,
			restY = 0f,
			restAngle = 0f,
			length = 50f,
			pivot = KeyGrid(
				listOf(KeyAxis("Angle", Floats.values(-90f, 0f, 90f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), Pivot(50f, 0f, -90f, 1f)),
					KeyCell(Ints.of(intArrayOf(1)), Pivot(50f, 0f, 0f, 1f)),
					KeyCell(Ints.of(intArrayOf(2)), Pivot(50f, 0f, 90f, 1f)),
				),
			),
		)
		val mesh = Mesh(
			id = "M0",
			name = "Arm",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(50f, -10f, 50f, 10f, 100f, 0f),
				uvs = Floats.values(0f, 0f, 0f, 1f, 1f, 0.5f),
				indices = Ints.of(intArrayOf(0, 1, 2)),
			),
			offsets = null,
			drawOrder = 500f,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(0.5f, 0.5f, 0f), InfluenceBlendMode.SKIN_DQS),
				DeformInfluence(
					source = InfluenceSource.Bone("B1"),
					weights = Floats.values(0.5f, 0.5f, 1f),
					blendMode = InfluenceBlendMode.SKIN_DQS,
					intensity = 1f,
					intensityChannels = listOf(
						KeyGrid(
							listOf(KeyAxis("Gate", Floats.values(0f, 1f))),
							listOf(
								KeyCell(Ints.of(intArrayOf(0)), ChannelValue.Scalar(0f)),
								KeyCell(Ints.of(intArrayOf(1)), ChannelValue.Scalar(1f)),
							),
						),
					),
				),
			),
		)
		val slice = SurfaceSlice(
			id = "S0",
			name = "ArmOverlay",
			meshId = "M0",
			indices = Ints.of(intArrayOf(0, 1, 2)),
			drawOrder = 620f,
			opacity = 0.75f,
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pAngle, pGate),
			meshes = listOf(mesh),
			// Legacy glue present on IR must NOT be emitted in v2 standard mode.
			glues = listOf(Glue("legacy", "M0", "M0", listOf(GluePair(0, 1, 0.5f, 0.5f)))),
			physics = Physics(fps = 60f, gravityX = 0.1f, gravityY = -0.9f, windX = 0.2f, windY = 0f),
			bones = listOf(bone0, bone1),
			surfaceSlices = listOf(slice),
		).withDerivedRenderRoot()

		val bytes = P2lrt.write(ir, P2lrt.Options(version = 2, advanced = false))
		val chunks = readChunks(bytes)
		assertTrue(chunks["BONE"] == 2, "Expected core BONE v2 chunk, got $chunks")
		assertTrue(chunks["INFL"] == 1, "Expected core INFL v1 chunk, got $chunks")
		assertTrue(chunks["SLCE"] == 1, "Expected core SLCE v1 chunk, got $chunks")
		assertTrue(chunks["PHYS"] == 3, "Expected PHYS v3 chunk, got $chunks")
		assertFalse("GLUE" in chunks, "Standard mode must emit ZERO GLUE chunks, got $chunks")
		assertFalse("SKIN" in chunks, "Standard mode must emit ZERO SKIN chunks, got $chunks")

		val runtime = P2lRuntime.load() ?: return
		runtime.load(bytes).use { rig ->
			for (angle in listOf(-60f, 0f, 45f, 90f)) {
				rig.set(mapOf("Angle" to angle, "Gate" to 1f))
				rig.evaluate()
				val kotlinPose = IrDeformationEvaluator.evaluate(ir.copy(glues = emptyList()), mapOf("Angle" to angle, "Gate" to 1f))
				val kotlinVerts = kotlinPose.worldPositions.getValue("M0")
				val rustHost = rig.vertices(0)
				val rustSlice = rig.vertices(1)
				assertTrue(rustHost.size == kotlinVerts.size && rustSlice.size == kotlinVerts.size)
				for (i in 0 until kotlinVerts.size / 2) {
					val kx = kotlinVerts[i * 2]
					val ky = -kotlinVerts[i * 2 + 1]
					assertTrue(abs(rustHost[i * 2] - kx) < 1e-3f && abs(rustHost[i * 2 + 1] - ky) < 1e-3f,
						"Host parity mismatch at angle=$angle v=$i: rust=(${rustHost[i * 2]}, ${rustHost[i * 2 + 1]}) kotlin=($kx, $ky)")
					assertTrue(abs(rustSlice[i * 2] - kx) < 1e-3f && abs(rustSlice[i * 2 + 1] - ky) < 1e-3f,
						"Slice parity mismatch at angle=$angle v=$i")
				}
				assertTrue(abs(rig.drawOrder(1) - 620f) < 1e-4f)
				assertTrue(abs(rig.opacity(1) - 0.75f) < 1e-4f)
			}
		}
	}

	private fun readChunks(bytes: ByteArray): Map<String, Int> {
		val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		val chunkCount = buf.getInt(16)
		val out = LinkedHashMap<String, Int>()
		var offset = 32
		repeat(chunkCount) {
			val tag = String(bytes, offset, 4, Charsets.US_ASCII)
			val version = buf.getShort(offset + 4).toInt() and 0xFFFF
			out[tag] = version
			offset += 40
		}
		return out
	}
}
