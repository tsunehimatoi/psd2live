/** Verifies lossless round-trip serialization of runtime extension specs through MerkleTreeV3. */
package io.github.psd2live.project

import io.github.psd2live.document.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals

class RuntimeExtensionsPersistenceTest {

	@Test
	fun runtimeExtensionSpecsAndMerkleTreeV3RoundTripLosslessly() {
		val collider = RigMeshCollider(
			meshId = "face",
			friction = 0.3f,
			margin = 1.5f,
			mode = 0,
			extendTop = 24f,
			stiffness = 0.65f,
			restitution = 0.25f,
			normalAngle = 135f,
			simIds = listOf("skirt"),
			openEdges = listOf(0, 2),
			inside = true,
		)
		val capsule = RigCollider(
			id = "torso_guard",
			capsule = true,
			deformerId = "spine_rot",
			ax = -12f,
			ay = -40f,
			bx = 12f,
			by = 40f,
			radiusA = 26f,
			radiusB = 30f,
			friction = 0.25f,
			mode = 1,
			stiffness = 0.8f,
			restitution = 0.1f,
			normalAngle = 95f,
			openArcStart = 15f,
			openArcSweep = 60f,
			inside = true,
			simIds = listOf("skirt", "coat"),
		)
		val surface = RigDynamicSurface("phone", "phone_screen", 0.05f, 0.05f, 0.95f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f)
		val graph = RigLogicGraphEdit(
			script = "param.AngleZ += smooth_damp(input.stroke_speed * 10.0, 0.15);",
			machines = listOf(
				RigLogicMachine(
					id = "main",
					initialState = "idle",
					states = listOf(
						RigLogicState("idle", clipId = "idle_clip", x = 10f, y = 20f),
						RigLogicState("happy", clipId = "happy_clip", onFinish = "idle", expressionId = "blush", x = 180f, y = 20f),
					),
				),
			),
			nodes = listOf(
				RigLogicNode("n1", "input", x = 24f, y = 40f, config = mapOf("name" to "stroke_speed")),
				RigLogicNode("n2", "write_param", x = 260f, y = 40f, muted = true, config = mapOf("param" to "AngleZ", "mode" to "add"), defaults = mapOf("value" to 0.5f)),
			),
			links = listOf(RigLogicLink("n1", "out", "n2", "value")),
		)

		assertEquals(collider, RuntimeExtensionSpecs.meshColliderFromJson(RuntimeExtensionSpecs.meshColliderToJson(collider)))
		assertEquals(capsule, RuntimeExtensionSpecs.colliderFromJson(RuntimeExtensionSpecs.colliderToJson(capsule)))
		assertEquals(surface, RuntimeExtensionSpecs.surfaceFromJson(RuntimeExtensionSpecs.surfaceToJson(surface)))
		assertEquals(graph, RuntimeExtensionSpecs.logicGraphFromJson(RuntimeExtensionSpecs.logicGraphToJson(graph)))

		// Verify MerkleTreeV3 write + read preserves all runtime extension rigEdits fields without loss.
		val snapshot = buildJsonObject {
			putJsonObject("rigEdits") {
				put("touchPolicies", buildJsonObject {
					put("eyebrow", TouchPolicy.PASSTHROUGH)
					put("hand", TouchPolicy.OCCLUDER)
				})
				putJsonArray("meshColliders") { add(RuntimeExtensionSpecs.meshColliderToJson(collider)) }
				putJsonArray("colliders") { add(RuntimeExtensionSpecs.colliderToJson(capsule)) }
				putJsonArray("dynamicSurfaces") { add(RuntimeExtensionSpecs.surfaceToJson(surface)) }
				put("logicGraph", RuntimeExtensionSpecs.logicGraphToJson(graph))
			}
		}
		val objectStore = InMemoryV3ObjectStore()
		val written = MerkleTreeV3.writeSnapshot(snapshot, objectStore)
		val assembled = MerkleTreeV3.readSnapshot(written.rootTreeHash, objectStore)
		val rigEdits = assembled.getValue("rigEdits").jsonObject
		assertEquals(TouchPolicy.PASSTHROUGH, rigEdits.getValue("touchPolicies").jsonObject.getValue("eyebrow").jsonPrimitive.int)
		assertEquals(TouchPolicy.OCCLUDER, rigEdits.getValue("touchPolicies").jsonObject.getValue("hand").jsonPrimitive.int)
		assertEquals(listOf(collider), rigEdits.getValue("meshColliders").jsonArray.map { RuntimeExtensionSpecs.meshColliderFromJson(it.jsonObject) })
		assertEquals(listOf(capsule), rigEdits.getValue("colliders").jsonArray.map { RuntimeExtensionSpecs.colliderFromJson(it.jsonObject) })
		assertEquals(listOf(surface), rigEdits.getValue("dynamicSurfaces").jsonArray.map { RuntimeExtensionSpecs.surfaceFromJson(it.jsonObject) })
		assertEquals(graph, RuntimeExtensionSpecs.logicGraphFromJson(rigEdits.getValue("logicGraph").jsonObject))
	}
}
