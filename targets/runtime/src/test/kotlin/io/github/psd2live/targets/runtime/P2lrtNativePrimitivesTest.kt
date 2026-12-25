package io.github.psd2live.targets.runtime

import io.github.psd2live.format.compile.Feature
import io.github.psd2live.format.compile.Handling
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
				val kotlinPose = IrDeformationEvaluator.evaluate(ir, mapOf("Angle" to angle, "Gate" to 1f))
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

	@Test
	fun v1GuardsBoneParentsAndSurfaceSlicesAndReportsAllV1Losses() {
		val p = Parameter("P", "P", 0f, 1f, 0f)
		val bone = Bone("B0", "Bone0", restX = 10f, restY = 20f, restAngle = 0f, length = 30f)
		val defUnderBone = Deformer.Rotation(
			id = "R0", name = "Rot0", parent = "B0", part = null, baseAngle = 0f,
			pivot = KeyGrid.single(Pivot(0f, 0f, 0f, 1f)),
		)
		val meshUnderBone = Mesh(
			id = "M0", name = "Mesh0", parent = "B0",
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 20f, 0f, 20f, 20f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f),
				indices = Ints.values(0, 1, 2),
			),
			offsets = null,
			influences = listOf(DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(1f, 1f, 1f), InfluenceBlendMode.SKIN_DQS)),
			maskedBy = listOf("S0"),
		)
		val slice = SurfaceSlice(
			id = "S0", name = "Slice0", meshId = "M0",
			indices = Ints.values(0, 1, 2),
			userData = "slice-tag",
		)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(p),
			deformers = listOf(defUnderBone),
			bones = listOf(bone),
			parts = listOf(Part("Part0", "Part0", listOf(ChildRef.MeshRef("M0"), ChildRef.MeshRef("S0")))),
			rootChildren = listOf(ChildRef.PartRef("Part0")),
			meshes = listOf(meshUnderBone),
			surfaceSlices = listOf(slice),
			physics = Physics(fps = 60f, gravityX = 0.25f, gravityY = -1f, windX = 0f, windY = 0f),
		).withDerivedRenderRoot()

		val losses = P2lrt.version1Losses(ir)
		assertTrue(losses.any { it.objectId == "B0" && it.feature == Feature.BONES && it.handling == Handling.DROPPED }, "Expected bone loss: $losses")
		assertTrue(losses.any { it.objectId == "M0" && it.feature == Feature.SKINNING && it.handling == Handling.DROPPED }, "Expected influence loss: $losses")
		assertTrue(losses.any { it.objectId == "S0" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED }, "Expected surfaceSlice loss: $losses")
		assertTrue(losses.any { it.objectId == "*" && it.feature == Feature.PHYSICS && it.handling == Handling.DROPPED && "forces" in it.note }, "Expected physics forces loss: $losses")

		// v1 export must NOT emit out-of-range bone parent or surface slice indices, and must load cleanly in Rust.
		val v1Bytes = P2lrt.write(ir, P2lrt.Options(version = 1))
		val runtime = P2lRuntime.load() ?: return
		runtime.load(v1Bytes).use { rig ->
			rig.evaluate()
			assertEquals(1, rig.meshIds.size)
		}
	}

	@Test
	fun v2WritesSurfaceSliceUserDataLiftsLegacyGluesAndRoundTripsNativeBoneCollider() {
		val pMove = Parameter("Move", "Move", 0f, 1f, 0f)
		val pGate = Parameter("Gate", "Gate", 0f, 1f, 1f)
		val bone = Bone(
			id = "B0", name = "Bone0", restX = 10f, restY = 20f, restAngle = 0f, length = 30f,
			pivot = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(10f, 20f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(10f, 20f, 90f, 1f)),
				),
			),
		)
		val meshA = Mesh(
			id = "MA", name = "MeshA", parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 20f, 0f, 20f, 20f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f),
				indices = Ints.values(0, 1, 2),
			),
			offsets = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(40f, 0f, 40f, 0f, 40f, 0f))),
				),
			),
			userData = "host-meta",
		)
		val meshB = Mesh(
			id = "MB", name = "MeshB", parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 20f, 0f, 20f, 20f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f),
				indices = Ints.values(0, 1, 2),
			),
			offsets = null,
		)
		val slice = SurfaceSlice(
			id = "S0", name = "Slice0", meshId = "MA",
			indices = Ints.values(0, 1, 2),
			userData = "slice-meta",
		)
		val glue = Glue(
			id = "G0",
			meshA = "MA",
			meshB = "MB",
			pairs = listOf(GluePair(0, 0, 0.5f, 0.5f)),
			channels = mapOf(
				Channel.GLUE_INTENSITY to KeyGrid(
					listOf(KeyAxis("Gate", Floats.values(0f, 1f))),
					listOf(
						KeyCell(Ints.values(0), ChannelValue.Scalar(0f)),
						KeyCell(Ints.values(1), ChannelValue.Scalar(1f)),
					),
				),
			),
			intensity = 1f,
		)
		val collider = ColliderIR(
			id = "bone_coll",
			capsule = false,
			deformer = "B0",
			ax = 20f, ay = 0f, bx = 20f, by = 0f,
			radiusA = 10f, radiusB = 10f,
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pMove, pGate),
			bones = listOf(bone),
			meshes = listOf(meshA, meshB),
			surfaceSlices = listOf(slice),
			glues = listOf(glue),
			advanced = AdvancedIR(colliders = listOf(collider)),
		).withDerivedRenderRoot()

		val bytes = P2lrt.write(ir, P2lrt.Options(version = 2, advanced = true))
		val chunks = readChunks(bytes)
		assertFalse("GLUE" in chunks, "v2 must lift glues into INFL and emit zero GLUE chunks")
		assertTrue("INFL" in chunks, "Expected lifted INFL chunk for unlifted ir.glues")
		assertTrue("UDAT" in chunks, "Expected UDAT chunk for host + slice userData")
		assertTrue("COLL" in chunks, "Expected COLL chunk for native-bone collider")
		assertTrue("BONE" in chunks && chunks["BONE"] == 2)

		// Verify UDAT contains 2 entries (host mesh 0 + slice drawable 2).
		val udatBuf = ByteBuffer.wrap(readChunkData(bytes, "UDAT")).order(ByteOrder.LITTLE_ENDIAN)
		assertEquals(2, udatBuf.getInt(0))

		// Round-trip through native Rust runtime: native-bone COLL loads cleanly & lifted glue matches Kotlin eval.
		val runtime = P2lRuntime.load() ?: return
		runtime.load(bytes).use { rig ->
			for ((mv, gate) in listOf(0f to 1f, 1f to 0f, 1f to 0.5f, 1f to 1f)) {
				rig.set(mapOf("Move" to mv, "Gate" to gate))
				rig.evaluate()
				val expected = IrDeformationEvaluator.evaluate(ir, mapOf("Move" to mv, "Gate" to gate))
				for ((idx, id) in listOf(0 to "MA", 1 to "MB")) {
					val kVerts = expected.worldPositions.getValue(id)
					val rVerts = rig.vertices(idx)
					assertEquals(kVerts.size, rVerts.size)
					for (v in 0 until kVerts.size / 2) {
						val kx = kVerts[v * 2]
						val ky = -kVerts[v * 2 + 1]
						assertTrue(
							abs(rVerts[v * 2] - kx) < 1e-3f && abs(rVerts[v * 2 + 1] - ky) < 1e-3f,
							"Lifted glue mismatch on $id at move=$mv gate=$gate v=$v: rust=(${rVerts[v * 2]}, ${rVerts[v * 2 + 1]}) kotlin=($kx, $ky)",
						)
					}
				}
			}
		}
	}

	@Test
	fun chainedDynamicGlueLiftingFailsFastAtTermCapInsteadOfExponentialBlowup() {
		val params = (0 until 12).map { i -> Parameter("Gate$i", "Gate$i", 0f, 1f, 0f) }
		val geo = MeshGeometry(
			positions = Floats.values(0f, 0f, 20f, 0f, 20f, 20f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		val meshA = Mesh("MA", "MeshA", null, geometry = geo, offsets = null)
		val meshB = Mesh("MB", "MeshB", null, geometry = geo, offsets = null)
		val glues = params.mapIndexed { i, p ->
			Glue(
				id = "DynGlue$i",
				meshA = "MA",
				meshB = "MB",
				pairs = listOf(GluePair(0, 0, 0.5f, 0.5f)),
				channels = mapOf(
					Channel.GLUE_INTENSITY to KeyGrid(
						listOf(KeyAxis(p.id, Floats.values(0f, 1f))),
						listOf(
							KeyCell(Ints.values(0), ChannelValue.Scalar(0f)),
							KeyCell(Ints.values(1), ChannelValue.Scalar(1f)),
						),
					),
				),
				intensity = 1f,
			)
		}
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = params,
			meshes = listOf(meshA, meshB),
			glues = glues,
		).withDerivedRenderRoot()

		val ex = assertFailsWith<IllegalStateException> {
			P2lrt.liftLegacyGlues(ir)
		}
		assertTrue(
			P2lrt.MAX_LEGACY_LIFT_TERMS_PER_VERTEX.toString() in ex.message.orEmpty() && "MA" in ex.message.orEmpty(),
			"Expected clear term-cap diagnostic naming cap and mesh, got: ${ex.message}",
		)
	}

	@Test
	fun colliderFilteringKeepsStandaloneCollidersWithHashAndDropsOrphanedSimulationColliders() {
		val geo = MeshGeometry(
			positions = Floats.values(0f, 0f, 20f, 0f, 20f, 20f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		fun minimalSim(id: String, targetMesh: String, colliders: List<String>) = SimulationIR(
			id = id,
			fps = 60f,
			substeps = 2,
			gravityX = 0f,
			gravityY = -1f,
			windX = 0f,
			windY = 0f,
			pinCompliance = 0f,
			targets = listOf(SimTarget(targetMesh, 3)),
			particles = SimParticles(
				invMass = Floats.values(0f, 1f, 1f),
				damping = Floats.values(0.9f, 0.9f, 0.9f),
				windFactor = Floats.values(1f, 1f, 1f),
				pinWeight = Floats.values(1f, 0f, 0f),
				goalCompliance = Floats.values(0f, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
				goalOffsetX = Floats.values(0f, 0f, 0f),
				goalOffsetY = Floats.values(0f, 0f, 0f),
				anchorMesh = listOf("", "", ""),
				anchorVertex = Ints.values(0, 0, 0),
			),
			stretch = SimStretch(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			triangles = SimTriangles(Ints.Empty, Ints.Empty, Ints.Empty, Floats.Empty),
			bends = SimBends(Ints.Empty, Ints.Empty, Floats.Empty),
			welds = SimWelds(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			longRange = SimLongRange(Ints.Empty, Ints.Empty, Floats.Empty),
			parameters = emptyList(),
			physicsGroups = emptyList(),
			statics = emptyList(),
			colliders = colliders,
		)

		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = emptyList(),
			meshes = listOf(Mesh("M_live", "Live", null, geometry = geo, offsets = null)),
			advanced = AdvancedIR(
				simulations = listOf(
					minimalSim("SimKeep", "M_live", listOf("SimKeep#0")),
					minimalSim("SimDrop", "M_missing", listOf("SimDrop#0", "SimDropPlain")),
				),
				colliders = listOf(
					ColliderIR("SimKeep#0", capsule = false, radiusA = 5f),
					ColliderIR("SimDrop#0", capsule = false, radiusA = 5f),
					ColliderIR("SimDropPlain", capsule = false, radiusA = 5f),
					ColliderIR("collar#1", capsule = false, radiusA = 5f),
				),
			),
		).withDerivedRenderRoot()

		val bytes = P2lrt.write(ir, P2lrt.Options(version = 2, advanced = true))
		val strs = readStringTable(bytes)
		val coll = readChunkData(bytes, "COLL")
		// Extension header: u16 feature, u16 hooks, 5 * u32 counts (all 0 for COLL) = 24 bytes, then u32 colliderCount.
		val collBuf = ByteBuffer.wrap(coll).order(ByteOrder.LITTLE_ENDIAN)
		val colliderCount = collBuf.getInt(24)
		assertEquals(2, colliderCount, "Expected SimKeep#0 and standalone collar#1 only")
		assertTrue("SimKeep#0" in strs, "Expected surviving simulation collider SimKeep#0")
		assertTrue("collar#1" in strs, "Expected standalone collider containing '#' to be preserved")
		assertFalse("SimDrop#0" in strs, "Orphaned simulation collider SimDrop#0 must be dropped")
		assertFalse("SimDropPlain" in strs, "Orphaned simulation collider without '#' must also be dropped")
	}

	private fun readStringTable(bytes: ByteArray): List<String> {
		val data = readChunkData(bytes, "STRS")
		val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
		val count = buf.getInt(0)
		val offsets = IntArray(count + 1) { i -> buf.getInt(4 + i * 4) }
		val base = 4 + (count + 1) * 4
		return List(count) { i -> String(data, base + offsets[i], offsets[i + 1] - offsets[i], Charsets.UTF_8) }
	}

	private fun readChunkData(bytes: ByteArray, wantedTag: String): ByteArray {
		val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		val chunkCount = buf.getInt(16)
		var offset = 32
		repeat(chunkCount) {
			val tag = String(bytes, offset, 4, Charsets.US_ASCII)
			if (tag == wantedTag) {
				val dataOffset = buf.getLong(offset + 8).toInt()
				val dataLen = buf.getLong(offset + 16).toInt()
				return bytes.copyOfRange(dataOffset, dataOffset + dataLen)
			}
			offset += 40
		}
		error("Chunk $wantedTag not found")
	}
}
