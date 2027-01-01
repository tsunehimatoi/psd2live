/** Verifies canvas breadcrumb ancestor resolution, collapsing, and mode menu mapping. */
package io.github.psd2live.ui.views

import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.ShortcutAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanvasBreadcrumbAndModeMenuTest {
	private fun rotation(id: String, name: String, parent: String? = null) = Deformer.Rotation(
		id = DeformerId(id),
		name = name,
		parent = parent?.let(::DeformerId),
		partId = null,
		baseAngle = 0f,
		geometryGrid = null,
	)

	private fun warp(id: String, name: String, parent: String? = null) = Deformer.Warp(
		id = DeformerId(id),
		name = name,
		parent = parent?.let(::DeformerId),
		partId = null,
		rows = 2,
		columns = 2,
		isQuadTransform = false,
		geometryGrid = null,
	)

	private fun drawable(id: String, name: String, parent: String? = null) = Drawable(
		id = DrawableId(id),
		name = name,
		parentDeformerId = parent?.let(::DeformerId),
		blendMode = BlendMode.Normal,
		maskedBy = emptyList(),
		mesh = null,
		geometryGrid = null,
	)

	private fun puppet(deformers: List<Deformer>, drawables: List<Drawable>) = PuppetModel(
		parameters = emptyList(),
		parts = emptyList(),
		deformers = deformers,
		drawables = drawables,
		rootChildren = emptyList(),
		rootPartId = null,
	)

	@Test
	fun resolvesAncestorChainForLayerAndDeformer() {
		val model = puppet(
			deformers = listOf(
				rotation("rot_head", "Head Rot"),
				warp("warp_hair", "Hair Warp", parent = "rot_head"),
			),
			drawables = listOf(
				drawable("draw_bangs", "FrontBangs", parent = "warp_hair"),
				drawable("draw_side", "SideHair", parent = "warp_hair"),
			),
		)
		val layerByDrawable = mapOf("draw_bangs" to "layer_bangs", "draw_side" to "layer_side")

		val layerChain = resolveBreadcrumbChain(
			puppet = model,
			ownLayerIdByDrawableId = layerByDrawable,
			layerIdByDrawableId = layerByDrawable,
			hierarchyParentOverrides = emptyMap(),
			selectedLayerId = "layer_bangs",
			selectedLayerIds = setOf("layer_bangs", "layer_side"),
			selectedDeformerId = null,
		)
		assertNotNull(layerChain)
		assertEquals(listOf("Head Rot", "Hair Warp", "FrontBangs"), layerChain.nodes.map { it.label })
		assertEquals(
			listOf(BreadcrumbNodeKind.ROTATION, BreadcrumbNodeKind.WARP, BreadcrumbNodeKind.MESH),
			layerChain.nodes.map { it.kind },
		)
		assertEquals(listOf(1, 2, 0), layerChain.nodes.map { it.childCount })
		assertEquals(1, layerChain.extraSelectionCount)

		val deformerChain = resolveBreadcrumbChain(
			puppet = model,
			ownLayerIdByDrawableId = layerByDrawable,
			layerIdByDrawableId = layerByDrawable,
			hierarchyParentOverrides = emptyMap(),
			selectedLayerId = null,
			selectedLayerIds = emptySet(),
			selectedDeformerId = "warp_hair",
		)
		assertNotNull(deformerChain)
		assertEquals(listOf("Head Rot", "Hair Warp"), deformerChain.nodes.map { it.label })
		assertEquals(0, deformerChain.extraSelectionCount)

		assertNull(
			resolveBreadcrumbChain(
				puppet = model,
				ownLayerIdByDrawableId = layerByDrawable,
				layerIdByDrawableId = layerByDrawable,
				hierarchyParentOverrides = emptyMap(),
				selectedLayerId = null,
				selectedLayerIds = emptySet(),
				selectedDeformerId = null,
			),
		)
	}

	@Test
	fun respectsHierarchyParentOverridesAndGuardsCycles() {
		val model = puppet(
			deformers = listOf(
				rotation("rot_a", "Root A"),
				warp("warp_b", "Warp B", parent = "rot_a"),
			),
			drawables = listOf(drawable("draw_1", "Part 1", parent = "warp_b")),
		)
		val map = mapOf("draw_1" to "layer_1")

		// Reparent warp_b to root (null)
		val reparented = resolveBreadcrumbChain(
			puppet = model,
			ownLayerIdByDrawableId = map,
			layerIdByDrawableId = map,
			hierarchyParentOverrides = mapOf("warp_b" to null),
			selectedLayerId = "layer_1",
			selectedLayerIds = setOf("layer_1"),
			selectedDeformerId = null,
		)
		assertNotNull(reparented)
		assertEquals(listOf("Warp B", "Part 1"), reparented.nodes.map { it.label })

		// Cyclic override must terminate safely
		val cyclic = resolveBreadcrumbChain(
			puppet = model,
			ownLayerIdByDrawableId = map,
			layerIdByDrawableId = map,
			hierarchyParentOverrides = mapOf("rot_a" to "warp_b"),
			selectedLayerId = "layer_1",
			selectedLayerIds = setOf("layer_1"),
			selectedDeformerId = null,
		)
		assertNotNull(cyclic)
		assertEquals(listOf("Root A", "Warp B", "Part 1"), cyclic.nodes.map { it.label })
	}

	@Test
	fun resolvesDirectChildrenWithDeformersFirstAndActivePathMarked() {
		val model = puppet(
			deformers = listOf(
				rotation("rot_head", "Head Rot"),
				warp("warp_hair", "Hair Warp", parent = "rot_head"),
				warp("warp_face", "Face Warp", parent = "rot_head"),
			),
			drawables = listOf(
				drawable("draw_ear", "Ear", parent = "rot_head"),
				drawable("draw_bangs", "Bangs", parent = "warp_hair"),
			),
		)
		val map = mapOf("draw_ear" to "layer_ear", "draw_bangs" to "layer_bangs")

		val children = resolveBreadcrumbChildren(
			parentDeformerId = "rot_head",
			puppet = model,
			ownLayerIdByDrawableId = map,
			layerIdByDrawableId = map,
			hierarchyParentOverrides = emptyMap(),
			activeChainIds = setOf("rot_head", "warp_hair", "draw_bangs"),
		)
		assertEquals(listOf("Hair Warp", "Face Warp", "Ear"), children.map { it.label })
		assertTrue(children[0].isDeformer && children[0].isCurrentPath)
		assertTrue(children[1].isDeformer && !children[1].isCurrentPath)
		assertFalse(children[2].isDeformer)
		assertEquals("layer_ear", children[2].selectionId)
	}

	@Test
	fun collapsesMiddleAncestorsWhenChainExceedsFourItems() {
		val nodes = listOf("Root", "Body", "Head", "Hair", "Bangs").mapIndexed { idx, name ->
			BreadcrumbNode(
				id = "n$idx",
				selectionId = "n$idx",
				label = name,
				kind = if (idx == 4) BreadcrumbNodeKind.MESH else BreadcrumbNodeKind.WARP,
				isDeformer = idx < 4,
				childCount = if (idx < 4) 1 else 0,
			)
		}

		val shortCollapsed = collapseBreadcrumbChain(nodes.take(4))
		assertEquals(4, shortCollapsed.leading.size)
		assertTrue(shortCollapsed.collapsed.isEmpty())
		assertTrue(shortCollapsed.trailing.isEmpty())

		val longCollapsed = collapseBreadcrumbChain(nodes)
		assertEquals(listOf("Root"), longCollapsed.leading.map { it.label })
		assertEquals(listOf("Body", "Head"), longCollapsed.collapsed.map { it.label })
		assertEquals(listOf("Hair", "Bangs"), longCollapsed.trailing.map { it.label })
	}

	@Test
	fun modeMenuPresentsFiveEditModesPlusPreviewWithUnifiedRig() {
		assertEquals(
			listOf(
				CanvasModeChoice.RIG,
				CanvasModeChoice.MESH,
				CanvasModeChoice.SIMULATE,
				CanvasModeChoice.SKELETON,
				CanvasModeChoice.PAINT,
				CanvasModeChoice.PREVIEW,
			),
			CanvasModeChoice.entries,
		)
		assertEquals(EditHierarchyMode.DEFORM, CanvasModeChoice.RIG.mode)
		assertEquals(EditHierarchyMode.EDIT, CanvasModeChoice.MESH.mode)
		assertNull(CanvasModeChoice.PREVIEW.mode)

		assertEquals(CanvasModeChoice.RIG, CanvasModeChoice.of(EditHierarchyMode.SELECT))
		assertEquals(CanvasModeChoice.RIG, CanvasModeChoice.of(EditHierarchyMode.DEFORM))
		assertEquals(CanvasModeChoice.MESH, CanvasModeChoice.of(EditHierarchyMode.EDIT))
		assertEquals(CanvasModeChoice.PREVIEW, CanvasModeChoice.of(CanvasMode.PREVIEW, EditHierarchyMode.DEFORM))

		assertEquals(CanvasModeChoice.RIG, CanvasModeChoice.forShortcut(ShortcutAction.MODE_SELECT))
		assertEquals(CanvasModeChoice.RIG, CanvasModeChoice.forShortcut(ShortcutAction.MODE_DEFORM))
		assertEquals(CanvasModeChoice.MESH, CanvasModeChoice.forShortcut(ShortcutAction.MODE_EDIT))
		assertEquals(CanvasModeChoice.PREVIEW, CanvasModeChoice.forShortcut(ShortcutAction.MODE_PREVIEW))
	}
}
