package io.github.psd2live.application

import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.migration.legacy.LegacyAssetSnapshotConverter
import io.github.psd2live.project.LayoutReference
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Phase 1 acceptance contract tests for the Immediate-Mode Single Source of Truth [AssetPool]:
 * 1. Single pixel authority: placing one asset onto N layers shares one pixel buffer (0 copies).
 * 2. Mutating [AssetPool] updates all referencing layers immediately without post-hoc reconciliation.
 * 3. Explicit `asset_make_unique` forks only the requested layer; no edit silently forks or creates `<name>+` layers.
 * 4. [AssetReferenceGraph] tracks live ref-counts, blocks non-cascade delete, supports `cascade = true` and `asset_purge_unused`.
 * 5. Lazy [EncodedPngPixelData] stays undecoded across open/hash/save/reopen until pixels are actually requested.
 * 6. Pre-refactor legacy JSON snapshots (`materials` + `layout.layerMaterials`) upgrade cleanly at the boundary into `assets` + per-layer `assetId`.
 */
class AssetPoolSingleSourceTest {
	@TempDir
	lateinit var temp: Path

	private fun solidRaster(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int = 255): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (i in 0 until w * h) {
			rgba[i * 4] = r.toByte()
			rgba[i * 4 + 1] = g.toByte()
			rgba[i * 4 + 2] = b.toByte()
			rgba[i * 4 + 3] = a.toByte()
		}
		return LayerRaster(w, h, rgba)
	}

	@Test
	fun sharedAssetZeroCopyPropagationMakeUniqueCascadeDeleteAndPurgeUnused() = runBlocking<Unit> {
		val base = Characters.head(false)
		val model = WorkspacePreviewBuilder().build(base)
		assertTrue(base.source is AssetBackedSourceArt, "Ingested document must use AssetBackedSourceArt")

		// Add one new bitmap asset and place it onto TWO distinct layers.
		val blue = solidRaster(16, 16, 20, 80, 220, 255)
		val added = base.withAssets(
			base.assets.putAsset(
				ImageAsset(
					id = AssetId("gem_shared"),
					name = "Gem",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(blue),
				),
			),
		)
		val p1 = WorkspaceMaterialEdits.place(added, model, "gem_shared", LayerCanvasRect(4f, 4f, 16f, 16f), null, "gem_left")
		val p2 = WorkspaceMaterialEdits.place(p1, model, "gem_shared", LayerCanvasRect(32f, 4f, 16f, 16f), null, "gem_right")

		// Both layers share the exact same pixel buffer instance (zero duplication).
		val leftBefore = p2.source.layers.single { it.id.raw == "gem_left" }.raster
		val rightBefore = p2.source.layers.single { it.id.raw == "gem_right" }.raster
		assertSame(leftBefore, rightBefore)

		val graph = AssetReferenceGraph.build(p2)
		assertEquals(listOf("gem_left", "gem_right"), graph.layersUsing(AssetId("gem_shared")))
		assertTrue(graph.isShared(AssetId("gem_shared")))

		// Immediate-mode pixel mutation updates BOTH layers in O(1) without any reconcile pass.
		val red = solidRaster(16, 16, 230, 30, 40, 255)
		val painted = p2.withAssetPixels(AssetId("gem_shared"), DirectRasterPixelData(red), AssetOrigin.PAINTED)
		assertSame(red, painted.source.layers.single { it.id.raw == "gem_left" }.raster)
		assertSame(red, painted.source.layers.single { it.id.raw == "gem_right" }.raster)
		assertEquals(AssetOrigin.PAINTED, painted.assets.require(AssetId("gem_shared")).origin)

		// Non-cascade delete refuses referenced asset and names both referencing layers.
		val err = assertFailsWith<IllegalArgumentException> {
			WorkspaceMaterialEdits.delete(painted, model = null, ids = listOf("gem_shared"), cascade = false)
		}
		assertTrue("gem_left" in err.message.orEmpty() && "gem_right" in err.message.orEmpty())

		// Explicit makeUnique clones ONLY gem_left; gem_right keeps gem_shared.
		val unique = WorkspaceMaterialEdits.makeUnique(painted, listOf("gem_left"))
		val leftId = unique.assetIdOfLayer("gem_left")!!
		assertNotEquals(AssetId("gem_shared"), leftId)
		assertEquals(AssetId("gem_shared"), unique.assetIdOfLayer("gem_right"))

		// Cascade delete on gem_shared removes gem_right AND gem_shared while keeping gem_left & its unique asset.
		val cascaded = WorkspaceMaterialEdits.delete(unique, model = null, ids = listOf("gem_shared"), cascade = true)
		assertNull(cascaded.assets.asset("gem_shared"))
		assertTrue(cascaded.source.layers.none { it.id.raw == "gem_right" })
		assertNotNull(cascaded.assets.asset(leftId))
		assertTrue(cascaded.source.layers.any { it.id.raw == "gem_left" })

		// Adding an unreferenced asset and running purgeUnused removes ONLY unreferenced assets.
		val withOrphan = cascaded.withAssets(
			cascaded.assets.putAsset(
				ImageAsset(
					id = AssetId("orphan_asset"),
					name = "Orphan",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(blue),
				),
			),
		)
		assertEquals(listOf(AssetId("orphan_asset")), AssetReferenceGraph.build(withOrphan).unusedAssets().map { it.id })
		val purged = WorkspaceMaterialEdits.purgeUnused(withOrphan)
		assertNull(purged.assets.asset("orphan_asset"))
		assertNotNull(purged.assets.asset(leftId))
	}

	@Test
	fun lazyEncodedPngAssetSurvivesV3SaveAndReopenWithoutEagerDecoding() = runBlocking<Unit> {
		val raster = solidRaster(12, 10, 50, 180, 90, 255)
		val pngBytes = PngCodec.write(RasterImage(12, 10, raster.rgba))
		var decodeCount = 0
		val lazyPixels = EncodedPngPixelData(pngBytes, decoder = { bytes ->
			decodeCount++
			val decoded = PngCodec.read(bytes)
			LayerRaster(decoded.width, decoded.height, decoded.rgba)
		})
		assertEquals(12, lazyPixels.width)
		assertEquals(10, lazyPixels.height)
		assertFalse(lazyPixels.hasDecodedRaster)

		val base = Characters.head(false)
		val doc = base.withAssets(
			base.assets.putAsset(
				ImageAsset(
					id = AssetId("lazy_cmo3_page_0"),
					name = "CMO3 Page 0",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.CMO3_LAYER,
					pixels = lazyPixels,
				),
			),
		)

		// Hashing and saving to v3 archive MUST NOT decode the lazy PNG payload!
		val rev = WorkspaceRevisions.of(doc)
		assertEquals(0, decodeCount, "Revision hashing must not eagerly decode lazy PNG assets")
		val store = WorkspaceStore(temp.resolve("store"))
		val tree = io.github.psd2live.history.WorkspaceHistoryTree(doc, rev, rev)
		val archive = temp.resolve("lazy-asset.psd2live")
		ProjectRepository(writeHeadCache = false).save(
			ProjectSaveCapture("lazy-proj", tree.state(), JsonObject(emptyMap()), null, store, persistFullHistory = true),
			archive,
		)
		assertEquals(0, decodeCount, "Saving lazy PNG asset to v3 must not eagerly decode it")

		// Reopening keeps it lazy until decodeRaster() is explicitly invoked.
		ProjectRepository().open(archive, io.github.psd2live.project.LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
			val reopenedDoc = opened.history.head().snapshot
			val reopenedAsset = assertNotNull(reopenedDoc.assets.asset("lazy_cmo3_page_0"))
			assertEquals(AssetOrigin.CMO3_LAYER, reopenedAsset.origin)
			assertEquals(12, reopenedAsset.width)
			assertEquals(10, reopenedAsset.height)
			assertFalse(reopenedAsset.pixels.hasDecodedRaster, "Reopened PNG asset must remain lazily decoded until read")
			val decoded = reopenedAsset.raster
			assertTrue(reopenedAsset.pixels.hasDecodedRaster)
			assertContentEquals(raster.rgba, decoded.rgba)
		}
	}

	@Test
	fun legacyMaterialsAndLayerMaterialsSnapshotUpgradesCleanlyAtBoundary() {
		val legacySnapshot = buildJsonObject {
			put("version", 1)
			put("canvasWidth", 64)
			put("canvasHeight", 64)
			putJsonArray("groups") {}
			putJsonArray("layers") {
				add(buildJsonObject {
					put("id", "face")
					put("name", "Face")
					put("rasterWidth", 8)
					put("rasterHeight", 8)
					put("rgbaBlob", "deadbeef")
				})
			}
			putJsonObject("layout") {
				putJsonObject("layerMaterials") { put("face", "mat_face_1") }
				putJsonObject("layerTags") { putJsonArray("face") { add(JsonPrimitive("skin")) } }
			}
			putJsonObject("materials") {
				putJsonArray("folders") {}
				putJsonArray("items") {
					add(buildJsonObject {
						put("id", "mat_face_1")
						put("name", "Face")
						put("kind", "BITMAP")
						put("rasterWidth", 8)
						put("rasterHeight", 8)
						put("rgbaBlob", "deadbeef")
						put("origin", "hero.psd#face")
					})
				}
			}
		}

		assertTrue(LegacyAssetSnapshotConverter.needsUpgrade(legacySnapshot))
		val upgraded = LegacyAssetSnapshotConverter.upgradeSnapshot(legacySnapshot)
		assertFalse(LegacyAssetSnapshotConverter.needsUpgrade(upgraded))
		assertNull(upgraded["materials"], "Legacy `materials` key must be stripped after upgrade")
		assertNull(upgraded["layout"]!!.jsonObject["layerMaterials"], "Legacy `layout.layerMaterials` must be stripped")
		assertNotNull(upgraded["assets"], "Upgraded snapshot must contain single-source `assets`")
		assertEquals("mat_face_1", upgraded["layers"]!!.jsonArray.single().jsonObject["assetId"]?.jsonPrimitive?.content)
		val upgradedItem = upgraded["assets"]!!.jsonObject["items"]!!.jsonArray.single().jsonObject
		assertEquals("PSD_LAYER", upgradedItem["origin"]?.jsonPrimitive?.content)
		assertEquals("hero.psd#face", upgradedItem["originUri"]?.jsonPrimitive?.content)
	}

	@Test
	fun directRasterAndEncodedPngProduceIdenticalCanonicalSha256AndDeduplicateLazily() {
		val rasterA = solidRaster(16, 12, 70, 140, 210, 255)
		val rasterOtherSize = solidRaster(32, 32, 10, 20, 30, 255)
		val pngA = PngCodec.write(RasterImage(16, 12, rasterA.rgba))
		val pngOther = PngCodec.write(RasterImage(32, 32, rasterOtherSize.rgba))

		val directA = DirectRasterPixelData(rasterA)
		var decodePrecomputedCount = 0
		val lazyWithPrecomputed = EncodedPngPixelData(
			pngBytes = pngA,
			decoder = { bytes ->
				decodePrecomputedCount++
				val d = PngCodec.read(bytes)
				LayerRaster(d.width, d.height, d.rgba)
			},
			canonicalSha256 = directA.sha256,
		)
		var decodeFallbackCount = 0
		val lazyFallback = EncodedPngPixelData(
			pngBytes = pngA,
			decoder = { bytes ->
				decodeFallbackCount++
				val d = PngCodec.read(bytes)
				LayerRaster(d.width, d.height, d.rgba)
			},
		)
		var decodeUnrelatedCount = 0
		val lazyUnrelated = EncodedPngPixelData(
			pngBytes = pngOther,
			decoder = { bytes ->
				decodeUnrelatedCount++
				val d = PngCodec.read(bytes)
				LayerRaster(d.width, d.height, d.rgba)
			},
		)

		// 1. Precomputed canonicalSha256 matches DirectRasterPixelData.sha256 with ZERO PNG decode!
		assertEquals(directA.sha256, lazyWithPrecomputed.sha256)
		assertEquals(0, decodePrecomputedCount, "Precomputed canonicalSha256 must match without decoding PNG")
		assertFalse(lazyWithPrecomputed.hasDecodedRaster)
		assertTrue(directA.samePixelsAs(lazyWithPrecomputed))
		assertEquals<io.github.psd2live.document.asset.AssetPixelData>(directA, lazyWithPrecomputed)
		assertEquals(directA.hashCode(), lazyWithPrecomputed.hashCode())

		// 2. Absent canonicalSha256 falls back to lazy decode+hash and matches DirectRasterPixelData.sha256 identically!
		assertEquals(directA.sha256, lazyFallback.sha256)
		assertEquals(1, decodeFallbackCount)
		assertTrue(directA.samePixelsAs(lazyFallback))

		// 3. AssetPool.findByContentHash deduplicates DirectRasterPixelData against lazy CMO3 PNG without decoding different-sized pages!
		val derived = ImageAsset(
			id = AssetId("mod_derived"),
			name = "GeneratedSamePixels",
			folderId = null,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.MODIFIER_DERIVED,
			pixels = DirectRasterPixelData(rasterA),
		)
		val cmo3Other = ImageAsset(
			id = AssetId("cmo3_page_other"),
			name = "PageOther",
			folderId = null,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.CMO3_LAYER,
			pixels = lazyUnrelated,
		)
		val cmo3Match = ImageAsset(
			id = AssetId("cmo3_page_match"),
			name = "PageMatch",
			folderId = null,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.CMO3_LAYER,
			pixels = EncodedPngPixelData(pngA, decoder = { bytes ->
				val d = PngCodec.read(bytes)
				LayerRaster(d.width, d.height, d.rgba)
			}),
		)
		val pool = AssetPool(assets = listOf(cmo3Other, cmo3Match)).withModifierDerivedAssets(listOf(derived))
		val found = pool.findByContentHash(directA.sha256, AssetKind.BITMAP, width = 16, height = 12)
		assertNotNull(found)
		assertEquals(AssetId("cmo3_page_match"), found.id, "Must skip read-only MODIFIER_DERIVED and deduplicate against lazy CMO3 page")
		assertEquals(0, decodeUnrelatedCount, "Differently sized lazy CMO3 pages must not be eagerly decoded during dedup")
		assertEquals(1, pool.modifierDerivedAssets().size)
		assertEquals(AssetPool.GENERATED_FOLDER_ID, pool.modifierDerivedAssets().single().folderId)
		assertEquals(2, pool.cmo3Assets().size)
	}

	@Test
	fun assetReferenceGraphAvoidsDoubleCountingAndTracksUnlayeredMeshesReferencesHdAndModifierDerived() = runBlocking<Unit> {
		val base = Characters.head(false)
		val model = WorkspacePreviewBuilder().build(base)

		val r1 = solidRaster(8, 8, 10, 20, 30, 255)
		val r2 = solidRaster(8, 8, 40, 50, 60, 255)
		val r3 = solidRaster(8, 8, 70, 80, 90, 255)
		val r4 = solidRaster(8, 8, 100, 110, 120, 255)
		val r5 = solidRaster(8, 8, 130, 140, 150, 255)

		val aPaired = ImageAsset(AssetId("a_paired"), "Paired", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(r1))
		val aUnlayeredMesh = ImageAsset(AssetId("a_unlayered"), "Unlayered", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(r2))
		val aRefOnly = ImageAsset(AssetId("a_ref_only"), "RefOnly", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(r3))
		val aHdOrig = ImageAsset(AssetId("a_hd_orig"), "HdOrig", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(r4))
		val aHdVec = ImageAsset(
			id = AssetId("a_hd_vec"),
			name = "HdVec",
			folderId = null,
			kind = AssetKind.VECTOR,
			origin = AssetOrigin.HD_VECTOR,
			pixels = DirectRasterPixelData(r4),
			svg = "<svg/>",
			hdOriginalAssetId = aHdOrig.id,
		)
		val aModDerived = ImageAsset(AssetId("a_mod"), "ModDerived", null, AssetKind.BITMAP, AssetOrigin.MODIFIER_DERIVED, DirectRasterPixelData(r5))
		val aTrueOrphan = ImageAsset(AssetId("a_orphan"), "Orphan", null, AssetKind.BITMAP, AssetOrigin.USER_IMPORT, DirectRasterPixelData(r5))

		var pool = base.assets
		for (a in listOf(aPaired, aUnlayeredMesh, aRefOnly, aHdOrig, aHdVec, aTrueOrphan)) pool = pool.putAsset(a)
		pool = pool.withModifierDerivedAssets(listOf(aModDerived))
		var doc = base.withAssets(pool)
		doc = WorkspaceMaterialEdits.place(doc, model, aPaired.id.raw, LayerCanvasRect(0f, 0f, 8f, 8f), null, "layer_paired")
		doc = doc.copy(
			layout = doc.layout.copy(
				references = listOf(LayoutReference(materialId = aRefOnly.id.raw, rect = LayerCanvasRect(0f, 0f, 8f, 8f), id = "ref_only")),
			),
		)

		// SceneState has a 1:1 mesh for `layer_paired` PLUS an unlayered ArtMesh (`layerId = null`) for `a_unlayered`!
		val pairedMesh = ArtMeshNode(
			id = "mesh_paired",
			name = "Paired",
			assetId = aPaired.id,
			layerId = "layer_paired",
			restPositions = floatArrayOf(0f, 0f, 8f, 0f, 8f, 8f, 0f, 8f),
			assetUvs = floatArrayOf(0f, 0f, 8f, 0f, 8f, 8f, 0f, 8f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val unlayeredMesh = ArtMeshNode(
			id = "mesh_unlayered",
			name = "Unlayered",
			assetId = aUnlayeredMesh.id,
			layerId = null,
			restPositions = floatArrayOf(0f, 0f, 8f, 0f, 8f, 8f, 0f, 8f),
			assetUvs = floatArrayOf(0f, 0f, 8f, 0f, 8f, 8f, 0f, 8f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val scene = SceneState(
			canvasWidth = 64,
			canvasHeight = 64,
			meshes = listOf(pairedMesh, unlayeredMesh),
			references = listOf(SceneReferenceNode("scene_ref_hd", aHdVec.id, LayerCanvasRect(0f, 0f, 8f, 8f))),
		)

		val graph = AssetReferenceGraph.build(doc, model = model, scene = scene)

		// 1:1 layer + drawable must count as 1 (NOT 2!) and must NOT be flagged shared!
		assertEquals(1, graph.refCount(aPaired.id), "1:1 CanvasLayer + ArtMesh must not be double-counted")
		assertFalse(graph.isShared(aPaired.id), "Single 1:1 CanvasLayer + ArtMesh is not shared")

		// Unlayered ArtMesh, LayoutReference, HD original, and MODIFIER_DERIVED must NEVER be marked unused!
		assertEquals(1, graph.refCount(aUnlayeredMesh.id))
		assertEquals(1, graph.refCount(aRefOnly.id))
		assertEquals(1, graph.refCount(aHdOrig.id))
		assertEquals(listOf(aHdVec.id), graph.hdDerivedUsing(aHdOrig.id))
		val unusedIds = graph.unusedAssets().mapTo(HashSet()) { it.id }
		assertTrue(aTrueOrphan.id in unusedIds, "True unreferenced user asset must appear in unusedAssets")
		assertFalse(aPaired.id in unusedIds)
		assertFalse(aUnlayeredMesh.id in unusedIds, "Unlayered ArtMesh asset must never be marked unused")
		assertFalse(aRefOnly.id in unusedIds, "Reference Image asset must never be marked unused")
		assertFalse(aHdOrig.id in unusedIds, "HD original asset referenced by hdOriginalAssetId must never be marked unused")
		assertFalse(aModDerived.id in unusedIds, "MODIFIER_DERIVED asset must never be marked unused")

		// Adding a second copied ArtMesh sharing `a_paired` raises refCount to 2 and isShared to true!
		val sceneWithCopy = scene.putMesh(pairedMesh.copy(id = "mesh_paired_copy", layerId = null))
		val sharedGraph = AssetReferenceGraph.build(doc, model = model, scene = sceneWithCopy)
		assertEquals(2, sharedGraph.refCount(aPaired.id))
		assertTrue(sharedGraph.isShared(aPaired.id))
	}
}
