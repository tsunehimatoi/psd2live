package io.github.psd2live.format.compile

import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RigIrVisibilityTest {
	private fun quad(): MeshGeometry = MeshGeometry(
		Floats.values(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f),
		Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
		Ints.values(0, 1, 2, 0, 2, 3),
	)

	private fun page(tag: Byte) = TexturePage(16, 16, Bytes.wrap(byteArrayOf(tag, 1, 2, 3)))

	@Test fun omitsHiddenMeshesPartsAndGuidePartsWhileRetainingLiveMasksAndSliceHosts() {
		val visible = Mesh("m_vis", "Visible", null, geometry = quad(), offsets = null, maskedBy = listOf("m_mask"), visible = true, page = 0)
		val hiddenUnused = Mesh("m_hid", "Hidden", null, geometry = quad(), offsets = null, visible = false, page = 1)
		val hiddenMask = Mesh("m_mask", "Mask", null, geometry = quad(), offsets = null, visible = false, page = 0)
		val hiddenPartMesh = Mesh("m_hpart", "HiddenPartMesh", null, geometry = quad(), offsets = null, visible = true, page = 1)
		val guideMesh = Mesh("m_guide", "Guide", null, geometry = quad(), offsets = null, visible = true, page = 1)
		val sliceHost = Mesh("m_host", "Host", null, geometry = quad(), offsets = null, visible = false, page = 2)
		val slice = SurfaceSlice("s_vis", "Slice", meshId = "m_host", indices = Ints.values(0, 1, 2), part = "p_vis", visible = true, page = 2)

		val parts = listOf(
			Part("p_vis", "Visible", listOf(ChildRef.MeshRef("m_vis"), ChildRef.MeshRef("m_hid"), ChildRef.MeshRef("m_mask"), ChildRef.MeshRef("m_host"), ChildRef.MeshRef("s_vis")), visible = true),
			Part("p_hid", "HiddenRoot", listOf(ChildRef.PartRef("p_hid_child")), visible = false),
			Part("p_hid_child", "HiddenChild", listOf(ChildRef.MeshRef("m_hpart")), visible = true),
			Part("p_guide", "Guide", listOf(ChildRef.MeshRef("m_guide")), visible = true, sketch = true),
		)
		val renderRoot = RenderGroup(
			null,
			RigIR.DEFAULT_DRAW_ORDER,
			listOf(
				RenderGroup("p_vis", 500, listOf(RenderMesh("m_vis"), RenderMesh("m_hid"), RenderMesh("m_mask"), RenderMesh("m_host"), RenderMesh("s_vis"))),
				RenderGroup("p_hid", 500, listOf(RenderGroup("p_hid_child", 500, listOf(RenderMesh("m_hpart"))))),
				RenderGroup("p_guide", 500, listOf(RenderMesh("m_guide"))),
			),
		)
		val deformerInHiddenPart = Deformer.Rotation("d_rot", "Rot", parent = null, part = "p_hid_child", baseAngle = 0f, pivot = null)
		val glueWithHidden = Glue("g1", "m_vis", "m_hid", listOf(GluePair(0, 0, 0.5f, 0.5f)))
		val glueWithKept = Glue("g2", "m_vis", "m_mask", listOf(GluePair(0, 0, 0.5f, 0.5f)))

		val ir = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = emptyList(),
			parts = parts,
			rootChildren = listOf(ChildRef.PartRef("p_vis"), ChildRef.PartRef("p_hid"), ChildRef.PartRef("p_guide")),
			deformers = listOf(deformerInHiddenPart),
			meshes = listOf(visible, hiddenUnused, hiddenMask, hiddenPartMesh, guideMesh, sliceHost),
			surfaceSlices = listOf(slice),
			glues = listOf(glueWithHidden, glueWithKept),
			renderRoot = renderRoot,
			textures = Textures(
				pages = listOf(page(10), page(20), page(30)),
				bindings = mapOf("m_vis" to 0, "m_hid" to 1, "m_mask" to 0, "m_hpart" to 1, "m_guide" to 1, "m_host" to 2, "s_vis" to 2),
			),
		)

		val result = RigIrVisibility.filter(ir, RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false))
		assertEquals(setOf("p_vis"), result.keptParts)
		assertEquals(setOf("m_vis", "m_mask", "m_host"), result.keptMeshes)
		assertEquals(setOf("s_vis"), result.keptSlices)
		assertEquals(RigIrVisibility.OmissionReason.HIDDEN_MESH, result.omittedMeshes["m_hid"])
		assertEquals(RigIrVisibility.OmissionReason.HIDDEN_PART, result.omittedMeshes["m_hpart"])
		assertEquals(RigIrVisibility.OmissionReason.GUIDE_PART, result.omittedMeshes["m_guide"])

		val out = result.ir
		assertEquals(listOf("m_vis", "m_mask", "m_host"), out.meshes.map { it.id })
		assertEquals(listOf("s_vis"), out.surfaceSlices.map { it.id })
		assertEquals(listOf("p_vis"), out.parts.map { it.id })
		assertEquals(listOf("g2"), out.glues.map { it.id })
		assertNull(out.deformers.single().part)
		// Page 1 was only used by omitted meshes, so pages compact from [0, 1, 2] -> [0, 2] remapped to [0, 1].
		assertEquals(2, out.textures.pages.size)
		assertEquals(0, out.textures.bindings["m_vis"])
		assertEquals(0, out.textures.bindings["m_mask"])
		assertEquals(1, out.textures.bindings["m_host"])
		assertEquals(1, out.textures.bindings["s_vis"])
		assertFalse("m_hid" in out.textures.bindings)
		assertEquals(1, out.meshes.single { it.id == "m_host" }.page)
		assertEquals(1, out.surfaceSlices.single().page)
		assertTrue(out.renderRoot.children.size == 1)
	}
}
