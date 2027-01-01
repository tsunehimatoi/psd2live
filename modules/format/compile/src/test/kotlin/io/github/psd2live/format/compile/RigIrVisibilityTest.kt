/** Verifies visibility filtering, atlas page compaction and dead-pixel clearing, and pruning of unused rig nodes. */
package io.github.psd2live.format.compile

import io.github.psd2live.format.model.*
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
		val visible = Mesh("m_vis", "Visible", "d_rot", geometry = quad(), offsets = null, maskedBy = listOf("m_mask"), visible = true, page = 0)
		val hiddenUnused = Mesh("m_hid", "Hidden", "d_dead", geometry = quad(), offsets = null, visible = false, page = 1)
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
		val deadDeformer = Deformer.Rotation("d_dead", "DeadRot", parent = null, part = "p_vis", baseAngle = 0f, pivot = null)
		val glueWithHidden = Glue("g1", "m_vis", "m_hid", listOf(GluePair(0, 0, 0.5f, 0.5f)))
		val glueWithKept = Glue("g2", "m_vis", "m_mask", listOf(GluePair(0, 0, 0.5f, 0.5f)))

		val ir = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = emptyList(),
			parts = parts,
			rootChildren = listOf(ChildRef.PartRef("p_vis"), ChildRef.PartRef("p_hid"), ChildRef.PartRef("p_guide")),
			deformers = listOf(deformerInHiddenPart, deadDeformer),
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
		assertEquals(listOf("d_rot"), out.deformers.map { it.id })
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

	@Test fun remapsTilePagesRetainsRenderGroupMasksAndHonorsPreExcludedMeshes() {
		val visible = Mesh("m_vis", "Visible", null, geometry = quad(), offsets = null, visible = true, page = 0, tile = "t_vis")
		val droppedNoGeo = Mesh("m_nogeo", "NoGeo", null, geometry = null, offsets = null, maskedBy = listOf("m_dropped_mask"), visible = true, page = 1)
		val droppedMask = Mesh("m_dropped_mask", "DroppedMask", null, geometry = quad(), offsets = null, visible = false, page = 1, tile = "t_drop")
		val groupMask = Mesh("m_group_mask", "GroupMask", null, geometry = quad(), offsets = null, visible = false, page = 2, tile = "t_gmask")
		val parts = listOf(
			Part(
				id = "p_vis",
				name = "Visible",
				children = listOf(ChildRef.MeshRef("m_vis"), ChildRef.MeshRef("m_nogeo"), ChildRef.MeshRef("m_dropped_mask"), ChildRef.MeshRef("m_group_mask")),
				visible = true,
			),
		)
		val renderRoot = RenderGroup(
			part = null,
			drawOrder = 500,
			children = listOf(
				RenderGroup(
					part = "p_vis",
					drawOrder = 500,
					children = listOf(RenderMesh("m_vis"), RenderMesh("m_nogeo"), RenderMesh("m_dropped_mask"), RenderMesh("m_group_mask")),
					composite = Composite(maskedBy = listOf("m_group_mask")),
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = emptyList(),
			parts = parts,
			rootChildren = listOf(ChildRef.PartRef("p_vis")),
			meshes = listOf(visible, droppedNoGeo, droppedMask, groupMask),
			renderRoot = renderRoot,
			textures = Textures(
				pages = listOf(page(1), page(2), page(3)),
				bindings = mapOf("m_vis" to 0, "m_dropped_mask" to 1, "m_group_mask" to 2),
				tilePages = listOf(PageSize(16, 16), PageSize(16, 16), PageSize(16, 16)),
				tiles = listOf(
					TextureTile("t_vis", "Vis", 16, 16, TilePlacement(0, 0f, 0f, 1f, 1f, 0f), null),
					TextureTile("t_drop", "Drop", 16, 16, TilePlacement(1, 0f, 0f, 1f, 1f, 0f), null),
					TextureTile("t_gmask", "GMask", 16, 16, TilePlacement(2, 0f, 0f, 1f, 1f, 0f), null),
				),
			),
		)

		val resolved = RigIrVisibility.resolve(
			ir = ir,
			options = RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false),
			preExcludedMeshes = setOf("m_nogeo"),
		)
		assertEquals(setOf("m_vis", "m_group_mask"), resolved.keptMeshes)
		assertFalse("m_dropped_mask" in resolved.keptMeshes, "Mask only referenced by pre-excluded mesh must be omitted")

		val filtered = RigIrVisibility.filter(ir, RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false))
		assertTrue("m_group_mask" in filtered.keptMeshes, "Hidden mask referenced on RenderGroup.composite must be kept")
		// Drop page 1 by removing m_nogeo first, then check tile page remapping 2 -> 1.
		val withoutNoGeo = ir.copy(meshes = listOf(visible, droppedMask, groupMask))
		val remapped = RigIrVisibility.filter(withoutNoGeo, RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false))
		assertEquals(2, remapped.ir.textures.pages.size)
		assertEquals(2, remapped.ir.textures.tilePages.size)
		val tileById = remapped.ir.textures.tiles.associateBy { it.id }
		assertEquals(0, tileById.getValue("t_vis").placement?.page)
		assertNull(tileById.getValue("t_drop").placement)
		assertEquals(1, tileById.getValue("t_gmask").placement?.page)
	}

	@Test fun clearsDeadPixelsOnSharedAtlasPageWhilePreservingDilationAndUnchangedPages() {
		val w = 128
		val h = 128
		// High-entropy pixels in both regions so clearing dead region measurably reduces PNG size.
		val sharedPixels = IntArray(w * h)
		for (y in 8 until 40) {
			for (x in 8 until 40) {
				sharedPixels[y * w + x] = (0xFF shl 24) or (((x * 7 + y * 13) and 0xFF) shl 16) or (((x * 11) and 0xFF) shl 8) or ((y * 17) and 0xFF)
			}
		}
		// Dilation border pixel 3px outside the surviving quad [8..40) -> at (42, 20), must survive 4px dilation!
		sharedPixels[20 * w + 42] = 0xFF112233.toInt()
		// Omitted mesh region [72..120) x [72..120) with noisy pixels that must be cleared to 0.
		for (y in 72 until 120) {
			for (x in 72 until 120) {
				sharedPixels[y * w + x] = (0xFF shl 24) or (((x * 37 + y * 53) and 0xFF) shl 16) or (((x * 19 + y * 29) and 0xFF) shl 8) or (((x * 41 + y * 7) and 0xFF))
			}
		}
		// Slice region [8..40) x [80..112) used by a surviving surface slice on the same shared page.
		for (y in 80 until 112) {
			for (x in 8 until 40) {
				sharedPixels[y * w + x] = 0xFF44AA88.toInt()
			}
		}
		val sharedPng = PngEncoder.encode(w, h, sharedPixels)

		val unchangedPixels = IntArray(32 * 32) { i -> 0xFF000000.toInt() or (i * 13 and 0xFFFFFF) }
		val unchangedPng = PngEncoder.encode(32, 32, unchangedPixels)

		val visGeom = MeshGeometry(
			positions = Floats.values(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			uvs = Floats.values(8f / w, 8f / h, 40f / w, 8f / h, 40f / w, 40f / h, 8f / w, 40f / h),
			indices = Ints.values(0, 1, 2, 0, 2, 3),
		)
		val omittedGeom = MeshGeometry(
			positions = Floats.values(0f, 0f, 48f, 0f, 48f, 48f, 0f, 48f),
			uvs = Floats.values(72f / w, 72f / h, 120f / w, 72f / h, 120f / w, 120f / h, 72f / w, 120f / h),
			indices = Ints.values(0, 1, 2, 0, 2, 3),
		)
		val sliceUvs = Floats.values(8f / w, 80f / h, 40f / w, 80f / h, 40f / w, 112f / h, 8f / w, 112f / h)
		val ir = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = emptyList(),
			parts = listOf(Part("p_main", "Main", listOf(ChildRef.MeshRef("m_vis"), ChildRef.MeshRef("m_hid"), ChildRef.MeshRef("m_other"), ChildRef.MeshRef("s_vis")))),
			rootChildren = listOf(ChildRef.PartRef("p_main")),
			meshes = listOf(
				Mesh("m_vis", "Vis", null, geometry = visGeom, offsets = null, visible = true, page = 0),
				Mesh("m_hid", "Hid", null, geometry = omittedGeom, offsets = null, visible = false, page = 0),
				Mesh("m_other", "Other", null, geometry = quad(), offsets = null, visible = true, page = 1),
			),
			surfaceSlices = listOf(
				SurfaceSlice("s_vis", "Slice", meshId = "m_vis", indices = Ints.values(0, 1, 2, 0, 2, 3), uvs = sliceUvs, part = "p_main", visible = true, page = 0),
			),
			renderRoot = RenderGroup(null, 500, listOf(RenderMesh("m_vis"), RenderMesh("m_hid"), RenderMesh("m_other"), RenderMesh("s_vis"))),
			textures = Textures(
				pages = listOf(
					TexturePage(w, h, Bytes.wrap(sharedPng)),
					TexturePage(32, 32, Bytes.wrap(unchangedPng)),
				),
				bindings = mapOf("m_vis" to 0, "m_hid" to 0, "s_vis" to 0, "m_other" to 1),
			),
		)

		val opts = RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false)
		val res1 = RigIrVisibility.filter(ir, opts)
		val res2 = RigIrVisibility.filter(ir, opts)

		val outPage0 = res1.ir.textures.pages[0].png.shared()
		val outPage1 = res1.ir.textures.pages[1].png.shared()
		assertContentEquals(outPage0, res2.ir.textures.pages[0].png.shared(), "Atlas clearing must be deterministic")
		assertContentEquals(unchangedPng, outPage1, "Unchanged page must remain byte-for-byte identical")
		assertTrue(outPage0.size < sharedPng.size, "Cleared PNG (${outPage0.size}) should be smaller than original (${sharedPng.size})")

		val decoded = assertNotNull(ImageIO.read(ByteArrayInputStream(outPage0)))
		val outArgb = IntArray(w * h)
		decoded.getRGB(0, 0, w, h, outArgb, 0, w)
		// Surviving mesh interior pixels remain intact.
		assertEquals(sharedPixels[20 * w + 20], outArgb[20 * w + 20])
		// Dilation border pixel (3px outside mesh UV) remains intact.
		assertEquals(sharedPixels[20 * w + 42], outArgb[20 * w + 42])
		// Surviving slice interior pixels remain intact.
		assertEquals(0xFF44AA88.toInt(), outArgb[96 * w + 20])
		// Omitted mesh region pixels are cleared to transparent black.
		assertEquals(0, outArgb[96 * w + 96])
		assertEquals(0, outArgb[75 * w + 75])
		assertEquals(0, outArgb[115 * w + 115])
	}

	@Test fun prunesDeadDeformerAndBoneSubtreesWithoutDanglingReferences() {
		val dRoot = Deformer.Rotation("d_root", "Root", parent = null, part = null, baseAngle = 0f, pivot = null)
		val dChild = Deformer.Warp("d_child", "Child", parent = "d_root", part = null, rows = 1, columns = 1, bilinear = true, lattice = null)
		val dInflChain = Deformer.Rotation("d_infl", "Infl", parent = "d_root", part = null, baseAngle = 0f, pivot = null)
		val dColl = Deformer.Rotation("d_coll", "Coll", parent = null, part = null, baseAngle = 0f, pivot = null)
		val dVbParent = Deformer.Rotation("d_vb_parent", "VbParent", parent = null, part = null, baseAngle = 0f, pivot = null)
		val dDeadRoot = Deformer.Rotation("d_dead_root", "DeadRoot", parent = null, part = null, baseAngle = 0f, pivot = null)
		val dDeadChild = Deformer.Rotation("d_dead_child", "DeadChild", parent = "d_dead_root", part = null, baseAngle = 0f, pivot = null)
		val dDeadColl = Deformer.Rotation("d_dead_coll", "DeadColl", parent = null, part = null, baseAngle = 0f, pivot = null)

		val bRoot = Bone("b_root", "BoneRoot", parent = "d_root")
		val bChild = Bone("b_child", "BoneChild", parent = "b_root")
		val bDead = Bone("b_dead", "BoneDead", parent = "d_dead_root")

		val visMesh = Mesh(
			id = "m_vis",
			name = "Vis",
			parent = "d_child",
			geometry = quad(),
			offsets = null,
			visible = true,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("b_child"), Floats.values(1f, 1f, 1f, 1f)),
				DeformInfluence(InfluenceSource.DeformerChain("d_infl"), Floats.values(1f, 1f, 1f, 1f)),
			),
		)
		val hidMesh = Mesh(
			id = "m_hid",
			name = "Hid",
			parent = "d_dead_child",
			geometry = quad(),
			offsets = null,
			visible = false,
			influences = listOf(DeformInfluence(InfluenceSource.Bone("b_dead"), Floats.values(1f, 1f, 1f, 1f))),
		)
		val ir = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = emptyList(),
			deformers = listOf(dRoot, dChild, dInflChain, dColl, dVbParent, dDeadRoot, dDeadChild, dDeadColl),
			bones = listOf(bRoot, bChild, bDead),
			meshes = listOf(visMesh, hidMesh),
			renderRoot = RenderGroup(null, 500, listOf(RenderMesh("m_vis"), RenderMesh("m_hid"))),
			advanced = AdvancedIR(
				virtualBones = listOf(Deformer.Rotation("vb1", "VB1", parent = "d_vb_parent", part = null, baseAngle = 0f, pivot = null)),
				colliders = listOf(
					ColliderIR("c_live", capsule = false, deformer = "d_coll", mesh = null, radiusA = 5f),
					ColliderIR("c_dead", capsule = false, deformer = "d_dead_coll", mesh = "m_hid", radiusA = 5f),
				),
			),
		)

		val out = RigIrVisibility.filter(ir, RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false)).ir
		assertEquals(setOf("d_root", "d_child", "d_infl", "d_coll", "d_vb_parent"), out.deformers.map { it.id }.toSet())
		assertEquals(setOf("b_root", "b_child"), out.bones.map { it.id }.toSet())
	}

	@Test fun prunesEmptyPartsAndRenderGroupsWhileProtectingReferencedParts() {
		val visMesh = Mesh("m_vis", "Vis", null, geometry = quad(), offsets = null, visible = true)
		val hidMesh = Mesh("m_hid", "Hid", null, geometry = quad(), offsets = null, visible = false)
		val noGeoMesh = Mesh("m_nogeo", "NoGeo", null, geometry = null, offsets = null, visible = true)
		val parts = listOf(
			Part("p_root", "Root", emptyList()),
			Part("p_vis", "Vis", listOf(ChildRef.MeshRef("m_vis")), composite = Composite(maskedByParts = listOf("p_mask_ref"))),
			Part("p_empty_parent", "EmptyParent", listOf(ChildRef.PartRef("p_empty_child"))),
			Part("p_empty_child", "EmptyChild", listOf(ChildRef.MeshRef("m_hid"), ChildRef.MeshRef("m_nogeo"))),
			Part("p_pose_a", "PoseA", emptyList()),
			Part("p_pose_link", "PoseLink", emptyList()),
			Part("p_clip_op", "ClipOpacity", emptyList()),
			Part("p_mask_ref", "MaskRef", emptyList()),
		)
		val renderRoot = RenderGroup(
			null,
			500,
			listOf(
				RenderGroup("p_vis", 500, listOf(RenderMesh("m_vis"))),
				RenderGroup("p_empty_parent", 500, listOf(RenderGroup("p_empty_child", 500, listOf(RenderMesh("m_hid"), RenderMesh("m_nogeo"))))),
			),
		)
		val ir = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = emptyList(),
			parts = parts,
			rootChildren = parts.map { ChildRef.PartRef(it.id) },
			rootPart = "p_root",
			meshes = listOf(visMesh, hidMesh, noGeoMesh),
			renderRoot = renderRoot,
			clips = listOf(
				Clip(
					id = "c1", name = "C1", group = "Idle", file = "c1", duration = 1f, fps = 30f, loop = false, curves = emptyList(),
					targetCurves = listOf(TargetCurve(CurveTarget.PartOpacity("p_clip_op"), 0f, 1f, emptyList())),
				),
			),
			advanced = AdvancedIR(
				pose = PoseIR(0.5f, listOf(listOf(PoseEntry("p_pose_a", listOf("p_pose_link")), PoseEntry("p_vis")))),
			),
		)

		val res = RigIrVisibility.filter(ir, RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false))
		assertEquals(setOf("m_vis"), res.keptMeshes)
		assertEquals(setOf("p_root", "p_vis", "p_pose_a", "p_pose_link", "p_clip_op", "p_mask_ref"), res.keptParts)
		assertFalse("p_empty_parent" in res.keptParts)
		assertFalse("p_empty_child" in res.keptParts)
		assertEquals(1, res.ir.renderRoot.children.size)
		assertEquals("p_vis", (res.ir.renderRoot.children.single() as RenderGroup).part)
	}

	@Test fun resolveExcludesOrphanedSlicesWhoseHostIsPreExcludedAndDropsTheirMasks() {
		val liveHost = Mesh("m_live", "Live", null, geometry = quad(), offsets = null, visible = true, page = 0)
		val droppedHost = Mesh("m_dropped", "Dropped", null, geometry = null, offsets = null, visible = true, page = 0)
		val orphanMask = Mesh("m_orphan_mask", "OrphanMask", null, geometry = quad(), offsets = null, visible = false, page = 0)
		val liveMask = Mesh("m_live_mask", "LiveMask", null, geometry = quad(), offsets = null, visible = false, page = 0)
		val liveMaskedByDroppedSlice = Mesh("m_user", "User", null, geometry = quad(), offsets = null, maskedBy = listOf("s_hidden_orphan"), visible = true, page = 0)

		val orphanSlice = SurfaceSlice(
			id = "s_orphan", name = "Orphan", meshId = "m_dropped", indices = Ints.values(0, 1, 2),
			maskedBy = listOf("m_orphan_mask"), visible = true, page = 0,
		)
		val hiddenOrphanSlice = SurfaceSlice(
			id = "s_hidden_orphan", name = "HiddenOrphan", meshId = "m_dropped", indices = Ints.values(0, 1, 2),
			visible = false, page = 0,
		)
		val liveSlice = SurfaceSlice(
			id = "s_live", name = "LiveSlice", meshId = "m_live", indices = Ints.values(0, 1, 2),
			maskedBy = listOf("m_live_mask"), visible = true, page = 0,
		)
		val ir = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = emptyList(),
			meshes = listOf(liveHost, droppedHost, orphanMask, liveMask, liveMaskedByDroppedSlice),
			surfaceSlices = listOf(orphanSlice, hiddenOrphanSlice, liveSlice),
		)

		val strict = RigIrVisibility.resolve(
			ir = ir,
			options = RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false),
			preExcludedMeshes = setOf("m_dropped"),
		)
		assertFalse("s_orphan" in strict.keptSlices, "Slice whose host is pre-excluded must not remain in keptSlices")
		assertFalse("s_hidden_orphan" in strict.keptSlices, "Hidden slice on pre-excluded host must not be revived as a mask")
		assertTrue("s_live" in strict.keptSlices)
		assertFalse("m_orphan_mask" in strict.keptMeshes, "Hidden mask used only by orphaned slice must not be retained")
		assertTrue("m_live_mask" in strict.keptMeshes, "Hidden mask used by surviving slice must be retained")

		val permissive = RigIrVisibility.resolve(
			ir = ir,
			options = RigIrVisibility.Options(hiddenParts = true, hiddenMeshes = true, guideParts = true),
			preExcludedMeshes = setOf("m_dropped"),
		)
		assertFalse("s_orphan" in permissive.keptSlices, "Orphaned slice must be excluded even when no visibility omissions occur")
		assertFalse("s_hidden_orphan" in permissive.keptSlices)
		assertTrue("s_live" in permissive.keptSlices)
	}

	@Test fun preservesMaskedByPartsTransformOwnerPartsAndSliceHostPageFallback() {
		val visible = Mesh("m_vis", "Visible", "d_owner", geometry = quad(), offsets = null, visible = true, page = 0)
		val hiddenUnused = Mesh("m_unused", "Unused", null, geometry = quad(), offsets = null, visible = false, page = 1)
		val hiddenMask = Mesh("m_mask", "Mask", null, geometry = quad(), offsets = null, visible = false, page = 0)
		val host = Mesh("m_host", "Host", "b_owner", geometry = quad(), offsets = null, visible = false, page = 2)
		val slice = SurfaceSlice("s_vis", "Slice", meshId = "m_host", indices = Ints.values(0, 1, 2), part = "p_vis", visible = true, page = -1)
		val def = Deformer.Rotation("d_owner", "OwnerDef", parent = null, part = "p_def_owner", baseAngle = 0f, pivot = null)
		val bone = Bone("b_owner", "OwnerBone", parent = null, part = "p_bone_owner")
		val parts = listOf(
			Part("p_vis", "Visible", listOf(ChildRef.MeshRef("m_vis"), ChildRef.MeshRef("m_unused"), ChildRef.MeshRef("m_host"), ChildRef.MeshRef("s_vis")),
				groupMode = GroupMode.ISOLATED, composite = Composite(maskedByParts = listOf("p_mask"))),
			Part("p_mask", "MaskPart", listOf(ChildRef.MeshRef("m_mask")), visible = true),
			Part("p_def_owner", "DefOwner", emptyList(), visible = true),
			Part("p_bone_owner", "BoneOwner", emptyList(), visible = true),
		)
		val ir = RigIR(
			canvas = Canvas(64f, 64f),
			parameters = emptyList(),
			parts = parts,
			rootChildren = parts.map { ChildRef.PartRef(it.id) },
			deformers = listOf(def),
			bones = listOf(bone),
			meshes = listOf(visible, hiddenUnused, hiddenMask, host),
			surfaceSlices = listOf(slice),
			textures = Textures(
				pages = listOf(page(1), page(2), page(3)),
				bindings = mapOf("m_vis" to 0, "m_unused" to 1, "m_mask" to 0, "m_host" to 2),
			),
		)
		val res = RigIrVisibility.filter(ir, RigIrVisibility.Options(hiddenParts = false, hiddenMeshes = false, guideParts = false))
		assertTrue("m_mask" in res.keptMeshes, "Hidden mesh in maskedByParts target must be retained")
		assertTrue("p_def_owner" in res.keptParts, "Owning part of live deformer must be retained")
		assertTrue("p_bone_owner" in res.keptParts, "Owning part of live bone must be retained")
		assertEquals(2, res.ir.textures.pages.size, "Unused page 1 should compact out while retaining slice host page 2 -> 1")
		assertEquals(1, res.ir.meshes.single { it.id == "m_host" }.page)
	}
}
