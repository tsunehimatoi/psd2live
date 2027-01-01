/**
 * Regression tests for workspace world-metric revision hashing, read-only archive probes,
 * legacy materialized-rig/checkpoint solidification, and generated-scene export presets.
 */
package io.github.psd2live.migration

import io.github.psd2live.MigrateCli
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingMotion
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.ExportService
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.SkeletonRig
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.BoneRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.document.SkeletonSpec
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.scene.SceneParameterRole
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.InMemoryV3ObjectStore
import io.github.psd2live.project.LegacyMigrationPolicy
import io.github.psd2live.project.MaterializedRigStore
import io.github.psd2live.project.PackObjectEncoding
import io.github.psd2live.project.PackObjectType
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectRefsState
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.ProjectSchemaRegistry
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.project.config
import io.github.psd2live.scenario.Characters
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationPersistenceExportP1RegressionTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun workspaceRevisionsHashesWorldOriginAndPixelsPerUnitAndPersistsThroughV3Save() = runBlocking<Unit> {
		val baseDoc = Characters.head(physics = false).withIngestedAssets()
		val preview = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreview(baseDoc.source, baseDoc.config())
		val baseScene = SceneStateMapper.fromRig(preview.rig, baseDoc.source, baseDoc.assets, preview.atlas)
		val docDefault = baseDoc.copy(scene = baseScene)
		val docOriginX = baseDoc.copy(scene = baseScene.copy(worldOriginX = 12.5f))
		val docOriginY = baseDoc.copy(scene = baseScene.copy(worldOriginX = 12.5f, worldOriginY = -4.25f))
		val docPpu = baseDoc.copy(scene = baseScene.copy(worldOriginX = 12.5f, worldOriginY = -4.25f, pixelsPerUnit = 512f))
		val docPpuChanged = baseDoc.copy(scene = baseScene.copy(worldOriginX = 12.5f, worldOriginY = -4.25f, pixelsPerUnit = 1024f))
		val docNegZero = baseDoc.copy(scene = baseScene.copy(worldOriginX = -0.0f, worldOriginY = -0.0f, pixelsPerUnit = 1024f))
		val docPosZero = baseDoc.copy(scene = baseScene.copy(worldOriginX = +0.0f, worldOriginY = +0.0f, pixelsPerUnit = 1024f))

		for (doc in listOf(docDefault, docOriginX, docOriginY, docPpu, docPpuChanged, docNegZero, docPosZero)) {
			assertEquals(WorkspaceRevisions.reference(doc), WorkspaceRevisions.of(doc))
		}
		assertNotEquals(WorkspaceRevisions.of(docDefault), WorkspaceRevisions.of(docOriginX))
		assertNotEquals(WorkspaceRevisions.of(docOriginX), WorkspaceRevisions.of(docOriginY))
		assertNotEquals(WorkspaceRevisions.of(docOriginY), WorkspaceRevisions.of(docPpu))
		assertNotEquals(WorkspaceRevisions.of(docPpu), WorkspaceRevisions.of(docPpuChanged))
		assertEquals(WorkspaceRevisions.of(docNegZero), WorkspaceRevisions.of(docPosZero))

		// Verify incremental v3 save does not drop worldOriginX/worldOriginY/pixelsPerUnit via Merkle/CAS reuse.
		val archive = temp.resolve("world-metrics.psd2live")
		val store = WorkspaceStore(temp.resolve("world-metrics-store"))
		val repo = ProjectRepository(writeHeadCache = false)
		val rev0 = WorkspaceRevisions.of(docDefault)
		val tree = WorkspaceHistoryTree(docDefault, rev0, rev0)
		repo.save(
			ProjectSaveCapture("world-metrics", tree.state(), JsonObject(emptyMap()), null, store, persistFullHistory = true),
			archive,
		)
		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head()
			val edited = head.snapshot.copy(
				scene = head.snapshot.scene.copy(worldOriginX = 48.5f, worldOriginY = -16.25f, pixelsPerUnit = 768f),
			)
			val rev1 = WorkspaceRevisions.of(edited)
			assertNotEquals(head.node.revisionId, rev1)
			opened.history.commit(head.node.id, edited, rev1, rev1, "Edit world metrics", "user")
			repo.save(
				ProjectSaveCapture(opened.projectId, opened.history.state(), opened.presentation, opened.source, opened.store, persistFullHistory = true),
				archive,
			)
		}
		repo.open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { reopened ->
			val loadedScene = reopened.history.head().snapshot.scene
			assertEquals(48.5f, loadedScene.worldOriginX)
			assertEquals(-16.25f, loadedScene.worldOriginY)
			assertEquals(768f, loadedScene.pixelsPerUnit)
		}
	}

	@Test
	fun readOnlyProbesNeverMutateOrTruncateArchiveOrDeleteAppendJournal() = runBlocking<Unit> {
		val base = Characters.head(physics = false)
		val repo = ProjectRepository(writeHeadCache = false)

		// Case A: Interrupted append with valid sibling `.p2l-append-journal` + 4 KiB uncommitted trailing bytes.
		val archiveWithJournal = temp.resolve("probe-journal-legacy-v3.psd2live")
		writeLegacyV3Archive(
			target = archiveWithJournal,
			projectId = "probe-journal",
			base = base,
			extraRootEntries = mapOf(
				"materials" to buildJsonObject {
					putJsonObject("materials") {
						putJsonArray("folders") {}
						putJsonArray("items") {}
					}
				},
			),
			schemaRegistry = ProjectSchemaRegistry.MAX_SUPPORTED + ProjectSchemaRegistry.RETIRED_V3_SCHEMAS,
		)
		val committedBytes = Files.readAllBytes(archiveWithJournal)
		val tailLen = minOf(committedBytes.size, 64)
		val tailCrc = CRC32().apply { update(committedBytes, committedBytes.size - tailLen, tailLen) }.value
		val journalPath = ProjectFormatV3.appendJournalPath(archiveWithJournal)
		Files.writeString(
			journalPath,
			buildJsonObject {
				put("version", 1)
				put("prevSize", committedBytes.size.toLong())
				put("tailLen", tailLen)
				put("prevTailCrc", tailCrc)
			}.toString(),
		)
		Files.write(archiveWithJournal, ByteArray(4096) { (it * 19 + 5).toByte() }, StandardOpenOption.APPEND)

		val bytesBeforeA = Files.readAllBytes(archiveWithJournal)
		val sizeBeforeA = Files.size(archiveWithJournal)
		val mtimeBeforeA = Files.getLastModifiedTime(archiveWithJournal)
		val journalBytesBeforeA = Files.readAllBytes(journalPath)
		val journalMtimeBeforeA = Files.getLastModifiedTime(journalPath)

		val detectedA = assertNotNull(ProjectFormatDetector.detect(archiveWithJournal))
		assertEquals(3, detectedA.containerVersion)
		assertEquals("probe-journal", detectedA.projectId)
		assertTrue(detectedA.hasRetiredLegacySchemas)

		val statsA = assertNotNull(ProjectFormatV3.inspectStats(archiveWithJournal))
		assertEquals(sizeBeforeA, statsA.archiveSizeBytes)

		val inspectA = ProjectMigrationGateway.inspectLegacyArchive(archiveWithJournal, repo)
		assertTrue(inspectA.needsConversion)
		assertTrue("legacy_materials" in inspectA.reasons)

		assertEquals(0, MigrateCli.run(listOf("migrate", archiveWithJournal.toString(), "--inspect", "--json")))

		val readOnlyResult = ProjectMigrationGateway.convertLegacyArchive(
			source = archiveWithJournal,
			keepBackup = false,
			path = ProjectMigrationPath.READ_ONLY_INSPECT,
			repository = repo,
		)
		try {
			assertTrue(readOnlyResult.converted)
			assertNotEquals(archiveWithJournal.toAbsolutePath().normalize(), readOnlyResult.targetFile.toAbsolutePath().normalize())
			assertFalse(ProjectMigrationGateway.inspectLegacyArchive(readOnlyResult.targetFile, repo).needsConversion)
		} finally {
			readOnlyResult.targetFile.parent?.toFile()?.deleteRecursively()
		}

		// Original archive AND its append journal must be 100% untouched on disk!
		assertEquals(sizeBeforeA, Files.size(archiveWithJournal), "Read-only probes must never change archive size")
		assertEquals(mtimeBeforeA, Files.getLastModifiedTime(archiveWithJournal), "Read-only probes must never change archive mtime")
		assertContentEquals(bytesBeforeA, Files.readAllBytes(archiveWithJournal), "Read-only probes must never mutate archive bytes")
		assertTrue(Files.isRegularFile(journalPath), "Read-only probes must never delete .p2l-append-journal")
		assertEquals(journalMtimeBeforeA, Files.getLastModifiedTime(journalPath), "Read-only probes must never touch journal mtime")
		assertContentEquals(journalBytesBeforeA, Files.readAllBytes(journalPath), "Read-only probes must never mutate journal bytes")

		// Case B: Uncommitted trailing tail > 64 KiB WITHOUT a journal file (backward EOCD scan fallback).
		val archiveWithLargeTail = temp.resolve("probe-tail-legacy-v3.psd2live")
		Files.write(archiveWithLargeTail, committedBytes)
		Files.write(archiveWithLargeTail, ByteArray(128 * 1024) { (it * 31 + 11).toByte() }, StandardOpenOption.APPEND)
		val bytesBeforeB = Files.readAllBytes(archiveWithLargeTail)
		val sizeBeforeB = Files.size(archiveWithLargeTail)
		val mtimeBeforeB = Files.getLastModifiedTime(archiveWithLargeTail)

		val detectedB = assertNotNull(ProjectFormatDetector.detect(archiveWithLargeTail))
		assertEquals(3, detectedB.containerVersion)
		assertEquals("probe-journal", detectedB.projectId)
		val inspectB = ProjectMigrationGateway.inspectLegacyArchive(archiveWithLargeTail, repo)
		assertTrue(inspectB.needsConversion)

		assertEquals(sizeBeforeB, Files.size(archiveWithLargeTail), "Read-only tail fallback must never truncate archive")
		assertEquals(mtimeBeforeB, Files.getLastModifiedTime(archiveWithLargeTail), "Read-only tail fallback must never change mtime")
		assertContentEquals(bytesBeforeB, Files.readAllBytes(archiveWithLargeTail), "Read-only tail fallback must never mutate bytes")
	}

	@Test
	fun materializedRigAndCheckpointSolidificationPreservesDefaultPhysicsAndPostAuthoredRigState() = runBlocking<Unit> {
		val base = Characters.head(physics = true)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val basePreview = pipeline.buildPreview(base.source, base.config())
		val expectedDefaultPhysicsIds = PhysicsCatalog.active(basePreview).map { it.id }.toSet()
		assertTrue(expectedDefaultPhysicsIds.isNotEmpty(), "Fixture Characters.head(physics=true) must produce default physics groups")

		// Encode pre-generator AuthoredRig (matching v4.1.4 rig/revisions/<rev>.json).
		val preGenEncoded = MaterializedRigCodec.encode(basePreview.authored, "legacy-v414-binding")
		val rigObjectEntries = LinkedHashMap<String, ByteArray>()
		fun putRigObj(bytes: ByteArray): String {
			val hash = WorkspaceRevisions.sha256(bytes)
			rigObjectEntries["${ProjectArchive.RIG_OBJECTS}/$hash.bin"] = bytes
			return hash
		}
		val matIndex = buildJsonObject {
			put("header", preGenEncoded.header)
			put("frame", putRigObj(preGenEncoded.objects.frame))
			putJsonArray("deformers") { preGenEncoded.objects.deformers.forEach { add(JsonPrimitive(putRigObj(it))) } }
			putJsonArray("meshes") { preGenEncoded.objects.meshes.forEach { add(JsonPrimitive(putRigObj(it))) } }
		}

		// Sub-case 1: Stored materialized rig (`rig/revisions/rev-legacy-1.json`) + default physics + swingEdit + journal generated_override.
		val targetWarp = assertNotNull(
			basePreview.authored.rig.puppet.deformers.firstOrNull { it is io.github.psd2live.rig.model.Deformer.Warp },
			"Expected at least one warp deformer",
		)
		val swing = RigSwingEdit(
			id = "swing-legacy-mat",
			name = "Front Strand",
			targets = listOf(targetWarp.id.raw),
			motions = listOf(SwingMotion(SwingKind.LATERAL, listOf("ParamSwingMat"))),
		)
		val matArchive = temp.resolve("v414-materialized-rig.psd2live")
		writeLegacyV3Archive(
			target = matArchive,
			projectId = "v414-mat",
			base = base,
			extraRigEntries = mapOf(
				"swings" to JsonArray(listOf(swing.toJson())),
			),
			extraZipEntries = rigObjectEntries + mapOf(
				"${MaterializedRigStore.FOLDER}/revisions/rev-legacy-1.json" to matIndex.toString().encodeToByteArray(),
			),
		)
		val repo = ProjectRepository(writeHeadCache = false)
		val matConverted = ProjectMigrationGateway.convertLegacyArchive(
			source = matArchive,
			keepBackup = false,
			path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
			repository = repo,
		)
		assertTrue(matConverted.converted)

		repo.open(matArchive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			assertNull(head.rigEdits.modifierStack, "Legacy archive without modifierStack must not get a non-null empty modifierStack")
			val scenePhysicsIds = head.scene.physics.map { it.id }.toSet()
			assertTrue(
				expectedDefaultPhysicsIds.all { it in scenePhysicsIds },
				"Materialized rig solidification dropped default physics: expected $expectedDefaultPhysicsIds in $scenePhysicsIds",
			)
			assertTrue(
				head.scene.parameters.any { it.id == "ParamSwingMat" },
				"Materialized rig solidification must finish pre-generator AuthoredRig so swing parameters are present",
			)
			assertEquals(listOf("swing-legacy-mat"), head.rigEdits.swingEdits.map { it.id })
		}

		// Sub-case 2: Checkpoint (`rig_checkpoint`) + default physics with an explicit disable + standalone enabled SkeletonSpec.
		val disabledPresetId = expectedDefaultPhysicsIds.firstOrNull { it in PhysicsGenerator.presetIds }
		val disabledNonPresetId = expectedDefaultPhysicsIds.firstOrNull { it !in PhysicsGenerator.presetIds }
		val firstDrawableId = basePreview.authored.rig.puppet.drawables.first().id.raw
		val skeletonSpec = SkeletonSpec(
			enabled = true,
			bones = listOf(
				SkeletonBone(
					id = "tail_1",
					name = "Tail 1",
					parentId = null,
					role = BoneRole.TAIL,
					headX = base.source.widthPx * 0.5f,
					headY = base.source.heightPx * 0.6f,
					tailX = base.source.widthPx * 0.5f,
					tailY = base.source.heightPx * 0.85f,
					drawableIds = listOf(firstDrawableId),
					chainIndex = 1,
				),
			),
		)
		val checkpointCmd = buildJsonObject {
			put("op", "rig_checkpoint")
			put("authored", matIndex)
		}
		val cpSettings = buildJsonObject {
			base.settings.forEach { (k, v) -> put(k, v) }
			when (disabledPresetId) {
				PhysicsGenerator.FRONT_HAIR_ID -> put("physicsFrontHair", false)
				PhysicsGenerator.BACK_HAIR_ID -> put("physicsBackHair", false)
				PhysicsGenerator.EYE_JELLY_ID -> put("physicsEyeJelly", false)
			}
		}
		val cpArchive = temp.resolve("v414-checkpoint-skeleton.psd2live")
		writeLegacyV3Archive(
			target = cpArchive,
			projectId = "v414-cp",
			base = base,
			extraRootEntries = mapOf(
				"settings" to buildJsonObject { put("settings", cpSettings) },
			),
			extraRigEntries = mapOf(
				"core" to buildJsonObject {
					put("skeleton", skeletonSpec.toJson())
					if (disabledNonPresetId != null) {
						putJsonArray("physicsDisabled") { add(JsonPrimitive(disabledNonPresetId)) }
					}
				},
			),
			journalChunks = listOf(JsonArray(listOf(checkpointCmd))),
			extraZipEntries = rigObjectEntries,
		)
		val cpConverted = ProjectMigrationGateway.convertLegacyArchive(
			source = cpArchive,
			keepBackup = false,
			path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
			repository = repo,
		)
		assertTrue(cpConverted.converted)

		repo.open(cpArchive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val head = opened.history.head().snapshot
			assertNull(head.rigEdits.modifierStack, "Standalone skeleton archive must keep modifierStack null")
			assertTrue(head.rigEdits.skeleton?.enabled == true, "Standalone skeleton must be preserved")
			val scenePhysicsIds = head.scene.physics.map { it.id }.toSet()
			val disabledSet = setOfNotNull(disabledPresetId, disabledNonPresetId)
			assertTrue(
				(expectedDefaultPhysicsIds - disabledSet).all { it in scenePhysicsIds },
				"Checkpoint solidification must preserve non-disabled default physics: expected ${expectedDefaultPhysicsIds - disabledSet} in $scenePhysicsIds",
			)
			for (disabled in disabledSet) {
				assertFalse(disabled in scenePhysicsIds, "Explicitly disabled physics $disabled must not be re-enabled")
			}
			val hasSkeletonDeformer = head.scene.deformers.any {
				it.id == SkeletonRig.torsoWarpId.raw || SkeletonRig.limbBones(skeletonSpec).any { b -> b.deformerId == it.id }
			}
			assertTrue(hasSkeletonDeformer, "Checkpoint solidification must bake standalone skeleton deformers into SceneState")
			val reopenedPreview = pipeline.buildPreview(
				source = head.source,
				config = head.config(),
				scene = head.scene,
				assets = head.assets,
				atlasState = head.atlas,
			)
			assertNotNull(reopenedPreview.rig.skeletonInput, "Reopened standalone skeleton scene must bind skeletonInput")
		}
	}

	@Test
	fun compileSceneAndExportServicePreservePresetsEyeBlinkAndPhysicsOnlyForGeneratedScenes() {
		val base = Characters.head(physics = true)
		val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
		val noSeeThroughConfig = base.config().copy(seeThroughBrows = false, seeThroughEyes = false)
		val basePreview = pipeline.buildPreview(base.source, noSeeThroughConfig)
		val referenceIr = RigIrCompiler.compile(basePreview)
		assertTrue(referenceIr.clips.map { it.id }.containsAll(listOf("Idle", "Blink", "Nod", "Shake")))
		assertTrue(referenceIr.parameterRoles.any { it.role == "EyeBlink" })
		assertTrue(referenceIr.physics.groups.isNotEmpty())

		// Build clean SSOT (AssetPool, SceneState, AtlasState) with empty scene.physics and empty scene.motions.
		val (pool, backedSource) = AssetPoolBuilder.rebind(base.source, base.assets, base.layerAssetIds())
		val scene = SceneStateMapper.fromRig(basePreview.rig, backedSource, pool, basePreview.atlas)
			.copy(physics = emptyList(), motions = emptyList(), authoredParameterRoles = emptyList())
		val atlasState = AtlasState(mode = AtlasMode.AUTO, config = noSeeThroughConfig.atlas.config)
		val (scenePreview, atlasOutput) = pipeline.buildPreviewFromScene(
			assets = pool,
			scene = scene,
			atlas = atlasState,
			rigEdits = RigEditOverlay.Empty,
			config = noSeeThroughConfig,
			source = backedSource,
		)

		// 1. Direct compileScene on generated PSD scene matches RigIrCompiler.compile presets, EyeBlink role, and physics.
		val sceneIr = RigIrCompiler.compileScene(
			assets = pool,
			scene = scene,
			atlasOutput = atlasOutput,
			rigEdits = RigEditOverlay.Empty,
			config = noSeeThroughConfig,
			analysis = scenePreview.analysis,
		)
		assertEquals(
			referenceIr.clips.map { it.id },
			sceneIr.clips.map { it.id },
			"Generated scene compileScene must preserve preset motions (Idle/Blink/Nod/Shake)",
		)
		assertTrue(
			sceneIr.parameterRoles.any { it.role == "EyeBlink" },
			"Generated scene compileScene must preserve EyeBlink parameter role",
		)
		assertEquals(
			referenceIr.physics.groups.map { it.id },
			sceneIr.physics.groups.map { it.id },
			"Generated scene compileScene must preserve generated default physics",
		)

		// 2. ExportService.writeStaged (MOC3) using SSOT sceneAssets/sceneState/atlasState emits motions, EyeBlink, and physics!
		val exportDir = temp.resolve("moc3-generated-export")
		Files.createDirectories(exportDir)
		val report = ExportService.writeStaged(
			preview = scenePreview,
			target = Moc3Target,
			options = ExportService.options(Moc3Target, "hero", noSeeThroughConfig),
			stage = exportDir,
			sceneAssets = pool,
			sceneState = scene,
			atlasState = atlasState,
		)
		assertTrue(report.files.any { it.endsWith(".physics3.json") }, "MOC3 export must emit physics3.json: ${report.files}")
		assertTrue(report.files.any { it.endsWith(".motion3.json") }, "MOC3 export must emit preset motion3.json files: ${report.files}")
		val model3Text = Files.readString(exportDir.resolve("hero.model3.json"))
		val model3Json = Json.parseToJsonElement(model3Text).jsonObject
		val groups = model3Json["Groups"]?.jsonArray.orEmpty().map { it.jsonObject["Name"]?.jsonPrimitive?.content }
		assertTrue("EyeBlink" in groups, "Exported model3.json must include EyeBlink group: $groups")

		// 3. Imported CMO3 (AtlasMode.EXTERNAL) must NOT inject unwanted presets, EyeBlink, or generated physics,
		//    even if caller passes a default PipelineConfig(), and must perform 0 eager PNG decodes.
		val cmo3SourceIr = RigIrCompiler.compile(basePreview, tileArt = true)
		val cmo3Bytes = Cmo3.write(Cmo3Target().convert(cmo3SourceIr, io.github.psd2live.format.compile.ExportOptions("ext-cmo3")).model)
		val imported = Cmo3ModelImport.prepareLazyScene(cmo3Bytes)
		val cmo3SceneWithoutPhysics = imported.scene.copy(physics = emptyList(), motions = emptyList(), authoredParameterRoles = emptyList())
		val (_, cmo3AtlasOut) = pipeline.buildPreviewFromScene(
			assets = imported.assets,
			scene = cmo3SceneWithoutPhysics,
			atlas = imported.atlas,
			rigEdits = RigEditOverlay.Empty,
			config = imported.config,
		)
		val cmo3Ir = RigIrCompiler.compileScene(
			assets = imported.assets,
			scene = cmo3SceneWithoutPhysics,
			atlasOutput = cmo3AtlasOut,
			rigEdits = RigEditOverlay.Empty,
			config = PipelineConfig(atlas = imported.atlas),
		)
		assertEquals(emptyList(), cmo3Ir.clips.map { it.id }, "External CMO3 scene must not inject generated preset motions")
		assertFalse(cmo3Ir.parameterRoles.any { it.role == "EyeBlink" }, "External CMO3 scene must not inject EyeBlink role")
		assertEquals(emptyList(), cmo3Ir.physics.groups.map { it.id }, "External CMO3 scene must not inject generated preset physics")
		for (asset in imported.assets.cmo3Assets()) {
			val png = assertNotNull(asset.pixels as? EncodedPngPixelData)
			assertFalse(png.hasDecodedRaster, "compileScene(EXTERNAL) must perform 0 eager PNG decodes")
		}

		// 4. Explicitly authored modifierStack or explicit authoredParameterRoles must not inject unwanted presets/EyeBlink.
		val explicitStackOverlay = RigEditOverlay(modifierStack = RigModifierStack().toJson())
		val explicitStackIr = RigIrCompiler.compileScene(
			assets = pool,
			scene = scene,
			atlasOutput = atlasOutput,
			rigEdits = explicitStackOverlay,
			config = noSeeThroughConfig.copy(rigEdits = explicitStackOverlay),
			analysis = scenePreview.analysis,
		)
		assertEquals(emptyList(), explicitStackIr.clips.map { it.id }, "Explicit modifierStack scene must not inject preset motions")
		assertFalse(explicitStackIr.parameterRoles.any { it.role == "EyeBlink" }, "Explicit modifierStack scene must not inject EyeBlink")
		assertEquals(emptyList(), explicitStackIr.physics.groups.map { it.id }, "Explicit modifierStack scene must not inject generated physics")

		val customRolesScene = scene.copy(authoredParameterRoles = listOf(SceneParameterRole("LipSync", listOf("ParamMouthOpenY"))))
		val customRolesIr = RigIrCompiler.compileScene(
			assets = pool,
			scene = customRolesScene,
			atlasOutput = atlasOutput,
			rigEdits = RigEditOverlay.Empty,
			config = noSeeThroughConfig,
			analysis = scenePreview.analysis,
		)
		assertFalse(
			customRolesIr.parameterRoles.any { it.role == "EyeBlink" },
			"Scene with explicit authoredParameterRoles must not inject EyeBlink",
		)
	}

	private fun writeLegacyV3Archive(
		target: Path,
		projectId: String,
		base: WorkspaceDocument,
		extraRootEntries: Map<String, JsonObject> = emptyMap(),
		extraRigEntries: Map<String, JsonElement> = emptyMap(),
		journalChunks: List<JsonArray> = emptyList(),
		extraZipEntries: Map<String, ByteArray> = emptyMap(),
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

		for (layer in base.source.layers) {
			val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
			val fileName = "$key-${layer.raster.width}x${layer.raster.height}.png"
			val pngBytes = PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
			addBytes("assets/$fileName", pngBytes)
		}
		addBytes("source/original.psd", PsdWriter.write(base.source))
		addBytes("workspace.json", "{}".encodeToByteArray())
		extraZipEntries.forEach { (k, v) -> addBytes(k, v) }

		val sourceJson = buildJsonObject {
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

		val rootSubtrees = LinkedHashMap<String, String>()
		rootSubtrees["source"] = putLoose(PackObjectType.BLOB, sourceJson)
		rootSubtrees["layers"] = putLoose(
			PackObjectType.BLOB,
			buildJsonObject {
				putJsonObject("layerVisibility") {}
				putJsonObject("layerOverrides") {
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
		rigEntries["core"] = putLoose(PackObjectType.BLOB, extraRigEntries["core"] ?: buildJsonObject {})
		for ((k, v) in extraRigEntries) {
			if (k != "core") rigEntries[k] = putLoose(PackObjectType.BLOB, v)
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
}
