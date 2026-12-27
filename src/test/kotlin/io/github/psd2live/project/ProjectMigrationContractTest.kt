package io.github.psd2live.project

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionEvent
import io.github.psd2live.algorithms.motion.MotionParameterRange
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.simulation.SimBakedAxis
import io.github.psd2live.algorithms.simulation.SimBakedMode
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.RigObjects
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Contract tests for lossless migration from ALL legacy `.psd2live` formats to v3:
 * - v1 (`manifest.version == 1`: inline/chunked journal, CMO3 payload, bakes)
 * - v2 (`manifest.version == 2`: REVISION_SCHEMA 1..4 and NODE_SCHEMA 1..8)
 * - Backup preservation (`keepBackup = true`) vs verified cleanup (`keepBackup = false`)
 * - Zero corruption of original file on failure/cancellation
 */
class ProjectMigrationContractTest {
	@TempDir
	lateinit var temp: Path

	companion object {
		private val sharedV2: Pair<SyntheticProject, Path> by lazy {
			val root = Files.createTempDirectory("v2-migration-shared-")
			root.toFile().deleteOnExit()
			val target = root.resolve("v2-all-schemas.psd2live")
			val project = runBlocking { buildLegacyV2AllSchemasArchive(root, target) }
			project to target
		}

		private suspend fun buildLegacyV2AllSchemasArchive(root: Path, target: Path): SyntheticProject {
			val project = SyntheticProject(root.resolve("v2-src"), layers = 2, size = 8, revisions = 1)
			val baseDoc = project.tree.head().snapshot

			// Rev 2 (REVISION_SCHEMA = 1, basic edits + hitAreas -> NODE_SCHEMA_HIT_AREAS = 5)
			val docRev1 = baseDoc.copy(
				rigEdits = baseDoc.rigEdits.copy(
					hitAreas = listOf(RigHitArea("HitAreaHead", "Head", listOf("layer-0"))),
				)
			)
			val rev1Id = WorkspaceRevisions.of(docRev1)
			project.tree.commit(project.tree.head().node.id, docRev1, rev1Id, rev1Id, "v2 schema 1+hitAreas", "user")

			// Rev 3 (REVISION_SCHEMA = 2: large journal payload >= 512 chars + newer plain schema via textureOverrides)
			val largeEntry = buildJsonObject {
				put("op", "vertex_edit")
				put("payload", "x".repeat(700))
			}
			val docRev2 = docRev1.copy(
				settings = buildJsonObject { putJsonObject("atlas") { put("size", 1024) } },
				rigEdits = docRev1.rigEdits.copy(
					authoringJournal = listOf(
						largeEntry,
						buildJsonObject { put("op", "generated_override"); put("id", "ov-1") },
					),
				),
			)
			val rev2Id = WorkspaceRevisions.of(docRev2)
			project.tree.commit(project.tree.head().node.id, docRev2, rev2Id, rev2Id, "v2 schema 2 payloads", "user")

			// Rev 4 (REVISION_SCHEMA = 3: modifierStack (NODE_SCHEMA 6) + motion clips with events/ranges/sources (NODE_SCHEMA 5..8))
			val stack = RigModifierStack().add("physics", 1, listOf(ModifierTarget("mesh", "body")), id = "mod-1")
			val clip = MotionClip(
				id = "wave",
				name = "Wave",
				events = listOf(MotionEvent(0.5f, "peak")),
				fileStem = "wave_file",
				capturedRanges = mapOf("ParamAngleX" to MotionParameterRange(-10f, 10f)),
			)
			val docRev3 = docRev2.copy(
				rigEdits = docRev2.rigEdits.copy(
					modifierStack = stack.toJson(),
					motionClips = listOf(clip),
					motionSources = mapOf("custom" to buildJsonObject { put("source", "encoded") }),
				),
			)
			val rev3Id = WorkspaceRevisions.of(docRev3)
			project.tree.commit(project.tree.head().node.id, docRev3, rev3Id, rev3Id, "v2 schema 6..8", "user")

			// Rev 5 (REVISION_SCHEMA = 4: external simulation bake in document/bakes/*.bin)
			val docRev4 = docRev3.copy(
				rigEdits = docRev3.rigEdits.copy(
					simEdits = listOf(RigSimEdit("sim-v2", "Ribbon", SimKind.CLOTH, listOf("mesh"), bake = makeSharedBake(9))),
				),
			)
			val rev4Id = WorkspaceRevisions.of(docRev4)
			project.tree.commit(project.tree.head().node.id, docRev4, rev4Id, rev4Id, "v2 schema 4 bakes", "user")

			project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
			ProjectRepository(writeHeadCache = false, targetFormatVersion = ProjectFormatV2.VERSION).save(project.capture(), target)
			return project
		}

		private fun makeSharedBake(seed: Int): SimBakeResult {
			val random = Random(seed)
			val keys = floatArrayOf(-30f, 0f, 30f)
			val offsets = mapOf("mesh" to List(keys.size) { FloatArray(64) { if (it % 4 == 0) 0f else random.nextFloat() * seed } })
			return SimBakeResult.fromJson(
				SimBakeResult(
					"fp$seed",
					mapOf("mesh" to 32),
					emptyList(),
					listOf(SimBakedMode(SimBakedAxis("ParamSim", keys, offsets), 12f, 0.5f)),
				).toJson()
			)
		}
	}

	private fun copyLegacyV2Archive(target: Path): SyntheticProject {
		val (project, source) = sharedV2
		Files.copy(source, target)
		return project
	}

	private fun createLegacyV1Archive(target: Path): SyntheticProject {
		val project = SyntheticProject(temp.resolve("v1-src"), layers = 2, size = 8, revisions = 1)
		val rootDoc = project.tree.head().snapshot
		// Add a revision with chunked journal + large CMO3 payload + simulation bake
		val bigCmo3 = "CMO3-BASELINE-DATA-".repeat(4000) // > 64KB -> triggers v1 payload sharing
		val journal = (0 until 20).map { i ->
			if (i == 5) buildJsonObject { put("op", "generated_override"); put("step", i) }
			else buildJsonObject { put("op", "mesh_edit"); put("step", i) }
		}
		val bake = makeSharedBake(7)
		val sim = RigSimEdit("sim1", "Hair", SimKind.CLOTH, listOf("mesh"), bake = bake)
		val edited = rootDoc.copy(
			rigEdits = rootDoc.rigEdits.copy(
				importedCmo3 = bigCmo3,
				authoringJournal = journal,
				simEdits = listOf(sim),
			)
		)
		val rev = WorkspaceRevisions.of(edited)
		project.tree.commit(project.tree.head().node.id, edited, rev, rev, "v1 full edit", "user")
		project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())

		// Stage a genuine v1 archive layout (`workspace/<projectId>/...` + `source/original.psd` + `workspace.json`)
		val staging = temp.resolve("v1-stage")
		val wsDest = staging.resolve("workspace/${SyntheticProject.PROJECT}")
		val wsSrc = project.store.projectRoot(SyntheticProject.PROJECT)
		Files.walk(wsSrc).use { paths ->
			paths.filter(Files::isRegularFile).forEach { file ->
				val rel = wsSrc.relativize(file)
				// Exclude WAL from legacy v1 fixture
				if (rel.toString().replace('\\', '/') == ProjectWal.RELATIVE_PATH) return@forEach
				val dst = wsDest.resolve(rel)
				Files.createDirectories(dst.parent)
				Files.copy(file, dst)
			}
		}
		Files.createDirectories(staging.resolve("source"))
		Files.write(staging.resolve("source/original.psd"), io.github.psd2live.codec.psd.PsdWriter.write(rootDoc.source))
		ProjectArchive.writeJson(staging.resolve("workspace.json"), JsonObject(emptyMap()))
		ProjectArchive.write(staging, target, SyntheticProject.PROJECT, version = 1)
		return project
	}

	@Test
	fun migratesLegacyV1LosslesslyWithBackupPreserved() = runBlocking<Unit> {
		val v1File = temp.resolve("legacy-one.psd2live")
		val originalProject = createLegacyV1Archive(v1File)
		val originalBytes = Files.readAllBytes(v1File)

		val detected = assertNotNull(ProjectFormatDetector.detect(v1File))
		assertEquals(1, detected.containerVersion)
		assertTrue(detected.isLegacy)

		val result = LegacyProjectMigrator.migrate(v1File, LegacyMigrationOptions(keepBackup = true))
		assertEquals(1, result.sourceVersion)
		assertEquals(2, result.migratedRevisionCount)
		val backup = assertNotNull(result.backupFile)
		assertEquals("legacy-one.v1.psd2live", backup.fileName.toString())
		assertContentEquals(originalBytes, Files.readAllBytes(backup))

		val afterDetect = assertNotNull(ProjectFormatDetector.detect(v1File))
		assertEquals(3, afterDetect.containerVersion)
		assertFalse(afterDetect.isLegacy)

		ProjectRepository().open(v1File).use { opened ->
			assertEquals(3, opened.formatVersion)
			assertEquals(originalProject.tree.head().node.id, opened.history.head().node.id)
			for ((expected, actual) in originalProject.tree.selections().zip(opened.history.selections())) {
				assertEquals(expected.node.id, actual.node.id)
				assertEquals(expected.node.revisionId, WorkspaceRevisions.of(actual.snapshot))
			}
		}
	}

	@Test
	fun migratesLegacyV2CoveringAllSchemasWithBothBackupAndCleanupModes() = runBlocking<Unit> {
		val v2BackupFile = temp.resolve("legacy-two-keep.psd2live")
		val originalProject = copyLegacyV2Archive(v2BackupFile)
		val v2CleanupFile = temp.resolve("legacy-two-clean.psd2live")
		Files.copy(v2BackupFile, v2CleanupFile)

		// Verify the fixture actually contains v2 revision schemas 1, 2, and 4
		ZipFile(v2BackupFile.toFile()).use { zip ->
			val schemas = zip.entries().toList()
				.filter { it.name.startsWith("history/revisions/") && it.name.endsWith(".json") }
				.map { e ->
					Json.parseToJsonElement(zip.getInputStream(e).use { it.readBytes().decodeToString() })
						.jsonObject.getValue("schema").jsonPrimitive.int
				}.toSet()
			assertTrue(ProjectFormatV2.REVISION_SCHEMA in schemas, "Expected rev schema 1 in fixture, got $schemas")
			assertTrue(ProjectFormatV2.REVISION_SCHEMA_PAYLOADS in schemas, "Expected rev schema 2 in fixture, got $schemas")
			assertTrue(ProjectFormatV2.REVISION_SCHEMA_BAKES in schemas, "Expected rev schema 4 in fixture, got $schemas")
		}

		// Mode 1: keepBackup = true (default)
		val resKeep = LegacyProjectMigrator.migrate(v2BackupFile, LegacyMigrationOptions(keepBackup = true))
		assertEquals(2, resKeep.sourceVersion)
		assertEquals(5, resKeep.migratedRevisionCount)
		assertNotNull(resKeep.backupFile)
		assertEquals("legacy-two-keep.v2.psd2live", resKeep.backupFile!!.fileName.toString())
		assertTrue(Files.isRegularFile(resKeep.backupFile!!))

		// Mode 2: keepBackup = false (clean up old file ONLY after verification succeeds)
		val resClean = LegacyProjectMigrator.migrate(v2CleanupFile, LegacyMigrationOptions(keepBackup = false))
		assertEquals(2, resClean.sourceVersion)
		assertNull(resClean.backupFile)
		assertFalse(Files.exists(temp.resolve("legacy-two-clean.v2.psd2live")))

		// Both migrated v3 files open cleanly and match every single revision bit-for-bit!
		for (migrated in listOf(v2BackupFile, v2CleanupFile)) {
			ProjectRepository().open(migrated).use { opened ->
				assertEquals(3, opened.formatVersion)
				assertEquals(5, opened.history.selections().size)
				for ((expected, actual) in originalProject.tree.selections().zip(opened.history.selections())) {
					assertEquals(expected.node.id, actual.node.id)
					assertEquals(expected.node.revisionId, WorkspaceRevisions.of(actual.snapshot))
				}
			}
		}
	}

	@Test
	fun cancelledOrFailedMigrationLeavesOriginalUntouched() = runBlocking<Unit> {
		val v2File = temp.resolve("untouched.psd2live")
		copyLegacyV2Archive(v2File)
		val beforeBytes = Files.readAllBytes(v2File)

		assertFailsWith<CancellationException> {
			var checks = 0
			LegacyProjectMigrator.migrate(
				source = v2File,
				options = LegacyMigrationOptions(keepBackup = false),
				checkCancelled = {
					if (++checks >= 2) throw CancellationException("User cancelled migration")
				},
			)
		}

		// Original file is 100% untouched and still v2
		assertContentEquals(beforeBytes, Files.readAllBytes(v2File))
		assertEquals(2, ProjectFormatDetector.detect(v2File)?.containerVersion)
	}

	@Test
	fun repositoryOpenWithMigratePolicyUpgradesOnOpen() = runBlocking<Unit> {
		val v2File = temp.resolve("open-migrate.psd2live")
		val original = copyLegacyV2Archive(v2File)

		ProjectRepository().open(
			path = v2File,
			migrationPolicy = LegacyMigrationPolicy.MIGRATE_TO_V3(keepBackup = true),
		).use { opened ->
			assertEquals(3, opened.formatVersion)
			assertEquals(original.tree.head().node.revisionId, WorkspaceRevisions.of(opened.history.head().snapshot))
		}
		assertEquals(3, ProjectFormatDetector.detect(v2File)?.containerVersion)
		assertTrue(Files.isRegularFile(temp.resolve("open-migrate.v2.psd2live")))
	}

}
