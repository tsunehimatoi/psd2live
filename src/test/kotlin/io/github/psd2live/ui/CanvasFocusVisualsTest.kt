package io.github.psd2live.ui

import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigInformationOverlay
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.HOVER_TINT_STRENGTH
import io.github.psd2live.render.MeshWireframe
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.state.CanvasFocusMode
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TabViewOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasFocusVisualsTest {
	@Test
	fun defaultTabViewOptionsAreFullOpacityNormalFocusMode() {
		val defaults = TabViewOptions.Default
		assertEquals(CanvasFocusMode.NORMAL, defaults.focusMode)
		assertFalse(defaults.dimUnselected)
		assertFalse(defaults.filterSelectedOnly)
		assertEquals(0.55f, defaults.dimUnselectedOpacity)
		assertFalse(defaults.showAllDeformers)
	}

	@Test
	fun focusModeCyclesAndSyncsLegacyFlags() {
		val start = TabViewOptions.Default
		val dim = start.cycleFocusMode()
		assertEquals(CanvasFocusMode.DIM, dim.focusMode)
		assertTrue(dim.dimUnselected)
		assertFalse(dim.filterSelectedOnly)

		val solo = dim.cycleFocusMode()
		assertEquals(CanvasFocusMode.SOLO, solo.focusMode)
		assertFalse(solo.dimUnselected)
		assertTrue(solo.filterSelectedOnly)

		val backToNormal = solo.cycleFocusMode()
		assertEquals(CanvasFocusMode.NORMAL, backToNormal.focusMode)
		assertFalse(backToNormal.dimUnselected)
		assertFalse(backToNormal.filterSelectedOnly)
	}

	@Test
	fun dimOpacityIsClampedOnNormalize() {
		assertEquals(0.15f, TabViewOptions(dimUnselectedOpacity = 0.01f).normalized().dimUnselectedOpacity)
		assertEquals(0.85f, TabViewOptions(dimUnselectedOpacity = 0.99f).normalized().dimUnselectedOpacity)
	}

	@Test
	fun focusModeCycleShortcutIsAltH() {
		assertEquals("Alt+H", Keymap.DEFAULT.labelFor(ShortcutAction.FOCUS_MODE_CYCLE))
	}

	@Test
	fun artworkDefaultsUseSubtleHoverTintAnd55PercentDim() {
		assertEquals(0.06f, HOVER_TINT_STRENGTH)
		assertEquals(0.55f, ArtworkOptions().dimmedAlphaMultiplier)
	}

	@Test
	fun meshBoundaryEdgesExcludeSharedInteriorDiagonal() {
		// Quad made of two triangles (0,1,2) and (0,2,3): diagonal (0,2) is shared, 4 perimeter edges remain.
		val indices = intArrayOf(0, 1, 2, 0, 2, 3)
		val boundary = MeshWireframe.boundaryEdges(indices)
		assertEquals(8, boundary.size)
		val pairs = (0 until boundary.size step 2).map { minOf(boundary[it], boundary[it + 1]) to maxOf(boundary[it], boundary[it + 1]) }.toSet()
		assertEquals(setOf(0 to 1, 1 to 2, 2 to 3, 0 to 3), pairs)
	}

	@Test
	fun activeHierarchyDeformerIdsWalksAncestorsOfSelectedPartOrDeformer() {
		val root = Deformer.Rotation(DeformerId("root"), "Root", null, null, 0f, null)
		val head = Deformer.Warp(DeformerId("head"), "Head", DeformerId("root"), null, 2, 2, false, null)
		val hair = Deformer.Warp(DeformerId("hair"), "Hair", DeformerId("head"), null, 2, 2, false, null)
		val unrelated = Deformer.Warp(DeformerId("arm"), "Arm", DeformerId("root"), null, 2, 2, false, null)
		val bangs = Drawable(DrawableId("bangs"), "Bangs", DeformerId("hair"), BlendMode.Normal, emptyList(),
			DrawableMesh(FloatArray(6), FloatArray(6), intArrayOf(0, 1, 2)), null)
		val model = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = listOf(root, head, hair, unrelated),
			drawables = listOf(bangs),
			rootChildren = emptyList(),
			rootPartId = null,
		)

		val forMesh = RigInformationOverlay.activeHierarchyDeformerIds(model, selectedDeformerId = null, selectedDrawableIds = setOf("bangs"))
		assertEquals(setOf("hair", "head", "root"), forMesh)

		val forDeformer = RigInformationOverlay.activeHierarchyDeformerIds(model, selectedDeformerId = "head")
		assertEquals(setOf("head", "root"), forDeformer)

		val forNothing = RigInformationOverlay.activeHierarchyDeformerIds(model, selectedDeformerId = null)
		assertEquals(emptySet(), forNothing)
	}

	@Test
	fun warpCornerBadgeIsOffsetOutsideTopLeftCornerHandle() {
		// 1x1 warp lattice with top-left corner at world (0, 0), right at (100, 0), down at (0, -100)
		val world = floatArrayOf(
			0f, 0f,
			100f, 0f,
			0f, -100f,
			100f, -100f,
		)
		val viewport = CanvasViewport(scale = 1.0, offsetX = 200.0, offsetY = 200.0, canvasWidth = 1000f, canvasHeight = 1000f)
		val outline = RigCanvasSupport.DeformerOutline("w1", world, columns = 1, depth = 0)
		val corners = RigCanvasSupport.deformerCorners(listOf(outline), viewport)
		val badge = corners.getValue("w1")
		val cornerScreenX = viewport.x(0f)
		val cornerScreenY = viewport.yFromWorld(0f)
		// Top-left Bezier corner handle sits at (cornerScreenX, cornerScreenY); badge is offset by (-12, -12).
		assertFalse(badge.contains(cornerScreenX, cornerScreenY))
		assertTrue(badge.bounds.x < cornerScreenX.toInt())
		assertTrue(badge.bounds.y < cornerScreenY.toInt())
	}
}
