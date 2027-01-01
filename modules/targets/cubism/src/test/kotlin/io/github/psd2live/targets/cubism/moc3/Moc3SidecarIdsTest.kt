/**
 * Verifies that Cubism sidecar files rewrite shortened IDs to match the written moc3 and omit unwritten parts.
 */
package io.github.psd2live.targets.cubism.moc3

import io.github.psd2live.format.compile.Handling
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.ExportNoticeReason
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.format.eval.canvasToParentSpaceFor
import io.github.psd2live.format.eval.restMeshesToCanvasSpace
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.json.FileReferences
import io.github.psd2live.targets.cubism.moc3.format.json.Model3Group
import io.github.psd2live.targets.cubism.moc3.format.json.Model3HitArea
import io.github.psd2live.targets.cubism.moc3.format.json.Model3Json
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Sidecars name the objects as the moc wrote them, and leave out parts it did not write. */
class Moc3SidecarIdsTest {
	/** An id longer than a moc record holds, so the lowering shortens it. */
	private val longParameter = "Param" + "X".repeat(70)

	private fun rig(): RigIR {
		val parameter = longParameter
		val rotation = Deformer.Rotation(
			id = "rot",
			name = "rot",
			parent = null,
			part = null,
			baseAngle = 20f,
			pivot = KeyGrid(
				listOf(KeyAxis(parameter, Floats.wrap(floatArrayOf(-1f, 1f)))),
				listOf(
					KeyCell(Ints.wrap(intArrayOf(0)), Pivot(32f, 32f, 0f, 1f)),
					KeyCell(Ints.wrap(intArrayOf(1)), Pivot(32f, 32f, 10f, 1f)),
				),
			),
		)
		val mesh = MeshGeometry(
			Floats.wrap(floatArrayOf(0f, 0f, 8f, 0f, 0f, 4f)),
			Floats.wrap(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)),
			Ints.wrap(intArrayOf(0, 1, 2)),
		)
		val meshes = listOf("a", "guide").map {
			Mesh(id = "mesh-$it", name = "mesh-$it", parent = rotation.id, blend = ColorBlend.NORMAL, geometry = mesh, offsets = null, page = 0)
		}
		val parts = listOf(
			Part(id = "PartA", name = "A", children = listOf(ChildRef.MeshRef(meshes[0].id))),
			Part(id = "PartGuide", name = "Guide", children = listOf(ChildRef.MeshRef(meshes[1].id)), sketch = true),
		)
		return restMeshesToCanvasSpace(
			RigIR(
				canvas = Canvas(width = 64f, height = 64f),
				parameters = listOf(Parameter(parameter, "p", -1f, 1f, 0f)),
				parts = parts,
				rootChildren = parts.map { ChildRef.PartRef(it.id) },
				deformers = listOf(rotation),
				meshes = meshes,
				renderRoot = RenderGroup(
					null,
					RigIR.DEFAULT_DRAW_ORDER,
					listOf(
						RenderGroup("PartA", RigIR.DEFAULT_DRAW_ORDER, listOf(RenderMesh(meshes[0].id))),
						RenderGroup("PartGuide", RigIR.DEFAULT_DRAW_ORDER, listOf(RenderMesh(meshes[1].id))),
					),
				),
			),
		)
	}

	private fun sidecar(kind: Moc3Sidecars.SidecarKind, name: String, json: String) = Moc3Sidecars.PassThroughSidecar(kind, name, json)

	private val exp3 = """{"Type":"Live2D Expression","Parameters":[{"Id":"$longParameter","Value":0.5,"Blend":"Add"},{"Id":"ParamElsewhere","Value":1,"Blend":"Overwrite"}]}"""
	private val pose3 = """{"Type":"Live2D Pose","FadeInTime":0.5,"Groups":[[{"Id":"PartA","Link":["PartGuide"]},{"Id":"PartGuide","Link":[]}],[{"Id":"PartGuide","Link":[]}]]}"""
	private val motion3 = """{"Version":3,"Meta":{"Duration":1,"CurveCount":3,"TotalSegmentCount":3,"TotalPointCount":6},"Curves":[""" +
		"""{"Target":"Parameter","Id":"$longParameter","Segments":[0,0,0,1,1]},{"Target":"PartOpacity","Id":"PartA","Segments":[0,1,1,0.2,1,0.4,0,1,0]},""" +
		"""{"Target":"PartOpacity","Id":"PartGuide","Segments":[0,1,2,1,0]}]}"""

	@Test fun sidecarsUseTheWrittenIdsAndDropUnwrittenParts() {
		val model = rig()
		val bundle = Moc3Sidecars.bundle(
			model,
			"m",
			pages = emptyList(),
			canvasToParentSpace = canvasToParentSpaceFor(model),
			sidecars = listOf(
				sidecar(Moc3Sidecars.SidecarKind.Expression, "m.e.exp3.json", exp3),
				sidecar(Moc3Sidecars.SidecarKind.Pose, "m.pose3.json", pose3),
				sidecar(Moc3Sidecars.SidecarKind.Motion, "m.idle.motion3.json", motion3),
			),
		)
		val files = bundle.files.associate { it.name to it.bytes.decodeToString() }
		val written = Moc3.readCdi3(files.getValue("m.cdi3.json")).parameters.single().id
		assertNotEquals(longParameter, written)
		val expression = Json.parseToJsonElement(files.getValue("m.e.exp3.json")).jsonObject.getValue("Parameters").jsonArray
		assertEquals(listOf(written, "ParamElsewhere"), expression.map { it.jsonObject.getValue("Id").jsonPrimitive.content })
		assertEquals("0.5", expression.first().jsonObject.getValue("Value").jsonPrimitive.content)
		val groups = Json.parseToJsonElement(files.getValue("m.pose3.json")).jsonObject.getValue("Groups").jsonArray
		assertEquals(
			listOf(listOf("PartA" to emptyList<String>())),
			groups.map { group ->
				group.jsonArray.map { entry ->
					entry.jsonObject.getValue("Id").jsonPrimitive.content to entry.jsonObject.getValue("Link").jsonArray.map { it.jsonPrimitive.content }
				}
			},
		)
		val motion = Json.parseToJsonElement(files.getValue("m.idle.motion3.json")).jsonObject
		assertEquals(listOf(written, "PartA"), motion.getValue("Curves").jsonArray.map { it.jsonObject.getValue("Id").jsonPrimitive.content })
		// The guide part's curve goes, and the counts a reader allocates from follow: a linear and a bezier segment.
		val meta = motion.getValue("Meta").jsonObject
		assertEquals(listOf(2, 2, 6, 1), listOf("CurveCount", "TotalSegmentCount", "TotalPointCount", "Duration").map { meta.getValue(it).jsonPrimitive.int })
	}

	@Test fun physicsInputsAndOutputsUseTheIdsWrittenInTheMoc() {
		val model = rig()
		val input = """{"Source":{"Target":"Parameter","Id":"$longParameter"},"Weight":0.000000125}"""
		val output = """{"Destination":{"Target":"Parameter","Id":"$longParameter"},"Scale":1.50}"""
		val other = """{"Source":{"Target":"Parameter","Id":"ParamElsewhere"}}"""
		val custom = """{"Source":{"Target":"Custom","Id":"$longParameter"}}"""
		val physics = sidecar(
			Moc3Sidecars.SidecarKind.Physics,
			"m.physics3.json",
			"""{"Version":3,"PhysicsSettings":[{"Id":"Hair","Input":[$input,$other,$custom],"Output":[$output]}]}""",
		)
		val bundle = Moc3Sidecars.bundle(
			model,
			"m",
			pages = emptyList(),
			canvasToParentSpace = canvasToParentSpaceFor(model),
			sidecars = listOf(physics),
		)
		val files = bundle.files.associate { it.name to it.bytes }
		val written = Moc3.read(files.getValue("m.moc3")).parameters.single().id
		assertNotEquals(longParameter, written)
		val exported = Json.parseToJsonElement(files.getValue("m.physics3.json").decodeToString()).jsonObject
		val setting = exported.getValue("PhysicsSettings").jsonArray.single().jsonObject
		val inputs = setting.getValue("Input").jsonArray.map { it.jsonObject }
		val destination = setting.getValue("Output").jsonArray.single().jsonObject
		assertEquals(
			listOf(written, "ParamElsewhere", longParameter),
			inputs.map { it.getValue("Source").jsonObject.getValue("Id").jsonPrimitive.content },
		)
		assertEquals(written, destination.getValue("Destination").jsonObject.getValue("Id").jsonPrimitive.content)
		assertEquals("0.000000125", inputs.first().getValue("Weight").jsonPrimitive.content)
		assertEquals("1.50", destination.getValue("Scale").jsonPrimitive.content)
		assertEquals("m.physics3.json", Moc3.readModel3(files.getValue("m.model3.json").decodeToString()).fileReferences.physics)
	}

	@Test fun collidingTruncationsUseDistinctWrittenIdsInSidecarsAndModelGroups() {
		val otherId = "${longParameter}_second"
		val model = rig().let { it.copy(parameters = it.parameters + Parameter(otherId, "q", 0f, 1f, 0f)) }
		val physics = sidecar(
			Moc3Sidecars.SidecarKind.Physics,
			"m.physics3.json",
			"""{"PhysicsSettings":[{"Input":[{"Source":{"Target":"Parameter","Id":"$longParameter"}}],"Output":[{"Destination":{"Target":"Parameter","Id":"$otherId"}}]}]}""",
		)
		val motion = sidecar(
			Moc3Sidecars.SidecarKind.Motion,
			"m.motion3.json",
			"""{"Curves":[{"Target":"Parameter","Id":"$longParameter"},{"Target":"Parameter","Id":"$otherId"}]}""",
		)
		val expression = sidecar(
			Moc3Sidecars.SidecarKind.Expression,
			"m.exp3.json",
			"""{"Parameters":[{"Id":"$longParameter"},{"Id":"$otherId"}]}""",
		)
		val source = Model3Json(
			version = 3,
			fileReferences = FileReferences("m.moc3", emptyList()),
			groups = listOf(
				Model3Group("Parameter", "EyeBlink", listOf(longParameter, otherId)),
				Model3Group("Part", "Parts", listOf("PartA", "PartGuide")),
				Model3Group("Custom", "External", listOf(longParameter)),
			),
		)
		val bundle = Moc3Sidecars.bundle(
			model,
			"m",
			pages = emptyList(),
			canvasToParentSpace = canvasToParentSpaceFor(model),
			sidecars = listOf(physics, motion, expression),
			source = source,
		)
		val files = bundle.files.associate { it.name to it.bytes }
		val written = Moc3.read(files.getValue("m.moc3")).parameters.map { it.id }
		assertEquals(2, written.distinct().size)
		assertEquals(written.first().take(50), written.last().take(50))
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
		assertEquals(
			listOf(
				Model3Group("Parameter", "EyeBlink", written),
				Model3Group("Part", "Parts", listOf("PartA")),
				Model3Group("Custom", "External", listOf(longParameter)),
			),
			Moc3.readModel3(files.getValue("m.model3.json").decodeToString()).groups,
		)
	}

	@Test fun aPoseOfUnwrittenPartsGoesWithItsReference() {
		val model = rig()
		val pose = sidecar(Moc3Sidecars.SidecarKind.Pose, "m.pose3.json", """{"Type":"Live2D Pose","Groups":[[{"Id":"PartGuide","Link":[]}]]}""")
		val bundle = Moc3Sidecars.bundle(model, "m", pages = emptyList(), canvasToParentSpace = canvasToParentSpaceFor(model), sidecars = listOf(pose))
		assertNull(bundle.files.firstOrNull { it.name == "m.pose3.json" })
		assertNull(Moc3.readModel3(bundle.files.single { it.name == "m.model3.json" }.bytes.decodeToString()).fileReferences.pose)
	}

	@Test fun anUnchangedSidecarKeepsItsText() {
		val model = rig()
		val ids = Moc3Export.toMocDocument(model, MocVersion.V53, canvasToParentSpaceFor(model)).writtenIds
		val motion = sidecar(Moc3Sidecars.SidecarKind.Motion, "m.motion3.json", """{"Version":3,"Curves":[{"Target":"PartOpacity","Id":"PartA","Segments":[0,1]}]}""")
		assertSame(motion, Moc3Sidecars.withWrittenIds(motion, model, ids))
	}

	@Test fun shortenedIdsAreOrderIndependentReadableAndApproximated() {
		val first = "modifier:m12:" + "chain-parameter:HairFront:12:hair_front_l:A".encodeToByteArray().joinToString("") { "%02x".format(it) }
		val second = "modifier:m12:" + "chain-parameter:HairFront:12:hair_front_r:A".encodeToByteArray().joinToString("") { "%02x".format(it) }
		val base = rig()
		val forward = base.copy(parameters = base.parameters + Parameter(first, "f", -1f, 1f, 0f) + Parameter(second, "s", -1f, 1f, 0f))
		val reversed = base.copy(parameters = base.parameters + Parameter(second, "s", -1f, 1f, 0f) + Parameter(first, "f", -1f, 1f, 0f))

		val fwdExport = Moc3Export.toMocDocument(forward, MocVersion.V53, canvasToParentSpaceFor(forward))
		val revExport = Moc3Export.toMocDocument(reversed, MocVersion.V53, canvasToParentSpaceFor(reversed))

		val fwdFirst = fwdExport.writtenIds.parameterId(first)
		val fwdSecond = fwdExport.writtenIds.parameterId(second)
		assertEquals(fwdFirst, revExport.writtenIds.parameterId(first))
		assertEquals(fwdSecond, revExport.writtenIds.parameterId(second))
		assertNotEquals(fwdFirst, fwdSecond)
		assertTrue(fwdFirst.startsWith("m12_chain_parameter_HairFront_"), "Expected readable decoded prefix, got $fwdFirst")
		assertTrue(fwdFirst.encodeToByteArray().size < 64)

		val truncationNotices = fwdExport.report.notices.filterIsInstance<ExportNotice.UnsupportedChange>()
			.filter { it.reason is ExportNoticeReason.IdTruncated || it.reason is ExportNoticeReason.IdTruncatedAndDisambiguated }
		assertTrue(truncationNotices.isNotEmpty())
		assertTrue(truncationNotices.all { Moc3Target.loss(it).handling == Handling.APPROXIMATED })
	}

	@Test fun truncatedAndOmittedDrawableIdsRewriteUserDataDisplayInfoAndModel3Sidecars() {
		val longMeshId = "ArtMesh_" + "D".repeat(70)
		val meshGeo = MeshGeometry(
			Floats.wrap(floatArrayOf(0f, 0f, 8f, 0f, 0f, 4f)),
			Floats.wrap(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)),
			Ints.wrap(intArrayOf(0, 1, 2)),
		)
		val meshes = listOf(
			Mesh(id = longMeshId, name = "LongDrawable", parent = null, blend = ColorBlend.NORMAL, geometry = meshGeo, offsets = null, page = 0),
			Mesh(id = "mesh-guide", name = "GuideDrawable", parent = null, blend = ColorBlend.NORMAL, geometry = meshGeo, offsets = null, page = 0),
		)
		// Parameters and parts all fit within 63 bytes; ONLY the drawable ID is truncated (and one drawable is omitted).
		val parts = listOf(
			Part(id = "PartA", name = "A", children = listOf(ChildRef.MeshRef(longMeshId))),
			Part(id = "PartGuide", name = "Guide", children = listOf(ChildRef.MeshRef("mesh-guide")), sketch = true),
		)
		val model = restMeshesToCanvasSpace(
			RigIR(
				canvas = Canvas(64f, 64f),
				parameters = listOf(Parameter("ParamA", "A", -1f, 1f, 0f)),
				parts = parts,
				rootChildren = parts.map { ChildRef.PartRef(it.id) },
				meshes = meshes,
				renderRoot = RenderGroup(
					null,
					RigIR.DEFAULT_DRAW_ORDER,
					listOf(
						RenderGroup("PartA", RigIR.DEFAULT_DRAW_ORDER, listOf(RenderMesh(longMeshId))),
						RenderGroup("PartGuide", RigIR.DEFAULT_DRAW_ORDER, listOf(RenderMesh("mesh-guide"))),
					),
				),
			),
		)
		val userDataSidecar = sidecar(
			Moc3Sidecars.SidecarKind.UserData,
			"m.userdata3.json",
			"""{"Version":3,"Meta":{"UserDataCount":2,"TotalUserDataSize":13},"UserData":[""" +
				"""{"Target":"ArtMesh","Id":"$longMeshId","Value":"tap:head"},""" +
				"""{"Target":"ArtMesh","Id":"mesh-guide","Value":"guide"}]}""",
		)
		val source = Model3Json(
			version = 3,
			fileReferences = FileReferences("m.moc3", emptyList()),
			groups = listOf(Model3Group("ArtMesh", "Drawables", listOf(longMeshId, "mesh-guide"))),
			hitAreas = listOf(Model3HitArea("Head", longMeshId), Model3HitArea("Guide", "mesh-guide")),
		)
		val bundle = Moc3Sidecars.bundle(
			model,
			"m",
			pages = emptyList(),
			canvasToParentSpace = canvasToParentSpaceFor(model),
			sidecars = listOf(userDataSidecar),
			source = source,
		)
		val files = bundle.files.associate { it.name to it.bytes }
		val writtenDrawable = Moc3.read(files.getValue("m.moc3")).artMeshes.single().id
		assertNotEquals(longMeshId, writtenDrawable)

		// Pass-through UserData sidecar must rewrite truncated ArtMesh ID, drop unwritten ArtMesh entry, and update Meta.
		val userData = Moc3.readUserData3(files.getValue("m.userdata3.json").decodeToString())
		assertEquals(listOf(writtenDrawable to "tap:head"), userData.userData.map { it.id to it.value })
		assertEquals(1, userData.meta.userDataCount)
		assertEquals("tap:head".encodeToByteArray().size, userData.meta.totalUserDataSize)

		// DisplayInfo and Model3 manifest must reference the truncated drawable ID and omit the unwritten guide drawable.
		assertEquals(listOf(writtenDrawable), Moc3.readCdi3(files.getValue("m.cdi3.json").decodeToString()).drawables.orEmpty().map { it.id })
		val manifest = Moc3.readModel3(files.getValue("m.model3.json").decodeToString())
		assertEquals(listOf(Model3HitArea("Head", writtenDrawable)), manifest.hitAreas)
		assertEquals(listOf(Model3Group("ArtMesh", "Drawables", listOf(writtenDrawable))), manifest.groups)

		// Pass-through UserData targeting only unwritten drawables is omitted completely along with its manifest reference.
		val onlyGuideUserData = sidecar(
			Moc3Sidecars.SidecarKind.UserData,
			"m.userdata3.json",
			"""{"Version":3,"Meta":{"UserDataCount":1,"TotalUserDataSize":5},"UserData":[{"Target":"ArtMesh","Id":"mesh-guide","Value":"guide"}]}""",
		)
		val prunedBundle = Moc3Sidecars.bundle(
			model,
			"m",
			pages = emptyList(),
			canvasToParentSpace = canvasToParentSpaceFor(model),
			sidecars = listOf(onlyGuideUserData),
		)
		assertNull(prunedBundle.files.firstOrNull { it.name == "m.userdata3.json" })
		assertNull(Moc3.readModel3(prunedBundle.files.single { it.name == "m.model3.json" }.bytes.decodeToString()).fileReferences.userData)
	}
}
