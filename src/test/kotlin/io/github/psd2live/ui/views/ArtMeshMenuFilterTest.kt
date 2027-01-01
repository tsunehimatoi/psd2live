/** Verifies ArtMesh context menu filtering, submenu layout, hierarchy drag guards, and i18n keys. */
package io.github.psd2live.ui.views

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.testing.MESSAGE_BUNDLES
import io.github.psd2live.testing.messageBundle
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.ModifierObjectOwner
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.ReferenceConversion
import io.github.psd2live.ui.components.stepDrawOrderByWheel
import io.github.psd2live.ui.views.tooloptions.ContextMenuItem
import io.github.psd2live.ui.views.tooloptions.contextMenuItems
import io.github.psd2live.ui.views.tooloptions.submenuPosition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtMeshMenuFilterTest {
	@Test
	fun depthSplitOnlyShowsWhenTwoOrMoreMeshesSelected() {
		assertFalse(shouldShowDepthSplitInArtMeshMenu(middleIds = emptyList(), hasMesh = true))
		assertFalse(shouldShowDepthSplitInArtMeshMenu(middleIds = listOf("m2"), hasMesh = false))
		assertTrue(shouldShowDepthSplitInArtMeshMenu(middleIds = listOf("m2"), hasMesh = true))
		assertTrue(shouldShowDepthSplitInArtMeshMenu(middleIds = listOf("m2", "m3"), hasMesh = true))
	}

	@Test
	fun svgPaintOrderOnlyShowsForVectorAssetOrSvgCandidate() {
		assertFalse(shouldShowSvgOrderInArtMeshMenu(isVectorAsset = false, hasHdCandidateSvg = false))
		assertTrue(shouldShowSvgOrderInArtMeshMenu(isVectorAsset = true, hasHdCandidateSvg = false))
		assertTrue(shouldShowSvgOrderInArtMeshMenu(isVectorAsset = false, hasHdCandidateSvg = true))
		assertTrue(shouldShowSvgOrderInArtMeshMenu(isVectorAsset = true, hasHdCandidateSvg = true))
	}

	@Test
	fun meshSplitAndReferenceConversionRequireEligibility() {
		assertFalse(shouldShowMeshSplitInArtMeshMenu(hasMesh = false, canCheckMeshSplits = true))
		assertFalse(shouldShowMeshSplitInArtMeshMenu(hasMesh = true, canCheckMeshSplits = false))
		assertTrue(shouldShowMeshSplitInArtMeshMenu(hasMesh = true, canCheckMeshSplits = true))

		assertFalse(shouldShowReferenceConversionInArtMeshMenu(ReferenceConversion("L1", toReference = true, enabled = false)))
		assertTrue(shouldShowReferenceConversionInArtMeshMenu(ReferenceConversion("L1", toReference = true, enabled = true)))
	}

	@Test
	fun projectAdaptiveHdScopeTracksActiveHdAssetsForToolsMenu() {
		val raster = DirectRasterPixelData(LayerRaster(2, 2, ByteArray(16) { 255.toByte() }))
		val origAsset = ImageAsset(AssetId("a_orig"), "orig", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, raster)
		val hdAsset = ImageAsset(
			id = AssetId("a_hd"),
			name = "hd",
			folderId = null,
			kind = AssetKind.VECTOR,
			origin = AssetOrigin.USER_IMPORT,
			pixels = raster,
			svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"2\" height=\"2\"/>",
			hdOriginal = raster,
			hdOriginalAssetId = origAsset.id,
		)
		val state = PSD2LiveState(
			assets = AssetPool(assets = listOf(origAsset, hdAsset)),
			layerAssetIds = mapOf("L_plain" to origAsset.id, "L_hd" to hdAsset.id),
		)
		val scope = projectAdaptiveHdScope(state)
		assertEquals(setOf("L_hd"), scope.activeHdIds)
		assertTrue(scope.hasAnyAction)
	}

	@Test
	fun submenuPositionAlignsTopToHoveredRowAndClampsInsideWindow() {
		val anchor = IntRect(left = 300, top = 100, right = 300, bottom = 360)
		val window = IntSize(1280, 720)
		val popupSize = IntSize(236, 140)

		val (aligned, opensLeft) = submenuPosition(
			anchor = anchor,
			window = window,
			size = popupSize,
			primaryWidth = 256,
			gap = 4,
			margin = 8,
			anchorOffsetY = 142,
		)
		assertFalse(opensLeft)
		assertEquals(304, aligned.x)
		assertEquals(242, aligned.y)

		// Near the bottom of the window, clamp so the popup never overflows past margin.
		val (clamped, _) = submenuPosition(
			anchor = anchor,
			window = window,
			size = popupSize,
			primaryWidth = 256,
			gap = 4,
			margin = 8,
			anchorOffsetY = 600,
		)
		assertEquals(720 - 140 - 8, clamped.y)
	}

	@Test
	fun resolveCompactedChainRespectsCompactToggleAndAppSettingsRoundTrip() {
		val parent = Deformer.Rotation(DeformerId("d_root"), "Root", parent = null, partId = null, baseAngle = 0f, geometryGrid = null)
		val child = Deformer.Rotation(DeformerId("d_child"), "Child", parent = DeformerId("d_root"), partId = null, baseAngle = 0f, geometryGrid = null)
		val deformerChildren = mapOf<String?, List<Deformer>>(
			null to listOf(parent),
			"d_root" to listOf(child),
		)
		val compacted = resolveCompactedChain(parent, deformerChildren, emptyMap(), emptyMap(), compact = true)
		assertEquals(listOf("d_root", "d_child"), compacted.deformers.map { it.id.raw })

		val expanded = resolveCompactedChain(parent, deformerChildren, emptyMap(), emptyMap(), compact = false)
		assertEquals(listOf("d_root"), expanded.deformers.map { it.id.raw })

		val prev = AppSettings.compactSingleChildDeformers
		try {
			AppSettings.compactSingleChildDeformers = false
			assertFalse(AppSettings.compactSingleChildDeformers)
			AppSettings.compactSingleChildDeformers = true
			assertTrue(AppSettings.compactSingleChildDeformers)
		} finally {
			AppSettings.compactSingleChildDeformers = prev
		}
	}

	@Test
	fun eyeScrubRowRangeInterpolatesFastVerticalSwipesWithoutSkippingRows() {
		assertEquals(3..3, resolveEyeScrubRowRange(lastRowIndex = -1, currentRowIndex = 3, rowCount = 10))
		assertEquals(2..6, resolveEyeScrubRowRange(lastRowIndex = 2, currentRowIndex = 6, rowCount = 10))
		assertEquals(1..5, resolveEyeScrubRowRange(lastRowIndex = 5, currentRowIndex = 1, rowCount = 10))
		assertTrue(resolveEyeScrubRowRange(lastRowIndex = 2, currentRowIndex = -1, rowCount = 10).isEmpty())
		assertTrue(resolveEyeScrubRowRange(lastRowIndex = 2, currentRowIndex = 12, rowCount = 10).isEmpty())
	}

	@Test
	fun hierarchyKeyboardSelectionHelpersInvertAndStepCleanly() {
		val ordered = listOf("L1", "L2", "L3", "L4")
		assertEquals(listOf("L1", "L3", "L4"), invertHierarchyLayerSelection(ordered, setOf("L2")))
		assertEquals(emptyList(), invertHierarchyLayerSelection(ordered, ordered.toSet()))

		assertEquals("L1", stepHierarchyOrderedId(ordered, null, +1))
		assertEquals("L4", stepHierarchyOrderedId(ordered, null, -1))
		assertEquals("L3", stepHierarchyOrderedId(ordered, "L2", +1))
		assertEquals("L1", stepHierarchyOrderedId(ordered, "L1", -1))
		assertNull(stepHierarchyOrderedId(emptyList(), null, +1))
	}

	@Test
	fun stepDrawOrderByWheelSupportsModifiersAndClampsBounds() {
		assertEquals(171, stepDrawOrderByWheel(170, scrollDeltaY = -1f))
		assertEquals(169, stepDrawOrderByWheel(170, scrollDeltaY = 1f))
		assertEquals(180, stepDrawOrderByWheel(170, scrollDeltaY = -1f, shiftPressed = true))
		assertEquals(160, stepDrawOrderByWheel(170, scrollDeltaY = 1f, shiftPressed = true))
		assertEquals(270, stepDrawOrderByWheel(170, scrollDeltaY = -1f, primaryPressed = true))
		assertEquals(70, stepDrawOrderByWheel(170, scrollDeltaY = 1f, primaryPressed = true))
		assertEquals(1000, stepDrawOrderByWheel(995, scrollDeltaY = -1f, shiftPressed = true))
		assertEquals(0, stepDrawOrderByWheel(5, scrollDeltaY = 1f, shiftPressed = true))
		assertEquals(170, stepDrawOrderByWheel(170, scrollDeltaY = 0f))
	}

	@Test
	fun contextMenuBuilderSkipsEmptySubmenusAndNormalizesDividers() {
		val built = contextMenuItems {
			divider()
			section("Layer")
			row {}
			divider()
			divider()
			submenu(id = "empty", label = "Empty") {}
			submenu(id = "nonEmpty", label = "Add") {
				divider()
				action("Child", onClick = {})
				divider()
			}
			divider()
			action("Danger", danger = true, onClick = {})
			divider()
		}
		assertEquals(6, built.size)
		assertTrue(built[0] is ContextMenuItem.Section)
		assertTrue(built[1] is ContextMenuItem.Row)
		assertTrue(built[2] is ContextMenuItem.Divider)
		val sub = built[3] as ContextMenuItem.Submenu
		assertEquals("nonEmpty", sub.id)
		assertEquals(1, sub.items.size)
		assertTrue(built[4] is ContextMenuItem.Divider)
		val dangerRow = built[5] as ContextMenuItem.Row
		assertTrue(dangerRow.danger)
		assertTrue(dangerRow.highlight)
	}

	@Test
	fun modifierOwnershipAndTreeDragBlockIncompatibleModifierOperations() {
		val ownership = HierarchyModifierOwnership(
			deformerOwners = mapOf(
				"modifier:m1:warp_iris" to ModifierObjectOwner("m1", "Eye Rig"),
			),
			meshOwners = mapOf(
				"ArtSeeThrough_2dcee5" to ModifierObjectOwner("m2", "See-Through", isSeeThroughCopy = true, originalDrawableId = "front_hair"),
			),
		)
		val baseDeformer = Deformer.Rotation(DeformerId("d_head"), "Head", parent = null, partId = null, baseAngle = 0f, geometryGrid = null)
		val modDeformer = Deformer.Rotation(DeformerId("modifier:m1:warp_iris"), "IrisPreserve", parent = DeformerId("d_head"), partId = null, baseAngle = 0f, geometryGrid = null)
		val deformers = listOf(baseDeformer, modDeformer)
		val parentById = mapOf("d_head" to null, "modifier:m1:warp_iris" to "d_head")

		assertEquals("d_head", ownership.nearestEditableParent("modifier:m1:warp_iris", parentById))
		assertNull(ownership.nearestEditableParent("modifier:m1:warp_iris", mapOf("modifier:m1:warp_iris" to null)))

		val baseDefRow = ItemLayoutInfo("d_head", "d_head", "d_head", "Head", isDeformer = true, currentParentId = null, top = 0f, bottom = 20f)
		val modDefRow = ItemLayoutInfo("modifier:m1:warp_iris", "modifier:m1:warp_iris", "modifier:m1:warp_iris", "IrisPreserve", isDeformer = true, currentParentId = "d_head", top = 20f, bottom = 40f)
		val normalMeshRow = ItemLayoutInfo("layer_face", "layer_face", "layer_face", "Face", isDeformer = false, currentParentId = "d_head", top = 40f, bottom = 60f, objectId = "mesh_face")
		val seeThroughRow = ItemLayoutInfo("ArtSeeThrough_2dcee5", "ArtSeeThrough_2dcee5", "ArtSeeThrough_2dcee5", "Front Hair (copy)", isDeformer = false, currentParentId = "d_head", top = 60f, bottom = 80f, objectId = "ArtSeeThrough_2dcee5")
		val bounds = listOf(baseDefRow, modDefRow, normalMeshRow, seeThroughRow)

		// 1. Dragging a normal mesh onto a modifier-generated deformer must be blocked with a clear reason.
		val drag = TreeDragState()
		drag.onPress(normalMeshRow, Offset(10f, 50f))
		drag.onMove(Offset(10f, 30f), bounds, deformers, emptyMap(), modifierOwnership = ownership)
		assertNull(drag.hoverTargetId, "Must block reparenting into modifier-generated deformer")
		assertEquals("modifier:m1:warp_iris", drag.hoverBlockedTargetId)
		assertNotNull(drag.hoverBlockedReason)

		// 2. Dragging a normal mesh onto a see-through copy mesh must be blocked.
		drag.onMove(Offset(10f, 70f), bounds, deformers, emptyMap(), modifierOwnership = ownership)
		assertNull(drag.hoverTargetId, "Must block dropping onto ArtSeeThrough_* copy")
		assertEquals("ArtSeeThrough_2dcee5", drag.hoverBlockedTargetId)
		assertNotNull(drag.hoverBlockedReason)

		// 3. Dragging a modifier-generated deformer itself must be blocked everywhere.
		drag.clear()
		drag.onPress(modDefRow, Offset(10f, 30f))
		drag.onMove(Offset(10f, 10f), bounds, deformers, emptyMap(), modifierOwnership = ownership)
		assertNull(drag.hoverTargetId, "Must block dragging modifier-generated deformer")
		assertNotNull(drag.hoverBlockedReason)

		// 4. Dragging a normal mesh onto its current parent shows already-here instead of a misleading move target.
		drag.clear()
		drag.onPress(normalMeshRow, Offset(10f, 50f))
		drag.onMove(Offset(10f, 10f), bounds, deformers, emptyMap(), modifierOwnership = ownership)
		assertNull(drag.hoverTargetId)
		assertNotNull(drag.hoverBlockedReason)
	}

	@Test
	fun appliedModifierIdsAreNotBlockedOnceModifierStackIsEmpty() {
		val bakedDeformer = Deformer.Rotation(
			DeformerId("modifier:m1:7368617265642f6465666f726d65723a4465666f726d4972697350726573657276654c"),
			"IrisPreserveL",
			parent = null,
			partId = null,
			baseAngle = 0f,
			geometryGrid = null,
		)
		val afterApply = HierarchyModifierOwnership.build(
			deformers = listOf(bakedDeformer),
			drawables = emptyList(),
			modifierReport = kotlinx.serialization.json.buildJsonObject {
				put("entries", kotlinx.serialization.json.JsonArray(emptyList()))
			},
		)
		assertFalse(
			afterApply.isModifierGeneratedDeformer(bakedDeformer.id.raw),
			"Baked deformers that keep modifier:m1:* IDs must be freely editable after m1 is applied",
		)

		val whileActive = HierarchyModifierOwnership.build(
			deformers = listOf(bakedDeformer),
			drawables = emptyList(),
			modifierReport = kotlinx.serialization.json.buildJsonObject {
				put("entries", kotlinx.serialization.json.JsonArray(listOf(
					kotlinx.serialization.json.buildJsonObject {
						put("id", kotlinx.serialization.json.JsonPrimitive("m1"))
						put("type", kotlinx.serialization.json.JsonPrimitive("eye/fitted"))
						put("name", kotlinx.serialization.json.JsonPrimitive("Eye Rig"))
						put("status", kotlinx.serialization.json.JsonPrimitive("active"))
						put("contributions", kotlinx.serialization.json.JsonArray(emptyList()))
					},
				)))
			},
		)
		assertTrue(
			whileActive.isModifierGeneratedDeformer(bakedDeformer.id.raw),
			"Objects with active modifier prefix must still be blocked while m1 is active",
		)
		assertEquals("Eye Rig", whileActive.ownerOfDeformer(bakedDeformer.id.raw)?.displayName)
	}

	@Test
	fun fourLanguageMenuKeysExistAndAreNonBlank() {
		val keys = listOf(
			"canvas.hierarchy.action.hide",
			"canvas.hierarchy.action.show",
			"canvas.hierarchy.action.delete",
			"canvas.hierarchy.menuTextureHd",
			"menu.tools.adaptiveHd",
			"canvas.hierarchy.toggleCompactDeformers",
			"canvas.hierarchy.showAll",
			"canvas.hierarchy.hideAll",
			"canvas.hierarchy.modifierGenerated",
			"canvas.hierarchy.modifierEditBlocked",
			"canvas.hierarchy.dropBlockedModifier",
			"canvas.hierarchy.dropBlockedCycle",
			"canvas.hierarchy.dropMoveInto",
			"canvas.hierarchy.dropAlreadyHere",
			"canvas.hierarchy.applyModifierAction",
			"canvas.hierarchy.selectOriginalLayer",
			"canvas.hierarchy.modifierBadge",
		)
		for (bundle in MESSAGE_BUNDLES) {
			val props = messageBundle(bundle)
			for (key in keys) {
				val value = props.getProperty(key)
				assertNotNull(value, "$bundle missing $key")
				assertTrue(value.isNotBlank(), "$bundle has blank $key")
			}
		}
	}
}
