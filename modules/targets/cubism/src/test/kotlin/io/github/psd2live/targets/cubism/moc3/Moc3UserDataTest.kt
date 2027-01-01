/**
 * Verifies that ArtMesh user data is exported deterministically into userdata3.json and referenced by model3.json.
 */
package io.github.psd2live.targets.cubism.moc3

import io.github.psd2live.format.model.*
import io.github.psd2live.format.eval.canvasToParentSpaceFor
import io.github.psd2live.format.eval.restMeshesToCanvasSpace
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Moc3UserDataTest {
	private fun rig(vararg userData: String): RigIR {
		val parameter = "p"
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
		val meshes = userData.mapIndexed { index, value ->
			Mesh(
				id = "mesh-$index",
				name = "mesh-$index",
				parent = rotation.id,
				blend = ColorBlend.NORMAL,
				geometry = mesh,
				offsets = null,
				page = 0,
				userData = value,
			)
		}
		return restMeshesToCanvasSpace(
			RigIR(
				canvas = Canvas(width = 64f, height = 64f),
				parameters = listOf(Parameter(parameter, "p", -1f, 1f, 0f)),
				deformers = listOf(rotation),
				meshes = meshes,
				rootChildren = meshes.map { ChildRef.MeshRef(it.id) },
				renderRoot = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, meshes.map { RenderMesh(it.id) }),
			),
		)
	}

	private fun bundle(model: RigIR, includeUserData: Boolean = true) = Moc3Sidecars.bundle(
		model,
		"m",
		pages = emptyList(),
		canvasToParentSpace = canvasToParentSpaceFor(model),
		options = Moc3ExportOptions(includeUserData = includeUserData),
	)

	@Test fun userDataIsWrittenAndReferencedFromTheManifest() {
		val files = bundle(rig("tap:head", "", "ゆれ")).files.associateBy { it.name }
		val manifest = Moc3.readModel3(files.getValue("m.model3.json").bytes.decodeToString())
		assertEquals("m.userdata3.json", manifest.fileReferences.userData)
		val userData = Moc3.readUserData3(files.getValue("m.userdata3.json").bytes.decodeToString())
		assertEquals(listOf("mesh-0" to "tap:head", "mesh-2" to "ゆれ"), userData.userData.map { it.id to it.value })
		assertEquals(listOf("ArtMesh"), userData.userData.map { it.target }.distinct())
		assertEquals(2, userData.meta.userDataCount)
		assertEquals("tap:head".length + "ゆれ".encodeToByteArray().size, userData.meta.totalUserDataSize)
	}

	@Test fun theOptionAndEmptyUserDataLeaveTheFileOut() {
		for (files in listOf(bundle(rig("tap:head"), includeUserData = false).files, bundle(rig("", "")).files)) {
			assertNull(files.firstOrNull { it.name.endsWith(".userdata3.json") })
			assertNull(Moc3.readModel3(files.single { it.name == "m.model3.json" }.bytes.decodeToString()).fileReferences.userData)
		}
	}

	@Test fun theBundleIsDeterministic() {
		val first = bundle(rig("a", "b")).files
		val second = bundle(rig("a", "b")).files
		assertEquals(first.map { it.name }, second.map { it.name })
		first.zip(second).forEach { (a, b) -> assertContentEquals(a.bytes, b.bytes, a.name) }
	}
}
