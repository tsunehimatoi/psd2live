/**
 * Verifies modifier-derived raster assets stay durable across projection,
 * state codec capture, and v3 save/reopen while ephemeral previews are stripped.
 */
package io.github.psd2live.application

import io.github.psd2live.application.asset.AssetPoolProjection
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.RigAnchors
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierRasterAssets
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.scenario.Characters
import io.github.psd2live.document.Bounds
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
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.project.LegacyMigrationPolicy
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.WorkspaceStateCodec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModifierDerivedAssetDurabilityTest {
	@TempDir
	lateinit var temp: Path

	private data class MouthOutlineFixture(
		val psdPath: Path,
		val builder: WorkspacePreviewBuilder,
		val docWithLips: WorkspaceDocument,
		val modelWithLips: RigPreviewModel,
		val mouthModifierId: String,
	)

	private suspend fun createMouthOutlineFixture(name: String): MouthOutlineFixture {
		val base = Characters.head(physics = false).source
		val mw = 120
		val mh = 80
		val mRgba = ByteArray(mw * mh * 4)
		var mp = 0
		for (y in 0 until mh) {
			for (x in 0 until mw) {
				val dx = (x - mw / 2f) / (mw * 0.42f)
				val dy = (y - mh / 2f) / (mh * 0.38f)
				val inside = dx * dx + dy * dy <= 1f
				mRgba[mp++] = (160 + (x * 40 / mw)).toByte()
				mRgba[mp++] = (50 + (y * 30 / mh)).toByte()
				mRgba[mp++] = 70.toByte()
				mRgba[mp++] = if (inside) 255.toByte() else 0
			}
		}
		val mouthLayer = WorkspaceSourceLayer(
			id = LayerId("mouth_open_layer"),
			name = "mouth open",
			groupPath = "Face",
			kind = SourceLayerKind.Raster,
			visible = true,
			order = 99,
			bounds = LayerBounds(base.widthPx / 2 - mw / 2, base.heightPx / 2 + 40, mw, mh),
			opacity = 1f,
			clipped = false,
			blend = LayerBlend.Normal,
			channelMask = ChannelMask.ALL,
			raster = LayerRaster(mw, mh, mRgba),
			sourceAssetId = null,
			sourceSpatialReferenceId = null,
			derived = false,
		)
		val combined = WorkspaceSourceArt(base.widthPx, base.heightPx, base.layers + mouthLayer, base.groups)
		val psd = temp.resolve("$name.psd").toAbsolutePath()
		Files.write(psd, PsdWriter.write(combined))

		val builder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>(
			rebuild = { doc -> builder.build(doc) },
			rebuildFrom = { doc, prev -> builder.build(doc, prev) },
		)
		val importer = WorkspaceSourceImporter(runtime, build = { doc -> builder.build(doc) })
		val commit = importer.importPsd(
			path = psd,
			projectId = null,
			state = runtime.state.value.state,
			discardUnsaved = true,
			modifiers = WorkspaceInitialModifiers.RECOMMENDED,
		)
		val doc = commit.capture.document
		val stack = RigModifierStack.fromJson(requireNotNull(doc.rigEdits.modifierStack))
		val mouthMod = requireNotNull(stack.instances.firstOrNull { it.type == "mouth" })
		val updatedCfg = JsonObject(
			mouthMod.config + ("outline" to JsonPrimitive(true)) + ("thickness" to JsonPrimitive(2.0f)),
		)
		val nextStack = stack.copy(
			instances = stack.instances.map { if (it.id == mouthMod.id) it.copy(config = updatedCfg) else it },
		)
		val docWithLips = doc.copy(rigEdits = doc.rigEdits.copy(modifierStack = nextStack.toJson()))
		val modelWithLips = builder.build(docWithLips, commit.capture.model)
		assertTrue(modelWithLips.rig.modifierRasterAssets.size >= 2, "Expected MouthLipLayer derived rasters")
		return MouthOutlineFixture(psd, builder, docWithLips, modelWithLips, mouthMod.id)
	}

	private fun guiStateFor(doc: WorkspaceDocument, preview: RigPreviewModel, projectedAssets: AssetPool): PSD2LiveState {
		val analysis = preview.analysis.copy(source = doc.source)
		return WorkspaceStateCodec.decode(doc.settings, PSD2LiveState()).copy(
			analysis = analysis,
			previewModel = preview,
			rigEdits = doc.rigEdits,
			layout = doc.layout,
			assets = projectedAssets,
			layerAssetIds = doc.layerAssetIds(),
			scene = doc.scene,
			atlas = doc.atlas,
			documentLayerVisibility = doc.layerVisibility,
			layerOverrides = doc.layerOverrides,
			parentOverrides = doc.parentOverrides,
			meshOverrides = doc.meshOverrides,
		)
	}

	private fun assertNoDuplicateAssetIds(pool: AssetPool, context: String) {
		val ids = pool.assets.map { it.id }
		assertEquals(ids.distinct().size, ids.size, "AssetPool must not contain duplicate AssetIds ($context): $ids")
	}

	private fun assertAllSceneMeshesResolveDurableAssets(doc: WorkspaceDocument, context: String) {
		assertTrue(doc.scene.meshes.isNotEmpty(), "Expected non-empty scene meshes ($context)")
		for (mesh in doc.scene.meshes) {
			val asset = doc.assets.asset(mesh.assetId)
			assertNotNull(asset, "Scene mesh '${mesh.id}' has dangling AssetId '${mesh.assetId.raw}' ($context)")
			assertFalse(
				asset.ephemeralPreview,
				"Scene mesh '${mesh.id}' references ephemeral preview asset '${mesh.assetId.raw}' ($context)",
			)
		}
	}

	private fun solidRaster(width: Int, height: Int, r: Int, g: Int, b: Int, a: Int = 255): LayerRaster {
		val rgba = ByteArray(width * height * 4)
		var o = 0
		while (o < rgba.size) {
			rgba[o++] = r.toByte()
			rgba[o++] = g.toByte()
			rgba[o++] = b.toByte()
			rgba[o++] = a.toByte()
		}
		return LayerRaster(width, height, rgba)
	}

	@Test
	fun modifierApplyPersistsDurableAssetsAcrossProjectionStateCodecAndSaveReopen() = runBlocking {
		val fixture = createMouthOutlineFixture("apply_durable")

		// 1. Before apply, live modifier preview rasters must project as ephemeralPreview = true
		//    and be stripped when capturing a persisted document through WorkspaceStateCodec.document().
		val liveProjected = AssetPoolProjection.withModifierDerived(fixture.docWithLips.assets, fixture.modelWithLips)
		val liveEphemeral = liveProjected.modifierDerivedAssets()
		assertTrue(liveEphemeral.size >= 2, "Live unapplied modifier rasters should project into Generated folder")
		assertTrue(liveEphemeral.all { it.ephemeralPreview }, "Live preview projections must stay ephemeralPreview = true")
		assertNoDuplicateAssetIds(liveProjected, "live preview projection")

		val liveCaptured = WorkspaceStateCodec.document(guiStateFor(fixture.docWithLips, fixture.modelWithLips, liveProjected))
		assertTrue(
			liveCaptured.assets.modifierDerivedAssets().isEmpty(),
			"Non-applied ephemeral modifier preview assets must be stripped by WorkspaceStateCodec.document()",
		)

		// 2. Apply prefix through mouth modifier: generated lip rasters must be ingested as DURABLE (ephemeralPreview = false).
		val applied = WorkspaceModifierEdits.apply(
			WorkspaceDocumentOperation(
				"modifier_apply",
				buildJsonObject {
					put("id", JsonPrimitive(fixture.mouthModifierId))
					put("scope", JsonPrimitive("prefix"))
				},
			),
			fixture.docWithLips,
			fixture.modelWithLips,
		)
		val durableDerived = applied.assets.modifierDerivedAssets()
		assertTrue(durableDerived.size >= 2, "modifier_apply must ingest durable MODIFIER_DERIVED assets")
		assertTrue(durableDerived.all { !it.ephemeralPreview }, "Applied modifier assets must be durable (ephemeralPreview = false)")
		assertTrue(durableDerived.all { it.folderId == AssetPool.GENERATED_FOLDER_ID })
		assertNoDuplicateAssetIds(applied.assets, "after modifier_apply")
		assertAllSceneMeshesResolveDurableAssets(applied, "after modifier_apply")

		// 3. AssetPoolProjection must preserve durable MODIFIER_DERIVED assets when refreshing ephemeral preview rasters.
		val appliedPreview = fixture.builder.build(applied)
		val projectedClean = AssetPoolProjection.withModifierDerived(applied.assets, appliedPreview)
		assertNoDuplicateAssetIds(projectedClean, "projection after modifier_apply")
		for (durable in durableDerived) {
			val retained = assertNotNull(projectedClean.asset(durable.id), "Durable asset ${durable.id.raw} lost during projection")
			assertFalse(retained.ephemeralPreview)
		}

		// Simulate simultaneous durable applied assets + live ephemeral preview rasters from an unapplied modifier.
		val projectedMixed = AssetPoolProjection.withModifierDerived(applied.assets, fixture.modelWithLips)
		assertNoDuplicateAssetIds(projectedMixed, "mixed durable + ephemeral projection")
		assertTrue(projectedMixed.assets.any { it.ephemeralPreview }, "Expected ephemeral preview assets in mixed projection")
		for (durable in durableDerived) {
			val retained = assertNotNull(projectedMixed.asset(durable.id), "Durable asset ${durable.id.raw} stripped by ephemeral refresh")
			assertFalse(retained.ephemeralPreview)
		}

		// 4. WorkspaceStateCodec.document() must preserve durable applied assets while stripping ephemeral previews.
		val guiCaptured = WorkspaceStateCodec.document(guiStateFor(applied, appliedPreview, projectedMixed))
		assertNoDuplicateAssetIds(guiCaptured.assets, "after WorkspaceStateCodec.document")
		assertTrue(guiCaptured.assets.assets.none { it.ephemeralPreview }, "Ephemeral preview assets must be stripped on GUI capture")
		for (durable in durableDerived) {
			val kept = assertNotNull(guiCaptured.assets.asset(durable.id), "Durable asset ${durable.id.raw} stripped by WorkspaceStateCodec.document")
			assertFalse(kept.ephemeralPreview)
		}
		assertAllSceneMeshesResolveDurableAssets(guiCaptured, "after WorkspaceStateCodec.document")

		// 5. Cold save/reopen round-trip must preserve every durable asset, exact pixels, and scene mesh references.
		val archive = temp.resolve("applied_durable.psd2live")
		val store = WorkspaceStore(temp.resolve("store_apply"))
		val rev = WorkspaceRevisions.of(guiCaptured)
		val history = WorkspaceHistoryTree(guiCaptured, rev, rev).state()
		ProjectRepository(writeHeadCache = false).save(
			ProjectSaveCapture("apply-durable-proj", history, JsonObject(emptyMap()), fixture.psdPath, store),
			archive,
		)
		ProjectRepository().open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val reopened = opened.history.head().snapshot
			assertNoDuplicateAssetIds(reopened.assets, "reopened after modifier_apply")
			assertAllSceneMeshesResolveDurableAssets(reopened, "reopened after modifier_apply")
			for (durable in durableDerived) {
				val restored = assertNotNull(reopened.assets.asset(durable.id), "Durable asset ${durable.id.raw} missing after reopen")
				assertEquals(AssetOrigin.MODIFIER_DERIVED, restored.origin)
				assertFalse(restored.ephemeralPreview)
				assertContentEquals(durable.pixels.decodeRaster().rgba, restored.pixels.decodeRaster().rgba)
			}
			val rebuilt = WorkspacePreviewBuilder().build(reopened)
			assertTrue(rebuilt.rig.puppet.drawables.isNotEmpty())
		}
	}

	@Test
	fun modifierFreezeIrPersistsDurableAssetsAcrossProjectionStateCodecAndSaveReopen() = runBlocking {
		val fixture = createMouthOutlineFixture("freeze_durable")

		val frozen = WorkspaceModifierEdits.apply(
			WorkspaceDocumentOperation("modifier_freeze_ir", buildJsonObject {}),
			fixture.docWithLips,
			fixture.modelWithLips,
		)
		val frozenStack = RigModifierStack.fromJson(requireNotNull(frozen.rigEdits.modifierStack))
		assertTrue(frozenStack.instances.isEmpty(), "modifier_freeze_ir must clear the modifier stack")

		val durableDerived = frozen.assets.modifierDerivedAssets()
		assertTrue(durableDerived.size >= 2, "modifier_freeze_ir must ingest durable MODIFIER_DERIVED assets")
		assertTrue(durableDerived.all { !it.ephemeralPreview }, "Frozen modifier assets must be durable (ephemeralPreview = false)")
		assertNoDuplicateAssetIds(frozen.assets, "after modifier_freeze_ir")
		assertAllSceneMeshesResolveDurableAssets(frozen, "after modifier_freeze_ir")

		val frozenPreview = fixture.builder.build(frozen)
		val projectedMixed = AssetPoolProjection.withModifierDerived(frozen.assets, fixture.modelWithLips)
		assertNoDuplicateAssetIds(projectedMixed, "mixed projection after modifier_freeze_ir")
		for (durable in durableDerived) {
			val retained = assertNotNull(projectedMixed.asset(durable.id), "Frozen durable asset ${durable.id.raw} lost during projection")
			assertFalse(retained.ephemeralPreview)
		}

		val guiCaptured = WorkspaceStateCodec.document(guiStateFor(frozen, frozenPreview, projectedMixed))
		assertNoDuplicateAssetIds(guiCaptured.assets, "after WorkspaceStateCodec.document (freeze)")
		assertTrue(guiCaptured.assets.assets.none { it.ephemeralPreview })
		assertAllSceneMeshesResolveDurableAssets(guiCaptured, "after WorkspaceStateCodec.document (freeze)")
		for (durable in durableDerived) {
			assertNotNull(guiCaptured.assets.asset(durable.id), "Frozen durable asset ${durable.id.raw} stripped by WorkspaceStateCodec.document")
		}

		val archive = temp.resolve("frozen_durable.psd2live")
		val store = WorkspaceStore(temp.resolve("store_freeze"))
		val rev = WorkspaceRevisions.of(guiCaptured)
		val history = WorkspaceHistoryTree(guiCaptured, rev, rev).state()
		ProjectRepository(writeHeadCache = false).save(
			ProjectSaveCapture("freeze-durable-proj", history, JsonObject(emptyMap()), fixture.psdPath, store),
			archive,
		)
		ProjectRepository().open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val reopened = opened.history.head().snapshot
			assertNoDuplicateAssetIds(reopened.assets, "reopened after modifier_freeze_ir")
			assertAllSceneMeshesResolveDurableAssets(reopened, "reopened after modifier_freeze_ir")
			for (durable in durableDerived) {
				val restored = assertNotNull(reopened.assets.asset(durable.id), "Frozen durable asset ${durable.id.raw} missing after reopen")
				assertEquals(AssetOrigin.MODIFIER_DERIVED, restored.origin)
				assertFalse(restored.ephemeralPreview)
				assertContentEquals(durable.pixels.decodeRaster().rgba, restored.pixels.decodeRaster().rgba)
			}
			val rebuilt = WorkspacePreviewBuilder().build(reopened)
			assertTrue(rebuilt.rig.puppet.drawables.isNotEmpty())
		}
	}

	@Test
	fun ingestIntoAssetPoolAndPoolHelpersDeduplicateAssetIdsAndSeparateDurableFromEphemeral() {
		val rBase = solidRaster(8, 8, 20, 40, 60)
		val rLipA = solidRaster(8, 8, 220, 40, 80)
		val rLipB = solidRaster(8, 8, 40, 200, 120)
		val rEphemeralOnly = solidRaster(8, 8, 90, 90, 220)

		val baseAsset = ImageAsset(
			id = AssetId("psd_base"),
			name = "Base",
			folderId = null,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.PSD_LAYER,
			pixels = DirectRasterPixelData(rBase),
		)
		val basePool = AssetPool(assets = listOf(baseAsset))
		val artA = TileArt("tile:lip-upper", rLipA.width, rLipA.height, Bytes.wrap(rLipA.rgba))
		val artB = TileArt("tile:lip-lower", rLipB.width, rLipB.height, Bytes.wrap(rLipB.rgba))

		// 1. First durable ingest marks asset durable (ephemeralPreview = false) in Generated folder.
		val (pool1, map1) = RigModifierRasterAssets.ingestIntoAssetPool(
			assets = basePool,
			tileArt = listOf(artA),
			nameByTileId = mapOf(artA.tile to "Upper Lip"),
			ephemeralPreview = false,
		)
		val idA = assertNotNull(map1[artA.tile])
		val assetA = assertNotNull(pool1.asset(idA))
		assertFalse(assetA.ephemeralPreview)
		assertEquals(AssetOrigin.MODIFIER_DERIVED, assetA.origin)
		assertEquals(AssetPool.GENERATED_FOLDER_ID, assetA.folderId)
		assertNoDuplicateAssetIds(pool1, "first durable ingest")

		// 2. Idempotent re-ingestion of the same TileArt returns the exact same AssetId with zero duplicates.
		val (pool1Again, map1Again) = RigModifierRasterAssets.ingestIntoAssetPool(
			assets = pool1,
			tileArt = listOf(artA),
			nameByTileId = mapOf(artA.tile to "Upper Lip"),
			ephemeralPreview = false,
		)
		assertEquals(idA, map1Again[artA.tile])
		assertEquals(pool1.assets.size, pool1Again.assets.size)
		assertNoDuplicateAssetIds(pool1Again, "idempotent re-ingest")
		assertFalse(assertNotNull(pool1Again.asset(idA)).ephemeralPreview)

		// 3. Ingesting a second distinct TileArt preserves the first durable asset with zero duplicate AssetIds.
		val (pool2, map2) = RigModifierRasterAssets.ingestIntoAssetPool(
			assets = pool1Again,
			tileArt = listOf(artB),
			nameByTileId = mapOf(artB.tile to "Lower Lip"),
			ephemeralPreview = false,
		)
		val idB = assertNotNull(map2[artB.tile])
		assertNoDuplicateAssetIds(pool2, "second distinct durable ingest")
		assertEquals(3, pool2.assets.size, "Expected base + 2 durable modifier-derived assets")
		assertFalse(assertNotNull(pool2.asset(idA)).ephemeralPreview)
		assertFalse(assertNotNull(pool2.asset(idB)).ephemeralPreview)

		// 4. Durable ingest must NOT reuse an ephemeral preview asset with matching pixels.
		val ephemeralMatchingA = ImageAsset(
			id = AssetId("generated:tile:lip-upper"),
			name = "Ephemeral Lip",
			folderId = AssetPool.GENERATED_FOLDER_ID,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.MODIFIER_DERIVED,
			pixels = DirectRasterPixelData(rLipA),
			ephemeralPreview = true,
		)
		val poolWithEphemeral = basePool.withModifierDerivedAssets(listOf(ephemeralMatchingA))
		val (durableFromEphemeralPool, durableMap) = RigModifierRasterAssets.ingestIntoAssetPool(
			assets = poolWithEphemeral,
			tileArt = listOf(artA),
			ephemeralPreview = false,
		)
		val durableIdFromEphemeral = assertNotNull(durableMap[artA.tile])
		assertFalse(durableIdFromEphemeral == ephemeralMatchingA.id, "Durable ingest must not bind to ephemeral AssetId")
		assertFalse(assertNotNull(durableFromEphemeralPool.asset(durableIdFromEphemeral)).ephemeralPreview)
		val strippedAfterDurable = durableFromEphemeralPool.withoutEphemeralPreviewAssets()
		assertNotNull(strippedAfterDurable.asset(durableIdFromEphemeral))
		assertNull(strippedAfterDurable.asset(ephemeralMatchingA.id))

		// 5. Ephemeral sync (`withModifierDerivedAssets`) must never duplicate or overwrite durable AssetIds.
		val overlappingEphemeral = assetA.copy(name = "Shadowed", ephemeralPreview = true)
		val freshEphemeral = ImageAsset(
			id = AssetId("generated:preview_only"),
			name = "Preview Only",
			folderId = AssetPool.GENERATED_FOLDER_ID,
			kind = AssetKind.BITMAP,
			origin = AssetOrigin.MODIFIER_DERIVED,
			pixels = DirectRasterPixelData(rEphemeralOnly),
			ephemeralPreview = true,
		)
		val synced = pool2.withModifierDerivedAssets(listOf(overlappingEphemeral, freshEphemeral, freshEphemeral))
		assertNoDuplicateAssetIds(synced, "withModifierDerivedAssets overlapping + repeated")
		assertEquals(4, synced.assets.size)
		assertFalse(assertNotNull(synced.asset(idA)).ephemeralPreview, "Durable asset must not be downgraded to ephemeral")
		assertEquals("Upper Lip", assertNotNull(synced.asset(idA)).name)
		assertTrue(assertNotNull(synced.asset(freshEphemeral.id)).ephemeralPreview)

		// 6. Projection with null model clears stale ephemeral previews while preserving durable assets and Generated folder.
		val cleared = AssetPoolProjection.withModifierDerived(synced, null)
		assertNoDuplicateAssetIds(cleared, "AssetPoolProjection.withModifierDerived(pool, null)")
		assertNull(cleared.asset(freshEphemeral.id))
		assertNotNull(cleared.asset(idA))
		assertNotNull(cleared.asset(idB))
		assertNotNull(cleared.folder(AssetPool.GENERATED_FOLDER_ID))

		// 7. WorkspaceStateCodec.document() strips ephemeral previews while retaining durable assets.
		val dummyAnalysis = PipelineAnalysis.lazyPreview(
			AssetBackedSourceArt(8, 8, synced, emptyList()),
			emptyList(),
			RigAnchors(Bounds(0f, 0f, 8f, 8f), Bounds(0f, 0f, 8f, 8f), Bounds(0f, 0f, 8f, 8f), 4f, 4f, 4f, 8f, 4f, 8f),
			emptyList(),
		) { BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB_PRE) }
		val codecDoc = WorkspaceStateCodec.document(PSD2LiveState(analysis = dummyAnalysis, assets = synced))
		assertNoDuplicateAssetIds(codecDoc.assets, "WorkspaceStateCodec.document on mixed pool")
		assertNotNull(codecDoc.assets.asset(idA))
		assertNotNull(codecDoc.assets.asset(idB))
		assertNull(codecDoc.assets.asset(freshEphemeral.id))

		// 8. withDurableModifierDerivedAssets replaces existing AssetIds in place without duplicates.
		val updatedA = assetA.copy(name = "Upper Lip Updated", ephemeralPreview = true)
		val replaced = synced.withDurableModifierDerivedAssets(listOf(updatedA, freshEphemeral))
		assertNoDuplicateAssetIds(replaced, "withDurableModifierDerivedAssets upsert")
		assertEquals(4, replaced.assets.size)
		assertEquals("Upper Lip Updated", assertNotNull(replaced.asset(idA)).name)
		assertFalse(assertNotNull(replaced.asset(idA)).ephemeralPreview)
		assertFalse(assertNotNull(replaced.asset(freshEphemeral.id)).ephemeralPreview)
	}
}
