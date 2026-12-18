package io.github.psd2live.ui

import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigInformationOverlay
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.FillBatch
import io.github.psd2live.render.HOVER_TINT_STRENGTH
import io.github.psd2live.render.LineBatch
import io.github.psd2live.render.MeshWireframe
import io.github.psd2live.render.PointBatch
import io.github.psd2live.render.PolylineBatch
import io.github.psd2live.render.RigGuides
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.views.effectiveSelectedLayerIds
import io.github.psd2live.ui.views.shouldRenderMeshWireframe
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.state.CanvasFocusMode
import io.github.psd2live.ui.state.CanvasModeSession
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.MeshWireframeScope
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.WorkspaceStateCodec
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
	fun warpCornerBadgeAlignsCleanlyWithTopLeftCorner() {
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
		val cornerScreenX = viewport.x(0f).toInt()
		val cornerScreenY = viewport.yFromWorld(0f).toInt()
		// Corner tab aligns flush with the deformer's top-left corner (no floating -12px offset).
		assertEquals(cornerScreenX, badge.bounds.x)
		assertEquals(cornerScreenY, badge.bounds.y)
	}

	@Test
	fun cleanDeformerLabelStripsModifierTagAndTruncatesLongNames() {
		assertEquals("头部容器", RigInformationOverlay.cleanDeformerLabel("头部容器 [modifier:m1:7368617265642f]"))
		assertEquals("Head Warp", RigInformationOverlay.cleanDeformerLabel("Head Warp"))
		val longName = "VeryLongDeformerNameExceedingTwentyFourChars"
		val truncated = RigInformationOverlay.cleanDeformerLabel(longName)
		assertTrue(truncated.length <= RigInformationOverlay.MAX_DEFORMER_LABEL_CHARS)
		assertTrue(truncated.endsWith("…"))
		assertFalse(truncated.contains("[modifier:"))
	}

	@Test
	fun warpGuidesRenderSubtleInnerGridAndOuterBorderWithoutTriangleCornerBadge() {
		val wSelected = Deformer.Warp(DeformerId("w_sel"), "Selected Warp", null, null, 2, 2, false, null)
		val wOther = Deformer.Warp(DeformerId("w_other"), "Other Warp", null, null, 2, 2, false, null)
		val model = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = listOf(wSelected, wOther),
			drawables = emptyList(),
			rootChildren = emptyList(),
			rootPartId = null,
		)
		// 3x3 grid points (9 vertices = 18 floats) for a 2x2 warp
		val grid = FloatArray(18) { i -> ((i / 2) % 3) * 50f * (if (i % 2 == 0) 1f else -1f) }
		val points = mapOf("w_sel" to grid, "w_other" to grid)
		val layers = RigInformationOverlay.warpLayers(
			model = model,
			points = points,
			ids = setOf("w_sel", "w_other"),
			selectedDeformerId = "w_sel",
			hoveredDeformerId = null,
			dimUnselected = false,
		)
		val selLayer = layers.first { it.warp.id.raw == "w_sel" }
		val otherLayer = layers.first { it.warp.id.raw == "w_other" }
		assertTrue(selLayer.isSelected)
		assertFalse(otherLayer.isSelected)
		assertEquals(0, otherLayer.pointRadius)
		assertTrue(selLayer.wireColor.alpha > otherLayer.wireColor.alpha)
		assertTrue(otherLayer.innerWireColor.alpha < otherLayer.wireColor.alpha)

		val viewport = CanvasViewport(scale = 1.0, offsetX = 0.0, offsetY = 0.0, canvasWidth = 1000f, canvasHeight = 1000f)
		val corners = RigCanvasSupport.deformerCorners(RigCanvasSupport.deformerOutlines(model, points), viewport)

		// Unselected 2x2 warp: subtle inner grid (4 interior segments = 16 floats) + outer perimeter (8 segments = 32 floats),
		// no point dots, and NO triangular corner wedge FillBatch.
		val otherGuides = RigGuides(viewport).apply { warps(listOf(otherLayer), corners) }
		val otherLines = otherGuides.items.filterIsInstance<LineBatch>()
		assertEquals(2, otherLines.size)
		assertEquals(4 * 4, otherLines[0].segments.size)
		assertEquals(8 * 4, otherLines[1].segments.size)
		assertTrue(otherGuides.items.filterIsInstance<PointBatch>().isEmpty())
		assertTrue(otherGuides.items.filterIsInstance<FillBatch>().isEmpty())

		// Selected 2x2 warp: inner grid + outer border + control points, and NO triangular corner wedge FillBatch.
		val selGuides = RigGuides(viewport).apply { warps(listOf(selLayer), corners) }
		val selLines = selGuides.items.filterIsInstance<LineBatch>()
		assertEquals(2, selLines.size)
		assertEquals(4 * 4, selLines[0].segments.size)
		assertEquals(8 * 4, selLines[1].segments.size)
		assertEquals(1, selGuides.items.filterIsInstance<PointBatch>().size)
		assertTrue(selGuides.items.filterIsInstance<FillBatch>().isEmpty())
	}

	@Test
	fun objectFocusAndSelectNeverRenderMeshWireframeEvenWhenShowMeshIsOn() {
		// Object Focus & SELECT must NEVER show mesh wireframe even when showMesh == true.
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.DEFORM, CanvasFocusLevel.OBJECT, showMesh = true))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.SELECT, CanvasFocusLevel.OBJECT, showMesh = true))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.SELECT, CanvasFocusLevel.ELEMENT, showMesh = true))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.PAINT, CanvasFocusLevel.OBJECT, showMesh = true))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.SKELETON, CanvasFocusLevel.OBJECT, showMesh = true))

		// Rest Mesh EDIT mode ALWAYS auto-shows mesh wireframe even when showMesh == false.
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.EDIT, CanvasFocusLevel.OBJECT, showMesh = true))
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.EDIT, CanvasFocusLevel.OBJECT, showMesh = false))
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.EDIT, CanvasFocusLevel.ELEMENT, showMesh = false))

		// Element Focus and SIMULATE respect showMesh under default ELEMENT_AND_EDIT scope.
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.DEFORM, CanvasFocusLevel.ELEMENT, showMesh = true))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.DEFORM, CanvasFocusLevel.ELEMENT, showMesh = false))
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.SIMULATE, CanvasFocusLevel.OBJECT, showMesh = true))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.SIMULATE, CanvasFocusLevel.OBJECT, showMesh = false))

		// ALWAYS scope shows mesh wireframe in Object Focus and SELECT when showMesh == true.
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.DEFORM, CanvasFocusLevel.OBJECT, showMesh = true, MeshWireframeScope.ALWAYS))
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.SELECT, CanvasFocusLevel.OBJECT, showMesh = true, MeshWireframeScope.ALWAYS))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.DEFORM, CanvasFocusLevel.OBJECT, showMesh = false, MeshWireframeScope.ALWAYS))

		// OFF scope hides mesh wireframe in Element Focus and SIMULATE, while EDIT still auto-shows.
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.DEFORM, CanvasFocusLevel.ELEMENT, showMesh = true, MeshWireframeScope.OFF))
		assertFalse(shouldRenderMeshWireframe(EditHierarchyMode.SIMULATE, CanvasFocusLevel.OBJECT, showMesh = true, MeshWireframeScope.OFF))
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.EDIT, CanvasFocusLevel.OBJECT, showMesh = true, MeshWireframeScope.OFF))
		assertTrue(shouldRenderMeshWireframe(EditHierarchyMode.EDIT, CanvasFocusLevel.OBJECT, showMesh = false, MeshWireframeScope.OFF))
	}

	@Test
	fun effectiveSelectedLayerIdsPreservesAllMultiSelectedObjects() {
		// Multi-selection in Object Mode uses all editor.objects.
		assertEquals(
			setOf("layer_a", "layer_b", "layer_c"),
			effectiveSelectedLayerIds(
				allowSelectionChrome = true,
				mode = CanvasMode.EDIT,
				editorObjectMode = true,
				editorObjects = setOf("layer_a", "layer_b", "layer_c"),
				selectedLayerId = "layer_a",
				selectedLayerIds = setOf("layer_a", "layer_b"),
			),
		)
		// Multi-selection via selectedLayerIds is preserved even when editorObjects is empty.
		assertEquals(
			setOf("layer_a", "layer_b"),
			effectiveSelectedLayerIds(
				allowSelectionChrome = true,
				mode = CanvasMode.EDIT,
				editorObjectMode = false,
				editorObjects = emptySet(),
				selectedLayerId = "layer_a",
				selectedLayerIds = setOf("layer_a", "layer_b"),
			),
		)
		// Single-selection falls back cleanly to selectedLayerId.
		assertEquals(
			setOf("layer_a"),
			effectiveSelectedLayerIds(
				allowSelectionChrome = true,
				mode = CanvasMode.EDIT,
				editorObjectMode = true,
				editorObjects = emptySet(),
				selectedLayerId = "layer_a",
				selectedLayerIds = emptySet(),
			),
		)
		// Preview mode with selection chrome disabled returns empty set.
		assertEquals(
			emptySet(),
			effectiveSelectedLayerIds(
				allowSelectionChrome = false,
				mode = CanvasMode.PREVIEW,
				editorObjectMode = true,
				editorObjects = setOf("layer_a", "layer_b"),
				selectedLayerId = "layer_a",
				selectedLayerIds = setOf("layer_a", "layer_b"),
			),
		)
	}

	@Test
	fun meshBoundaryChainsAndHoverSilhouetteUseSmoothPolylines() {
		// Quad made of two triangles (0,1,2) and (0,2,3) -> 1 closed 4-vertex boundary loop.
		val indices = intArrayOf(0, 1, 2, 0, 2, 3)
		val chains = MeshWireframe.boundaryChains(indices)
		assertEquals(1, chains.size)
		assertTrue(chains[0].closed)
		assertEquals(4, chains[0].vertices.size)

		val mesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f),
			uvs = FloatArray(8),
			indices = indices,
		)
		val drawable = Drawable(DrawableId("d1"), "Quad", null, BlendMode.Normal, emptyList(), mesh, null)
		val geometry = RigDeformedGeometry(
			worldPositions = mapOf(drawable.id to mesh.positions),
			drawOrder = emptyMap(),
			opacity = emptyMap(),
			multiplyColor = emptyMap(),
			screenColor = emptyMap(),
		)
		val silhouette = MeshWireframe.hoverSilhouette(geometry, listOf(drawable), 0xFF5CA8FF.toInt())
		// Smooth halo + stroke as PolylineBatch (zero disconnected LineBatch segments).
		assertEquals(2, silhouette.size)
		assertTrue(silhouette.all { it is PolylineBatch })
		assertTrue(silhouette.filterIsInstance<PolylineBatch>().all { it.closed })
	}

	@Test
	fun perModeMeshTogglesDefaultAndStayIndependentAcrossModes() {
		val defaults = TabViewOptions.Default
		assertFalse(defaults.showMeshInObjectMode)
		assertTrue(defaults.showMeshInEditMode)
		assertFalse(defaults.effectiveShowMesh(inEditMode = false))
		assertTrue(defaults.effectiveShowMesh(inEditMode = true))

		// Toggling in Object/Select mode leaves Edit mode untouched.
		val objOn = defaults.withShowMeshForMode(inEditMode = false, on = true)
		assertTrue(objOn.showMeshInObjectMode)
		assertTrue(objOn.showMeshInEditMode)
		assertTrue(objOn.effectiveShowMesh(inEditMode = false))
		assertTrue(objOn.effectiveShowMesh(inEditMode = true))

		// Toggling in Edit mode leaves Object/Select mode untouched.
		val editOff = objOn.withShowMeshForMode(inEditMode = true, on = false)
		assertTrue(editOff.showMeshInObjectMode)
		assertFalse(editOff.showMeshInEditMode)
		assertTrue(editOff.effectiveShowMesh(inEditMode = false))
		assertFalse(editOff.effectiveShowMesh(inEditMode = true))

		// Switching hierarchy modes preserves both per-mode mesh toggles on CanvasModeSession.
		val session = CanvasModeSession(view = editOff)
		val inEdit = session.withHierarchyView(EditHierarchyMode.EDIT)
		assertTrue(inEdit.view.showMeshInObjectMode)
		assertFalse(inEdit.view.showMeshInEditMode)
		val backToRig = inEdit.withHierarchyView(EditHierarchyMode.DEFORM)
		assertTrue(backToRig.view.showMeshInObjectMode)
		assertFalse(backToRig.view.showMeshInEditMode)
	}

	@Test
	fun perModeMeshTogglesRoundTripThroughWorkspaceStateCodecWithBackwardCompatDefaults() {
		val defaults = TabViewOptions.Default
		val defaultEncoded = WorkspaceStateCodec.encode(PSD2LiveState())
		val defaultEditView = defaultEncoded["workspaces"]!!.jsonArray[0].jsonObject["canvases"]!!
			.jsonArray[0].jsonObject["editSession"]!!.jsonObject["view"]!!.jsonObject
		// Default values are omitted so older workspaces keep backward-compatible bytes.
		assertFalse("showMeshInObjectMode" in defaultEditView)
		assertFalse("showMeshInEditMode" in defaultEditView)

		// Legacy workspace without the new keys decodes to Object=OFF, Edit=ON.
		val decodedLegacy = WorkspaceStateCodec.decode(defaultEncoded)
		assertFalse(decodedLegacy.activeTabView.showMeshInObjectMode)
		assertTrue(decodedLegacy.activeTabView.showMeshInEditMode)

		// Non-default values (Object=ON, Edit=OFF) round-trip cleanly.
		val customView = defaults.copy(showMeshInObjectMode = true, showMeshInEditMode = false)
		val base = PSD2LiveState()
		val customState = base.updateCanvas(base.activeCanvas.id) { canvas ->
			canvas.updateSession(CanvasMode.EDIT) { it.copy(view = customView) }
		}
		val customEncoded = WorkspaceStateCodec.encode(customState)
		val decodedCustom = WorkspaceStateCodec.decode(customEncoded)
		assertTrue(decodedCustom.activeTabView.showMeshInObjectMode)
		assertFalse(decodedCustom.activeTabView.showMeshInEditMode)
	}
}
