/**
 * Verifies explicit one-shot conversion of legacy v1, v2, pre-refactor v3, and imported CMO3 archives
 * into clean v3 projects with backup preservation, zero re-entry, and pixel-level fidelity.
 */
package io.github.psd2live.migration

import io.github.psd2live.MigrateCli
import io.github.psd2live.application.WorkspaceFailure
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRuntime
import io.github.psd2live.application.WorkspaceSourceImporter
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetBackedSourceLayer
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.LegacyMigrationPolicy
import io.github.psd2live.project.LegacyProjectConversionRequiredException
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.ProjectSchemaRegistry
import io.github.psd2live.project.ProjectThumbnail
import io.github.psd2live.project.UnsupportedProjectFormatException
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
import io.github.psd2live.rig.model.SourceLayerRef
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.DefaultLegacyProjectMigrationBridge
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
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

		val (checkpointCmd, rigObjectEntries) = ExplicitLegacyTestFixtures.buildSyntheticModifierCheckpoint(
			basePreview, firstTile.width, firstTile.height,
		)

		val width = base.source.widthPx
		val height = base.source.heightPx
		val beforeRgba = ExplicitLegacyTestFixtures.renderLegacy(basePreview, width, height)

		val archive = temp.resolve("old-v3-legacy.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
			target = archive,
			projectId = "legacy-v3",
			base = base,
			extraRootEntries = mapOf(
				"generation-source" to buildJsonObject {
					put("generationSource", ExplicitLegacyTestFixtures.buildLegacySourceJson(base))
				},
				"mesh-source" to buildJsonObject {
					put("meshSource", ExplicitLegacyTestFixtures.buildLegacySourceJson(base))
				},
				"materials" to ExplicitLegacyTestFixtures.buildLegacyMaterialsEntry("mat_legacy_v3", firstLayer),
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

		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		ExplicitLegacyTestFixtures.createHost(temp, "oldv3-reject").use { host ->
			assertFailsWith<LegacyProjectConversionRequiredException> {
				host.openProject(archive, discardUnsaved = true, repository = repo)
			}
		}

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

		val converted = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = true, repository = repo)
		assertTrue(converted.converted)
		val backup = assertNotNull(converted.backupFile, "keepBackup = true must create sibling .bak.psd2live")
		assertTrue(Files.isRegularFile(backup))
		assertTrue(originalBytes.contentEquals(Files.readAllBytes(backup)), "Backup bytes must match original bit-for-bit")

		val postReport = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertFalse(postReport.needsConversion, "Converted archive must never re-enter conversion: ${postReport.reasons}")

		ExplicitLegacyTestFixtures.createHost(temp, "oldv3-open").use { host ->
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
			val afterRgba = ExplicitLegacyTestFixtures.renderScene(headDoc, atlasOutput, width, height)
			ExplicitLegacyTestFixtures.assertPixelEquivalence("old-v3", beforeRgba, afterRgba, width, height)
		}
	}

	@Test
	fun legacyV1AndV2ArchivesConvertOnceWithBackupZeroReEntryAndPixelFidelity() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val width = base.source.widthPx
		val height = base.source.heightPx
		val beforeRgba = ExplicitLegacyTestFixtures.renderLegacy(basePreview, width, height)
		val repo = ProjectRepository(writeHeadCache = false)

		val v1Archive = temp.resolve("legacy-v1.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV1ArchiveWithMaterials(temp, base, v1Archive)
		val v1OriginalBytes = Files.readAllBytes(v1Archive)

		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(v1Archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		ExplicitLegacyTestFixtures.createHost(temp, "v1-reject").use { host ->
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

		ExplicitLegacyTestFixtures.createHost(temp, "v1-open").use { host ->
			val opened = host.openProject(v1Archive, discardUnsaved = true, repository = repo)
			val headDoc = opened.document
			assertTrue(headDoc.source is AssetBackedSourceArt)
			assertTrue(headDoc.scene.meshes.isNotEmpty())
			assertNotNull(headDoc.atlas.plan)
			val (_, atlasOutput) = pipeline.buildPreviewFromScene(
				headDoc.assets, headDoc.scene, headDoc.atlas, headDoc.rigEdits, headDoc.config(),
			)
			val afterRgba = ExplicitLegacyTestFixtures.renderScene(headDoc, atlasOutput, width, height)
			ExplicitLegacyTestFixtures.assertPixelEquivalence("v1", beforeRgba, afterRgba, width, height)
		}

		val v2Archive = temp.resolve("legacy-v2.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV2Archive(temp, base, v2Archive)
		val v2OriginalBytes = Files.readAllBytes(v2Archive)

		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(v2Archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		ExplicitLegacyTestFixtures.createHost(temp, "v2-reject").use { host ->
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

		ExplicitLegacyTestFixtures.createHost(temp, "v2-open").use { host ->
			val opened = host.openProject(v2Archive, discardUnsaved = true, repository = repo)
			val headDoc = opened.document
			assertTrue(headDoc.source is AssetBackedSourceArt)
			assertTrue(headDoc.scene.meshes.isNotEmpty())
			assertNotNull(headDoc.atlas.plan)
			assertFalse("atlasArrangement" in headDoc.settings)
			val (_, atlasOutput) = pipeline.buildPreviewFromScene(
				headDoc.assets, headDoc.scene, headDoc.atlas, headDoc.rigEdits, headDoc.config(),
			)
			val afterRgba = ExplicitLegacyTestFixtures.renderScene(headDoc, atlasOutput, width, height)
			ExplicitLegacyTestFixtures.assertPixelEquivalence("v2", beforeRgba, afterRgba, width, height)
		}
	}

	@Test
	fun legacyImportedCmo3ArchiveConvertsToLazyEncodedPngPagesWithZeroDecodeAndPixelFidelity() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val cmo3Bytes = ExplicitLegacyTestFixtures.compileCmo3Bytes(base, tileArt = true)
		val cmo3Base64 = ExplicitLegacyTestFixtures.encodeBase64(cmo3Bytes)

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
		val beforeRgba = ExplicitLegacyTestFixtures.renderScene(
			base.copy(
				assets = lazyPreview.assets,
				scene = lazyPreview.scene,
				atlas = lazyPreview.atlas,
				rigEdits = lazyPreview.config.rigEdits,
				settings = WorkspaceSettingsCodec.encode(lazyPreview.config),
			),
			beforeAtlasOut,
			width,
			height,
		)

		val archive = temp.resolve("legacy-cmo3.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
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

			val afterRgba = ExplicitLegacyTestFixtures.renderScene(headDoc, atlasOutput, width, height)
			ExplicitLegacyTestFixtures.assertPixelEquivalence("legacy-cmo3", beforeRgba, afterRgba, width, height)
		}
	}

	/** Old projects hold the keys edited over an imported model as offsets from its base on the canvas, in pixels. */
	@Test
	fun keysEditedOverALegacyImportedCmo3StayWhereTheyWere() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val fixture = ExplicitLegacyTestFixtures.buildCmo3KeyEditFixture(base)

		val archive = temp.resolve("legacy-cmo3-keys.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
			target = archive,
			projectId = "legacy-cmo3-keys",
			base = base,
			importedCmo3Base64 = fixture.cmo3Base64,
			extraRigEntries = mapOf("keyformSetEdits" to fixture.keyformSetEdits),
		)
		val repo = ProjectRepository(writeHeadCache = false)
		assertTrue(ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, repository = repo).converted)
		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val puppet = SceneStateMapper.toPuppetModel(opened.history.head().snapshot.scene)
			val points = RigGeometryTools.geometry(puppet, "mesh", fixture.meshId, fixture.key).points
			val farthest = fixture.wanted.indices.maxOf { abs(fixture.wanted[it] - points[it]) }
			assertTrue(farthest <= 1e-3f, "${fixture.meshId} is $farthest away from its edited key")
		}
	}

	private fun BuiltRig.mesh(id: String) = puppet.drawables.single { it.id.raw == id }
	private fun BuiltRig.meshOf(layer: String) = ownLayerIdByDrawableId.entries.single { it.value == layer }.key

	/** The modifiers reshape what the author edited, so they run after the edits and find what those made. */
	@Test
	fun handEditsAreReplayedUnderTheModifiersAndNotOverThem() = runBlocking<Unit> {
		val mesh = ExplicitLegacyTestFixtures.generatedHead().rig.puppet.drawables.first().id.raw
		val j1 = ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.warpOver("Mine", mesh))
		val j2 = ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.warpOver("Mine", mesh), ExplicitLegacyTestFixtures.drag("Mine", 2))
		val plain = ExplicitLegacyTestFixtures.controlPoints(
			ExplicitLegacyTestFixtures.converted(ExplicitLegacyTestFixtures.handEdited(temp, "hand-warp", j1)),
			"Mine",
		)
		val both = ExplicitLegacyTestFixtures.controlPoints(
			ExplicitLegacyTestFixtures.converted(
				ExplicitLegacyTestFixtures.handEdited(temp, "hand-warp-modified", j2, ExplicitLegacyTestFixtures.adjusted("Mine", 7)),
			),
			"Mine",
		)
		assertEquals(plain[0] + 9f, both[0], 1e-3f)
		assertEquals(plain.drop(1), both.drop(1))
	}

	@Test
	fun modifiersOverACheckpointAreEvaluated() = runBlocking<Unit> {
		val generated = ExplicitLegacyTestFixtures.generatedHead()
		val mesh = generated.rig.puppet.drawables.first().id.raw
		val objects = LinkedHashMap<String, ByteArray>()
		val journal = JsonArray(
			ExplicitLegacyTestFixtures.journal("""{"op":"art_primitive"}""") +
				ExplicitLegacyTestFixtures.checkpoint(generated.rig, objects) +
				ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.warpOver("Mine", mesh)),
		)
		val plain = ExplicitLegacyTestFixtures.controlPoints(
			ExplicitLegacyTestFixtures.converted(ExplicitLegacyTestFixtures.handEdited(temp, "checkpoint", journal, entries = objects)),
			"Mine",
		)
		val modified = ExplicitLegacyTestFixtures.controlPoints(
			ExplicitLegacyTestFixtures.converted(
				ExplicitLegacyTestFixtures.handEdited(temp, "checkpoint-modified", journal, ExplicitLegacyTestFixtures.adjusted("Mine", 7), entries = objects),
			),
			"Mine",
		)
		assertEquals(plain[0] + 7f, modified[0], 1e-3f)
	}

	/** A mesh is drawn a little wider than its picture, and its vertices out there stay out there. */
	@Test
	fun verticesOfAStoredRigKeepTheirPlaceOnThePicture() = runBlocking<Unit> {
		val generated = ExplicitLegacyTestFixtures.generatedHead()
		val drawable = generated.rig.puppet.drawables.first()
		val texture = io.github.psd2live.core.LayerTexture.of(generated.rig.puppet, drawable).texture
		val (u, v) = texture.uvOfRaster(-2f, 5f).toList()
		val wide = drawable.copy(mesh = drawable.mesh!!.let { DrawableMesh(it.positions, floatArrayOf(u, v) + it.uvs.drop(2), it.indices) })
		val rig = generated.rig.copy(puppet = generated.rig.puppet.copy(drawables = generated.rig.puppet.drawables.map { if (it.id == drawable.id) wide else it }))
		val objects = LinkedHashMap<String, ByteArray>()
		val archive = ExplicitLegacyTestFixtures.handEdited(
			temp, "wide", JsonArray(listOf(ExplicitLegacyTestFixtures.checkpoint(rig, objects))), entries = objects,
		)
		ExplicitLegacyTestFixtures.converted(archive)
		val uvs = ProjectRepository(writeHeadCache = false).open(archive).use { it.history.head().snapshot.scene.mesh(drawable.id.raw)!!.assetUvs }
		assertEquals(-2f, uvs[0], 1e-3f)
		assertEquals(5f, uvs[1], 1e-3f)
	}

	@Test
	fun modifiersOverACheckpointOfAnImportedModelAreEvaluated() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val cmo3 = ExplicitLegacyTestFixtures.compileCmo3Bytes(base, tileArt = true)
		val imported = Cmo3ModelImport.read(cmo3)
		val mesh = imported.puppet.drawables.first { it.mesh != null }.id.raw
		val rig = BuiltRig(imported.puppet, imported.pages, emptyMap(), imported.puppet.drawables.associate { it.id.raw to it.id.raw }, 0f, 0f, 1f, 1f, emptyList())
		val objects = LinkedHashMap<String, ByteArray>()
		val journal = JsonArray(
			listOf(ExplicitLegacyTestFixtures.checkpoint(rig, objects)) +
				ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.warpOver("Mine", mesh)),
		)
		suspend fun project(name: String, stack: RigModifierStack) = ExplicitLegacyTestFixtures.controlPoints(
			ExplicitLegacyTestFixtures.converted(
				temp.resolve("$name.psd2live").also { archive ->
					ExplicitLegacyTestFixtures.writeLegacyV3Archive(
						archive, name, base,
						importedCmo3Base64 = ExplicitLegacyTestFixtures.encodeBase64(cmo3),
						journalChunks = listOf(journal),
						extraRigEntries = mapOf("modifierStack" to stack.toJson()),
						extraZipEntries = objects,
					)
				},
			),
			"Mine",
		)
		val plain = project("imported", RigModifierStack())
		assertEquals(plain[0] + 7f, project("imported-modified", ExplicitLegacyTestFixtures.adjusted("Mine", 7, plain.size))[0], 1e-3f)
	}

	/** The mesh and the ID a project keeps for a layer are the ones its edits were made on, whatever today's mesher makes. */
	@Test
	fun aProjectKeepsItsMeshesAndTheirIds() = runBlocking<Unit> {
		val generated = ExplicitLegacyTestFixtures.generatedHead()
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
			val puppet = ExplicitLegacyTestFixtures.converted(
				ExplicitLegacyTestFixtures.handEdited(temp, "kept-${path.wire}", ExplicitLegacyTestFixtures.journal(edit), core = core),
				path,
			)
			val kept = assertNotNull(puppet.drawables.single { it.id.raw == "Kept" }.mesh)
			assertEquals(corners.map { it.content.toFloat() }.toMutableList().also { it[2] += 3f }, kept.positions.toList())
			assertEquals(generated.rig.puppet.drawables.size, puppet.drawables.size)
			assertTrue(puppet.deformers.isEmpty(), "$path made deformers the project does not have: ${puppet.deformers.map { it.id.raw }}")
		}
	}

	@Test
	fun anEditNothingConvertsStopsTheConversionAndLeavesTheProject() = runBlocking<Unit> {
		val archive = ExplicitLegacyTestFixtures.handEdited(temp, "unconverted", ExplicitLegacyTestFixtures.journal("""{"op":"canvas_depth_split"}"""))
		val before = Files.readAllBytes(archive)
		val failure = assertFailsWith<IllegalStateException> { ExplicitLegacyTestFixtures.converted(archive) }
		assertTrue("canvas_depth_split" in failure.message!!, failure.message)
		assertTrue(before.contentEquals(Files.readAllBytes(archive)))
	}

	@Test
	fun aMeshHiddenByHandStaysHiddenInAnImportedModel() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val ir = RigIrCompiler.compile(PSD2LivePipeline().buildPreview(base.source, base.config()), tileArt = true)
		val mesh = ir.meshes.first().id
		val archive = temp.resolve("legacy-cmo3-hidden.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
			archive, "legacy-cmo3-hidden", base,
			importedCmo3Base64 = ExplicitLegacyTestFixtures.encodeBase64(ExplicitLegacyTestFixtures.compileCmo3Bytes(base, tileArt = true)),
			extraRigEntries = mapOf("core" to buildJsonObject { putJsonObject("importedLayerIds") { put(mesh, base.source.layers.first().id.raw) } }),
			journalChunks = listOf(ExplicitLegacyTestFixtures.journal("""{"op":"structure","edits":[{"action":"visibility","kind":"mesh","id":"$mesh","visible":false}]}""")),
		)
		assertFalse(ExplicitLegacyTestFixtures.converted(archive).drawables.single { it.id.raw == mesh }.isVisible)
	}

	/** Painting changes a layer's picture and its bounds, and neither its mesh nor where on the canvas the picture is. */
	@Test
	fun aPaintedLayerShowsTodaysPictureOnTheMeshItHad() = runBlocking<Unit> {
		val figure = Characters.figure()
		val mesh = ExplicitLegacyTestFixtures.plainFigure().rig.meshOf("leg_l")
		val today = ExplicitLegacyTestFixtures.repainted(figure.source, "leg_l", LayerBounds(220, 300, 20, 30), 0x20C040FF)
		val j = ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.warpOver("Mine", mesh))
		val before = ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, "unpainted", figure, j)).scene.mesh(mesh)!!
		val document = ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, "painted", figure, j, today = today))
		val after = document.scene.mesh(mesh)!!
		assertEquals(before.restPositions.toList(), after.restPositions.toList())
		val picture = document.assets.require(after.assetId).raster
		val layer = document.source.layers.single { it.id.raw == "leg_l" }
		val original = figure.source.layers.single { it.id.raw == "leg_l" }.bounds
		for (i in after.assetUvs.indices) {
			val (origin, now) = if (i % 2 == 0) original.left to layer.bounds.left else original.top to layer.bounds.top
			assertEquals(before.assetUvs[i] + origin, after.assetUvs[i] + now, 1e-2f)
		}
		assertTrue(after.assetUvs.indices.all { after.assetUvs[it] in -3f..(if (it % 2 == 0) picture.width else picture.height) + 3f })
		fun opaque(x: Int, y: Int) = picture.rgba[((y - layer.bounds.top) * picture.width + x - layer.bounds.left) * 4 + 3].toInt() != 0
		assertTrue(opaque(230, 310))
		assertFalse(opaque(230, 380))
	}

	@Test
	fun aVertexFarFromTheCanvasDoesNotStretchItsPicture() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val mesh = ExplicitLegacyTestFixtures.generatedHead().rig.puppet.drawables.first()
		val far = """{"op":"canvas_geometry","kind":"mesh","id":"${mesh.id.raw}","key":{},"preserve_image":true,"v":2,"n":${mesh.mesh!!.positions.size},"q":0,"i":[0],"d":[9000,0]}"""
		val document = ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, "far", head, ExplicitLegacyTestFixtures.journal(far)))
		assertTrue(document.assets.assets.all { it.width <= 80 && it.height <= 80 }, document.assets.assets.map { "${it.width}x${it.height}" }.toString())
	}

	/** The modifiers measure the art the rig was generated from, so a picture that changed later moves nothing. */
	@Test
	fun modifiersMeasureTheArtTheRigWasGeneratedFrom() = runBlocking<Unit> {
		val builder = WorkspacePreviewBuilder()
		val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) })
		val imported = WorkspaceSourceImporter(runtime, readPsd = { Characters.figure().source }).importPsd(
			Files.createTempFile(temp, "source", ".psd"), null,
			runtime.state.value.state, initialConfig = PipelineConfig(atlasSize = 512, generatePhysics = false), modifiers = WorkspaceInitialModifiers.RECOMMENDED,
		).capture
		val figure = imported.document
		val stack = RigModifierStack.fromJson(figure.rigEdits.modifierStack!!)
		val edits = ExplicitLegacyTestFixtures.journal("""{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"${imported.model.rig.meshOf("top")}","name":"Mine"}]}""")
		val today = ExplicitLegacyTestFixtures.repainted(figure.source, "face", LayerBounds(200, 60, 12, 12), 0x20C040FF)
		val before = ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, "measured", figure, edits, stack)).scene
		val after = ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, "measured-painted", figure, edits, stack, today)).scene
		assertTrue(before.deformers.isNotEmpty())
		assertEquals(before.keyforms, after.keyforms)
		assertEquals(before.meshes.associate { it.id to it.restPositions.toList() }, after.meshes.associate { it.id to it.restPositions.toList() })
	}

	/** An order set on a layer goes over the recorded ones and follows the layer's own mesh, not its copies. */
	@Test
	fun theDrawOrderOfALayerGoesOverTheEdits() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val mesh = ExplicitLegacyTestFixtures.generatedHead().rig.meshOf("face")
		val edits = ExplicitLegacyTestFixtures.journal(
			ExplicitLegacyTestFixtures.pasted(mesh, "Copy"),
			ExplicitLegacyTestFixtures.renamed("mesh", mesh, "Mine"),
			"""{"op":"structure","edits":[{"action":"static","kind":"mesh","id":"Mine","draw_order":444},{"action":"static","kind":"mesh","id":"Copy","draw_order":555}]}""",
		)
		val settings = buildJsonObject { putJsonObject("drawOrderOverrides") { put("face", 777) } }
		for ((name, stack) in listOf("ordered" to RigModifierStack(), "ordered-stackless" to null)) {
			val rig = ExplicitLegacyTestFixtures.shown(ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, name, head, edits, stack, settings = settings)))
			assertEquals(777f to 555f, rig.mesh("Mine").drawOrder to rig.mesh("Copy").drawOrder, name)
		}
	}

	/** The app shows the meshes of a layer that is on, which must not bring back one that was hidden by itself. */
	@Test
	fun aMeshHiddenByHandStaysHiddenInALayerThatIsOn() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val (hair, face) = ExplicitLegacyTestFixtures.generatedHead().rig.let { it.meshOf("hair") to it.meshOf("face") }
		val edits = ExplicitLegacyTestFixtures.journal(
			ExplicitLegacyTestFixtures.visibility(face, false),
			ExplicitLegacyTestFixtures.pasted(hair, "Copy"),
			ExplicitLegacyTestFixtures.pasted(face, "FaceCopy"),
		)
		val document = ExplicitLegacyTestFixtures.opened(
			ExplicitLegacyTestFixtures.oldProject(temp, "hidden", head, edits, layers = ExplicitLegacyTestFixtures.on("face" to true, "hair" to false)),
		)
		val rig = ExplicitLegacyTestFixtures.shown(document)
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
		assertTrue(expected.drawables.map { it.mesh!!.vertexCount } != ExplicitLegacyTestFixtures.generatedHead().rig.puppet.drawables.map { it.mesh!!.vertexCount })
		val fields = setOf(
			"meshSpacing", "meshOuterMargin", "meshEdgeMode", "meshEdgeWidth", "meshMaxEdgeDistance", "meshInteriorDensity",
			"meshFillAlgorithm", "meshSuppressBoundaryDiagonals", "meshFillParameters", "meshOverrides", "alphaThreshold", "meshUnits", "meshTrace",
		)
		val record = buildJsonObject {
			put("op", "mesh_generation_baseline")
			put("settings", JsonObject(WorkspaceSettingsCodec.encode(earlier).filterKeys { it in fields }))
		}
		val mesh = expected.drawables.first().id.raw
		val converted = ExplicitLegacyTestFixtures.converted(
			ExplicitLegacyTestFixtures.oldProject(temp, "settings", head, JsonArray(listOf(record) + ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.warpOver("Mine", mesh)))),
		)
		assertEquals(expected.drawables.map { it.mesh!!.indices.toList() }, converted.drawables.map { it.mesh!!.indices.toList() })
	}

	/** Without a stack the release made the copies over the bangs itself, on top of the stored rig and its edits. */
	@Test
	fun theCopiesOverTheBangsAreMadeOfAStoredRig() = runBlocking<Unit> {
		val figure = Characters.browed()
		val generated = PSD2LivePipeline().buildPreview(figure.source, figure.config().copy(seeThroughBrows = false, seeThroughEyes = false))
		val (brow, bangs) = generated.rig.let { it.meshOf("brow_l") to it.meshOf("front_hair") }
		val objects = LinkedHashMap<String, ByteArray>()
		val edits = JsonArray(
			listOf(ExplicitLegacyTestFixtures.checkpoint(generated.rig.copy(seeThrough = null), objects)) +
				ExplicitLegacyTestFixtures.journal(
					ExplicitLegacyTestFixtures.renamed("mesh", brow, "MyBrow"),
					ExplicitLegacyTestFixtures.renamed("mesh", bangs, "MyBangs"),
				),
		)
		suspend fun copies(name: String, on: Boolean) = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(
				ExplicitLegacyTestFixtures.oldProject(
					temp, name, figure, edits, stack = null, objects = objects,
					settings = buildJsonObject { put("seeThroughBrows", on); put("seeThroughEyes", on) },
				),
			),
		).puppet.drawables.filter { it.id.raw.endsWith(SeeThroughLayers.SUFFIX) }
		val copy = copies("browed", true).single { it.id.raw == "MyBrow" + SeeThroughLayers.SUFFIX }
		assertEquals(listOf("MyBangs"), copy.maskedBy.map { it.raw })
		assertTrue(copies("browed-off", false).isEmpty())
	}

	/** Layers deleted after the first edits still took part in the rig those edits were made on. */
	@Test
	fun editsMadeBeforeALayerWasDeletedStillApply() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val (hair, face) = ExplicitLegacyTestFixtures.generatedHead().rig.let { it.meshOf("hair") to it.meshOf("face") }
		val layers = buildJsonObject { putJsonArray("deletedLayerIds") { add(JsonPrimitive("face")) } }
		val edits = ExplicitLegacyTestFixtures.journal(
			ExplicitLegacyTestFixtures.warpOver("OnFace", face),
			ExplicitLegacyTestFixtures.warpOver("OnHair", hair),
			"""{"op":"layer_membership"}""",
		)
		for ((name, stack) in listOf("deleted" to RigModifierStack(), "deleted-stackless" to null)) {
			val puppet = ExplicitLegacyTestFixtures.shown(
				ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, name, head, edits, stack, layers = layers)),
			).puppet
			assertEquals(listOf(hair), puppet.drawables.map { it.id.raw }, name)
			assertEquals("OnHair", puppet.drawables.single().parentDeformerId?.raw)
		}
	}

	/** Without stored meshes an edit per vertex cannot be told from one on a mesh that is made otherwise now. */
	@Test
	fun anEditOfAMeshMadeOtherwiseNowIsLeftOutAndReported() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val mesh = ExplicitLegacyTestFixtures.generatedHead().rig.puppet.drawables.first().id.raw
		fun moved(channels: String) = """{"op":"set","target":"mesh:$mesh","key":{"P":1},"geometry":{"positionDeltas":[1,1,1,1]}$channels}"""
		val edits = ExplicitLegacyTestFixtures.journal(
			moved(""","channels":{"opacity":0.25}"""),
			"""{"op":"canvas_geometry","kind":"mesh","id":"$mesh","key":{},"points":[1,1,2,2]}""",
			"""{"op":"vertex_group_put","target":"mesh:$mesh","name":"Pin","kind":"pin","weights":[1,1]}""",
			"""{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"$mesh","name":"Kept"}]}""",
		)
		val lists = buildJsonObject {
			put("parameters", ExplicitLegacyTestFixtures.journal("""{"id":"P","name":"P","min":0,"max":1,"default":0,"created":true}"""))
			put("keyformSets", ExplicitLegacyTestFixtures.journal("""{"target":{"kind":"ART_MESH","id":"$mesh"},"coordinate":{"P":1},"geometry":{"positionDeltas":[1,1,1,1]}}"""))
		}
		val archive = ExplicitLegacyTestFixtures.oldProject(temp, "drifted", head, edits, rig = mapOf("core" to lists))
		val repo = ProjectRepository(writeHeadCache = false)
		val result = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false, repository = repo)
		assertEquals(
			listOf("a keyform", "journal entry #0 (set)", "journal entry #1 (canvas_geometry)", "journal entry #2 (vertex_group_put)"),
			result.skippedEdits.map { it.substringBefore(" of mesh $mesh") },
		)
		val drawable = repo.open(archive).use { SceneStateMapper.toPuppetModel(it.history.head().snapshot.scene) }.drawables.single { it.id.raw == mesh }
		assertEquals("Kept", drawable.name)
		assertTrue(drawable.channelGrids.gridsByChannel.isNotEmpty(), "the opacity recorded with the offsets")
		val seed = ExplicitLegacyTestFixtures.journal("""{"op":"rig_mesh_seed","layer_id":"none","mesh":{"layer_id":"none"}}""")
		val failure = assertFailsWith<IllegalStateException> {
			ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, "seeded", head, JsonArray(seed + edits.drop(1))))
		}
		assertTrue("#1 (op=canvas_geometry)" in failure.message!! && "4.1.4" in failure.message!!, failure.message)
	}

	/** A swing's parameter that its author moved into a folder of their own stays there. */
	@Test
	fun aGeneratedParameterStaysInTheFolderItWasMovedTo() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val warp = PSD2LivePipeline().buildPreview(head.source, head.config()).rig.puppet.deformers.first { it is Deformer.Warp }.id.raw
		val swing = ExplicitLegacyTestFixtures.swingJson("sway", "Sway", listOf(warp), "ParamSway")
		val edits = ExplicitLegacyTestFixtures.journal(
			"""{"op":"structure","edits":[{"action":"create","kind":"param_group","id":"Folder","name":"Folder","parent_id":null}]}""",
			"""{"op":"structure","edits":[{"action":"move","kind":"parameter","id":"ParamSway","parent_id":"Folder"}]}""",
		)
		val puppet = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(ExplicitLegacyTestFixtures.oldProject(temp, "swing", head, edits, stack = null, rig = mapOf("swings" to JsonArray(listOf(swing))))),
		).puppet
		val folder = puppet.parameterTree.filterIsInstance<ParameterNode.Group>().single { it.id.raw == "Folder" }
		assertEquals(listOf("ParamSway"), folder.children.map { (it as ParameterNode.Param).id.raw })
	}

	/** A project names the meshes of some layers; the mesh of another layer must not keep a name that one of those has. */
	@Test
	fun aMeshMakesRoomForAnotherMeshsKeptName() = runBlocking<Unit> {
		val head = Characters.head(physics = false)
		val (hair, face) = ExplicitLegacyTestFixtures.generatedHead().rig.let { it.meshOf("hair") to it.meshOf("face") }
		val core = buildJsonObject { putJsonObject("splitDrawableIds") { put("face", hair) } }
		val rig = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(
				ExplicitLegacyTestFixtures.oldProject(
					temp, "names", head,
					ExplicitLegacyTestFixtures.journal("""{"op":"structure","edits":[{"action":"rename","kind":"mesh","id":"$hair","name":"Mine"}]}"""),
					rig = mapOf("core" to core),
				),
			),
		)
		assertEquals("Mine", rig.mesh(hair).name)
		assertEquals(hair, rig.meshOf("face"))
		assertTrue(rig.meshOf("hair") !in setOf(hair, face))
	}

	@Test
	fun aPictureChangedInAnImportedModelHasAPageOfItsOwn() = runBlocking<Unit> {
		val (cmo3, project) = ExplicitLegacyTestFixtures.importedHead()
		val (painted, other) = project.source.layers.map { it.id.raw }
		val bounds = project.source.layers.first().bounds
		val half = LayerBounds(bounds.left, bounds.top, bounds.width, bounds.height / 2)
		val edits = ExplicitLegacyTestFixtures.journal(
			ExplicitLegacyTestFixtures.renamed("mesh", painted, "Mine"),
			ExplicitLegacyTestFixtures.pasted("Mine", "Copy"),
		)
		val document = ExplicitLegacyTestFixtures.opened(
			ExplicitLegacyTestFixtures.oldProject(
				temp, "imported-painted", project, edits, stack = null,
				today = ExplicitLegacyTestFixtures.repainted(project.source, painted, half, 0x20C040FF),
				cmo3 = cmo3,
			),
		)
		val rig = ExplicitLegacyTestFixtures.shown(document)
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
		fun alphaAt(vertex: Int) = picture.rgba[(mesh.assetUvs[vertex * 2 + 1].toInt().coerceIn(0, picture.height - 1) * picture.width + mesh.assetUvs[vertex * 2].toInt().coerceIn(0, picture.width - 1)) * 4 + 3].toInt()
		val lowest = (0 until mesh.assetUvs.size / 2).maxBy { mesh.assetUvs[it * 2 + 1] }
		assertEquals(0, alphaAt(lowest))
	}

	/** Once rebuilt, a mesh showed the picture the project kept of it, packed apart from the pages of the import. */
	@Test
	fun aRebuiltMeshOfAnImportedModelShowsThePictureOfTheProject() = runBlocking<Unit> {
		val (cmo3, project) = ExplicitLegacyTestFixtures.importedHead()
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
		val green = project.copy(source = ExplicitLegacyTestFixtures.repainted(project.source, drawable.id.raw, bounds, 0x20C040FF))
		val document = ExplicitLegacyTestFixtures.opened(
			ExplicitLegacyTestFixtures.oldProject(
				temp, "imported-rebuilt", green,
				JsonArray(listOf(ExplicitLegacyTestFixtures.checkpoint(rig, objects))),
				stack = null, objects = objects, cmo3 = cmo3,
			),
		)
		val mesh = document.scene.mesh(drawable.id.raw)!!
		assertEquals(0xC0.toByte(), document.assets.require(mesh.assetId).raster.let { it.rgba[(it.height / 2 * it.width + it.width / 2) * 4 + 1] })
		for (axis in 0..1) {
			val offsets = (axis until positions.size step 2).map { mesh.assetUvs[it] - positions[it] }
			assertEquals(offsets.min(), offsets.max(), 1e-2f)
		}
	}

	@Test
	fun theLayersOfAnImportedModelKeepTheirVisibilityAndOrder() = runBlocking<Unit> {
		val (cmo3, project) = ExplicitLegacyTestFixtures.importedHead()
		val (hidden, ordered) = project.source.layers.map { it.id.raw }
		val edits = ExplicitLegacyTestFixtures.journal(
			ExplicitLegacyTestFixtures.pasted(hidden, "Copy"),
			ExplicitLegacyTestFixtures.renamed("mesh", hidden, "Mine"),
			ExplicitLegacyTestFixtures.renamed("mesh", ordered, "Other"),
		)
		val settings = buildJsonObject { putJsonObject("drawOrderOverrides") { put(ordered, 777) } }
		val rig = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(
				ExplicitLegacyTestFixtures.oldProject(
					temp, "imported-layers", project, edits, stack = null,
					layers = ExplicitLegacyTestFixtures.on(hidden to false, ordered to true), settings = settings, cmo3 = cmo3,
				),
			),
		)
		assertEquals(mapOf("Mine" to false, "Copy" to false, "Other" to true), rig.puppet.drawables.associate { it.id.raw to it.isVisible })
		assertEquals(777f, rig.mesh("Other").drawOrder)
		val shownAgain = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(
				ExplicitLegacyTestFixtures.oldProject(
					temp, "imported-by-hand", project,
					ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.visibility(ordered, false)),
					stack = null, layers = ExplicitLegacyTestFixtures.on(ordered to true), cmo3 = cmo3,
				),
			),
		)
		assertFalse(shownAgain.mesh(ordered).isVisible)
		val off = project.copy(
			source = io.github.psd2live.document.WorkspaceSourceArt(
				project.source.widthPx, project.source.heightPx,
				project.source.layers.map { io.github.psd2live.document.WorkspaceSourceLayer.of(it).copy(visible = it.id.raw != hidden) },
				emptyList(),
			),
		)
		val asImported = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(
				ExplicitLegacyTestFixtures.oldProject(
					temp, "imported-off", off,
					ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.renamed("mesh", hidden, "Mine")),
					stack = null, cmo3 = cmo3,
				),
			),
		)
		assertEquals(mapOf("Mine" to false, ordered to true), asImported.puppet.drawables.associate { it.id.raw to it.isVisible })
		val turnedOn = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(
				ExplicitLegacyTestFixtures.oldProject(
					temp, "imported-on", project,
					ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.renamed("mesh", hidden, "Mine")),
					stack = null, layers = ExplicitLegacyTestFixtures.on(hidden to true),
					cmo3 = ExplicitLegacyTestFixtures.importedHead(visible = false).first,
				),
			),
		)
		assertTrue(turnedOn.mesh("Mine").isVisible)
	}

	@Test
	fun aSwingOfAnImportedModelIsKept() = runBlocking<Unit> {
		val (cmo3, project) = ExplicitLegacyTestFixtures.importedHead()
		val mesh = project.source.layers.first().id.raw
		val swing = ExplicitLegacyTestFixtures.swingJson("sway", "Sway", listOf("Mine"), "ParamSway")
		val puppet = ExplicitLegacyTestFixtures.shown(
			ExplicitLegacyTestFixtures.opened(
				ExplicitLegacyTestFixtures.oldProject(
					temp, "imported-swing", project,
					ExplicitLegacyTestFixtures.journal(ExplicitLegacyTestFixtures.warpOver("Mine", mesh)),
					stack = null, rig = mapOf("swings" to JsonArray(listOf(swing))), cmo3 = cmo3,
				),
			),
		).puppet
		assertTrue(puppet.parameters.any { it.id.raw == "ParamSway" })
		assertEquals(listOf("ParamSway"), (puppet.deformers.single { it.id.raw == "Mine" } as Deformer.Warp).geometryGrid!!.axes.map { it.parameterId.raw })
	}

	@Test
	fun preRefactorV3RetiredSubtreeSchemasRouteToExplicitConversionAndPreserveAllRigAndArchivePayloads() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val firstLayer = base.source.layers.first()
		val archive = temp.resolve("real-pre-refactor-v3.psd2live")

		val logImgPng = ExplicitLegacyTestFixtures.encodePng(2, 2, 0xFF.toByte())
		val logImgHash = WorkspaceRevisions.sha256(logImgPng)
		val logImgPath = "images/$logImgHash.png"
		val thumbPng = ExplicitLegacyTestFixtures.encodePng(4, 4, 0xAA.toByte())
		val workspaceJson = buildJsonObject {
			putJsonArray("logEntries") {
				addJsonObject {
					put("message", "Rendered preview")
					put("tag", "Agent")
					put("imagePath", logImgPath)
				}
			}
		}
		val tasksJson = ExplicitLegacyTestFixtures.buildLegacyTasksJson()
		val rigFixture = ExplicitLegacyTestFixtures.buildPreRefactorRigFixture(firstLayer.id.raw)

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

		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
			target = archive,
			projectId = "pre-refactor-v3",
			base = base,
			customSourceJson = ExplicitLegacyTestFixtures.buildLegacyCustomSourceJson(base),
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
			extraRigEntries = rigFixture.rigEntries,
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

		val rejected = assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		assertEquals(3, rejected.containerVersion)
		assertTrue(rejected.reasons.any { it.startsWith("legacy_v3_schemas:") })
		val failure = WorkspaceFailure.from(rejected)
		assertEquals("legacy_project_conversion_required", failure.code)
		assertTrue("p2l migrate" in failure.details.toString())

		assertEquals(3, DefaultLegacyProjectMigrationBridge.detectLegacyVersion(archive))
		assertNotNull(ProjectFormatV3.inspectStats(archive))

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
			val backedFirst = head.source.layers.first() as AssetBackedSourceLayer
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
			assertEquals(listOf(rigFixture.generatorOverride), head.rigEdits.generatorOverrides)
			val logs = opened.presentation["logEntries"]?.jsonArray
			assertNotNull(logs)
			assertEquals(1, logs.size)
			assertNotNull(logs[0].jsonObject["image"]?.jsonPrimitive?.content, "Log image must be preserved and reopened cleanly")
			assertEquals(listOf("task-legacy-1"), opened.store.loadTasks("pre-refactor-v3").map { it.id })
		}
		assertTrue(ProjectThumbnail.read(archive) != null, "Thumbnail must survive conversion")

		val previewForTargets = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreview(base.source, base.config())
		val staleScaffoldPlugin = ModifierPluginReference(
			id = BuiltinModifierPlugins.reference("rig.scaffold", 2)!!.id,
			version = "1.0.0",
			digest = "0".repeat(64),
		)
		val staleStack = RigModifierStack().add(
			type = "rig.scaffold",
			version = 2,
			targets = previewForTargets.rig.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) },
			id = "scaffold-1",
			plugin = staleScaffoldPlugin,
		)
		val pathAArchive = temp.resolve("pre-refactor-v3-stale-pathA.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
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
			extraRigEntries = mapOf("modifierStack" to staleStack.toJson()),
		)
		assertTrue(
			ProjectMigrationGateway.convertLegacyArchive(
				source = pathAArchive,
				keepBackup = false,
				path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
				repository = repo,
			).converted,
		)
		ExplicitLegacyTestFixtures.createHost(temp, "pathA-stale-open").use { host ->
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
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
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
			extraRigEntries = mapOf("modifierStack" to staleStack.toJson()),
		)
		assertTrue(
			ProjectMigrationGateway.convertLegacyArchive(
				source = pathBArchive,
				keepBackup = false,
				path = ProjectMigrationPath.RECOMPUTE_MODERN,
				repository = repo,
			).converted,
		)
		ExplicitLegacyTestFixtures.createHost(temp, "pathB-stale-open").use { host ->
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

		val futureArchive = temp.resolve("future-v3.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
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

		val emptyLegacyArchive = temp.resolve("empty-legacy-keys.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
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

		val ungeneratedArchive = temp.resolve("ungenerated-legacy.psd2live")
		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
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

		val convTemp = Files.createTempDirectory("psd2live-legacy-conv-")
		val roTemp = Files.createTempDirectory("psd2live-readonly-")
		ProjectArchive.deleteTemporaryDirectory(convTemp)
		ProjectArchive.deleteTemporaryDirectory(roTemp)
		assertFalse(Files.exists(convTemp))
		assertFalse(Files.exists(roTemp))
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

		ExplicitLegacyTestFixtures.writeLegacyV3Archive(
			target = archive,
			projectId = "legacy-layout-refs",
			base = base,
			workspaceJson = workspaceJson,
			extraRootEntries = mapOf(
				"materials" to ExplicitLegacyTestFixtures.buildLegacyMaterialsEntry("mat_ref_legacy", firstLayer),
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

		val report = ProjectMigrationGateway.inspectLegacyArchive(archive, repo)
		assertTrue(report.needsConversion)
		assertTrue("legacy_layout_references" in report.reasons, "Expected legacy_layout_references in ${report.reasons}")
		assertFailsWith<LegacyProjectConversionRequiredException> {
			repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}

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
}
