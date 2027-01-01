/**
 * Verifies multi-writer physics group cataloging and blending, vertical (Y) source type
 * round-tripping in Physics3 JSON, and empty-input vs. outputless group activation rules.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.document.RigEditOverlay
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhysicsCatalogAndVerticalSourceTest {

	@Test
	fun multiWriterUserGroupsRemainActiveAndShadowGeneratedPresets() {
		val groupA = RigPhysicsEdit(
			id = "GroupA",
			name = "Primary Hair",
			inputs = listOf(PhysicsInput("ParamAngleX", 100f, PhysicsSourceType.X)),
			outputs = listOf(PhysicsOutput("ParamHairFront", vertex = 1, scale = 1f, weight = 100f, type = PhysicsSourceType.ANGLE)),
			segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
		)
		val groupB = RigPhysicsEdit(
			id = "GroupB",
			name = "Secondary Hair Blend",
			inputs = listOf(PhysicsInput("ParamAngleZ", 100f, PhysicsSourceType.ANGLE)),
			outputs = listOf(
				PhysicsOutput("ParamHairFront", vertex = 1, scale = 1f, weight = 50f, type = PhysicsSourceType.ANGLE),
				PhysicsOutput("ParamHairBack", vertex = 1, scale = 1f, weight = 100f, type = PhysicsSourceType.ANGLE),
			),
			segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
		)
		val overlay = RigEditOverlay(physicsEdits = listOf(groupA, groupB))
		val available = setOf("ParamAngleX", "ParamAngleZ", "ParamHairFront", "ParamHairBack")
		val presets = PhysicsGenerator.Presets(frontHair = true, backHair = true, eyeJelly = false)

		val rows = PhysicsCatalog.groups(presets, presets, overlay, available)
		val byId = rows.associateBy { it.id }

		val rowA = assertNotNull(byId["GroupA"])
		assertTrue(rowA.active)
		assertNull(rowA.issue)

		val rowB = assertNotNull(byId["GroupB"])
		assertTrue(rowB.active, "Second user group sharing an output must remain active for Cubism multi-group blending")
		assertEquals(PhysicsIssue.Code.OUTPUT_TAKEN, rowB.issue?.code)
		assertFalse(rowB.issue!!.blocking)

		// Both generated presets on ParamHairFront and ParamHairBack remain shadowed by user groups.
		val presetFront = assertNotNull(byId[PhysicsGenerator.FRONT_HAIR_ID])
		assertFalse(presetFront.active)
		assertEquals("GroupA", presetFront.shadowedBy)

		val presetBack = assertNotNull(byId[PhysicsGenerator.BACK_HAIR_ID])
		assertFalse(presetBack.active)
		assertEquals("GroupB", presetBack.shadowedBy)

		val activeIds = rows.filter { it.active }.map { it.id }
		assertEquals(listOf("GroupA", "GroupB"), activeIds)
	}

	@Test
	fun multiWriterGroupsBlendSequentiallyInPhysicsEngine() {
		val ranges = mapOf(
			"ParamTiltA" to PhysicsEngine.Range(-30f, 30f, 0f),
			"ParamTiltB" to PhysicsEngine.Range(-30f, 30f, 0f),
			"ParamOut" to PhysicsEngine.Range(-10f, 10f, 0f),
		)
		val groupA = RigPhysicsEdit(
			id = "WriterA",
			name = "Writer A",
			inputs = listOf(PhysicsInput("ParamTiltA", 100f, PhysicsSourceType.ANGLE)),
			outputs = listOf(PhysicsOutput("ParamOut", vertex = 1, scale = 10f, weight = 100f, type = PhysicsSourceType.ANGLE)),
			segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.5f)),
		)
		val groupB = RigPhysicsEdit(
			id = "WriterB",
			name = "Writer B",
			inputs = listOf(PhysicsInput("ParamTiltB", 100f, PhysicsSourceType.ANGLE)),
			outputs = listOf(PhysicsOutput("ParamOut", vertex = 1, scale = 10f, weight = 50f, type = PhysicsSourceType.ANGLE)),
			segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.5f)),
		)
		val onlyA = PhysicsEngine(listOf(groupA), ranges, 60f)
		val onlyB = PhysicsEngine(listOf(groupB.copy(outputs = listOf(groupB.outputs.single().copy(weight = 100f)))), ranges, 60f)
		val blended = PhysicsEngine(listOf(groupA, groupB), ranges, 60f)

		val pose = mapOf("ParamTiltA" to 25f, "ParamTiltB" to -15f)
		var outA = 0f
		var outB = 0f
		var outBlended = 0f
		repeat(20) {
			outA = onlyA.step(pose, 1f / 60f).getValue("ParamOut")
			outB = onlyB.step(pose, 1f / 60f).getValue("ParamOut")
			outBlended = blended.step(pose, 1f / 60f).getValue("ParamOut")
		}
		assertTrue(abs(outA - outB) > 0.1f, "Writers should diverge under opposite inputs")
		val expectedBlend = outA * 0.5f + outB * 0.5f
		assertEquals(expectedBlend, outBlended, 1e-4f)
	}

	@Test
	fun physics3JsonRoundTripsVerticalSourceType() {
		val inputJson = """
		{
		  "Version": 3,
		  "Meta": {
		    "PhysicsSettingCount": 1,
		    "TotalInputCount": 3,
		    "TotalOutputCount": 2,
		    "VertexCount": 2,
		    "Fps": 60,
		    "EffectiveForces": { "Gravity": { "X": 0, "Y": -1 }, "Wind": { "X": 0, "Y": 0 } },
		    "PhysicsDictionary": [
		      { "Id": "VerticalGroup", "Name": "Vertical Group" }
		    ]
		  },
		  "PhysicsSettings": [
		    {
		      "Id": "VerticalGroup",
		      "Input": [
		        { "Source": { "Target": "Parameter", "Id": "ParamInX" }, "Weight": 60, "Type": "X", "Reflect": false },
		        { "Source": { "Target": "Parameter", "Id": "ParamInY" }, "Weight": 80, "Type": "Y", "Reflect": true },
		        { "Source": { "Target": "Parameter", "Id": "ParamInA" }, "Weight": 40, "Type": "Angle", "Reflect": false }
		      ],
		      "Output": [
		        { "Destination": { "Target": "Parameter", "Id": "ParamOutY" }, "VertexIndex": 1, "Scale": 2.5, "Weight": 100, "Type": "Y", "Reflect": false },
		        { "Destination": { "Target": "Parameter", "Id": "ParamOutA" }, "VertexIndex": 1, "Scale": 1.5, "Weight": 100, "Type": "Angle", "Reflect": false }
		      ],
		      "Vertices": [
		        { "Position": { "X": 0, "Y": 0 }, "Mobility": 1, "Delay": 1, "Acceleration": 1, "Radius": 0 },
		        { "Position": { "X": 0, "Y": 10 }, "Mobility": 0.9, "Delay": 0.9, "Acceleration": 1.2, "Radius": 10 }
		      ],
		      "Normalization": {
		        "Position": { "Minimum": -10, "Default": 0, "Maximum": 10 },
		        "Angle": { "Minimum": -10, "Default": 0, "Maximum": 10 }
		      }
		    }
		  ]
		}
		""".trimIndent()

		val parsed = Physics3Json.read(inputJson)
		val setting = parsed.settings.single()
		assertEquals(listOf(PhysicsSourceType.X, PhysicsSourceType.Y, PhysicsSourceType.ANGLE), setting.inputs.map { it.type })
		assertEquals(listOf(PhysicsSourceType.Y, PhysicsSourceType.ANGLE), setting.outputs.map { it.type })

		// IR round-trip and JSON re-serialization preserve Y cleanly.
		val irGroup = Physics3Json.group(setting)
		assertEquals(setting, Physics3Json.setting(irGroup))
		val written = assertNotNull(Physics3Json.write(listOf(setting), 60))
		val reparsed = Physics3Json.read(written).settings.single()
		assertEquals(setting.inputs, reparsed.inputs)
		assertEquals(setting.outputs, reparsed.outputs)
	}

	@Test
	fun emptyInputPhysicsGroupWithOutputsRemainsActiveWhileOutputlessStaysBlocked() {
		val noInput = RigPhysicsEdit(
			id = "ResetGroup",
			name = "Rest Reset",
			inputs = emptyList(),
			outputs = listOf(PhysicsOutput("ParamHairFront", vertex = 1, scale = 1f, weight = 100f, type = PhysicsSourceType.ANGLE)),
			segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
		)
		val emptyGroup = RigPhysicsEdit(
			id = "BlankGroup",
			name = "Blank",
			inputs = emptyList(),
			outputs = emptyList(),
			segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
		)
		val overlay = RigEditOverlay(physicsEdits = listOf(noInput, emptyGroup))
		val available = setOf("ParamHairFront")
		val presets = PhysicsGenerator.Presets(false, false, false)

		val rows = PhysicsCatalog.groups(presets, presets, overlay, available).associateBy { it.id }

		val resetRow = assertNotNull(rows["ResetGroup"])
		assertEquals(PhysicsIssue.Code.NO_INPUT, resetRow.issue?.code)
		assertFalse(resetRow.issue!!.blocking)
		assertTrue(resetRow.active, "Empty-input physics group with outputs must stay active to match Cubism evaluation")

		val blankRow = assertNotNull(rows["BlankGroup"])
		assertEquals(PhysicsIssue.Code.NO_OUTPUT, blankRow.issue?.code)
		assertTrue(blankRow.issue!!.blocking)
		assertFalse(blankRow.active, "Outputless physics group must remain blocked")
	}
}
