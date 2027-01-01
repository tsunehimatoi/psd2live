/**
 * Verifies explicit one-shot conversion of legacy v1, v2, pre-refactor v3, and imported CMO3 archives
 * into clean v3 projects with backup preservation, zero re-entry, and pixel-level fidelity.
 */
package io.github.psd2live.migration

import io.github.psd2live.MigrateCli
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.simulation.SimBakedAxis
import io.github.psd2live.algorithms.simulation.SimBakedMode
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingMotion
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceFailure
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRuntime
import io.github.psd2live.application.WorkspaceSourceImporter
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.IrFrameRenderer
import io.github.psd2live.core.LayerTexture
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.atlas.AtlasBuildOutput
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.interior.InteriorMotionSettings
import io.github.psd2live.document.interior.InteriorSurfaceSettings
import io.github.psd2live.document.interior.NativeInteriorEffect
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.model.Parameter as IrParameter
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.InMemoryV3ObjectStore
import io.github.psd2live.project.LegacyMigrationPolicy
import io.github.psd2live.project.LegacyProjectConversionRequiredException
import io.github.psd2live.project.PackObjectEncoding
import io.github.psd2live.project.PackObjectType
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectRefsState
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.ProjectSchemaRegistry
import io.github.psd2live.project.ProjectThumbnail
import io.github.psd2live.project.UnsupportedProjectFormatException
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.ArtSource
import io.github.psd2live.rig.model.ArtSourceId
import io.github.psd2live.rig.model.ArtSourceLayer
import io.github.psd2live.rig.model.AtlasPage
import io.github.psd2live.rig.model.AtlasPlacement
import io.github.psd2live.rig.model.AtlasTile
import io.github.psd2live.rig.model.AtlasTileId
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.SourceLayerRef
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.cmo3.Cmo3GraphIndex
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.ui.state.DefaultLegacyProjectMigrationBridge
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DoD Gate 2 verification: Explicit one-shot legacy archive conversion boundary (`ProjectMigrationGateway` /
 * `WorkspaceHost.openProject`) across genuine v1, v2, old-v3 (with `authoringJournal`, `RigCheckpoint` +
 * `modifier_rasters`, `generationSource`, `meshSource`, `deletedLayerIds`, `materials`, `layerMaterials`,
 * `atlasArrangement`, `TexturePin`), and legacy `importedCmo3` archives.
 *
 * Verifies:
 * 1. Opening any v1, v2, or pre-refactor v3 archive under [LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION]
 *    or via [WorkspaceHost.openProject] throws [LegacyProjectConversionRequiredException].
 * 2. One-shot conversion creates an untouched `.bak.psd2live` backup, produces a 100% clean `(AssetPool, SceneState,
 *    AtlasState)` v3 archive, and clears all legacy fields so reopening NEVER enters conversion again.
 * 3. Visual rendering before vs. after conversion matches within `< 0.5 / 255` mean channel error and
 *    `< 0.1%` significantly differing pixels via [IrFrameRenderer].
 */
class ExplicitLegacyConversionTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun oldV3ArchiveWithAllLegacyFieldsConvertsOnceWithBackupZeroReEntryAndPixelFidelity() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val firstLayer = base.source.layers.first()
		val firstTile = assertNotNull(basePreview.rig.puppet.atlas.tiles.firstOrNull(), "Base fixture must have at least one atlas tile")

		// Synthesize a legacy RigCheckpoint carrying `modifier_rasters` (TileArt) inside authoringJournal.
		val modW = firstTile.width
		val modH = firstTile.height
		val modRgba = ByteArray(modW * modH * 4) { i ->
			when (i % 4) {
				0 -> 210.toByte()
				1 -> 80.toByte()
				2 -> 140.toByte()
				else -> 255.toByte()
			}
		}
		// Use a dedicated modifier tile ID so beforeRgba (rendered from unmodified basePreview) stays visually comparable
		// while still verifying checkpoint modifier_rasters ingestion into AssetPool as MODIFIER_DERIVED.
		val modTileArt = TileArt("mod_synthetic_tile", modW, modH, Bytes.wrap(modRgba))
		val rigWithModRaster = basePreview.rig.copy(modifierRasterAssets = listOf(modTileArt))
		val encodedRig = MaterializedRigCodec.encode(
			authored = AuthoredRig(rigWithModRaster, basePreview.authored.visibilityTargets),
			bindingKey = "legacy-binding",
		)
		val rigObjectEntries = LinkedHashMap<String, ByteArray>()
		fun storeRigObj(bytes: ByteArray): String {
			val hash = WorkspaceRevisions.sha256(bytes)
			rigObjectEntries["${ProjectArchive.RIG_OBJECTS}/$hash.bin"] = bytes
			return hash
		}
		val checkpointIndex = buildJsonObject {
			put("header", encodedRig.header)
			put("frame", storeRigObj(encodedRig.objects.frame))
			putJsonArray("deformers") { encodedRig.objects.deformers.forEach { add(JsonPrimitive(storeRigObj(it))) } }
			putJsonArray("meshes") { encodedRig.objects.meshes.forEach { add(JsonPrimitive(storeRigObj(it))) } }
		}
		val checkpointCmd = buildJsonObject {
			put("op", "rig_checkpoint")
			put("authored", checkpointIndex)
		}

		val width = base.source.widthPx
		val height = base.source.heightPx
		val beforeRgba = renderLegacy(basePreview, width, height)

		val archive = temp.resolve("old-v3-legacy.psd2live")
		writeLegacyV3Archive(
			target = archive,
			projectId = "legacy-v3",
			base = base,
			extraRootEntries = mapOf(
				"generation-source" to buildJsonObject {
					put("generationSource", buildLegacySourceJson(base))
				},
				"mesh-source" to buildJsonObject {
					put("meshSource", buildLegacySourceJson(base))
				},
				"materials" to buildJsonObject {
					putJsonObject("materials") {
						putJsonArray("folders") {}
						putJsonArray("items") {
							addJsonObject {
								put("id", "mat_legacy_v3")
								put("name", firstLayer.name)
								put("kind", "BITMAP")
								put("rasterWidth", firstLayer.raster.width)
								put("rasterHeight", firstLayer.raster.height)
								put("rgbaBlob", WorkspaceRevisions.rasterDigest(firstLayer.raster.rgba))
								put("origin", "legacy.psd#${firstLayer.name}")
							}
						}
					}
				},
				"layout" to buildJsonObject {
					putJsonObject("layout") {
						putJsonObject("layerMaterials") { put(firstLayer.id.raw, "mat_legacy_v3") }
					}
				},
				"document" to buildJsonObject {
					putJsonArray("deletedLayerIds") { add(JsonPrimitive("ghost_legacy_layer")) }
					putJsonObject("textureOverrides") {
						putJsonObject(firstLayer.id.raw) {
							put("density", 1.0)
							put("lock", true)
							putJsonObject("pin") {
								put("page", 0)
								put("x", 8)
								put("y", 8)
							}
						}
					}
				},
				"settings" to buildJsonObject {
					putJsonObject("settings") {
						base.settings.forEach { (k, v) -> put(k, v) }
						putJsonObject("atlasArrangement") {
							put("version", 1)
							put("pageSize", 256)
							putJsonArray("pages") {}
						}
					}
				},
			),
			journalChunks = listOf(JsonArray(listOf(checkpointCmd))),
			extraZipEntries = rigObjectEntries,
		)
		val originalBytes = Files.readAllBytes(archive)
		val repo = ProjectRepository(writeHeadCache = false)

		// 1. Both ProjectRepository and WorkspaceHost.openProject reject old-v3 archive before conversion.
		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		createHost("oldv3-reject").use { host ->
			assertFailsWith<LegacyProjectConversionRequiredException> {
				host.openProject(archive, discardUnsaved = true, repository = repo)
			}
		}

		// 2. Inspect detects all legacy state markers cleanly.
		val initialReport = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertTrue(initialReport.needsConversion, "Old v3 archive must trigger explicit conversion")
		assertTrue("legacy_generation_source" in initialReport.reasons)
		assertTrue("legacy_mesh_source" in initialReport.reasons)
		assertTrue("soft_deleted_layer_ghosts" in initialReport.reasons)
		assertTrue("legacy_texture_overrides" in initialReport.reasons)
		assertTrue("legacy_atlas_arrangement" in initialReport.reasons)
		assertTrue("legacy_authoring_journal" in initialReport.reasons)
		assertTrue("legacy_materials" in initialReport.reasons)
		assertTrue("legacy_layer_materials" in initialReport.reasons)

		// 3. Explicit one-shot conversion creates exact .bak.psd2live backup and upgrades in place.
		val converted = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = true, repository = repo)
		assertTrue(converted.converted)
		val backup = assertNotNull(converted.backupFile, "keepBackup = true must create sibling .bak.psd2live")
		assertTrue(Files.isRegularFile(backup))
		assertTrue(originalBytes.contentEquals(Files.readAllBytes(backup)), "Backup bytes must match original bit-for-bit")

		// 4. Reopening converted archive MUST NOT enter legacy conversion again and succeeds via WorkspaceHost.openProject.
		val postReport = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertFalse(postReport.needsConversion, "Converted archive must never re-enter conversion: ${postReport.reasons}")

		createHost("oldv3-open").use { host ->
			val opened = host.openProject(archive, discardUnsaved = true, repository = repo)
			val headDoc = opened.document
			assertTrue(headDoc.source is AssetBackedSourceArt, "Converted archive must use AssetBackedSourceArt")
			assertTrue(headDoc.assets.assets.isNotEmpty(), "Converted archive must populate AssetPool")
			assertTrue(
				headDoc.assets.modifierDerivedAssets().isNotEmpty(),
				"Legacy RigCheckpoint modifier_rasters must be ingested into AssetPool as MODIFIER_DERIVED",
			)
			assertTrue(headDoc.scene.meshes.isNotEmpty(), "Converted archive must populate authoritative SceneState")
			assertNotNull(headDoc.atlas.plan, "Converted archive must populate authoritative AtlasState.plan")
			assertFalse("atlasArrangement" in headDoc.settings, "Legacy atlasArrangement must be removed from settings")

			val (afterModel, atlasOutput) = pipeline.buildPreviewFromScene(
				assets = headDoc.assets,
				scene = headDoc.scene,
				atlas = headDoc.atlas,
				rigEdits = headDoc.rigEdits,
				config = headDoc.config(),
			)
			assertEquals(basePreview.rig.puppet.deformers.size, afterModel.rig.puppet.deformers.size)
			assertEquals(basePreview.rig.puppet.parameters.size, afterModel.rig.puppet.parameters.size)
			val afterRgba = renderScene(headDoc, atlasOutput, width, height)
			assertPixelEquivalence("old-v3", beforeRgba, afterRgba, width, height)
		}
	}

	@Test
	fun legacyV1AndV2ArchivesConvertOnceWithBackupZeroReEntryAndPixelFidelity() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val width = base.source.widthPx
		val height = base.source.heightPx
		val beforeRgba = renderLegacy(basePreview, width, height)
		val repo = ProjectRepository(writeHeadCache = false)

		// --- Build genuine v1 archive (version = 1 + materials + layout.layerMaterials + deletedLayerIds + generationSource) ---
		val v1Archive = temp.resolve("legacy-v1.psd2live")
		writeLegacyV1ArchiveWithMaterials(base, v1Archive)
		val v1OriginalBytes = Files.readAllBytes(v1Archive)

		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(v1Archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		createHost("v1-reject").use { host ->
			assertFailsWith<LegacyProjectConversionRequiredException> {
				host.openProject(v1Archive, discardUnsaved = true, repository = repo)
			}
		}
		val v1Report = ProjectMigrationGateway.inspectLegacyArchive(v1Archive, repo)
		assertTrue(v1Report.needsConversion)
		assertEquals(1, v1Report.containerVersion)
		assertTrue("container_v1" in v1Report.reasons)

		val v1Result = ProjectMigrationGateway.convertLegacyArchive(v1Archive, keepBackup = true, repository = repo)
		assertTrue(v1Result.converted)
		val v1Bak = assertNotNull(v1Result.backupFile)
		assertTrue(v1OriginalBytes.contentEquals(Files.readAllBytes(v1Bak)))
		val postV1 = ProjectMigrationGateway.inspectLegacyArchive(v1Archive, repo)
		assertFalse(postV1.needsConversion, "Converted v1 must not re-enter conversion: ${postV1.reasons}")

		createHost("v1-open").use { host ->
			val opened = host.openProject(v1Archive, discardUnsaved = true, repository = repo)
			val headDoc = opened.document
			assertTrue(headDoc.source is AssetBackedSourceArt)
			assertTrue(headDoc.scene.meshes.isNotEmpty())
			assertNotNull(headDoc.atlas.plan)
			val (_, atlasOutput) = pipeline.buildPreviewFromScene(
				headDoc.assets, headDoc.scene, headDoc.atlas, headDoc.rigEdits, headDoc.config(),
			)
			val afterRgba = renderScene(headDoc, atlasOutput, width, height)
			assertPixelEquivalence("v1", beforeRgba, afterRgba, width, height)
		}

		// --- Build genuine v2 archive (version = 2 + atlasArrangement + TexturePin + generationSource + deletedLayerIds) ---
		val v2Archive = temp.resolve("legacy-v2.psd2live")
		writeLegacyV2Archive(base, v2Archive)
		val v2OriginalBytes = Files.readAllBytes(v2Archive)

		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(v2Archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		createHost("v2-reject").use { host ->
			assertFailsWith<LegacyProjectConversionRequiredException> {
				host.openProject(v2Archive, discardUnsaved = true, repository = repo)
			}
		}
		val v2Report = ProjectMigrationGateway.inspectLegacyArchive(v2Archive, repo)
		assertTrue(v2Report.needsConversion)
		assertEquals(ProjectArchive.LEGACY_V2_VERSION, v2Report.containerVersion)
		assertTrue("container_v2" in v2Report.reasons)
		assertTrue("legacy_generation_source" in v2Report.reasons)
		assertTrue("soft_deleted_layer_ghosts" in v2Report.reasons)
		assertTrue("legacy_texture_overrides" in v2Report.reasons)
		assertTrue("legacy_atlas_arrangement" in v2Report.reasons)

		val v2Result = ProjectMigrationGateway.convertLegacyArchive(v2Archive, keepBackup = true, repository = repo)
		assertTrue(v2Result.converted)
		val v2Bak = assertNotNull(v2Result.backupFile)
		assertTrue(v2OriginalBytes.contentEquals(Files.readAllBytes(v2Bak)))
		val postV2 = ProjectMigrationGateway.inspectLegacyArchive(v2Archive, repo)
		assertFalse(postV2.needsConversion, "Converted v2 must not re-enter conversion: ${postV2.reasons}")

		createHost("v2-open").use { host ->
			val opened = host.openProject(v2Archive, discardUnsaved = true, repository = repo)
			val headDoc = opened.document
			assertTrue(headDoc.source is AssetBackedSourceArt)
			assertTrue(headDoc.scene.meshes.isNotEmpty())
			assertNotNull(headDoc.atlas.plan)
			assertFalse("atlasArrangement" in headDoc.settings)
			val (_, atlasOutput) = pipeline.buildPreviewFromScene(
				headDoc.assets, headDoc.scene, headDoc.atlas, headDoc.rigEdits, headDoc.config(),
			)
			val afterRgba = renderScene(headDoc, atlasOutput, width, height)
			assertPixelEquivalence("v2", beforeRgba, afterRgba, width, height)
		}
	}

	@Test
	fun legacyImportedCmo3ArchiveConvertsToLazyEncodedPngPagesWithZeroDecodeAndPixelFidelity() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val ir = RigIrCompiler.compile(basePreview, tileArt = true)
		val cmo3Bytes = Cmo3.write(Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model)
		val cmo3Base64 = Base64.getEncoder().encodeToString(cmo3Bytes)

		val lazyPreview = Cmo3ModelImport.prepareLazyScene(cmo3Bytes, config = PipelineConfig())
		val width = lazyPreview.source.widthPx
		val height = lazyPreview.source.heightPx
		val (_, beforeAtlasOut) = pipeline.buildPreviewFromScene(
			assets = lazyPreview.assets,
			scene = lazyPreview.scene,
			atlas = lazyPreview.atlas,
			rigEdits = lazyPreview.config.rigEdits,
			config = lazyPreview.config,
		)
		val beforeRgba = IrFrameRenderer.open(
			RigIrCompiler.compileScene(lazyPreview.assets, lazyPreview.scene, beforeAtlasOut, lazyPreview.config.rigEdits, lazyPreview.config),
			false,
		).use { renderer ->
			renderer.render(emptyMap(), 0f, FrameSpec(0f, 0f, width.toFloat(), height.toFloat(), width, height)).argb
		}

		val archive = temp.resolve("legacy-cmo3.psd2live")
		writeLegacyV3Archive(
			target = archive,
			projectId = "legacy-cmo3",
			base = base,
			importedCmo3Base64 = cmo3Base64,
		)
		val repo = ProjectRepository(writeHeadCache = false)

		val report = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertTrue(report.needsConversion)
		assertTrue("legacy_imported_cmo3" in report.reasons)
		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		val result = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = true, repository = repo)
		assertTrue(result.converted)
		assertNotNull(result.backupFile)
		assertFalse(ProjectMigrationGateway.inspectLegacyArchive(archive, repo).needsConversion)

		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val headDoc = opened.history.head().snapshot
			assertEquals(AtlasMode.EXTERNAL, headDoc.atlas.mode)
			assertNotNull(headDoc.atlas.plan)
			val cmo3Assets = headDoc.assets.cmo3Assets()
			assertTrue(cmo3Assets.isNotEmpty(), "CMO3 pages must be stored transparently in AssetPool")
			for (asset in cmo3Assets) {
				val pngData = assertNotNull(asset.pixels as? EncodedPngPixelData, "CMO3 page must remain lazy EncodedPngPixelData")
				assertFalse(pngData.hasDecodedRaster, "Reopened lazy CMO3 page must have 0 eager PNG decodes before preview")
			}

			val (_, atlasOutput) = pipeline.buildPreviewFromScene(
				assets = headDoc.assets,
				scene = headDoc.scene,
				atlas = headDoc.atlas,
				rigEdits = headDoc.rigEdits,
				config = headDoc.config(),
			)
			for (asset in cmo3Assets) {
				val pngData = asset.pixels as EncodedPngPixelData
				assertFalse(pngData.hasDecodedRaster, "Lazy CMO3 page must STILL have 0 eager PNG decodes after preview build")
			}

			val afterRgba = renderScene(headDoc, atlasOutput, width, height)
			assertPixelEquivalence("legacy-cmo3", beforeRgba, afterRgba, width, height)
		}
	}

	/** Old projects hold the keys edited over an imported model as offsets from its base on the canvas, in pixels. */
	@Test
	fun keysEditedOverALegacyImportedCmo3StayWhereTheyWere() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(base.source, base.config()), tileArt = true)
		val cmo3 = Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model
		val mesh = ir.meshes.first { mesh -> mesh.parent != null && mesh.offsets?.axes?.isNotEmpty() == true }
		val source = Cmo3GraphIndex(cmo3.root as CModelSource).drawableByIdStr.getValue(mesh.id)
		val canvasBase = source.positions as FloatArray
		val defaults = ir.parameters.associate { it.id to it.default }
		val key = mesh.offsets!!.axes.associate { it.parameter to defaults.getValue(it.parameter) } + mesh.offsets!!.axes.first().let { it.parameter to it.keys[0] }
		val wanted = FloatArray(canvasBase.size) { mesh.geometry!!.positions[it] + 0.01f }

		val archive = temp.resolve("legacy-cmo3-keys.psd2live")
		writeLegacyV3Archive(
			target = archive,
			projectId = "legacy-cmo3-keys",
			base = base,
			importedCmo3Base64 = Base64.getEncoder().encodeToString(Cmo3.write(cmo3)),
			extraRigEntries = mapOf("keyformSetEdits" to buildJsonArray {
				addJsonObject {
					putJsonObject("target") { put("kind", "ART_MESH"); put("id", mesh.id) }
					putJsonObject("coordinate") { key.forEach { (parameter, value) -> put(parameter, value) } }
					putJsonObject("geometry") {
						putJsonArray("positionDeltas") { for (i in wanted.indices) add(JsonPrimitive(wanted[i] - canvasBase[i])) }
					}
				}
			}),
		)
		val repo = ProjectRepository(writeHeadCache = false)
		assertTrue(ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, repository = repo).converted)
		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val puppet = SceneStateMapper.toPuppetModel(opened.history.head().snapshot.scene)
			val points = RigGeometryTools.geometry(puppet, "mesh", mesh.id, key).points
			val farthest = wanted.indices.maxOf { abs(wanted[it] - points[it]) }
			assertTrue(farthest <= 1e-3f, "${mesh.id} is $farthest away from its edited key")
		}
	}

	/** An old project over the art of a drawn head: the meshes it kept for its layers, the author's [journal] and the modifiers over it. */
	private fun handEdited(name: String, journal: JsonArray, stack: RigModifierStack = RigModifierStack(), core: JsonObject = JsonObject(emptyMap()),
	                       entries: Map<String, ByteArray> = emptyMap()): Path = temp.resolve("$name.psd2live").also { archive ->
		writeLegacyV3Archive(archive, name, Characters.head(physics = false), journalChunks = listOf(journal), extraZipEntries = entries,
			extraRigEntries = mapOf("core" to core, "modifierStack" to stack.toJson()))
	}

	private suspend fun converted(archive: Path, path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY): PuppetModel {
		val repo = ProjectRepository(writeHeadCache = false)
		assertTrue(ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, path = path, repository = repo).converted)
		return repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { SceneStateMapper.toPuppetModel(it.history.head().snapshot.scene) }
	}

	private fun PuppetModel.controlPoints(warp: String) = (deformers.single { it.id.raw == warp } as Deformer.Warp).geometryGrid!!.cells.single().form.controlPoints

	private fun generatedHead() = Characters.head(physics = false).let { head ->
		PSD2LivePipeline().buildPreview(head.source, head.config().let { it.copy(rigEdits = it.rigEdits.copy(modifierStack = RigModifierStack().toJson())) })
	}

	/** The first corner of a warp, moved by [x] as releases up to 4.1.4 recorded a drag. */
	private fun drag(warp: String, x: Int, values: Int = 18) =
		"""{"op":"canvas_geometry","kind":"warp","id":"$warp","key":{},"v":2,"n":$values,"q":0,"i":[0],"d":[$x,0]}"""
	private fun warpOver(id: String, mesh: String) = """{"op":"canvas_create_warp","id":"$id","name":"$id","meshes":["$mesh"],"rows":2,"columns":2}"""
	private fun journal(vararg entries: String) = JsonArray(entries.map(Json::parseToJsonElement))

	/** The modifiers reshape what the author edited, so they run after the edits and find what those made. */
	@Test
	fun handEditsAreReplayedUnderTheModifiersAndNotOverThem() = runBlocking<Unit> {
		val mesh = generatedHead().rig.puppet.drawables.first().id.raw
		val plain = converted(handEdited("hand-warp", journal(warpOver("Mine", mesh)))).controlPoints("Mine")
		val both = converted(handEdited("hand-warp-modified", journal(warpOver("Mine", mesh), drag("Mine", 2)), adjusted("Mine", 7))).controlPoints("Mine")
		assertEquals(plain[0] + 9f, both[0], 1e-3f)
		assertEquals(plain.drop(1), both.drop(1))
	}

	/** A `rig_checkpoint` of [rig]; its objects go into [objects], by archive entry. */
	private fun checkpoint(rig: BuiltRig, objects: MutableMap<String, ByteArray>): JsonObject {
		val encoded = MaterializedRigCodec.encode(AuthoredRig(rig, emptyList()), "legacy-binding")
		fun store(bytes: ByteArray) = JsonPrimitive(WorkspaceRevisions.sha256(bytes)).also { objects["${ProjectArchive.RIG_OBJECTS}/${it.content}.bin"] = bytes }
		return buildJsonObject {
			put("op", "rig_checkpoint")
			putJsonObject("authored") {
				put("header", encoded.header)
				put("frame", store(encoded.objects.frame))
				put("deformers", JsonArray(encoded.objects.deformers.map(::store)))
				put("meshes", JsonArray(encoded.objects.meshes.map(::store)))
			}
		}
	}

	private fun adjusted(warp: String, x: Int, values: Int = 18) = ModifierAuthorEdits.append(RigModifierStack(), listOf(ModifierTarget("deformer", warp)))
		.let { it.withOverrides(it.instances.single().id, listOf(Json.parseToJsonElement(drag(warp, x, values)).jsonObject)) }

	@Test
	fun modifiersOverACheckpointAreEvaluated() = runBlocking<Unit> {
		val generated = generatedHead()
		val mesh = generated.rig.puppet.drawables.first().id.raw
		val objects = LinkedHashMap<String, ByteArray>()
		// What precedes a checkpoint is in it: a split, which nothing converts, does not stop the project.
		val journal = JsonArray(journal("""{"op":"art_primitive"}""") + checkpoint(generated.rig, objects) + journal(warpOver("Mine", mesh)))
		val plain = converted(handEdited("checkpoint", journal, entries = objects)).controlPoints("Mine")
		val modified = converted(handEdited("checkpoint-modified", journal, adjusted("Mine", 7), entries = objects)).controlPoints("Mine")
		assertEquals(plain[0] + 7f, modified[0], 1e-3f)
	}

	/** A mesh is drawn a little wider than its picture, and its vertices out there stay out there. */
	@Test
	fun verticesOfAStoredRigKeepTheirPlaceOnThePicture() = runBlocking<Unit> {
		val generated = generatedHead()
		val drawable = generated.rig.puppet.drawables.first()
		val texture = LayerTexture.of(generated.rig.puppet, drawable).texture
		val (u, v) = texture.uvOfRaster(-2f, 5f).toList()
		val wide = drawable.copy(mesh = drawable.mesh!!.let { DrawableMesh(it.positions, floatArrayOf(u, v) + it.uvs.drop(2), it.indices) })
		val rig = generated.rig.copy(puppet = generated.rig.puppet.copy(drawables = generated.rig.puppet.drawables.map { if (it.id == drawable.id) wide else it }))
		val objects = LinkedHashMap<String, ByteArray>()
		val archive = handEdited("wide", JsonArray(listOf(checkpoint(rig, objects))), entries = objects)
		converted(archive)
		val uvs = ProjectRepository(writeHeadCache = false).open(archive).use { it.history.head().snapshot.scene.mesh(drawable.id.raw)!!.assetUvs }
		assertEquals(-2f, uvs[0], 1e-3f)
		assertEquals(5f, uvs[1], 1e-3f)
	}

	@Test
	fun modifiersOverACheckpointOfAnImportedModelAreEvaluated() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(base.source, base.config()), tileArt = true)
		val cmo3 = Cmo3.write(Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model)
		val imported = Cmo3ModelImport.read(cmo3)
		val mesh = imported.puppet.drawables.first { it.mesh != null }.id.raw
		val rig = BuiltRig(imported.puppet, imported.pages, emptyMap(), imported.puppet.drawables.associate { it.id.raw to it.id.raw }, 0f, 0f, 1f, 1f, emptyList())
		val objects = LinkedHashMap<String, ByteArray>()
		val journal = JsonArray(listOf(checkpoint(rig, objects)) + journal(warpOver("Mine", mesh)))
		suspend fun project(name: String, stack: RigModifierStack) = converted(temp.resolve("$name.psd2live").also { archive ->
			writeLegacyV3Archive(archive, name, base, importedCmo3Base64 = Base64.getEncoder().encodeToString(cmo3), journalChunks = listOf(journal),
				extraRigEntries = mapOf("modifierStack" to stack.toJson()), extraZipEntries = objects)
		}).controlPoints("Mine")
		val plain = project("imported", RigModifierStack())
		assertEquals(plain[0] + 7f, project("imported-modified", adjusted("Mine", 7, plain.size))[0], 1e-3f)
	}

	/** The mesh and the ID a project keeps for a layer are the ones its edits were made on, whatever today's mesher makes. */
	@Test
	fun aProjectKeepsItsMeshesAndTheirIds() = runBlocking<Unit> {
		val generated = generatedHead()
		val (mesh, layer) = generated.rig.layerIdByDrawableId.entries.first()
		val bounds = Characters.head(physics = false).source.layers.single { it.id.raw == layer }.bounds
		val corners = listOf(bounds.left, bounds.top, bounds.left + bounds.width, bounds.top, bounds.left, bounds.top + bounds.height).map { JsonPrimitive(it.toFloat()) }
		val core = buildJsonObject {
			putJsonObject("splitDrawableIds") { put(layer, "Kept") }
			putJsonObject("meshSeeds") {
				putJsonObject(layer) {
					put("id", mesh)
					put("layer_id", layer)
					putJsonObject("mesh") {
						put("canvas_positions", JsonArray(corners))
						put("canvas_uvs", JsonArray(corners))
						put("triangles", JsonArray(listOf(0, 1, 2).map(::JsonPrimitive)))
					}
				}
			}
		}
		val edit = """{"op":"canvas_geometry","kind":"mesh","id":"Kept","key":{},"v":2,"n":6,"q":0,"i":[1],"d":[3,0]}"""
		for (path in listOf(ProjectMigrationPath.LOSSLESS_SOLIDIFY, ProjectMigrationPath.IMPORT_PURE_IR)) {
			val puppet = converted(handEdited("kept-${path.wire}", journal(edit), core = core), path)
			val kept = assertNotNull(puppet.drawables.single { it.id.raw == "Kept" }.mesh)
			assertEquals(corners.map { it.content.toFloat() }.toMutableList().also { it[2] += 3f }, kept.positions.toList())
			assertEquals(generated.rig.puppet.drawables.size, puppet.drawables.size)
			assertTrue(puppet.deformers.isEmpty(), "$path made deformers the project does not have: ${puppet.deformers.map { it.id.raw }}")
		}
	}

	@Test
	fun anEditNothingConvertsStopsTheConversionAndLeavesTheProject() = runBlocking<Unit> {
		val archive = handEdited("unconverted", journal("""{"op":"canvas_depth_split"}"""))
		val before = Files.readAllBytes(archive)
		val failure = assertFailsWith<IllegalStateException> { converted(archive) }
		assertTrue("canvas_depth_split" in failure.message!!, failure.message)
		assertTrue(before.contentEquals(Files.readAllBytes(archive)))
	}

	@Test
	fun aMeshHiddenByHandStaysHiddenInAnImportedModel() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(base.source, base.config()), tileArt = true)
		val mesh = ir.meshes.first().id
		val archive = temp.resolve("legacy-cmo3-hidden.psd2live")
		writeLegacyV3Archive(
			archive, "legacy-cmo3-hidden", base,
			importedCmo3Base64 = Base64.getEncoder().encodeToString(Cmo3.write(Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model)),
			extraRigEntries = mapOf("core" to buildJsonObject { putJsonObject("importedLayerIds") { put(mesh, base.source.layers.first().id.raw) } }),
			journalChunks = listOf(journal("""{"op":"structure","edits":[{"action":"visibility","kind":"mesh","id":"$mesh","visible":false}]}""")),
		)
		assertFalse(converted(archive).drawables.single { it.id.raw == mesh }.isVisible)
	}

	/**
	 * An old project, as releases up to 4.1.4 saved it: the art its rig was generated from ([base]), the art it shows now
	 * once a picture changed ([today]), its author's [journal], and no modifier stack unless it has a [stack].
	 */
	private fun oldProject(
		name: String,
		base: WorkspaceDocument,
		journal: JsonArray = journal(),
		stack: RigModifierStack? = RigModifierStack(),
		today: SourceArt = base.source,
		layers: JsonObject = JsonObject(emptyMap()),
		settings: JsonObject = JsonObject(emptyMap()),
		rig: Map<String, JsonElement> = emptyMap(),
		objects: Map<String, ByteArray> = emptyMap(),
		cmo3: ByteArray? = null,
	): Path = temp.resolve("$name.psd2live").also { archive ->
		val frozen = if (today === base.source) emptyMap() else mapOf("generation-source" to buildJsonObject { put("generationSource", buildLegacySourceJson(base)) })
		writeLegacyV3Archive(
			archive, name, base.copy(source = today), journalChunks = listOf(journal),
			importedCmo3Base64 = cmo3?.let(Base64.getEncoder()::encodeToString),
			extraRootEntries = frozen + mapOf(
				"layers" to JsonObject(mapOf("layerOverrides" to buildLegacyLayerOverridesJson(base)) + layers),
				"settings" to buildJsonObject { put("settings", JsonObject(base.settings + settings)) },
			),
			extraRigEntries = rig + listOfNotNull(stack?.let { "modifierStack" to it.toJson() }),
			extraZipEntries = objects + base.source.layers.associate { layer ->
				val key = WorkspaceRevisions.sha256(WorkspaceRevisions.rasterDigest(layer.raster.rgba).encodeToByteArray())
				"assets/$key-${layer.raster.width}x${layer.raster.height}.png" to PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
			},
		)
	}

	private suspend fun opened(archive: Path, path: ProjectMigrationPath = ProjectMigrationPath.LOSSLESS_SOLIDIFY): WorkspaceDocument {
		val repo = ProjectRepository(writeHeadCache = false)
		assertTrue(ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, path = path, repository = repo).converted)
		return repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { it.history.head().snapshot }
	}

	/** The rig the app shows for [document], as it opens it. */
	private suspend fun shown(document: WorkspaceDocument): BuiltRig = WorkspacePreviewBuilder().build(document).rig
	private fun BuiltRig.mesh(id: String) = puppet.drawables.single { it.id.raw == id }
	private fun BuiltRig.meshOf(layer: String) = ownLayerIdByDrawableId.entries.single { it.value == layer }.key
	private fun on(vararg layers: Pair<String, Boolean>) = buildJsonObject { putJsonObject("layerVisibility") { layers.forEach { (id, shown) -> put(id, shown) } } }
	private fun visibility(mesh: String, shown: Boolean) =
		"""{"op":"structure","edits":[{"action":"visibility","kind":"mesh","id":"$mesh","visible":$shown}]}"""
	private fun renamed(kind: String, from: String, to: String) = """{"op":"convert_id","renames":[{"kind":"$kind","from":"$from","to":"$to"}]}"""
	private fun pasted(mesh: String, copy: String) = """{"op":"object_paste","objects":[{"kind":"mesh","id":"$mesh","new_id":"$copy"}]}"""

	/** [source] whose [layer] shows a picture of one [colour] at [bounds]. */
	private fun repainted(source: SourceArt, layer: String, bounds: LayerBounds, colour: Int): SourceArt {
		val rgba = ByteArray(bounds.width * bounds.height * 4) { (colour ushr (24 - 8 * (it % 4))).toByte() }
		return WorkspaceSourceArt(source.widthPx, source.heightPx, source.layers.map {
			if (it.id.raw != layer) it else WorkspaceSourceLayer.of(it).copy(bounds = bounds, raster = LayerRaster(bounds.width, bounds.height, rgba), rect = null)
		}, source.groups)
	}

	private fun plainFigure() = Characters.figure().let { figure ->
		PSD2LivePipeline().buildPreview(figure.source, figure.config().let { it.copy(rigEdits = it.rigEdits.copy(modifierStack = RigModifierStack().toJson())) })
	}

	/** Painting changes a layer's picture and its bounds, and neither its mesh nor where on the canvas the picture is. */
	@Test
	fun aPaintedLayerShowsTodaysPictureOnTheMeshItHad() = runBlocking<Unit> {
		val figure = Characters.figure()
		val mesh = plainFigure().rig.meshOf("leg_l")
		// The leg was erased but for a small part of it; the edit puts the project on the path with edits.
		val today = repainted(figure.source, "leg_l", LayerBounds(220, 300, 20, 30), 0x20C040FF)
		val before = opened(oldProject("unpainted", figure, journal(warpOver("Mine", mesh)))).scene.mesh(mesh)!!
		val document = opened(oldProject("painted", figure, journal(warpOver("Mine", mesh)), today = today))
		val after = document.scene.mesh(mesh)!!
		assertEquals(before.restPositions.toList(), after.restPositions.toList())
		val picture = document.assets.require(after.assetId).raster
		val layer = document.source.layers.single { it.id.raw == "leg_l" }
		val original = figure.source.layers.single { it.id.raw == "leg_l" }.bounds
		for (i in after.assetUvs.indices) {
			val (origin, now) = if (i % 2 == 0) original.left to layer.bounds.left else original.top to layer.bounds.top
			assertEquals(before.assetUvs[i] + origin, after.assetUvs[i] + now, 1e-2f)
		}
		// Past its picture the mesh shows nothing, so the picture has to reach as far as the mesh does.
		assertTrue(after.assetUvs.indices.all { after.assetUvs[it] in -3f..(if (it % 2 == 0) picture.width else picture.height) + 3f })
		fun opaque(x: Int, y: Int) = picture.rgba[((y - layer.bounds.top) * picture.width + x - layer.bounds.left) * 4 + 3].toInt() != 0
		assertTrue(opaque(230, 310))
		assertFalse(opaque(230, 380))
	}

	@Test
	fun aVertexFarFromTheCanvasDoesNotStretchItsPicture() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val mesh = generatedHead().rig.puppet.drawables.first()
		val far = """{"op":"canvas_geometry","kind":"mesh","id":"${mesh.id.raw}","key":{},"preserve_image":true,"v":2,"n":${mesh.mesh!!.positions.size},"q":0,"i":[0],"d":[9000,0]}"""
		val document = opened(oldProject("far", head, journal(far)))
		assertTrue(document.assets.assets.all { it.width <= 80 && it.height <= 80 }, document.assets.assets.map { "${it.width}x${it.height}" }.toString())
	}

	/** The modifiers measure the art the rig was generated from, so a picture that changed later moves nothing. */
	@Test
	fun modifiersMeasureTheArtTheRigWasGeneratedFrom() = runBlocking<Unit> {
		val builder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
		val imported = WorkspaceSourceImporter(runtime, readPsd = { Characters.figure().source }).importPsd(Files.createTempFile(temp, "source", ".psd"), null,
			runtime.state.value.state, initialConfig = PipelineConfig(atlasSize = 512, generatePhysics = false), modifiers = WorkspaceInitialModifiers.RECOMMENDED).capture
		val figure = imported.document
		val stack = RigModifierStack.fromJson(figure.rigEdits.modifierStack!!)
		val edits = journal("""{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"${imported.model.rig.meshOf("top")}","name":"Mine"}]}""")
		val today = repainted(figure.source, "face", LayerBounds(200, 60, 12, 12), 0x20C040FF)
		val before = opened(oldProject("measured", figure, edits, stack)).scene
		val after = opened(oldProject("measured-painted", figure, edits, stack, today)).scene
		assertTrue(before.deformers.isNotEmpty())
		assertEquals(before.keyforms, after.keyforms)
		assertEquals(before.meshes.associate { it.id to it.restPositions.toList() }, after.meshes.associate { it.id to it.restPositions.toList() })
	}

	/** An order set on a layer goes over the recorded ones and follows the layer's own mesh, not its copies. */
	@Test
	fun theDrawOrderOfALayerGoesOverTheEdits() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val mesh = generatedHead().rig.meshOf("face")
		val edits = journal(pasted(mesh, "Copy"), renamed("mesh", mesh, "Mine"),
			"""{"op":"structure","edits":[{"action":"static","kind":"mesh","id":"Mine","draw_order":444},{"action":"static","kind":"mesh","id":"Copy","draw_order":555}]}""")
		val settings = buildJsonObject { putJsonObject("drawOrderOverrides") { put("face", 777) } }
		for ((name, stack) in listOf("ordered" to RigModifierStack(), "ordered-stackless" to null)) {
			val rig = shown(opened(oldProject(name, head, edits, stack, settings = settings)))
			assertEquals(777f to 555f, rig.mesh("Mine").drawOrder to rig.mesh("Copy").drawOrder, name)
		}
	}

	/** The app shows the meshes of a layer that is on, which must not bring back one that was hidden by itself. */
	@Test
	fun aMeshHiddenByHandStaysHiddenInALayerThatIsOn() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val (hair, face) = generatedHead().rig.let { it.meshOf("hair") to it.meshOf("face") }
		// A copy is shown with its original's layer, and its original being hidden does not matter.
		val edits = journal(visibility(face, false), pasted(hair, "Copy"), pasted(face, "FaceCopy"))
		val document = opened(oldProject("hidden", head, edits, layers = on("face" to true, "hair" to false)))
		val rig = shown(document)
		assertEquals(mapOf(face to false, hair to false, "Copy" to false, "FaceCopy" to true), rig.puppet.drawables.associate { it.id.raw to it.isVisible })
		assertTrue(document.source.layers.single { it.id.raw == "face" }.visible)
		assertEquals(mapOf("hair" to false), document.layerVisibility)
	}

	/** A record of earlier mesh settings belongs to the meshes that the later records build on. */
	@Test
	fun theRigIsGeneratedWithTheMeshSettingsItsEditsWereMadeWith() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val earlier = head.config().copy(meshOuterMargin = 6f, meshInteriorDensity = 9f)
		val expected = PSD2LivePipeline().buildPreview(head.source, earlier.copy(rigEdits = earlier.rigEdits.copy(modifierStack = RigModifierStack().toJson()))).rig.puppet
		assertTrue(expected.drawables.map { it.mesh!!.vertexCount } != generatedHead().rig.puppet.drawables.map { it.mesh!!.vertexCount })
		val fields = setOf("meshSpacing", "meshOuterMargin", "meshEdgeMode", "meshEdgeWidth", "meshMaxEdgeDistance", "meshInteriorDensity", "meshFillAlgorithm",
			"meshSuppressBoundaryDiagonals", "meshFillParameters", "meshOverrides", "alphaThreshold", "meshUnits", "meshTrace")
		val record = buildJsonObject {
			put("op", "mesh_generation_baseline")
			put("settings", JsonObject(WorkspaceSettingsCodec.encode(earlier).filterKeys { it in fields }))
		}
		val mesh = expected.drawables.first().id.raw
		val converted = converted(oldProject("settings", head, JsonArray(listOf(record) + journal(warpOver("Mine", mesh)))))
		assertEquals(expected.drawables.map { it.mesh!!.indices.toList() }, converted.drawables.map { it.mesh!!.indices.toList() })
	}

	/** Without a stack the release made the copies over the bangs itself, on top of the stored rig and its edits. */
	@Test
	fun theCopiesOverTheBangsAreMadeOfAStoredRig() = runBlocking<Unit> {
		val figure = Characters.browed()
		val generated = PSD2LivePipeline().buildPreview(figure.source, figure.config().copy(seeThroughBrows = false, seeThroughEyes = false))
		val (brow, bangs) = generated.rig.let { it.meshOf("brow_l") to it.meshOf("front_hair") }
		val objects = LinkedHashMap<String, ByteArray>()
		val edits = JsonArray(listOf(checkpoint(generated.rig.copy(seeThrough = null), objects)) + journal(renamed("mesh", brow, "MyBrow"), renamed("mesh", bangs, "MyBangs")))
		suspend fun copies(name: String, on: Boolean) = shown(opened(oldProject(name, figure, edits, stack = null, objects = objects,
			settings = buildJsonObject { put("seeThroughBrows", on); put("seeThroughEyes", on) }))).puppet.drawables.filter { it.id.raw.endsWith(SeeThroughLayers.SUFFIX) }
		val copy = copies("browed", true).single { it.id.raw == "MyBrow" + SeeThroughLayers.SUFFIX }
		assertEquals(listOf("MyBangs"), copy.maskedBy.map { it.raw })
		assertTrue(copies("browed-off", false).isEmpty())
	}

	/** Layers deleted after the first edits still took part in the rig those edits were made on. */
	@Test
	fun editsMadeBeforeALayerWasDeletedStillApply() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val (hair, face) = generatedHead().rig.let { it.meshOf("hair") to it.meshOf("face") }
		val layers = buildJsonObject { putJsonArray("deletedLayerIds") { add(JsonPrimitive("face")) } }
		val edits = journal(warpOver("OnFace", face), warpOver("OnHair", hair), """{"op":"layer_membership"}""")
		for ((name, stack) in listOf("deleted" to RigModifierStack(), "deleted-stackless" to null)) {
			val puppet = shown(opened(oldProject(name, head, edits, stack, layers = layers))).puppet
			assertEquals(listOf(hair), puppet.drawables.map { it.id.raw }, name)
			assertEquals("OnHair", puppet.drawables.single().parentDeformerId?.raw)
		}
	}

	/** Without stored meshes an edit per vertex cannot be told from one on a mesh that is made otherwise now. */
	@Test
	fun anEditOfAMeshMadeOtherwiseNowIsLeftOutAndReported() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val mesh = generatedHead().rig.puppet.drawables.first().id.raw
		fun moved(channels: String) = """{"op":"set","target":"mesh:$mesh","key":{"P":1},"geometry":{"positionDeltas":[1,1,1,1]}$channels}"""
		val edits = journal(
			moved(""","channels":{"opacity":0.25}"""), """{"op":"canvas_geometry","kind":"mesh","id":"$mesh","key":{},"points":[1,1,2,2]}""",
			"""{"op":"vertex_group_put","target":"mesh:$mesh","name":"Pin","kind":"pin","weights":[1,1]}""",
			"""{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"$mesh","name":"Kept"}]}""")
		val lists = buildJsonObject {
			put("parameters", journal("""{"id":"P","name":"P","min":0,"max":1,"default":0,"created":true}"""))
			put("keyformSets", journal("""{"target":{"kind":"ART_MESH","id":"$mesh"},"coordinate":{"P":1},"geometry":{"positionDeltas":[1,1,1,1]}}"""))
		}
		val archive = oldProject("drifted", head, edits, rig = mapOf("core" to lists))
		val repo = ProjectRepository(writeHeadCache = false)
		val result = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, repository = repo)
		assertEquals(listOf("a keyform", "journal entry #0 (set)", "journal entry #1 (canvas_geometry)", "journal entry #2 (vertex_group_put)"),
			result.skippedEdits.map { it.substringBefore(" of mesh $mesh") })
		val drawable = repo.open(archive).use { SceneStateMapper.toPuppetModel(it.history.head().snapshot.scene) }.drawables.single { it.id.raw == mesh }
		assertEquals("Kept", drawable.name)
		assertTrue(drawable.channelGrids.gridsByChannel.isNotEmpty(), "the opacity recorded with the offsets")
		// A project that keeps its meshes cannot drift, so there the same edit is an error.
		val seed = journal("""{"op":"rig_mesh_seed","layer_id":"none","mesh":{"layer_id":"none"}}""")
		val failure = assertFailsWith<IllegalStateException> { opened(oldProject("seeded", head, JsonArray(seed + edits.drop(1)))) }
		assertTrue("#1 (op=canvas_geometry)" in failure.message!! && "4.1.4" in failure.message!!, failure.message)
	}

	/** A swing's parameter that its author moved into a folder of their own stays there. */
	@Test
	fun aGeneratedParameterStaysInTheFolderItWasMovedTo() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val warp = PSD2LivePipeline().buildPreview(head.source, head.config()).rig.puppet.deformers.first { it is Deformer.Warp }.id.raw
		val swing = RigSwingEdit("sway", "Sway", listOf(warp), listOf(SwingMotion(SwingKind.LATERAL, listOf("ParamSway"))))
		val edits = journal("""{"op":"structure","edits":[{"action":"create","kind":"param_group","id":"Folder","name":"Folder","parent_id":null}]}""",
			"""{"op":"structure","edits":[{"action":"move","kind":"parameter","id":"ParamSway","parent_id":"Folder"}]}""")
		val puppet = shown(opened(oldProject("swing", head, edits, stack = null, rig = mapOf("swings" to JsonArray(listOf(swing.toJson())))))).puppet
		val folder = puppet.parameterTree.filterIsInstance<ParameterNode.Group>().single { it.id.raw == "Folder" }
		assertEquals(listOf("ParamSway"), folder.children.map { (it as ParameterNode.Param).id.raw })
	}

	/** A project names the meshes of some layers; the mesh of another layer must not keep a name that one of those has. */
	@Test
	fun aMeshMakesRoomForAnotherMeshsKeptName() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val (hair, face) = generatedHead().rig.let { it.meshOf("hair") to it.meshOf("face") }
		val core = buildJsonObject { putJsonObject("splitDrawableIds") { put("face", hair) } }
		val rig = shown(opened(oldProject("names", head, journal("""{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"$hair","name":"Mine"}]}"""), rig = mapOf("core" to core))))
		assertEquals("Mine", rig.mesh(hair).name)
		assertEquals(hair, rig.meshOf("face"))
		assertTrue(rig.meshOf("hair") !in setOf(hair, face))
	}

	/** A model with the head's meshes, as another program would hand it over, and what the project keeps of each mesh's picture. */
	private fun importedHead(visible: Boolean = true): Pair<ByteArray, WorkspaceDocument> {
		val head = Characters.head(physics = false)
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(head.source, head.config().copy(generateDeformers = false)), tileArt = true)
			.let { model -> model.copy(meshes = model.meshes.map { it.copy(visible = visible) }) }
		val cmo3 = Cmo3.write(Cmo3Target().convert(ir, ExportOptions("head-cmo3")).model)
		val layers = Cmo3ModelImport.read(cmo3).puppet.drawables.map { drawable ->
			val mesh = drawable.mesh!!
			val xs = mesh.positions.filterIndexed { i, _ -> i % 2 == 0 }
			val ys = mesh.positions.filterIndexed { i, _ -> i % 2 == 1 }
			val bounds = LayerBounds(floor(xs.min()).toInt(), floor(ys.min()).toInt(), ceil(xs.max()).toInt() - floor(xs.min()).toInt(), ceil(ys.max()).toInt() - floor(ys.min()).toInt())
			WorkspaceSourceLayer.of(head.source.layers.first()).copy(id = LayerId(drawable.id.raw), name = drawable.name, bounds = bounds,
				raster = LayerRaster(bounds.width, bounds.height, ByteArray(bounds.width * bounds.height * 4)))
		}
		return cmo3 to head.copy(source = WorkspaceSourceArt(head.source.widthPx, head.source.heightPx, layers, emptyList()))
	}

	@Test
	fun aPictureChangedInAnImportedModelHasAPageOfItsOwn() = runBlocking<Unit> {
		val (cmo3, project) = importedHead()
		val (painted, other) = project.source.layers.map { it.id.raw }
		val bounds = project.source.layers.first().bounds
		// Half the picture was erased, and the mesh was renamed and copied before that.
		val half = LayerBounds(bounds.left, bounds.top, bounds.width, bounds.height / 2)
		val edits = journal(renamed("mesh", painted, "Mine"), pasted("Mine", "Copy"))
		val document = opened(oldProject("imported-painted", project, edits, stack = null, today = repainted(project.source, painted, half, 0x20C040FF), cmo3 = cmo3))
		val rig = shown(document)
		val page = document.scene.mesh("Mine")!!.assetId
		assertEquals(page, document.scene.mesh("Copy")!!.assetId)
		assertTrue(document.scene.mesh(other)!!.assetId != page)
		assertEquals(3, rig.puppet.drawables.size)
		val mesh = document.scene.mesh("Mine")!!
		val picture = document.assets.require(page).raster
		for (i in mesh.assetUvs.indices step 2) {
			val (x, y) = mesh.assetUvs[i] to mesh.assetUvs[i + 1]
			assertTrue(x in 0f..picture.width.toFloat() && y in 0f..picture.height.toFloat(), "$x, $y outside ${picture.width}x${picture.height}")
		}
		val colours = (picture.rgba.indices step 4).map { picture.rgba[it + 1] to picture.rgba[it + 3] }.toSet()
		assertEquals(setOf(0xC0.toByte() to 0xFF.toByte(), 0.toByte() to 0.toByte()), colours)
		// The top of the mesh shows the colour and its bottom, which was erased, nothing.
		fun alphaAt(vertex: Int) = picture.rgba[(mesh.assetUvs[vertex * 2 + 1].toInt().coerceIn(0, picture.height - 1) * picture.width + mesh.assetUvs[vertex * 2].toInt().coerceIn(0, picture.width - 1)) * 4 + 3].toInt()
		val lowest = (0 until mesh.assetUvs.size / 2).maxBy { mesh.assetUvs[it * 2 + 1] }
		assertEquals(0, alphaAt(lowest))
	}

	/** Once rebuilt, a mesh showed the picture the project kept of it, packed apart from the pages of the import. */
	@Test
	fun aRebuiltMeshOfAnImportedModelShowsThePictureOfTheProject() = runBlocking<Unit> {
		val (cmo3, project) = importedHead()
		val imported = Cmo3ModelImport.read(cmo3)
		val drawable = imported.puppet.drawables.first()
		val (positions, indices) = drawable.mesh!!.let { it.positions to it.indices }
		val bounds = project.source.layers.first().bounds
		val page = imported.puppet.atlas.pages.size
		val source = ArtSourceId("cmo3-painted-art")
		val tile = AtlasTile(AtlasTileId("rebuilt"), "rebuilt", bounds.width, bounds.height, AtlasPlacement(page, 0f, 0f, 1f, 1f, 0f), SourceLayerRef(source, drawable.id.raw, true))
		val uvs = FloatArray(positions.size) { if (it % 2 == 0) (positions[it] - bounds.left) / bounds.width else (positions[it] - bounds.top) / bounds.height }
		val puppet = imported.puppet.copy(
			drawables = imported.puppet.drawables.map { if (it.id == drawable.id) it.copy(mesh = DrawableMesh(positions, uvs, indices), atlasTileId = tile.id, texturePage = page) else it },
			atlas = imported.puppet.atlas.copy(pages = imported.puppet.atlas.pages + AtlasPage(bounds.width, bounds.height), tiles = imported.puppet.atlas.tiles + tile),
			sources = imported.puppet.sources + ArtSource(source, "art", null, "", listOf(ArtSourceLayer(drawable.id.raw, "art", "", bounds.left, bounds.top, bounds.width, bounds.height, visible = true))),
		)
		val rig = BuiltRig(puppet, imported.pages + (drawable.id.raw to page), emptyMap(), puppet.drawables.associate { it.id.raw to it.id.raw }, 0f, 0f, 1f, 1f, emptyList())
		val objects = LinkedHashMap<String, ByteArray>()
		val green = project.copy(source = repainted(project.source, drawable.id.raw, bounds, 0x20C040FF))
		val document = opened(oldProject("imported-rebuilt", green, JsonArray(listOf(checkpoint(rig, objects))), stack = null, objects = objects, cmo3 = cmo3))
		val mesh = document.scene.mesh(drawable.id.raw)!!
		assertEquals(0xC0.toByte(), document.assets.require(mesh.assetId).raster.let { it.rgba[(it.height / 2 * it.width + it.width / 2) * 4 + 1] })
		for (axis in 0..1) {
			val offsets = (axis until positions.size step 2).map { mesh.assetUvs[it] - positions[it] }
			assertEquals(offsets.min(), offsets.max(), 1e-2f)
		}
	}

	@Test
	fun theLayersOfAnImportedModelKeepTheirVisibilityAndOrder() = runBlocking<Unit> {
		val (cmo3, project) = importedHead()
		val (hidden, ordered) = project.source.layers.map { it.id.raw }
		val edits = journal(pasted(hidden, "Copy"), renamed("mesh", hidden, "Mine"), renamed("mesh", ordered, "Other"))
		val settings = buildJsonObject { putJsonObject("drawOrderOverrides") { put(ordered, 777) } }
		val rig = shown(opened(oldProject("imported-layers", project, edits, stack = null, layers = on(hidden to false, ordered to true), settings = settings, cmo3 = cmo3)))
		assertEquals(mapOf("Mine" to false, "Copy" to false, "Other" to true), rig.puppet.drawables.associate { it.id.raw to it.isVisible })
		assertEquals(777f, rig.mesh("Other").drawOrder)
		val shownAgain = shown(opened(oldProject("imported-by-hand", project, journal(visibility(ordered, false)), stack = null, layers = on(ordered to true), cmo3 = cmo3)))
		assertFalse(shownAgain.mesh(ordered).isVisible)
		val off = project.copy(source = WorkspaceSourceArt(project.source.widthPx, project.source.heightPx,
			project.source.layers.map { WorkspaceSourceLayer.of(it).copy(visible = it.id.raw != hidden) }, emptyList()))
		val asImported = shown(opened(oldProject("imported-off", off, journal(renamed("mesh", hidden, "Mine")), stack = null, cmo3 = cmo3)))
		assertEquals(mapOf("Mine" to false, ordered to true), asImported.puppet.drawables.associate { it.id.raw to it.isVisible })
		// A model whose meshes came hidden, with one of their layers turned on since.
		val turnedOn = shown(opened(oldProject("imported-on", project, journal(renamed("mesh", hidden, "Mine")), stack = null, layers = on(hidden to true),
			cmo3 = importedHead(visible = false).first)))
		assertTrue(turnedOn.mesh("Mine").isVisible)
	}

	@Test
	fun aSwingOfAnImportedModelIsKept() = runBlocking<Unit> {
		val (cmo3, project) = importedHead()
		val mesh = project.source.layers.first().id.raw
		val swing = RigSwingEdit("sway", "Sway", listOf("Mine"), listOf(SwingMotion(SwingKind.LATERAL, listOf("ParamSway"))))
		val puppet = shown(opened(oldProject("imported-swing", project, journal(warpOver("Mine", mesh)), stack = null, rig = mapOf("swings" to JsonArray(listOf(swing.toJson()))), cmo3 = cmo3))).puppet
		assertTrue(puppet.parameters.any { it.id.raw == "ParamSway" })
		assertEquals(listOf("ParamSway"), (puppet.deformers.single { it.id.raw == "Mine" } as Deformer.Warp).geometryGrid!!.axes.map { it.parameterId.raw })
	}

	@Test
	fun preRefactorV3RetiredSubtreeSchemasRouteToExplicitConversionAndPreserveAllRigAndArchivePayloads() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val firstLayer = base.source.layers.first()
		val archive = temp.resolve("real-pre-refactor-v3.psd2live")

		val logImgPng = PngCodec.write(RasterImage(2, 2, ByteArray(16) { 0xFF.toByte() }))
		val logImgHash = WorkspaceRevisions.sha256(logImgPng)
		val logImgPath = "images/$logImgHash.png"
		val thumbPng = PngCodec.write(RasterImage(4, 4, ByteArray(64) { 0xAA.toByte() }))
		val workspaceJson = buildJsonObject {
			putJsonArray("logEntries") {
				addJsonObject {
					put("message", "Rendered preview")
					put("tag", "Agent")
					put("imagePath", logImgPath)
				}
			}
		}
		val tasksJson = buildJsonObject {
			put("version", 1)
			putJsonArray("tasks") {
				addJsonObject {
					put("id", "task-legacy-1")
					put("objective", "Preserve tasks across migration")
					putJsonArray("plan") {}
					put("status", "DONE")
					put("progress", 1.0)
					put("inputRevisionId", "rev-0")
					put("inputHistoryHeadNodeId", "head-0")
					put("createdAt", Instant.EPOCH.toString())
					put("updatedAt", Instant.EPOCH.toString())
					putJsonArray("artifactIds") {}
					putJsonArray("events") {}
				}
			}
		}

		val stack = RigModifierStack().add("physics", 1, listOf(ModifierTarget("mesh", "body")), id = "mod-keep")
		val bake = SimBakeResult(
			"fp-mig",
			mapOf("mesh" to 2),
			emptyList(),
			listOf(SimBakedMode(SimBakedAxis("ParamSimMig", floatArrayOf(-1f, 0f, 1f), mapOf("mesh" to listOf(floatArrayOf(0f, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 0f), floatArrayOf(1f, 2f, 3f, 4f)))), 8f, 0.5f)),
		)
		val sim = RigSimEdit("sim-mig", "Ribbon", SimKind.CLOTH, listOf("mesh"), bake = bake)
		val effect = NativeInteriorEffect(
			id = "fx-mig",
			target = firstLayer.id.raw,
			name = "Gloss",
			enabled = true,
			settings = InteriorSurfaceSettings(),
			motion = InteriorMotionSettings(),
			sources = listOf(
				IrParameter("ParamSrcX", "Src X", -1f, 1f, 0f),
				IrParameter("ParamSrcY", "Src Y", -1f, 1f, 0f),
			),
			created = emptySet(),
			generated = emptyList(),
			bindings = listOf(
				BlendBinding(
					parameter = "ParamSrcX",
					keys = Floats.values(-1f, 0f, 1f),
					neutralIndex = 1,
					shapes = listOf(
						MeshShape(deltas = Floats.values(0f, 0f), drawOrder = 0f, opacity = 1f, multiply = Rgb(1f, 1f, 1f), screen = Rgb(0f, 0f, 0f)),
						MeshShape(deltas = Floats.values(0f, 0f), drawOrder = 0f, opacity = 1f, multiply = Rgb(1f, 1f, 1f), screen = Rgb(0f, 0f, 0f)),
						MeshShape(deltas = Floats.values(1f, 0f), drawOrder = 0f, opacity = 1f, multiply = Rgb(1f, 1f, 1f), screen = Rgb(0f, 0f, 0f)),
					),
				),
			),
			groups = emptyList(),
			meshStamp = "stamp-1",
			guides = emptyList(),
			errorPixels = 0.0,
			tolerancePixels = 1.0,
		)
		val swing = RigSwingEdit(
			id = "swing-mig",
			name = "Strand",
			targets = listOf(firstLayer.id.raw),
			motions = listOf(SwingMotion(SwingKind.LATERAL, listOf("ParamSwing1"))),
		)
		val genOverride = buildJsonObject {
			put("op", "generated_override")
			put("target", "mesh:${firstLayer.id.raw}")
			putJsonObject("key") { put("ParamAngleX", 30.0f) }
			putJsonArray("base") { add(JsonPrimitive(0f)); add(JsonPrimitive(0f)) }
			putJsonArray("points") { add(JsonPrimitive(1f)); add(JsonPrimitive(0f)) }
		}

		val retiredSchemas = mapOf(
			ProjectSchemaRegistry.DOCUMENT to 1,
			ProjectSchemaRegistry.SOURCE to 1,
			ProjectSchemaRegistry.LAYERS to 1,
			ProjectSchemaRegistry.SETTINGS to 1,
			ProjectSchemaRegistry.LAYOUT to 1,
			ProjectSchemaRegistry.RIG_CORE to 1,
			ProjectSchemaRegistry.RIG_MODIFIERS to 1,
			ProjectSchemaRegistry.RIG_PHYSICS to 1,
			ProjectSchemaRegistry.RIG_SWINGS to 1,
			ProjectSchemaRegistry.RIG_INTERIOR_EFFECTS to 1,
			ProjectSchemaRegistry.RIG_SIMULATIONS to 1,
		) + ProjectSchemaRegistry.RETIRED_V3_SCHEMAS

		val customSource = buildJsonObject {
			put("canvasWidth", base.source.widthPx)
			put("canvasHeight", base.source.heightPx)
			putJsonArray("groups") {}
			putJsonArray("layers") {
				for ((idx, layer) in base.source.layers.withIndex()) {
					addJsonObject {
						put("id", layer.id.raw)
						put("name", layer.name)
						put("groupPath", layer.groupPath)
						put("kind", layer.kind.name)
						put("visible", layer.visible)
						put("order", layer.order)
						put("left", layer.bounds.left)
						put("top", layer.bounds.top)
						put("width", layer.bounds.width)
						put("height", layer.bounds.height)
						put("opacity", layer.opacity)
						put("clipped", layer.clipped)
						put("blend", layer.blend.name)
						put("channelRed", true)
						put("channelGreen", idx != 0)
						put("channelBlue", true)
						put("channelAlpha", true)
						put("rasterWidth", layer.raster.width)
						put("rasterHeight", layer.raster.height)
						put("rgbaBlob", WorkspaceRevisions.rasterDigest(layer.raster.rgba))
						if (idx == 0) {
							putJsonArray("rect") {
								add(JsonPrimitive(layer.bounds.left + 0.25f))
								add(JsonPrimitive(layer.bounds.top + 0.25f))
								add(JsonPrimitive((layer.bounds.width - 0.5f).coerceAtLeast(0.5f)))
								add(JsonPrimitive((layer.bounds.height - 0.5f).coerceAtLeast(0.5f)))
							}
						}
					}
				}
			}
		}

		writeLegacyV3Archive(
			target = archive,
			projectId = "pre-refactor-v3",
			base = base,
			customSourceJson = customSource,
			workspaceJson = workspaceJson,
			schemaRegistry = retiredSchemas,
			extraRootEntries = mapOf(
				"materials" to buildJsonObject {
					putJsonObject("materials") {
						putJsonArray("folders") {}
						putJsonArray("items") {}
					}
				},
			),
			extraRigEntries = mapOf(
				"modifierStack" to stack.toJson(),
				"simulations" to JsonArray(listOf(sim.toJson())),
				"interiorEffects" to JsonArray(listOf(effect.toJson())),
				"swings" to JsonArray(listOf(swing.toJson())),
				"warps" to JsonArray(emptyList()),
				"keyformSetEdits" to JsonArray(emptyList()),
				"extensions" to buildJsonObject {
					putJsonArray("generatorOverrides") { add(genOverride) }
				},
			),
			extraZipEntries = mapOf(
				logImgPath to logImgPng,
				ProjectThumbnail.ENTRY to thumbPng,
				"auxiliary/tasks.json" to tasksJson.toString().encodeToByteArray(),
			),
		)

		val repo = ProjectRepository(writeHeadCache = false)
		val detected = assertNotNull(ProjectFormatDetector.detect(archive))
		assertEquals(3, detected.containerVersion)
		assertTrue(detected.hasRetiredLegacySchemas)

		// 1. Direct open throws LegacyProjectConversionRequiredException (NEVER "Please upgrade PSD2Live").
		val rejected = assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		assertEquals(3, rejected.containerVersion)
		assertTrue(rejected.reasons.any { it.startsWith("legacy_v3_schemas:") })
		val failure = WorkspaceFailure.from(rejected)
		assertEquals("legacy_project_conversion_required", failure.code)
		assertTrue("p2l migrate" in failure.details.toString())

		// 2. UI bridge and storage stats recognize legacy v3 cleanly without swallowing an upgrade error.
		assertEquals(3, DefaultLegacyProjectMigrationBridge.detectLegacyVersion(archive))
		assertNotNull(ProjectFormatV3.inspectStats(archive))

		// 3. Explicit conversion preserves simEdits+bake, interiorEffects, swingEdits,
		//    generatorOverrides, layer rect/channelMask, log images, thumbnail, and auxiliary tasks.
		val report = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertTrue(report.needsConversion)
		assertTrue(report.reasons.any { it.startsWith("legacy_v3_schemas:") })

		val result = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = true, repository = repo)
		assertTrue(result.converted)
		assertNotNull(result.backupFile)
		assertFalse(ProjectMigrationGateway.inspectLegacyArchive(archive, repo).needsConversion)

		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			assertTrue(head.source is AssetBackedSourceArt)
			val backedFirst = head.source.layers.first() as io.github.psd2live.document.asset.AssetBackedSourceLayer
			assertEquals(
				LayerCanvasRect(
					firstLayer.bounds.left + 0.25f,
					firstLayer.bounds.top + 0.25f,
					(firstLayer.bounds.width - 0.5f).coerceAtLeast(0.5f),
					(firstLayer.bounds.height - 0.5f).coerceAtLeast(0.5f),
				),
				backedFirst.record.rect,
			)
			assertEquals(ChannelMask(red = true, green = false, blue = true, alpha = true), backedFirst.channelMask)
			assertEquals(listOf("sim-mig"), head.rigEdits.simEdits.map { it.id })
			assertNotNull(head.rigEdits.simEdits.single().bake, "Simulation bake must survive conversion")
			assertEquals(listOf("fx-mig"), head.rigEdits.interiorEffects.map { it.id })
			assertEquals(listOf("swing-mig"), head.rigEdits.swingEdits.map { it.id })
			assertEquals(listOf(genOverride), head.rigEdits.generatorOverrides)
			val logs = opened.presentation["logEntries"]?.jsonArray
			assertNotNull(logs)
			assertEquals(1, logs.size)
			assertNotNull(logs[0].jsonObject["image"]?.jsonPrimitive?.content, "Log image must be preserved and reopened cleanly")
			assertEquals(listOf("task-legacy-1"), opened.store.loadTasks("pre-refactor-v3").map { it.id })
		}
		assertTrue(ProjectThumbnail.read(archive) != null, "Thumbnail must survive conversion")

		// 4. Pre-refactor v3 archive with old-version pinned builtin modifiers (e.g. rig.scaffold@1.0.69):
		//    - Path A (LOSSLESS_SOLIDIFY) must bake into SceneState and leave 0 modifier instances (no broken/disabled modifiers on reopen).
		//    - Path B (RECOMPUTE_MODERN) must rebind builtin plugins to current versions and keep SceneState.Empty so rig.scaffold evaluates cleanly.
		val previewForTargets = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreview(base.source, base.config())
		val staleScaffoldPlugin = ModifierPluginReference(
			id = BuiltinModifierPlugins.reference("rig.scaffold", 2)!!.id,
			version = "1.0.0",
			digest = "0".repeat(64),
		)
		val staleStack = RigModifierStack()
			.add(
				type = "rig.scaffold",
				version = 2,
				targets = previewForTargets.rig.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) },
				id = "scaffold-1",
				plugin = staleScaffoldPlugin,
			)
		val pathAArchive = temp.resolve("pre-refactor-v3-stale-pathA.psd2live")
		writeLegacyV3Archive(
			target = pathAArchive,
			projectId = "pre-refactor-v3-stale-a",
			base = base,
			schemaRegistry = retiredSchemas,
			extraRootEntries = mapOf(
				"materials" to buildJsonObject {
					putJsonObject("materials") {
						putJsonArray("folders") {}
						putJsonArray("items") {}
					}
				},
			),
			extraRigEntries = mapOf(
				"modifierStack" to staleStack.toJson(),
			),
		)
		assertTrue(
			ProjectMigrationGateway.convertLegacyArchive(
				source = pathAArchive,
				keepBackup = false,
				path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
				repository = repo,
			).converted,
		)
		createHost("pathA-stale-open").use { host ->
			val opened = host.openProject(pathAArchive, discardUnsaved = true, repository = repo)
			val head = opened.document
			assertTrue(head.scene.meshes.isNotEmpty(), "Path A must solidify evaluated meshes into SceneState")
			val convertedStack = RigModifierStack.fromJson(assertNotNull(head.rigEdits.modifierStack))
			assertEquals(
				emptyList(),
				convertedStack.instances,
				"Path A (LOSSLESS_SOLIDIFY) must bake modifiers into SceneState and leave 0 stale modifier instances",
			)
			val disabledOrFailed = opened.model.modifierEvaluation?.entries.orEmpty()
				.filter { it.status != ModifierStatus.ACTIVE }
			assertEquals(emptyList(), disabledOrFailed, "Reopened Path A project must have 0 broken/disabled modifiers")
		}

		val pathBArchive = temp.resolve("pre-refactor-v3-stale-pathB.psd2live")
		writeLegacyV3Archive(
			target = pathBArchive,
			projectId = "pre-refactor-v3-stale-b",
			base = base,
			schemaRegistry = retiredSchemas,
			extraRootEntries = mapOf(
				"materials" to buildJsonObject {
					putJsonObject("materials") {
						putJsonArray("folders") {}
						putJsonArray("items") {}
					}
				},
			),
			extraRigEntries = mapOf(
				"modifierStack" to staleStack.toJson(),
			),
		)
		assertTrue(
			ProjectMigrationGateway.convertLegacyArchive(
				source = pathBArchive,
				keepBackup = false,
				path = ProjectMigrationPath.RECOMPUTE_MODERN,
				repository = repo,
			).converted,
		)
		createHost("pathB-stale-open").use { host ->
			val opened = host.openProject(pathBArchive, discardUnsaved = true, repository = repo)
			val head = opened.document
			assertTrue(head.scene.meshes.isEmpty(), "Path B with active modifierStack must keep SceneState.Empty so rig.scaffold runs on clean base")
			val reboundStack = RigModifierStack.fromJson(assertNotNull(head.rigEdits.modifierStack))
			assertEquals(listOf("scaffold-1"), reboundStack.instances.map { it.id })
			assertEquals(
				BuiltinModifierPlugins.reference("rig.scaffold", 2),
				reboundStack.instances.single().plugin,
				"Path B must rebind historical builtin plugin versions onto the current build",
			)
			val disabledOrFailed = opened.model.modifierEvaluation?.entries.orEmpty()
				.filter { it.status != ModifierStatus.ACTIVE }
			assertEquals(emptyList(), disabledOrFailed, "Reopened Path B project must evaluate all rebound modifiers cleanly without errors")
		}
	}

	@Test
	fun genuineNewerSubtreeSchemaStillThrowsUnsupportedFormatAndEmptyLegacyKeysNeverDeadlock() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val repo = ProjectRepository(writeHeadCache = false)

		// 1. Genuine unknown/future subtree schema must still throw UnsupportedProjectFormatException.
		val futureArchive = temp.resolve("future-v3.psd2live")
		writeLegacyV3Archive(
			target = futureArchive,
			projectId = "future-v3",
			base = base,
			schemaRegistry = ProjectSchemaRegistry.MAX_SUPPORTED + ("rig.futureSubtree" to 1),
		)
		val ex = assertFailsWith<UnsupportedProjectFormatException> {
			repo.open(futureArchive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		assertEquals(mapOf("rig.futureSubtree" to 1), ex.unsupportedSchemas)
		assertNull(DefaultLegacyProjectMigrationBridge.detectLegacyVersion(futureArchive))
		assertEquals("unsupported_project_format", WorkspaceFailure.from(ex).code)

		// 2. Empty legacy keys (authoringJournal=[], warps=[]) must be detected by inspect (no deadlock with open).
		val emptyLegacyArchive = temp.resolve("empty-legacy-keys.psd2live")
		writeLegacyV3Archive(
			target = emptyLegacyArchive,
			projectId = "empty-legacy",
			base = base,
			extraRigEntries = mapOf(
				"warps" to JsonArray(emptyList()),
				"journal" to JsonArray(emptyList()),
			),
		)
		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(emptyLegacyArchive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		val emptyReport = ProjectMigrationGateway.inspectLegacyArchive(emptyLegacyArchive, repo)
		assertTrue(emptyReport.needsConversion, "Empty legacy keys must trigger conversion to prevent inspect/open deadlock")
		assertEquals(0, MigrateCli.run(listOf("migrate", emptyLegacyArchive.toString(), "--inspect", "--json")))
		assertEquals(0, MigrateCli.run(listOf("migrate", emptyLegacyArchive.toString(), "--json")))
		assertFalse(ProjectMigrationGateway.inspectLegacyArchive(emptyLegacyArchive, repo).needsConversion)

		// 3. Clean SSOT v3 archive with generatorOverrides must NOT falsely trigger legacy conversion.
		val cleanDoc = repo.open(emptyLegacyArchive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			head.copy(
				rigEdits = head.rigEdits.copy(
					generatorOverrides = listOf(buildJsonObject { put("op", "generated_override"); put("target", "mesh:a") }),
				),
			)
		}
		val cleanArchive = temp.resolve("clean-with-gen-overrides.psd2live")
		val store = WorkspaceStore(temp.resolve("clean-store"))
		val rev = WorkspaceRevisions.of(cleanDoc)
		val hist = WorkspaceHistoryTree(cleanDoc, rev, rev)
		repo.save(
			ProjectSaveCapture("clean-gen", hist.state(), JsonObject(emptyMap()), null, store, persistFullHistory = true),
			cleanArchive,
		)
		val cleanReport = ProjectMigrationGateway.inspectLegacyArchive(cleanArchive, repo)
		assertFalse(cleanReport.needsConversion, "Clean v3 archive with generatorOverrides must not re-trigger migration: ${cleanReport.reasons}")

		// 4. Ungenerated legacy project converts without forcing rig generation.
		val ungeneratedArchive = temp.resolve("ungenerated-legacy.psd2live")
		writeLegacyV3Archive(
			target = ungeneratedArchive,
			projectId = "ungenerated-legacy",
			base = base,
			extraRootEntries = mapOf(
				"layout" to buildJsonObject {
					putJsonObject("layout") {
						putJsonObject("generation") {
							put("generated", false)
						}
					}
				},
			),
		)
		assertTrue(ProjectMigrationGateway.convertLegacyArchive(ungeneratedArchive, keepBackup = false, repository = repo).converted)
		repo.open(ungeneratedArchive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			assertFalse(head.layout.generation.generated)
			assertTrue(head.scene.meshes.isEmpty(), "Ungenerated legacy project must stay ungenerated after conversion")
		}

		// 5. ProjectArchive.deleteTemporaryDirectory accepts converter temp prefixes without leaking.
		val convTemp = Files.createTempDirectory("psd2live-legacy-conv-")
		val roTemp = Files.createTempDirectory("psd2live-readonly-")
		ProjectArchive.deleteTemporaryDirectory(convTemp)
		ProjectArchive.deleteTemporaryDirectory(roTemp)
		assertFalse(Files.exists(convTemp))
		assertFalse(Files.exists(roTemp))
	}

	private fun createHost(name: String): WorkspaceHost<HeadlessPresentation.View> {
		val presentation = HeadlessPresentation()
		return WorkspaceHost(presentation, storeRoot = temp.resolve("host-$name")).also {
			presentation.attach(it)
		}
	}

	private fun buildLegacySourceJson(base: WorkspaceDocument): JsonObject = buildJsonObject {
		put("canvasWidth", base.source.widthPx)
		put("canvasHeight", base.source.heightPx)
		putJsonArray("groups") {}
		putJsonArray("layers") {
			for (layer in base.source.layers) {
				addJsonObject {
					put("id", layer.id.raw)
					put("name", layer.name)
					put("groupPath", layer.groupPath)
					put("kind", layer.kind.name)
					put("visible", layer.visible)
					put("order", layer.order)
					put("left", layer.bounds.left)
					put("top", layer.bounds.top)
					put("width", layer.bounds.width)
					put("height", layer.bounds.height)
					put("opacity", layer.opacity)
					put("clipped", layer.clipped)
					put("blend", layer.blend.name)
					put("rasterWidth", layer.raster.width)
					put("rasterHeight", layer.raster.height)
					put("rgbaBlob", WorkspaceRevisions.rasterDigest(layer.raster.rgba))
				}
			}
		}
	}

	@Test
	fun legacyLayoutReferencesAndIllegalLogImagePathConvertCleanlyToSceneReferences() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val firstLayer = base.source.layers.first()
		val archive = temp.resolve("legacy-layout-refs.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)

		val workspaceJson = buildJsonObject {
			putJsonArray("logEntries") {
				addJsonObject {
					put("message", "Entry with Windows-illegal path chars")
					put("tag", "Agent")
					put("imagePath", "images/bad<>:\"|?*.png")
				}
			}
		}

		writeLegacyV3Archive(
			target = archive,
			projectId = "legacy-layout-refs",
			base = base,
			workspaceJson = workspaceJson,
			extraRootEntries = mapOf(
				"materials" to buildJsonObject {
					putJsonObject("materials") {
						putJsonArray("folders") {}
						putJsonArray("items") {
							addJsonObject {
								put("id", "mat_ref_legacy")
								put("name", firstLayer.name)
								put("kind", "BITMAP")
								put("rasterWidth", firstLayer.raster.width)
								put("rasterHeight", firstLayer.raster.height)
								put("rgbaBlob", WorkspaceRevisions.rasterDigest(firstLayer.raster.rgba))
								put("origin", "legacy.psd#${firstLayer.name}")
							}
						}
					}
				},
				"layout" to buildJsonObject {
					putJsonObject("layout") {
						putJsonArray("references") {
							addJsonObject {
								put("id", "reference")
								put("materialId", "mat_ref_legacy")
								putJsonArray("rect") {
									add(JsonPrimitive(12f))
									add(JsonPrimitive(18f))
									add(JsonPrimitive(40f))
									add(JsonPrimitive(30f))
								}
								put("opacity", 0.7f)
								put("visible", true)
								put("rotation", 45f)
								put("locked", true)
								put("under", true)
								putJsonObject("pins") { put("ParamAngleX", 15f) }
							}
							addJsonObject {
								put("id", "ref_second")
								put("materialId", "mat_ref_legacy")
								putJsonArray("rect") {
									add(JsonPrimitive(2f))
									add(JsonPrimitive(4f))
									add(JsonPrimitive(20f))
									add(JsonPrimitive(24f))
								}
								put("opacity", 0.35f)
								put("visible", false)
							}
						}
					}
				},
			),
		)

		// Opening directly under REQUIRE_EXPLICIT_CONVERSION must flag legacy_layout_references.
		val report = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertTrue(report.needsConversion)
		assertTrue("legacy_layout_references" in report.reasons, "Expected legacy_layout_references in ${report.reasons}")
		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

		// Explicit conversion migrates layout.references -> scene.references and survives Windows-illegal imagePath cleanly.
		val result = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = true, repository = repo)
		assertTrue(result.converted)
		val postReport = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertFalse(postReport.needsConversion, "Converted archive must never re-enter conversion: ${postReport.reasons}")

		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val doc = opened.history.head().snapshot
			assertEquals(2, doc.scene.references.size)
			val first = doc.scene.references[0]
			assertEquals("reference", first.id)
			assertEquals("mat_ref_legacy", first.assetId.raw)
			assertEquals(LayerCanvasRect(12f, 18f, 40f, 30f), first.rect)
			assertEquals(0.7f, first.opacity, 1e-4f)
			assertEquals(true, first.visible)
			assertEquals(45f, first.rotation, 1e-4f)
			assertEquals(true, first.locked)
			assertEquals(true, first.under)
			assertEquals(listOf(mapOf("ParamAngleX" to 15f)), first.pins)

			val second = doc.scene.references[1]
			assertEquals("ref_second", second.id)
			assertEquals(false, second.visible)
			assertEquals(0.35f, second.opacity, 1e-4f)

			val logs = opened.presentation["logEntries"]?.jsonArray
			assertNotNull(logs)
			assertEquals(1, logs.size)
			assertNull(logs[0].jsonObject["imagePath"], "Unsafe imagePath must be stripped during conversion")
			assertNull(logs[0].jsonObject["image"], "Unsafe imagePath must not resolve an archive entry")
		}
	}

	private fun buildLegacyLayerOverridesJson(base: WorkspaceDocument): JsonObject = buildJsonObject {
		for ((k, ov) in base.layerOverrides) {
			putJsonObject(k) {
				put("type", ov.type.name)
				put("tag", ov.tag.name)
				put("side", ov.side.name)
				if (ov.parameter.isNotEmpty()) put("parameter", ov.parameter)
				if (ov.switchId != 0) put("switchId", ov.switchId)
			}
		}
	}

	private fun writeLegacyV3Archive(
		target: Path,
		projectId: String,
		base: WorkspaceDocument,
		extraRootEntries: Map<String, JsonObject> = emptyMap(),
		extraRigEntries: Map<String, JsonElement> = emptyMap(),
		journalChunks: List<JsonArray> = emptyList(),
		importedCmo3Base64: String? = null,
		extraZipEntries: Map<String, ByteArray> = emptyMap(),
		customSourceJson: JsonObject? = null,
		workspaceJson: JsonObject = JsonObject(emptyMap()),
		schemaRegistry: Map<String, Int> = ProjectSchemaRegistry.MAX_SUPPORTED,
	) {
		val entries = ArrayList<ProjectFormatV3.ArchiveSourceEntry>()
		val seen = HashSet<String>()
		fun addBytes(name: String, data: ByteArray) {
			if (seen.add(name)) entries += ProjectFormatV3.ArchiveSourceEntry.Bytes(name, data)
		}
		fun putLoose(type: PackObjectType, elem: JsonElement): String {
			val payload = elem.toString().encodeToByteArray()
			val hash = InMemoryV3ObjectStore.computeObjectHash(type, PackObjectEncoding.CANONICAL_JSON, payload)
			val framed = ByteBuffer.allocate(6 + payload.size).order(ByteOrder.BIG_ENDIAN)
				.put(type.code)
				.put(PackObjectEncoding.CANONICAL_JSON.code)
				.putInt(payload.size)
				.put(payload)
				.array()
			addBytes("${ProjectFormatV3.OBJECTS_LOOSE_PREFIX}${hash.substring(0, 2)}/$hash.p2lo", framed)
			return hash
		}

		// Store raster PNG blobs for all source layers.
		for (layer in base.source.layers) {
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
			val fileName = "$key-${layer.raster.width}x${layer.raster.height}.png"
			val pngBytes = PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
			addBytes("assets/$fileName", pngBytes)
		}
		addBytes("source/original.psd", PsdWriter.write(base.source))
		addBytes("workspace.json", workspaceJson.toString().encodeToByteArray())
		extraZipEntries.forEach { (k, v) -> addBytes(k, v) }

		val rootSubtrees = LinkedHashMap<String, String>()
		rootSubtrees["source"] = putLoose(PackObjectType.BLOB, customSourceJson ?: buildLegacySourceJson(base))
		rootSubtrees["layers"] = putLoose(
			PackObjectType.BLOB,
			buildJsonObject {
				putJsonObject("layerVisibility") {}
				put("layerOverrides", buildLegacyLayerOverridesJson(base))
				putJsonObject("parentOverrides") {}
				putJsonObject("meshOverrides") {}
			},
		)
		rootSubtrees["settings"] = putLoose(
			PackObjectType.BLOB,
			extraRootEntries["settings"] ?: buildJsonObject { put("settings", base.settings) },
		)
		for ((k, v) in extraRootEntries) {
			if (k != "settings") rootSubtrees[k] = putLoose(PackObjectType.BLOB, v)
		}

		val rigEntries = LinkedHashMap<String, String>()
		rigEntries["core"] = putLoose(PackObjectType.BLOB, buildJsonObject {})
		for ((k, v) in extraRigEntries) {
			rigEntries[k] = putLoose(PackObjectType.BLOB, v)
		}
		if (journalChunks.isNotEmpty()) {
			val chunkHashes = journalChunks.map { chunk -> putLoose(PackObjectType.JOURNAL_CHUNK, chunk) }
			rigEntries["journal"] = putLoose(
				PackObjectType.TREE,
				buildJsonObject {
					putJsonArray("chunks") { chunkHashes.forEach { add(JsonPrimitive(it)) } }
				},
			)
		}
		if (importedCmo3Base64 != null) {
			rigEntries["importedCmo3"] = putLoose(PackObjectType.BLOB, JsonPrimitive(importedCmo3Base64))
		}
		rootSubtrees["rig"] = putLoose(
			PackObjectType.TREE,
			buildJsonObject {
				put("kind", "tree")
				putJsonObject("entries") { rigEntries.forEach { (k, h) -> put(k, h) } }
			},
		)

		val rootTreeHash = putLoose(
			PackObjectType.TREE,
			buildJsonObject {
				put("kind", "tree")
				putJsonObject("entries") { rootSubtrees.forEach { (k, h) -> put(k, h) } }
			},
		)
		val commit = ProjectFormatV3.CommitRecord(
			id = "legacy-head-1",
			parentId = null,
			revisionId = "rev-legacy-1",
			snapshotHash = "snap-legacy-1",
			treeHash = rootTreeHash,
			summary = "Legacy v3 snapshot",
			actor = "user",
			taskId = null,
			createdAt = Instant.EPOCH.toString(),
		)
		addBytes(ProjectFormatV3.HISTORY_INDEX, ProjectFormatV3.encodeHistoryIndex(listOf(commit)))
		val refs = ProjectRefsState(headNodeId = commit.id, currentBranch = "main", branches = mapOf("main" to commit.id))
		ProjectFormatV3.encodeRefsEntries(refs, listOf(commit.id)).forEach { addBytes(it.name, it.data) }

		ProjectFormatV3.writeStoredArchive(
			target = target,
			projectId = projectId,
			entries = entries,
			requiredCapabilities = emptySet(),
			optionalCapabilities = emptySet(),
			schemaRegistry = schemaRegistry,
		)
	}

	private fun writeLegacyV1ArchiveWithMaterials(base: WorkspaceDocument, target: Path) {
		val staging = temp.resolve("v1-staging")
		val projectId = "legacy-v1-proj"
		val store = WorkspaceStore(staging.resolve("workspace"))
		val rev = WorkspaceRevisions.of(base)
		val tree = WorkspaceHistoryTree(base, rev, rev)
		store.persistHistory(projectId, tree.state())

		val snapKey = WorkspaceStore.snapshotKey(rev)
		val snapPath = staging.resolve("workspace/$projectId/history/snapshots/$snapKey.json")
		val rawSnap = Json.parseToJsonElement(Files.readString(snapPath)).jsonObject
		val firstLayer = base.source.layers.first()
		val blobHash = WorkspaceRevisions.rasterDigest(firstLayer.raster.rgba)
		val legacySrc = buildLegacySourceJson(base)
		val injected = buildJsonObject {
			rawSnap.forEach { (k, v) -> if (k != "scene" && k != "atlas" && k != "assets" && k != "layers") put(k, v) }
			put("layers", legacySrc.getValue("layers"))
			put("generationSource", legacySrc)
			putJsonArray("deletedLayerIds") { add(JsonPrimitive("ghost_v1_layer")) }
			putJsonObject("layout") {
				putJsonObject("layerMaterials") { put(firstLayer.id.raw, "mat_legacy_v1") }
			}
			putJsonObject("materials") {
				putJsonArray("folders") {}
				putJsonArray("items") {
					addJsonObject {
						put("id", "mat_legacy_v1")
						put("name", firstLayer.name)
						put("kind", "BITMAP")
						put("rasterWidth", firstLayer.raster.width)
						put("rasterHeight", firstLayer.raster.height)
						put("rgbaBlob", blobHash)
						put("origin", "legacy.psd#${firstLayer.name}")
					}
				}
			}
		}
		Files.writeString(snapPath, injected.toString())

		// Ensure raster blobs exist in workspace/$projectId/blobs/ for v1 reader.
		val blobsDir = staging.resolve("workspace/$projectId/blobs")
		Files.createDirectories(blobsDir)
		for (layer in base.source.layers) {
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
			val fileName = "$key-${layer.raster.width}x${layer.raster.height}.png"
			Files.write(blobsDir.resolve(fileName), PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba)))
		}

		Files.createDirectories(staging.resolve("source"))
		Files.write(staging.resolve("source/original.psd"), PsdWriter.write(base.source))
		ProjectArchive.writeJson(staging.resolve("workspace.json"), JsonObject(emptyMap()))
		ProjectArchive.write(staging, target, projectId, version = 1)
	}

	private fun writeLegacyV2Archive(base: WorkspaceDocument, target: Path) {
		val staging = temp.resolve("v2-staging")
		val projectId = "legacy-v2-proj"
		val firstLayerId = base.source.layers.first().id.raw
		val headId = "v2-head-1"
		val snapHash = "v2-snap-1"
		val snapKey = WorkspaceStore.snapshotKey(snapHash)
		val headNodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())

		val nodeHashes = LinkedHashMap<String, String>()
		fun writeNode(kind: String, value: JsonObject) {
			val wrapped = buildJsonObject { put("value", value) }
			val encoded = ProjectArchive.json.encodeToString(JsonElement.serializer(), wrapped)
			val hash = WorkspaceRevisions.sha256(encoded.encodeToByteArray())
			val nodePath = staging.resolve("document/nodes/$kind/$hash.json")
			Files.createDirectories(nodePath.parent)
			Files.writeString(nodePath, encoded)
			nodeHashes[kind] = hash
		}

		writeNode("source", buildLegacySourceJson(base))
		writeNode("generation-source", buildJsonObject { put("generationSource", buildLegacySourceJson(base)) })
		writeNode(
			"document",
			buildJsonObject {
				putJsonArray("deletedLayerIds") { add(JsonPrimitive("ghost_v2_layer")) }
				putJsonObject("textureOverrides") {
					putJsonObject(firstLayerId) {
						put("density", 1.0)
						put("lock", true)
						putJsonObject("pin") {
							put("page", 0)
							put("x", 4)
							put("y", 4)
						}
					}
				}
			},
		)
		writeNode(
			"layers",
			buildJsonObject {
				putJsonObject("layerVisibility") {}
				put("layerOverrides", buildLegacyLayerOverridesJson(base))
				putJsonObject("parentOverrides") {}
				putJsonObject("meshOverrides") {}
			},
		)
		writeNode(
			"settings",
			buildJsonObject {
				putJsonObject("settings") {
					base.settings.forEach { (k, v) -> put(k, v) }
					putJsonObject("atlasArrangement") {
						put("version", 1)
						put("pageSize", 256)
						putJsonArray("pages") {}
					}
				}
			},
		)
		writeNode("rig", buildJsonObject { putJsonObject("rigEdits") {} })

		ProjectArchive.writeJson(
			staging.resolve("history/HEAD.json"),
			buildJsonObject { put("headNodeId", headId) },
		)
		ProjectArchive.writeJson(
			staging.resolve("history/nodes/$headNodeKey.json"),
			buildJsonObject {
				put("id", headId)
				put("snapshotHash", snapHash)
			},
		)
		ProjectArchive.writeJson(
			staging.resolve("history/revisions/$snapKey.json"),
			buildJsonObject {
				putJsonObject("nodes") { nodeHashes.forEach { (k, h) -> put(k, h) } }
				putJsonArray("payloads") {}
				putJsonArray("bakes") {}
			},
		)

		val assetsDir = staging.resolve("assets")
		Files.createDirectories(assetsDir)
		for (layer in base.source.layers) {
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
			val fileName = "$key-${layer.raster.width}x${layer.raster.height}.png"
			Files.write(assetsDir.resolve(fileName), PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba)))
		}
		Files.createDirectories(staging.resolve("source"))
		Files.write(staging.resolve("source/original.psd"), PsdWriter.write(base.source))
		ProjectArchive.writeJson(staging.resolve("workspace.json"), JsonObject(emptyMap()))
		ProjectArchive.write(staging, target, projectId, version = ProjectArchive.LEGACY_V2_VERSION)
	}

	private fun renderLegacy(model: RigPreviewModel, width: Int, height: Int): IntArray =
		IrFrameRenderer.open(RigIrCompiler.compile(model), false).use { renderer ->
			renderer.render(emptyMap(), 0f, FrameSpec(0f, 0f, width.toFloat(), height.toFloat(), width, height)).argb
		}

	private fun renderScene(
		doc: WorkspaceDocument,
		atlasOutput: AtlasBuildOutput,
		width: Int,
		height: Int,
	): IntArray = IrFrameRenderer.open(
		RigIrCompiler.compileScene(doc.assets, doc.scene, atlasOutput, doc.rigEdits, doc.config()),
		false,
	).use { renderer ->
		renderer.render(emptyMap(), 0f, FrameSpec(0f, 0f, width.toFloat(), height.toFloat(), width, height)).argb
	}

	private fun assertPixelEquivalence(label: String, beforeRgba: IntArray, afterRgba: IntArray, width: Int, height: Int) {
		assertEquals(beforeRgba.size, afterRgba.size, "$label frame buffer size mismatch")
		var totalChannelDiff = 0L
		var sigDiffPixels = 0
		val pixelCount = width * height
		for (p in 0 until pixelCount) {
			val a0 = (beforeRgba[p] ushr 24) and 0xFF
			val a1 = (afterRgba[p] ushr 24) and 0xFF
			val da = abs(a0 - a1)
			val dr = abs((((beforeRgba[p] ushr 16) and 0xFF) * a0) / 255 - (((afterRgba[p] ushr 16) and 0xFF) * a1) / 255)
			val dg = abs((((beforeRgba[p] ushr 8) and 0xFF) * a0) / 255 - (((afterRgba[p] ushr 8) and 0xFF) * a1) / 255)
			val db = abs(((beforeRgba[p] and 0xFF) * a0) / 255 - ((afterRgba[p] and 0xFF) * a1) / 255)
			totalChannelDiff += (da + dr + dg + db)
			if (maxOf(da, dr, dg, db) > 4) sigDiffPixels++
		}
		val meanChannelError = totalChannelDiff.toDouble() / (pixelCount * 4.0)
		val sigDiffRatio = sigDiffPixels.toDouble() / pixelCount.toDouble()
		assertTrue(
			meanChannelError < 0.5,
			"$label mean channel error $meanChannelError exceeded 0.5/255 threshold (sig=$sigDiffPixels/$pixelCount)",
		)
		assertTrue(
			sigDiffRatio < 0.001,
			"$label significantly differing pixel ratio $sigDiffRatio exceeded 0.1% threshold (mean=$meanChannelError, sig=$sigDiffPixels/$pixelCount)",
		)
	}
}
