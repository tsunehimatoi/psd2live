/**
 * Verifies that P2lrtTarget omits hidden meshes, hidden parts, and unreferenced texture pages when disabled.
 */
package io.github.psd2live.targets.runtime

import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class P2lrtVisibilityExportTest {
	private fun quad() = MeshGeometry(
		Floats.values(0f, 0f, 10f, 0f, 10f, 10f),
		Floats.values(0f, 0f, 1f, 0f, 1f, 1f),
		Ints.values(0, 1, 2),
	)

	@Test fun p2lrtTargetSkipsHiddenMeshesAndPartsWhenDisabled() {
		val ir = RigIR(
			canvas = Canvas(32f, 32f),
			parameters = emptyList(),
			parts = listOf(
				Part("PartVisible", "Visible", listOf(ChildRef.MeshRef("MeshVisible"), ChildRef.MeshRef("MeshHidden")), visible = true),
				Part("PartHidden", "HiddenPart", listOf(ChildRef.MeshRef("MeshInHiddenPart")), visible = false),
			),
			rootChildren = listOf(ChildRef.PartRef("PartVisible"), ChildRef.PartRef("PartHidden")),
			meshes = listOf(
				Mesh("MeshVisible", "Visible", null, geometry = quad(), offsets = null, visible = true, page = 0),
				Mesh("MeshHidden", "Hidden", null, geometry = quad(), offsets = null, visible = false, page = 1),
				Mesh("MeshInHiddenPart", "InHiddenPart", null, geometry = quad(), offsets = null, visible = true, page = 1),
			),
			renderRoot = RenderGroup(
				null,
				RigIR.DEFAULT_DRAW_ORDER,
				listOf(
					RenderGroup("PartVisible", 500, listOf(RenderMesh("MeshVisible"), RenderMesh("MeshHidden"))),
					RenderGroup("PartHidden", 500, listOf(RenderMesh("MeshInHiddenPart"))),
				),
			),
			textures = Textures(
				pages = listOf(
					TexturePage(4, 4, Bytes.wrap(byteArrayOf(1, 2, 3, 4))),
					TexturePage(4, 4, Bytes.wrap(byteArrayOf(5, 6, 7, 8))),
				),
				bindings = mapOf("MeshVisible" to 0, "MeshHidden" to 1, "MeshInHiddenPart" to 1),
			),
		)

		val defaultPrepared = P2lrtTarget.prepareIr(ir, ExportOptions("char"))
		assertEquals(3, defaultPrepared.meshes.size)
		assertEquals(2, defaultPrepared.textures.pages.size)

		val prunedOpts = ExportOptions("char", settings = mapOf("hidden_meshes" to "false", "hidden_parts" to "false"))
		val prunedPrepared = P2lrtTarget.prepareIr(ir, prunedOpts)
		assertEquals(listOf("MeshVisible"), prunedPrepared.meshes.map { it.id })
		assertEquals(listOf("PartVisible"), prunedPrepared.parts.map { it.id })
		assertEquals(1, prunedPrepared.textures.pages.size)

		val fullFiles = mutableMapOf<String, ByteArray>()
		val prunedFiles = mutableMapOf<String, ByteArray>()
		Compiler.export(P2lrtTarget, ir, ExportOptions("char")) { path, bytes -> fullFiles[path] = bytes }
		Compiler.export(P2lrtTarget, ir, prunedOpts) { path, bytes -> prunedFiles[path] = bytes }
		val fullStr = fullFiles.getValue("char.p2lrt").decodeToString()
		val prunedStr = prunedFiles.getValue("char.p2lrt").decodeToString()
		assertTrue("MeshHidden" in fullStr)
		assertFalse("MeshHidden" in prunedStr)
		assertFalse("MeshInHiddenPart" in prunedStr)
		assertTrue("MeshVisible" in prunedStr)
	}
}
