/**
 * Verifies `ArtMeshThumbnailCache` DPI tiering, rotated/split/sparse/hidden mesh rendering,
 * progressive cache fallback, concurrent deduplication, and stable cache keys across rebuilds.
 */
package io.github.psd2live.ui.components

import androidx.compose.ui.graphics.toPixelMap
import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.CubismRuntimeBundle
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.RigAnchors
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ArtMeshPreviewTest {

	@BeforeTest
	fun clearCache() {
		ArtMeshThumbnailCache.clearForTesting()
	}

	@Test
	fun dpiTierQuantizesAcrossScales() {
		assertEquals(32, ArtMeshThumbnailCache.tier(1))
		assertEquals(32, ArtMeshThumbnailCache.tier(14))
		assertEquals(32, ArtMeshThumbnailCache.tier(32))
		assertEquals(64, ArtMeshThumbnailCache.tier(33))
		assertEquals(64, ArtMeshThumbnailCache.tier(64))
		assertEquals(128, ArtMeshThumbnailCache.tier(96))
		assertEquals(256, ArtMeshThumbnailCache.tier(180))
		assertEquals(512, ArtMeshThumbnailCache.tier(360))
		assertEquals(512, ArtMeshThumbnailCache.tier(900))
	}

	@Test
	fun splitMeshesOnSameAtlasPageRenderOnlyTheirOwnTriangles() {
		val page = makeImage(128, 128) { x, _ ->
			if (x < 64) 0xFFFF2020.toInt() else 0xFF2040FF.toInt()
		}
		val leftMesh = quadMesh(0f, 0f, 64f, 128f, u0 = 0f, v0 = 0f, u1 = 0.5f, v1 = 1f)
		val rightMesh = quadMesh(64f, 0f, 128f, 128f, u0 = 0.5f, v0 = 0f, u1 = 1f, v1 = 1f)
		val left = drawable("left", leftMesh)
		val right = drawable("right", rightMesh)
		val model = buildModel(listOf(left, right), listOf(page))

		val leftReq = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, left, 64))
		val rightReq = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, right, 64))
		val leftReady = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(leftReq))
		val rightReady = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(rightReq))

		val leftCenter = leftReady.image.toPixelMap()[leftReady.image.width / 2, leftReady.image.height / 2]
		val rightCenter = rightReady.image.toPixelMap()[rightReady.image.width / 2, rightReady.image.height / 2]
		assertTrue(leftCenter.red > 0.8f && leftCenter.blue < 0.25f, "Left piece should be red, got $leftCenter")
		assertTrue(rightCenter.blue > 0.8f && rightCenter.red < 0.25f, "Right piece should be blue, got $rightCenter")
	}

	@Test
	fun rotatedAtlasTileRendersUprightViaMeshPositions() {
		// On the atlas page, the top of the upright art is stored along the RIGHT edge (u > 0.75)
		// because the tile is rotated 90 degrees clockwise in UV space.
		val page = makeImage(128, 128) { x, _ ->
			if (x >= 96) 0xFF20E020.toInt() else 0xFF2020E0.toInt()
		}
		// Upright world quad: TL(0,0), TR(100,0), BR(100,100), BL(0,100).
		// UVs map TL->(1,0), TR->(1,1), BR->(0,1), BL->(0,0), so world TOP (y=0) samples u=1 (green).
		val rotatedMesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f),
			uvs = floatArrayOf(1f, 0f, 1f, 1f, 0f, 1f, 0f, 0f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val item = drawable("rotated", rotatedMesh)
		val model = buildModel(listOf(item), listOf(page))

		val req = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, item, 64))
		val ready = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(req))
		val map = ready.image.toPixelMap()
		val topPixel = map[ready.image.width / 2, 2]
		val bottomPixel = map[ready.image.width / 2, ready.image.height - 3]
		assertTrue(topPixel.green > 0.7f && topPixel.blue < 0.3f, "Top should be green after un-rotation, got $topPixel")
		assertTrue(bottomPixel.blue > 0.7f && bottomPixel.green < 0.3f, "Bottom should be blue after un-rotation, got $bottomPixel")
	}

	@Test
	fun hiddenDrawableAndHiddenPartStillRenderPreview() {
		val page = makeImage(64, 64) { _, _ -> 0xFFFFAA00.toInt() }
		val hidden = drawable("hidden", quadMesh(0f, 0f, 64f, 64f), visible = false)
		val hiddenPart = Part(
			id = PartId("p_hidden"),
			name = "HiddenPart",
			children = listOf(OrgChild.Drawable(hidden.id)),
			isVisible = false,
		)
		val model = buildModel(listOf(hidden), listOf(page), parts = listOf(hiddenPart))

		val req = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, hidden, 32))
		val ready = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(req))
		val center = ready.image.toPixelMap()[ready.image.width / 2, ready.image.height / 2]
		assertTrue(center.alpha > 0.9f && center.red > 0.8f, "Hidden drawable should still render visibly, got $center")
	}

	@Test
	fun sparseMeshTrimsAndRerendersSharplyAtRequestedTier() {
		// Large 256x256 quad where only a 24x24 patch in the top-left corner is opaque.
		val page = makeImage(256, 256) { x, y ->
			if (x in 16 until 40 && y in 16 until 40) 0xFF30D060.toInt() else 0x00000000
		}
		val sparse = drawable("sparse", quadMesh(0f, 0f, 256f, 256f))
		val model = buildModel(listOf(sparse), listOf(page))

		val req = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, sparse, 64))
		val ready = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(req))
		// After adaptive zoom-in re-render, the trimmed square should fill close to the 64px tier (not ~6px).
		assertTrue(ready.image.width >= 40 && ready.image.height >= 40,
			"Expected zoomed sparse thumbnail near 64px, got ${ready.image.width}x${ready.image.height}")
		val center = ready.image.toPixelMap()[ready.image.width / 2, ready.image.height / 2]
		assertTrue(center.alpha > 0.9f && center.green > 0.7f, "Expected opaque green center, got $center")
	}

	@Test
	fun fullyTransparentOrMissingMeshReturnsEmpty() {
		val clearPage = makeImage(64, 64) { _, _ -> 0x00000000 }
		val emptyMesh = drawable("clear", quadMesh(0f, 0f, 64f, 64f))
		val noMesh = drawable("nomesh", null)
		val model = buildModel(listOf(emptyMesh, noMesh), listOf(clearPage))

		assertNull(ArtMeshThumbnailCache.buildRequest(model, noMesh, 32))
		val req = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, emptyMesh, 32))
		assertIs<ArtMeshThumbOutcome.Empty>(ArtMeshThumbnailCache.renderSynchronously(req))
	}

	@Test
	fun cacheReusesExactTierAndProvidesProgressiveFallbackOnTierUpgrade() {
		val page = makeImage(128, 128) { _, _ -> 0xFFCC4488.toInt() }
		val item = drawable("cached", quadMesh(0f, 0f, 128f, 128f))
		val model = buildModel(listOf(item), listOf(page))

		val req32 = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, item, 32))
		val first = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(req32))
		val second = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(req32))
		assertSame(first.image, second.image, "Identical tier request must reuse cached ImageBitmap")

		val req256 = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, item, 256))
		assertNull(ArtMeshThumbnailCache.cachedExact(req256))
		assertSame(first.image, ArtMeshThumbnailCache.bestCachedImage(req256),
			"Upgrading to a larger DPI tier should immediately supply the already-cached lower tier")

		val upgraded = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(req256))
		assertTrue(upgraded.image.width > first.image.width,
			"Upgraded tier bitmap (${upgraded.image.width}) should be higher resolution than tier 32 (${first.image.width})")
	}

	@Test
	fun concurrentGetOrRenderDeduplicatesWork() = runBlocking {
		val page = makeImage(128, 128) { _, _ -> 0xFF44BBEE.toInt() }
		val item = drawable("concurrent", quadMesh(0f, 0f, 128f, 128f))
		val model = buildModel(listOf(item), listOf(page))
		val req = assertNotNull(ArtMeshThumbnailCache.buildRequest(model, item, 64))

		val results = (0 until 8).map {
			async { ArtMeshThumbnailCache.getOrRender(req) }
		}.awaitAll()

		val first = assertIs<ArtMeshThumbOutcome.Ready>(results.first())
		results.forEach { outcome ->
			val ready = assertIs<ArtMeshThumbOutcome.Ready>(outcome)
			assertSame(first.image, ready.image)
		}
	}

	@Test
	fun rebuiltModelWithIdenticalMeshAndDeformerContentPreservesGpuAndCpuCacheKeys() {
		val pageImg = makeImage(128, 128) { _, _ -> 0xFF55AAFF.toInt() }
		fun makeDeformers(baseAngle: Float): List<Deformer> = listOf(
			Deformer.Rotation(DeformerId("d_root"), "Root", parent = null, partId = null, baseAngle = baseAngle, geometryGrid = null),
			Deformer.Warp(DeformerId("d_child"), "Child", parent = DeformerId("d_root"), partId = null, rows = 2, columns = 2, isQuadTransform = false, geometryGrid = null),
		)
		val d1 = drawable("face", quadMesh(0f, 0f, 128f, 128f)).copy(parentDeformerId = DeformerId("d_child"))
		val d2 = drawable("face", quadMesh(0f, 0f, 128f, 128f)).copy(parentDeformerId = DeformerId("d_child"))
		val d3 = drawable("face", quadMesh(0f, 0f, 120f, 128f)).copy(parentDeformerId = DeformerId("d_child"))

		val model1 = buildModel(listOf(d1), listOf(pageImg), deformers = makeDeformers(0f), pageContentKey = "stable-page")
		val model2 = buildModel(listOf(d2), listOf(pageImg), deformers = makeDeformers(0f), pageContentKey = "stable-page")
		val model3 = buildModel(listOf(d3), listOf(pageImg), deformers = makeDeformers(0f), pageContentKey = "stable-page")
		val model4 = buildModel(listOf(d2), listOf(pageImg), deformers = makeDeformers(15f), pageContentKey = "stable-page")

		val gpuKey1 = assertNotNull(ArtMeshThumbnailCache.buildGpuKey(model1, d1))
		val gpuKey2 = assertNotNull(ArtMeshThumbnailCache.buildGpuKey(model2, d2))
		val gpuKey3 = assertNotNull(ArtMeshThumbnailCache.buildGpuKey(model3, d3))
		val gpuKey4 = assertNotNull(ArtMeshThumbnailCache.buildGpuKey(model4, d2))

		assertEquals(gpuKey1, gpuKey2, "Rebuilt PuppetModel with identical mesh & deformer content must keep the exact same GpuThumbKey")
		assertNotEquals(gpuKey1, gpuKey3, "Changed mesh vertex positions must produce a distinct GpuThumbKey")
		assertNotEquals(gpuKey1, gpuKey4, "Changed ancestor deformer angle must produce a distinct GpuThumbKey")

		val req1 = assertNotNull(ArtMeshThumbnailCache.buildRequest(model1, d1, 32))
		val req2 = assertNotNull(ArtMeshThumbnailCache.buildRequest(model2, d2, 32))
		val rendered = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.renderSynchronously(req1))
		val cachedHit = assertIs<ArtMeshThumbOutcome.Ready>(ArtMeshThumbnailCache.cachedExact(req2))
		assertSame(rendered.image, cachedHit.image, "CPU thumbnail cache must hit across rebuilt PuppetModel when content is unchanged")
	}

	private fun makeImage(width: Int, height: Int, argb: (Int, Int) -> Int): BufferedImage =
		BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
			for (y in 0 until height) {
				for (x in 0 until width) {
					setRGB(x, y, argb(x, y))
				}
			}
		}

	private fun quadMesh(
		x0: Float,
		y0: Float,
		x1: Float,
		y1: Float,
		u0: Float = 0f,
		v0: Float = 0f,
		u1: Float = 1f,
		v1: Float = 1f,
	): DrawableMesh = DrawableMesh(
		positions = floatArrayOf(x0, y0, x1, y0, x1, y1, x0, y1),
		uvs = floatArrayOf(u0, v0, u1, v0, u1, v1, u0, v1),
		indices = intArrayOf(0, 1, 2, 0, 2, 3),
	)

	private fun drawable(id: String, mesh: DrawableMesh?, page: Int = 0, visible: Boolean = true): Drawable =
		Drawable(
			id = DrawableId(id),
			name = id,
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = mesh,
			geometryGrid = null,
			drawOrder = 500f,
			opacity = 1f,
			isVisible = visible,
			texturePage = page,
		)

	private fun buildModel(
		drawables: List<Drawable>,
		pages: List<BufferedImage>,
		parts: List<Part> = emptyList(),
		deformers: List<Deformer> = emptyList(),
		pageContentKey: String = "",
	): RigPreviewModel {
		val rootChildren = if (parts.isNotEmpty()) {
			parts.map { OrgChild.Part(it.id) }
		} else {
			drawables.map { OrgChild.Drawable(it.id) }
		}
		val puppet = PuppetModel(
			parameters = emptyList(),
			parts = parts,
			deformers = deformers,
			drawables = drawables,
			rootChildren = rootChildren,
			rootPartId = null,
			canvasWidth = 256f,
			canvasHeight = 256f,
		).withDerivedRenderRoot()
		val bounds = Bounds(0f, 0f, 256f, 256f)
		val analysis = PipelineAnalysis(
			WorkspaceSourceArt(256, 256, emptyList(), emptyList()),
			emptyList(),
			RigAnchors(bounds, bounds, bounds, 128f, 128f, 128f, 192f, 192f, 224f),
			emptyList(),
			pages.first(),
		)
		val atlasPages = pages.map { img ->
			if (pageContentKey.isEmpty()) {
				AtlasPage(img)
			} else {
				val w = img.width
				val h = img.height
				val rgba = ByteArray(w * h * 4)
				var dst = 0
				for (y in 0 until h) {
					for (x in 0 until w) {
						val argb = img.getRGB(x, y)
						rgba[dst++] = ((argb ushr 16) and 0xFF).toByte()
						rgba[dst++] = ((argb ushr 8) and 0xFF).toByte()
						rgba[dst++] = (argb and 0xFF).toByte()
						rgba[dst++] = ((argb ushr 24) and 0xFF).toByte()
					}
				}
				AtlasPage.fromStraightRgba(w, h, rgba, pageContentKey)
			}
		}
		return RigPreviewModel(
			analysis = analysis,
			atlas = PackedAtlas(atlasPages, emptyMap()),
			rig = BuiltRig(puppet, emptyMap(), emptyMap(), emptyMap(), 128f, 128f, 128f, 128f, emptyList()),
			config = PipelineConfig(),
			runtimeBundle = CubismRuntimeBundle.deferred { error("Not used in thumbnail unit test") },
		)
	}
}
