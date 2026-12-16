package io.github.psd2live.project

import io.github.psd2live.document.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class RuntimeExtensionsPersistenceTest {

	@Test
	fun runtimeExtensionSpecsAndProjectFormatV2RoundTripLosslessly() {
		val collider = RigMeshCollider("face", friction = 0.3f, margin = 1.5f)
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
		)

		assertEquals(collider, RuntimeExtensionSpecs.meshColliderFromJson(RuntimeExtensionSpecs.meshColliderToJson(collider)))
		assertEquals(surface, RuntimeExtensionSpecs.surfaceFromJson(RuntimeExtensionSpecs.surfaceToJson(surface)))
		assertEquals(graph, RuntimeExtensionSpecs.logicGraphFromJson(RuntimeExtensionSpecs.logicGraphToJson(graph)))

		// Verify ProjectFormatV2 split + assemble preserves all new rigEdits fields without loss.
		val snapshot = buildJsonObject {
			putJsonObject("rigEdits") {
				put("touchPolicies", buildJsonObject {
					put("eyebrow", TouchPolicy.PASSTHROUGH)
					put("hand", TouchPolicy.OCCLUDER)
				})
				putJsonArray("meshColliders") { add(RuntimeExtensionSpecs.meshColliderToJson(collider)) }
				putJsonArray("dynamicSurfaces") { add(RuntimeExtensionSpecs.surfaceToJson(surface)) }
				put("logicGraph", RuntimeExtensionSpecs.logicGraphToJson(graph))
			}
		}
		val tempDir = Files.createTempDirectory("p2l-v2-ext")
		try {
			val index = ProjectFormatV2.split(tempDir, snapshot)
			val assembled = ProjectFormatV2.join(tempDir, index)
			val rigEdits = assembled.getValue("rigEdits").jsonObject
			assertEquals(TouchPolicy.PASSTHROUGH, rigEdits.getValue("touchPolicies").jsonObject.getValue("eyebrow").jsonPrimitive.int)
			assertEquals(TouchPolicy.OCCLUDER, rigEdits.getValue("touchPolicies").jsonObject.getValue("hand").jsonPrimitive.int)
			assertEquals(listOf(collider), rigEdits.getValue("meshColliders").jsonArray.map { RuntimeExtensionSpecs.meshColliderFromJson(it.jsonObject) })
			assertEquals(listOf(surface), rigEdits.getValue("dynamicSurfaces").jsonArray.map { RuntimeExtensionSpecs.surfaceFromJson(it.jsonObject) })
			assertEquals(graph, RuntimeExtensionSpecs.logicGraphFromJson(rigEdits.getValue("logicGraph").jsonObject))
		} finally {
			tempDir.toFile().deleteRecursively()
		}
	}
}
