package io.github.psd2live.targets.runtime

import io.github.psd2live.format.model.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertTrue

class P2lrtExtensionsRoundTripTest {

	@Test
	fun encodesOptionalTouchGraphMeshColliderAndSurfaceChunks() {
		val geomFace = MeshGeometry(
			positions = Floats.of(floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)),
			uvs = Floats.of(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)),
			indices = Ints.of(intArrayOf(0, 1, 2, 0, 2, 3)),
		)
		val geomPhone = MeshGeometry(
			positions = Floats.of(floatArrayOf(10f, 10f, 60f, 10f, 60f, 90f, 10f, 90f)),
			uvs = Floats.of(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)),
			indices = Ints.of(intArrayOf(0, 1, 2, 0, 2, 3)),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("AngleZ", "AngleZ", -30f, 30f, 0f)),
			meshes = listOf(
				Mesh(id = "face", name = "Face", parent = null, geometry = geomFace, offsets = null, drawOrder = 10f),
				Mesh(id = "phone_screen", name = "PhoneScreen", parent = null, geometry = geomPhone, offsets = null, drawOrder = 20f),
			),
			advanced = AdvancedIR(
				hitAreas = listOf(HitAreaIR("HitAreaFace", "Face", listOf("face"))),
				touchPolicies = mapOf("phone_screen" to 2),
				meshColliders = listOf(MeshColliderIR("face", friction = 0.25f, margin = 1.5f)),
				dynamicSurfaces = listOf(DynamicSurfaceIR("phone", "phone_screen", 0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)),
				logicGraph = LogicGraphIR(
					registerCount = 4,
					stateSlots = 0,
					inputs = listOf(GraphInputIR("stroke_speed", 0f)),
					ops = listOf(
						GraphOpIR.ReadInput(0, 0),
						GraphOpIR.Const(1, 10f),
						GraphOpIR.Mul(0, 1, 2),
						GraphOpIR.Const(3, 1f),
						GraphOpIR.WriteParam("AngleZ", 2, 3, GraphWriteMode.ADD),
					),
					machines = listOf(
						StateMachineIR(
							id = "main",
							initialState = "idle",
							states = listOf(SmStateIR("idle"), SmStateIR("happy")),
							transitions = listOf(SmTransitionIR(from = "idle", to = "happy", condReg = 0, priority = 5)),
						),
					),
				),
			),
		)

		val bytes = P2lrt.write(ir)
		val tags = readChunkTags(bytes)
		assertTrue("HITA" in tags, "Expected HITA chunk, got $tags")
		assertTrue("TOCH" in tags, "Expected TOCH chunk, got $tags")
		assertTrue("GRPH" in tags, "Expected GRPH chunk, got $tags")
		assertTrue("MCOL" in tags, "Expected MCOL chunk, got $tags")
		assertTrue("SURF" in tags, "Expected SURF chunk, got $tags")
	}

	private fun readChunkTags(bytes: ByteArray): Set<String> {
		val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		val chunkCount = buf.getInt(16)
		val tags = LinkedHashSet<String>()
		var offset = 32
		repeat(chunkCount) {
			tags += String(bytes, offset, 4, Charsets.US_ASCII)
			offset += 40
		}
		return tags
	}
}
