/**
 * Verifies that physics3.json decoding handles empty inputs, BOMs, and missing optional fields cleanly.
 */
package io.github.psd2live.targets.cubism.moc3

import io.github.psd2live.targets.cubism.moc3.format.Moc3
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Physics3JsonDecodeTest {

	@Test
	fun emptyWhitespaceAndBomDecodeToEmptyRig() {
		for (sample in listOf("", "   \r\n\t ", "\uFEFF", "\uFEFF  \n")) {
			val decoded = Moc3.readPhysics3(sample)
			assertTrue(decoded.physicsSettings.isEmpty())
			assertEquals(0, decoded.meta.physicsSettingCount)
		}
	}

	@Test
	fun missingEffectiveForceVectorComponentsDefaultCleanly() {
		val json = """
		{
		  "Version": 3,
		  "Meta": {
		    "PhysicsSettingCount": 0,
		    "TotalInputCount": 0,
		    "TotalOutputCount": 0,
		    "VertexCount": 0,
		    "EffectiveForces": {
		      "Gravity": {},
		      "Wind": {}
		    },
		    "PhysicsDictionary": []
		  },
		  "PhysicsSettings": []
		}
		""".trimIndent()

		val decoded = Moc3.readPhysics3(json)
		assertEquals(JsonPrimitive(0), decoded.meta.effectiveForces.gravity.x)
		assertEquals(JsonPrimitive(0), decoded.meta.effectiveForces.gravity.y)
		assertEquals(JsonPrimitive(0), decoded.meta.effectiveForces.wind.x)
		assertEquals(JsonPrimitive(0), decoded.meta.effectiveForces.wind.y)
	}

	@Test
	fun missingMetaAndTopLevelFieldsDecodeToEmptySettings() {
		val nonPhysicsMeta = """
		{
		  "Version": 3,
		  "Meta": {
		    "Duration": 3.0,
		    "Fps": 30.0,
		    "Loop": true
		  },
		  "Curves": []
		}
		""".trimIndent()
		val fromMotionLike = Moc3.readPhysics3(nonPhysicsMeta)
		assertTrue(fromMotionLike.physicsSettings.isEmpty())
		assertEquals(JsonPrimitive(30.0), fromMotionLike.meta.fps)
		assertEquals(JsonPrimitive(-1), fromMotionLike.meta.effectiveForces.gravity.y)

		val withoutMetaOrSettings = """{"Version": 3, "Parameters": []}"""
		assertTrue(Moc3.readPhysics3(withoutMetaOrSettings).physicsSettings.isEmpty())

		val emptyObject = "{}"
		assertTrue(Moc3.readPhysics3(emptyObject).physicsSettings.isEmpty())
	}
}
