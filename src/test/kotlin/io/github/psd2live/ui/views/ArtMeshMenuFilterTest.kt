package io.github.psd2live.ui.views

import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.testing.MESSAGE_BUNDLES
import io.github.psd2live.testing.messageBundle
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.ReferenceConversion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
	fun fourLanguageMenuKeysExistAndAreNonBlank() {
		val keys = listOf(
			"canvas.hierarchy.action.hide",
			"canvas.hierarchy.action.show",
			"canvas.hierarchy.action.delete",
			"canvas.hierarchy.menuTextureHd",
			"menu.tools.adaptiveHd",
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
