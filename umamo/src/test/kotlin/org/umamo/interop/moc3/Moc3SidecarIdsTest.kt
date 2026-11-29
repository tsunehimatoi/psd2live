package org.umamo.interop.moc3

import kotlinx.serialization.json.*
import org.umamo.format.moc3.Moc3
import org.umamo.format.moc3.json.FileReferences
import org.umamo.format.moc3.json.Model3Group
import org.umamo.format.moc3.json.Model3Json
import org.umamo.interop.mocVersion
import org.umamo.render.canvasToParentSpaceFor
import org.umamo.render.restMeshesToCanvasSpace
import org.umamo.runtime.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Sidecars name the objects as the moc wrote them, and leave out parts it did not write. */
class Moc3SidecarIdsTest {
	/** An id longer than a moc record holds, so the lowering shortens it. */
	private val longParameter = "Param" + "X".repeat(70)

	private fun puppet(): PuppetModel {
		val parameter = ParameterId(longParameter)
		val rotation = Deformer.Rotation(DeformerId("rot"), "rot", null, null, 20f,
			KeyformGrid(listOf(KeyformAxis(parameter, floatArrayOf(-1f, 1f))),
				listOf(KeyformCell(intArrayOf(0), RotationPivotForm(32f, 32f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(32f, 32f, 10f, 1f)))))
		val mesh = DrawableMesh(floatArrayOf(0f, 0f, 8f, 0f, 0f, 4f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2))
		val drawables = listOf("a", "guide").map {
			Drawable(DrawableId("mesh-$it"), "mesh-$it", rotation.id, BlendMode.Normal, emptyList(), mesh, null, texturePage = 0)
		}
		val parts = listOf(Part(PartId("PartA"), "A", listOf(OrgChild.Drawable(drawables[0].id))),
			Part(PartId("PartGuide"), "Guide", listOf(OrgChild.Drawable(drawables[1].id)), isSketch = true))
		return restMeshesToCanvasSpace(PuppetModel(listOf(Parameter(parameter, "p", -1f, 1f, 0f)), parts,
			listOf(rotation), drawables, parts.map { OrgChild.Part(it.id) }, null,
			canvasWidth = 64f, canvasHeight = 64f).withDerivedRenderRoot())
	}

	private fun sidecar(kind: Moc3Sidecars.SidecarKind, name: String, json: String) = Moc3Sidecars.PassThroughSidecar(kind, name, json)

	private val exp3 = """{"Type":"Live2D Expression","Parameters":[{"Id":"$longParameter","Value":0.5,"Blend":"Add"},{"Id":"ParamElsewhere","Value":1,"Blend":"Overwrite"}]}"""
	private val pose3 = """{"Type":"Live2D Pose","FadeInTime":0.5,"Groups":[[{"Id":"PartA","Link":["PartGuide"]},{"Id":"PartGuide","Link":[]}],[{"Id":"PartGuide","Link":[]}]]}"""
	private val motion3 = """{"Version":3,"Meta":{"Duration":1,"CurveCount":3,"TotalSegmentCount":3,"TotalPointCount":6},"Curves":[""" +
		"""{"Target":"Parameter","Id":"$longParameter","Segments":[0,0,0,1,1]},{"Target":"PartOpacity","Id":"PartA","Segments":[0,1,1,0.2,1,0.4,0,1,0]},""" +
		"""{"Target":"PartOpacity","Id":"PartGuide","Segments":[0,1,2,1,0]}]}"""

	@Test fun sidecarsUseTheWrittenIdsAndDropUnwrittenParts() {
		val model = puppet()
		val bundle = Moc3Sidecars.bundle(model, "m", pages = emptyList(), canvasToParentSpace = canvasToParentSpaceFor(model), sidecars = listOf(
			sidecar(Moc3Sidecars.SidecarKind.Expression, "m.e.exp3.json", exp3),
			sidecar(Moc3Sidecars.SidecarKind.Pose, "m.pose3.json", pose3),
			sidecar(Moc3Sidecars.SidecarKind.Motion, "m.idle.motion3.json", motion3)))
		val files = bundle.files.associate { it.name to it.bytes.decodeToString() }
		val written = Moc3.readCdi3(files.getValue("m.cdi3.json")).parameters.single().id
		assertNotEquals(longParameter, written)
		val expression = Json.parseToJsonElement(files.getValue("m.e.exp3.json")).jsonObject.getValue("Parameters").jsonArray
		assertEquals(listOf(written, "ParamElsewhere"), expression.map { it.jsonObject.getValue("Id").jsonPrimitive.content })
		assertEquals("0.5", expression.first().jsonObject.getValue("Value").jsonPrimitive.content)
		val groups = Json.parseToJsonElement(files.getValue("m.pose3.json")).jsonObject.getValue("Groups").jsonArray
		assertEquals(listOf(listOf("PartA" to emptyList<String>())), groups.map { group -> group.jsonArray.map { entry ->
			entry.jsonObject.getValue("Id").jsonPrimitive.content to entry.jsonObject.getValue("Link").jsonArray.map { it.jsonPrimitive.content }
		} })
		val motion = Json.parseToJsonElement(files.getValue("m.idle.motion3.json")).jsonObject
		assertEquals(listOf(written, "PartA"), motion.getValue("Curves").jsonArray.map { it.jsonObject.getValue("Id").jsonPrimitive.content })
		// The guide part's curve goes, and the counts a reader allocates from follow: a linear and a bezier segment.
		val meta = motion.getValue("Meta").jsonObject
		assertEquals(listOf(2, 2, 6, 1), listOf("CurveCount", "TotalSegmentCount", "TotalPointCount", "Duration").map { meta.getValue(it).jsonPrimitive.int })
	}

	@Test fun physicsInputsAndOutputsUseTheIdsWrittenInTheMoc() {
		val model = puppet()
		val input = """{"Source":{"Target":"Parameter","Id":"$longParameter"},"Weight":0.000000125}"""
		val output = """{"Destination":{"Target":"Parameter","Id":"$longParameter"},"Scale":1.50}"""
		val other = """{"Source":{"Target":"Parameter","Id":"ParamElsewhere"}}"""
		val custom = """{"Source":{"Target":"Custom","Id":"$longParameter"}}"""
		val physics = sidecar(Moc3Sidecars.SidecarKind.Physics, "m.physics3.json",
			"""{"Version":3,"PhysicsSettings":[{"Id":"Hair","Input":[$input,$other,$custom],"Output":[$output]}]}""")
		val bundle = Moc3Sidecars.bundle(model, "m", pages = emptyList(), canvasToParentSpace = canvasToParentSpaceFor(model),
			sidecars = listOf(physics))
		val files = bundle.files.associate { it.name to it.bytes }
		val written = Moc3.read(files.getValue("m.moc3")).parameters.single().id
		assertNotEquals(longParameter, written)
		val exported = Json.parseToJsonElement(files.getValue("m.physics3.json").decodeToString()).jsonObject
		val setting = exported.getValue("PhysicsSettings").jsonArray.single().jsonObject
		val inputs = setting.getValue("Input").jsonArray.map { it.jsonObject }
		val destination = setting.getValue("Output").jsonArray.single().jsonObject
		assertEquals(listOf(written, "ParamElsewhere", longParameter),
			inputs.map { it.getValue("Source").jsonObject.getValue("Id").jsonPrimitive.content })
		assertEquals(written, destination.getValue("Destination").jsonObject.getValue("Id").jsonPrimitive.content)
		assertEquals("0.000000125", inputs.first().getValue("Weight").jsonPrimitive.content)
		assertEquals("1.50", destination.getValue("Scale").jsonPrimitive.content)
		assertEquals("m.physics3.json", Moc3.readModel3(files.getValue("m.model3.json").decodeToString()).fileReferences.physics)
	}

	@Test fun collidingTruncationsUseDistinctWrittenIdsInSidecarsAndModelGroups() {
		val otherId = "${longParameter}_second"
		val model = puppet().let { it.copy(parameters = it.parameters + Parameter(ParameterId(otherId), "q", 0f, 1f, 0f)) }
		val physics = sidecar(Moc3Sidecars.SidecarKind.Physics, "m.physics3.json",
			"""{"PhysicsSettings":[{"Input":[{"Source":{"Target":"Parameter","Id":"$longParameter"}}],"Output":[{"Destination":{"Target":"Parameter","Id":"$otherId"}}]}]}""")
		val motion = sidecar(Moc3Sidecars.SidecarKind.Motion, "m.motion3.json",
			"""{"Curves":[{"Target":"Parameter","Id":"$longParameter"},{"Target":"Parameter","Id":"$otherId"}]}""")
		val expression = sidecar(Moc3Sidecars.SidecarKind.Expression, "m.exp3.json",
			"""{"Parameters":[{"Id":"$longParameter"},{"Id":"$otherId"}]}""")
		val source = Model3Json(version = 3, fileReferences = FileReferences("m.moc3", emptyList()), groups = listOf(
			Model3Group("Parameter", "EyeBlink", listOf(longParameter, otherId)),
			Model3Group("Part", "Parts", listOf("PartA", "PartGuide")),
			Model3Group("Custom", "External", listOf(longParameter)),
		))
		val bundle = Moc3Sidecars.bundle(model, "m", pages = emptyList(), canvasToParentSpace = canvasToParentSpaceFor(model),
			sidecars = listOf(physics, motion, expression), source = source)
		val files = bundle.files.associate { it.name to it.bytes }
		val written = Moc3.read(files.getValue("m.moc3")).parameters.map { it.id }
		assertEquals(2, written.distinct().size)
		assertEquals(written.first().take(60), written.last().take(60))
		assertNotEquals(listOf(longParameter, otherId), written)

		fun payload(name: String) = Json.parseToJsonElement(files.getValue(name).decodeToString()).jsonObject
		fun id(reference: JsonElement) = reference.jsonObject.getValue("Id").jsonPrimitive.content
		val group = payload("m.physics3.json").getValue("PhysicsSettings").jsonArray.single().jsonObject
		val input = group.getValue("Input").jsonArray.single().jsonObject.getValue("Source")
		val output = group.getValue("Output").jsonArray.single().jsonObject.getValue("Destination")
		assertEquals(written, listOf(id(input), id(output)))
		assertEquals(written, payload("m.motion3.json").getValue("Curves").jsonArray.map(::id))
		assertEquals(written, payload("m.exp3.json").getValue("Parameters").jsonArray.map(::id))
		assertEquals(written, Moc3.readCdi3(files.getValue("m.cdi3.json").decodeToString()).parameters.map { it.id })
		assertEquals(listOf(
			Model3Group("Parameter", "EyeBlink", written),
			Model3Group("Part", "Parts", listOf("PartA")),
			Model3Group("Custom", "External", listOf(longParameter)),
		), Moc3.readModel3(files.getValue("m.model3.json").decodeToString()).groups)
	}

	@Test fun aPoseOfUnwrittenPartsGoesWithItsReference() {
		val model = puppet()
		val pose = sidecar(Moc3Sidecars.SidecarKind.Pose, "m.pose3.json", """{"Type":"Live2D Pose","Groups":[[{"Id":"PartGuide","Link":[]}]]}""")
		val bundle = Moc3Sidecars.bundle(model, "m", pages = emptyList(), canvasToParentSpace = canvasToParentSpaceFor(model), sidecars = listOf(pose))
		assertNull(bundle.files.firstOrNull { it.name == "m.pose3.json" })
		assertNull(Moc3.readModel3(bundle.files.single { it.name == "m.model3.json" }.bytes.decodeToString()).fileReferences.pose)
	}

	@Test fun anUnchangedSidecarKeepsItsText() {
		val model = puppet()
		val ids = org.umamo.interop.moc3.export.Moc3Export.toMocDocument(model, model.runtimeTarget.mocVersion(), canvasToParentSpaceFor(model)).writtenIds
		val motion = sidecar(Moc3Sidecars.SidecarKind.Motion, "m.motion3.json", """{"Version":3,"Curves":[{"Target":"PartOpacity","Id":"PartA","Segments":[0,1]}]}""")
		assertSame(motion, Moc3Sidecars.withWrittenIds(motion, model, ids))
	}
}
