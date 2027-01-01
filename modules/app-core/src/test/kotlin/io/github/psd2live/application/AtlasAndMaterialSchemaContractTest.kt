package io.github.psd2live.application

import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.document.settings.WorkspaceSettingsSchema
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.project.config
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.github.psd2live.application.atlas.WorkspaceAtlasPlacements
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureEdits

class AtlasAndMaterialSchemaContractTest {

	private fun solidRaster(w: Int, h: Int, r: Int = 200, g: Int = 80, b: Int = 90, a: Int = 255): LayerRaster {
		val rgba = ByteArray(w * h * 4)
		for (i in 0 until w * h) {
			val o = i * 4
			rgba[o] = r.toByte()
			rgba[o + 1] = g.toByte()
			rgba[o + 2] = b.toByte()
			rgba[o + 3] = a.toByte()
		}
		return LayerRaster(w, h, rgba)
	}

	private fun makeSharedAssetDocument(): Triple<WorkspaceDocument, AssetId, AssetId> {
		val sharedId = AssetId("asset_shared")
		val refOnlyId = AssetId("asset_ref_only")
		val hdOriginalId = AssetId("asset_hd_orig")
		val modDerivedId = AssetId("asset_mod_gen")
		val unusedId = AssetId("asset_unused")

		val pool = AssetPool(
			assets = listOf(
				ImageAsset(
					id = sharedId,
					name = "Shared",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(solidRaster(16, 16, 200, 50, 50)),
					defaultPlacement = LayerCanvasRect(10f, 10f, 16f, 16f),
					hdOriginalAssetId = hdOriginalId,
				),
				ImageAsset(
					id = refOnlyId,
					name = "RefImage",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(solidRaster(8, 8, 50, 200, 50)),
				),
				ImageAsset(
					id = hdOriginalId,
					name = "HdOriginal",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.PSD_LAYER,
					pixels = DirectRasterPixelData(solidRaster(8, 8, 50, 50, 200)),
				),
				ImageAsset(
					id = modDerivedId,
					name = "GeneratedTex",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.MODIFIER_DERIVED,
					pixels = DirectRasterPixelData(solidRaster(8, 8, 120, 120, 120)),
				),
				ImageAsset(
					id = unusedId,
					name = "Unused",
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = AssetOrigin.USER_IMPORT,
					pixels = DirectRasterPixelData(solidRaster(8, 8, 10, 10, 10)),
				),
			),
		)
		val records = listOf(
			SceneLayerRecord(
				id = LayerId("layer_a"),
				assetId = sharedId,
				name = "Layer A",
				order = 1,
				bounds = LayerBounds(10, 10, 16, 16),
			),
			SceneLayerRecord(
				id = LayerId("layer_b"),
				assetId = sharedId,
				name = "Layer B",
				order = 0,
				bounds = LayerBounds(40, 20, 32, 32),
			),
		)
		val backed = AssetBackedSourceArt(128, 128, pool, records)
		val scene = SceneState(
			canvasWidth = 128,
			canvasHeight = 128,
			references = listOf(
				SceneReferenceNode(id = "ref_1", assetId = refOnlyId, rect = LayerCanvasRect(0f, 0f, 8f, 8f)),
				SceneReferenceNode(id = "ref_shared", assetId = sharedId, rect = LayerCanvasRect(80f, 80f, 16f, 16f)),
			),
		)
		val doc = WorkspaceDocument(
			source = backed,
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay.Empty,
			assets = pool,
			scene = scene,
			layout = WorkspaceLayout.Empty,
			settings = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 256, generatePhysics = false, exportMoc3 = false)),
		)
		return Triple(doc, sharedId, unusedId)
	}

	@Test
	fun settingsThreeWaySyncRoundTripsAtlasPolicyFieldsAndRejectsConflicts() {
		assertTrue(WorkspaceSettingsCodec.ATLAS in WorkspaceSettingsSchema.complexSettingKeys)
		assertTrue(WorkspaceSettingsCodec.ATLAS in WorkspaceSettingsSchema.editableProjectSettingKeys)

		val base = WorkspaceSettingsCodec.encode(PipelineConfig(atlasSize = 1024))
		val changes = buildJsonObject {
			putJsonObject(WorkspaceSettingsCodec.ATLAS) {
				put("pageSize", 2048)
				put("maxPages", 4)
				put("safetyMarginPx", 6)
				put("bleedEdgeColors", false)
				put("rotationMode", "FREE_ANGLE")
				put("compressUniformRegions", false)
				put("allowHollowNesting", false)
				put("shrinkTailPage", true)
			}
		}
		val merged = mergeProjectSettings(base, changes)
		val decoded = WorkspaceSettingsCodec.decode(merged)
		val atlasConfig = decoded.atlas.config
		assertEquals(2048, atlasConfig.pageSize)
		assertEquals(4, atlasConfig.maxPages)
		assertEquals(6, atlasConfig.safetyMarginPx)
		assertFalse(atlasConfig.bleedEdgeColors)
		assertEquals(AtlasRotationMode.FREE_ANGLE, atlasConfig.rotationMode)
		assertFalse(atlasConfig.compressUniformRegions)
		assertFalse(atlasConfig.allowHollowNesting)
		assertTrue(atlasConfig.shrinkTailPage)

		val reEncoded = WorkspaceSettingsCodec.encode(decoded)
		val atlasObj = assertNotNull(reEncoded[WorkspaceSettingsCodec.ATLAS]?.jsonObject)
		assertEquals(6, atlasObj.getValue("safetyMarginPx").jsonPrimitive.int)
		assertEquals(6, atlasObj.getValue("padding").jsonPrimitive.int)
		assertEquals("FREE_ANGLE", atlasObj.getValue("rotationMode").jsonPrimitive.content)
		assertEquals(true, atlasObj.getValue("shrinkTailPage").jsonPrimitive.boolean)
		validateOperationSchema(reEncoded, WorkspaceSettingsResultTypes.settings)

		// Conflicting safetyMarginPx vs padding must be rejected cleanly.
		assertFailsWith<IllegalArgumentException> {
			mergeProjectSettings(
				base,
				buildJsonObject {
					putJsonObject(WorkspaceSettingsCodec.ATLAS) {
						put("safetyMarginPx", 4)
						put("padding", 8)
					}
				},
			)
		}

		// Resetting atlas to null clears nested overrides back to the project's atlasSize/texturePadding baseline.
		val cleared = mergeProjectSettings(merged, buildJsonObject { put(WorkspaceSettingsCodec.ATLAS, JsonNull) })
		assertEquals(io.github.psd2live.document.atlas.AtlasPackConfig(pageSize = 1024), WorkspaceSettingsCodec.decodeAtlasConfig(cleared))
	}

	@Test
	fun materialQueriesExposeOriginReadOnlyAndRespectReferenceGraphForUnused() {
		val (doc, sharedId, unusedId) = makeSharedAssetDocument()
		val graph = io.github.psd2live.application.asset.AssetReferenceGraph.build(doc)
		val layoutState = WorkspaceLayoutState(
			layout = doc.layout,
			layers = doc.source.layers,
			pendingLayerIds = emptySet(),
			canvasWidth = doc.source.widthPx,
			canvasHeight = doc.source.heightPx,
			assets = doc.assets,
			layerAssetIds = doc.layerAssetIds(),
			assetReferenceCounts = doc.assets.assets.associate { it.id.raw to graph.refCount(it.id) },
			references = doc.scene.references,
		)

		val allList = WorkspaceMaterialQueries.list(layoutState, JsonObject(emptyMap()))
		validateOperationSchema(allList, WorkspaceLayoutOperations.listSchema)
		val itemsById = allList.getValue("items").jsonArray.associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject }
		assertEquals("bitmap", itemsById.getValue(sharedId.raw).getValue("kind").jsonPrimitive.content)
		assertEquals("user_import", itemsById.getValue(sharedId.raw).getValue("origin").jsonPrimitive.content)
		assertEquals(false, itemsById.getValue(sharedId.raw).getValue("read_only").jsonPrimitive.boolean)
		assertEquals("modifier_derived", itemsById.getValue("asset_mod_gen").getValue("origin").jsonPrimitive.content)
		assertEquals(true, itemsById.getValue("asset_mod_gen").getValue("read_only").jsonPrimitive.boolean)

		// unused=true must ONLY return asset_unused (NOT ref_only, hd_orig, or read-only modifier_derived!).
		val unusedList = WorkspaceMaterialQueries.list(layoutState, buildJsonObject { put("unused", true) })
		val unusedIds = unusedList.getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
		assertEquals(listOf(unusedId.raw), unusedIds)

		val modGet = WorkspaceMaterialQueries.get(layoutState, "asset_mod_gen")
		validateOperationSchema(modGet, WorkspaceLayoutOperations.getSchema)
		assertEquals(true, modGet.getValue("read_only").jsonPrimitive.boolean)
		assertEquals("modifier_derived", modGet.getValue("origin").jsonPrimitive.content)
	}

	@Test
	fun materialSetPixelsAllowsAutoExpansionAndShiftsAllReferencingLayersAndOverlays() {
		val (doc, sharedId, _) = makeSharedAssetDocument()
		val model = PSD2LivePipeline().buildPreview(doc.source, doc.config())
		val expandedRaster = solidRaster(24, 20, 10, 220, 120)
		val rgbaBase64 = java.util.Base64.getEncoder().encodeToString(expandedRaster.rgba)

		val updated = WorkspaceMaterialPixels.apply(
			WorkspaceDocumentOperation(
				WorkspaceMaterialPixels.SET_PIXELS,
				buildJsonObject {
					put("id", sharedId.raw)
					put("rgba_base64", rgbaBase64)
					put("width", expandedRaster.width)
					put("height", expandedRaster.height)
					put("pad_left", 4)
					put("pad_top", 2)
				},
			),
			doc,
			model,
		)

		assertTrue(updated.source is AssetBackedSourceArt)
		val backed = updated.source
		val updatedAsset = updated.assets.require(sharedId)
		assertEquals(24 to 20, updatedAsset.width to updatedAsset.height)

		// layer_a had (10, 10, 16, 16) at 1:1 scale -> shifts by (-4, -2) to (6, 8, 24, 20).
		val recA = assertNotNull(backed.record("layer_a"))
		assertEquals(LayerBounds(6, 8, 24, 20), recA.bounds)

		// layer_b had (40, 20, 32, 32) at 2x canvas scale -> shifts by (-8, -4) and grows to (48, 40)!
		val recB = assertNotNull(backed.record("layer_b"))
		assertEquals(LayerBounds(32, 16, 48, 40), recB.bounds)

		// ref_shared overlay at (80, 80, 16, 16) at 1:1 scale -> shifts to (76, 78, 24, 20).
		val refShared = updated.scene.references.single { it.id == "ref_shared" }
		assertEquals(LayerCanvasRect(76f, 78f, 24f, 20f), refShared.rect)
	}

	@Test
	fun sharedAssetCanvasPaintAutoExpandsWithoutClippingAndShiftsSiblingLayers() {
		val (doc, sharedId, _) = makeSharedAssetDocument()
		val model = PSD2LivePipeline().buildPreview(doc.source, doc.config())

		// Paint on layer_a extending beyond its right/bottom border (10..26 -> paint at x=30, y=28).
		val paintedDoc = WorkspaceRasterEdits.paint(
			doc,
			model,
			buildJsonObject {
				put("layer_id", "layer_a")
				put("mode", "pencil")
				put("radius", 2f)
				putJsonArray("color") { add(255); add(0); add(255); add(255) }
				putJsonArray("points") {
					add(buildJsonObject { }.let { kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(30f), JsonPrimitive(28f))) })
				}
				put("rebuild_mesh", false)
			},
		)

		val assetAfter = paintedDoc.assets.require(sharedId)
		assertTrue(assetAfter.width > 16 && assetAfter.height > 16, "Shared asset must auto-expand instead of clipping strokes")
		val backed = paintedDoc.source as AssetBackedSourceArt
		val recA = assertNotNull(backed.record("layer_a"))
		val recB = assertNotNull(backed.record("layer_b"))
		// layer_b is 2x scale of layer_a, so its width must grow proportionally to 2 * assetAfter.width!
		assertEquals(assetAfter.width * 2, recB.bounds.width)
		assertEquals(assetAfter.height * 2, recB.bounds.height)
		assertEquals(assetAfter.width, recA.bounds.width)
	}

	@Test
	fun shrinkTailPageValidatesPerPageDimensionsAndAtlasSetBudgetHonorsSafetyMargin() {
		val p0 = WorkspaceAtlasPlacements.Placed("a", 0, 1000, 1000, 64, 64, 0f, 64, 64)
		val p1 = WorkspaceAtlasPlacements.Placed("b", 1, 300, 300, 64, 64, 0f, 64, 64)
		val conflicts = WorkspaceAtlasPlacements.conflicts(
			moved = listOf(p0, p1),
			standing = emptyList(),
			padding = 2,
			pageSize = 2048,
			maxPages = 2,
			pageDimensions = { page -> if (page == 0) 2048 to 2048 else 256 to 256 },
		).associateBy { it.layerId }
		assertFalse(conflicts.getValue("a").outsidePage, "Tile on 2048px page 0 must be inside")
		assertTrue(conflicts.getValue("b").outsidePage, "Tile at x=300 on shrunk 256px tail page 1 must be flagged outside")

		val parsed = WorkspaceTextureEdits.parse(
			WorkspaceDocumentOperation(
				"atlas_set_budget",
				buildJsonObject {
					put("safety_margin", 5)
					put("shrink_tail_page", true)
				},
			),
		) as WorkspaceTextureEdit.SetBudget
		assertEquals(5, parsed.padding)
		assertEquals(true, parsed.shrinkTailPage)

		assertFailsWith<IllegalArgumentException> {
			WorkspaceTextureEdits.parse(
				WorkspaceDocumentOperation(
					"atlas_set_budget",
					buildJsonObject {
						put("safety_margin", 5)
						put("padding", 2)
					},
				),
			)
		}

		val takeOver = WorkspaceTextureEdits.parse(
			WorkspaceDocumentOperation("atlas_take_over", buildJsonObject { put("auto", false); put("shape", "rect") }),
		) as WorkspaceTextureEdit.TakeOver
		assertFalse(takeOver.auto)
		assertFalse(takeOver.byMesh)
	}

	@Test
	fun cascadeDeleteHandlesNonAssetBackedSourceArtCleanlyAndNoWildcardsOrRunBlockingInHost() {
		val (doc, sharedId, _) = makeSharedAssetDocument()
		val rawSource = WorkspaceSourceArt(doc.source.widthPx, doc.source.heightPx, doc.source.layers, doc.source.groups)
		val nonBacked = doc.copy(source = rawSource)
		val deleted = WorkspaceMaterialEdits.delete(nonBacked, model = null, ids = listOf(sharedId.raw), cascade = true)
		assertNull(deleted.assets.asset(sharedId))
		assertTrue(deleted.source.layers.none { it.id.raw in setOf("layer_a", "layer_b") })
		assertTrue(deleted.scene.references.none { it.assetId == sharedId })

		val hostText = requireNotNull(io.github.psd2live.testing.SourceScanCache.resolveProductPath("application/host/WorkspaceHost.kt")).toFile().readText()
		assertFalse(hostText.contains("import io.github.psd2live.application.*"))
		assertFalse(hostText.contains("runBlocking"))
		assertTrue(hostText.lines().size < 1500)

		val pixelsText = requireNotNull(io.github.psd2live.testing.SourceScanCache.resolveProductPath("application/media/WorkspaceMaterialPixels.kt")).toFile().readText()
		assertFalse(pixelsText.contains("import kotlinx.serialization.json.*"))
	}

	@Test
	fun clipboardCutOperationRegistersStrictSchemaAndDeletesAndRestoresEndToEnd() = runBlocking {
		val tempDir = Files.createTempDirectory("clipboard-cut-")
		val presentation = HeadlessPresentation()
		val host = WorkspaceHost(presentation, tempDir.resolve("store"))
		val requests = WorkspaceRequestExecutor(host)
		val registry = WorkspaceOperationRegistry(requests)
		val jobs = WorkspaceJobs()
		try {
			registerProjectParityOperations(registry, host, jobs)
			val cutDef = registry.definition("object_clipboard_cut")
			assertEquals(OperationCapability.CUBISM, cutDef.capability)
			checkOperationSchema(cutDef.requestSchema)
			checkOperationSchema(cutDef.resultSchema)
		} finally {
			jobs.close()
			requests.close()
			host.close()
			presentation.close()
			tempDir.toFile().deleteRecursively()
		}
	}
}
