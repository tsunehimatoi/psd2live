/**
 * Verifies Physics3 JSON parsing and stepping for edge cases such as many inputs/outputs,
 * anchor-only strands, degenerate normalization, and empty input.
 */
package io.github.psd2live.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Physics3JsonImportTest {

	@Test
	fun readsAndStepsRealWorldEdgeCasePhysics3Json() {
		val inputs = (1..18).joinToString(",") { i ->
			"""{"Source":{"Target":"Parameter","Id":"ParamIn$i"},"Weight":50,"Type":"Angle","Reflect":false}"""
		}
		val outputs = (1..20).joinToString(",") { i ->
			"""{"Destination":{"Target":"Parameter","Id":"ParamOut$i"},"VertexIndex":$i,"Scale":1,"Weight":100,"Type":"Angle","Reflect":false}"""
		}
		val vertices = (0..18).joinToString(",") { i ->
			"""{"Position":{"X":0,"Y":${i * 5}},"Mobility":0.9,"Delay":0.9,"Acceleration":1.2,"Radius":${if (i == 0) 0 else 5}}"""
		}
		val json = """
		{
		  "Version": 3,
		  "Meta": {
		    "PhysicsSettingCount": 3,
		    "TotalInputCount": 19,
		    "TotalOutputCount": 22,
		    "VertexCount": 22,
		    "Fps": 60,
		    "EffectiveForces": { "Gravity": {}, "Wind": {} },
		    "PhysicsDictionary": [
		      { "Id": "SettingMany", "Name": "Many" },
		      { "Id": "SettingAnchorOnly", "Name": "AnchorOnly" },
		      { "Id": "SettingDegenerateNorm", "Name": "DegenerateNorm" }
		    ]
		  },
		  "PhysicsSettings": [
		    {
		      "Id": "SettingMany",
		      "Input": [$inputs, {"Source":{"Target":"Parameter","Id":""},"Weight":100,"Type":"Angle","Reflect":false}],
		      "Output": [$outputs, {"Destination":{"Target":"Parameter","Id":""},"VertexIndex":1,"Scale":1,"Weight":100,"Type":"Angle","Reflect":false}],
		      "Vertices": [$vertices],
		      "Normalization": {
		        "Position": { "Minimum": -10, "Default": 0, "Maximum": 10 },
		        "Angle": { "Minimum": -10, "Default": 0, "Maximum": 10 }
		      }
		    },
		    {
		      "Id": "SettingAnchorOnly",
		      "Input": [{"Source":{"Target":"Parameter","Id":"ParamIn1"},"Weight":100,"Type":"Angle","Reflect":false}],
		      "Output": [{"Destination":{"Target":"Parameter","Id":"ParamAnchorOut"},"VertexIndex":1,"Scale":1,"Weight":100,"Type":"Angle","Reflect":false}],
		      "Vertices": [{"Position":{"X":0,"Y":0},"Mobility":1,"Delay":1,"Acceleration":1,"Radius":0}],
		      "Normalization": {
		        "Position": { "Minimum": -10, "Default": 0, "Maximum": 10 },
		        "Angle": { "Minimum": -10, "Default": 0, "Maximum": 10 }
		      }
		    },
		    {
		      "Id": "SettingDegenerateNorm",
		      "Input": [{"Source":{"Target":"Parameter","Id":"ParamIn1"},"Weight":100,"Type":"X","Reflect":false}],
		      "Output": [{"Destination":{"Target":"Parameter","Id":"ParamZeroNormOut"},"VertexIndex":1,"Scale":1,"Weight":100,"Type":"Angle","Reflect":false}],
		      "Vertices": [
		        {"Position":{"X":0,"Y":0},"Mobility":1,"Delay":1,"Acceleration":1,"Radius":0},
		        {"Position":{"X":0,"Y":10},"Mobility":0.9,"Delay":0.9,"Acceleration":1.2,"Radius":10}
		      ],
		      "Normalization": {
		        "Position": { "Minimum": 0, "Default": 0, "Maximum": 0 },
		        "Angle": { "Minimum": 0, "Default": 0, "Maximum": 0 }
		      }
		    }
		  ]
		}
		""".trimIndent()

		val parsed = Physics3Json.read(json)
		assertEquals(60f, parsed.fps)
		assertEquals(3, parsed.settings.size)

		val many = parsed.settings[0]
		assertEquals(18, many.inputs.size)
		assertEquals(20, many.outputs.size)
		assertEquals(18, many.segments.size)

		val anchorOnly = parsed.settings[1]
		assertTrue(anchorOnly.segments.isEmpty())
		assertEquals(1, anchorOnly.outputs.single().vertex)

		val ranges = buildMap {
			for (i in 1..18) put("ParamIn$i", PhysicsEngine.Range(-30f, 30f, 0f))
			for (i in 1..20) put("ParamOut$i", PhysicsEngine.Range(-1f, 1f, 0f))
			put("ParamAnchorOut", PhysicsEngine.Range(-1f, 1f, 0f))
			put("ParamZeroNormOut", PhysicsEngine.Range(-1f, 1f, 0f))
		}
		val engine = PhysicsEngine(parsed.settings, ranges, parsed.fps)
		val driven = engine.step(mapOf("ParamIn1" to 25f), 1f / 30f)
		assertTrue(driven.values.all(Float::isFinite))
		// Outputs at vertex 19 and 20 exceed the 18-segment strand and write nothing.
		assertTrue("ParamOut19" !in driven && "ParamOut20" !in driven)
		// Anchor-only strand writes nothing.
		assertTrue("ParamAnchorOut" !in driven)
	}

	@Test
	fun readsEmptyPhysics3AsNoSettings() {
		val parsed = Physics3Json.read("")
		assertTrue(parsed.settings.isEmpty())
	}
}
