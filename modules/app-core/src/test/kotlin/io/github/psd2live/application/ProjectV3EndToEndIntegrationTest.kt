/**
 * End-to-end integration tests verifying v2-to-v3 archive migration, MCP Git history refs,
 * GC repacking, compaction thresholds, and shallow copy saves.
 */
package io.github.psd2live.application

import io.github.psd2live.document.settings.HistoryCompactionSettings
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectArchive
import io.github.psd2live.project.ProjectFormatDetector
import io.github.psd2live.project.ProjectFormatV3
import io.github.psd2live.project.ProjectManifestV3
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end integration test across the v3 storage engine, lossless legacy migrator,
 * MCP Git history layer, real [ProjectRepositoryHistoryStorageHook], and compaction threshold evaluation.
 */
@org.junit.jupiter.api.Tag("integration")
class ProjectV3EndToEndIntegrationTest {
	@TempDir
	lateinit var tempDir: Path

	private fun writeSyntheticV2Archive(path: Path, projectId: String, settings: JsonObject) {
		val headNodeId = "v2-head-node"
		val docNode = buildJsonObject {
			putJsonObject("value") {
				putJsonObject("layerVisibility") {}
				putJsonObject("layerOverrides") {}
				putJsonObject("parentOverrides") {}
			}
		}.toString()
		val settingsNode = buildJsonObject {
			putJsonObject("value") { put("settings", settings) }
		}.toString()
		val sourceNode = buildJsonObject {
			putJsonObject("value") {
				put("canvasWidth", 32)
				put("canvasHeight", 32)
				put("layers", JsonArray(emptyList()))
				put("groups", JsonArray(emptyList()))
			}
		}.toString()
		val docHash = WorkspaceRevisions.sha256(docNode.encodeToByteArray())
		val settingsHash = WorkspaceRevisions.sha256(settingsNode.encodeToByteArray())
		val sourceHash = WorkspaceRevisions.sha256(sourceNode.encodeToByteArray())
		val revisionIndex = buildJsonObject {
			putJsonObject("nodes") {
				put("document", docHash)
				put("settings", settingsHash)
				put("source", sourceHash)
			}
		}.toString()
		val snapHash = WorkspaceRevisions.sha256(revisionIndex.encodeToByteArray())
		val snapKey = WorkspaceStore.snapshotKey(snapHash)
		val headNodeKey = WorkspaceRevisions.sha256(headNodeId.encodeToByteArray())
		val manifest = buildJsonObject {
			put("format", ProjectManifestV3.FORMAT_NAME)
			put("containerVersion", 2)
			put("version", 2)
			put("projectId", projectId)
		}.toString()
		val headJson = buildJsonObject { put("headNodeId", headNodeId) }.toString()
		val nodeJson = buildJsonObject {
			put("id", headNodeId)
			put("snapshotHash", snapHash)
		}.toString()

		ZipOutputStream(Files.newOutputStream(path)).use { zip ->
			fun entry(name: String, content: String) {
				zip.putNextEntry(ZipEntry(name))
				zip.write(content.encodeToByteArray())
				zip.closeEntry()
			}
			entry(ProjectArchive.MANIFEST, manifest)
			entry("history/HEAD.json", headJson)
			entry("history/nodes/$headNodeKey.json", nodeJson)
			entry("history/revisions/$snapKey.json", revisionIndex)
			entry("document/nodes/document/$docHash.json", docNode)
			entry("document/nodes/settings/$settingsHash.json", settingsNode)
			entry("document/nodes/source/$sourceHash.json", sourceNode)
		}
	}

	@Test
	fun v2ArchiveMigratesToV3AndSupportsMcpGitHistoryRefsRoundTripGcAndThresholdEvaluation() = runBlocking {
		val archivePath = tempDir.resolve("e2e-character.psd2live")

		// 1. Write a real legacy v2 project archive with edited settings.
		writeSyntheticV2Archive(
			path = archivePath,
			projectId = "e2e-v2-project",
			settings = buildJsonObject {
				put("atlasSize", 2048)
				put("meshSpacing", 48)
			},
		)

		// 2. Detect v2 and migrate explicitly to v3 with backup preserved.
		val detectedBefore = assertNotNull(ProjectFormatDetector.detect(archivePath))
		assertEquals(2, detectedBefore.containerVersion)
		assertTrue(detectedBefore.isLegacy)

		val migrated = ProjectMigrationGateway.convertLegacyArchive(archivePath, keepBackup = true)
		assertEquals(2, migrated.sourceContainerVersion)
		assertEquals(archivePath, migrated.targetFile)
		val backupFile = assertNotNull(migrated.backupFile)
		assertTrue(Files.isRegularFile(backupFile))
		assertEquals("e2e-character.bak.psd2live", backupFile.fileName.toString())

		val detectedAfter = assertNotNull(ProjectFormatDetector.detect(archivePath))
		assertEquals(ProjectFormatV3.VERSION, detectedAfter.containerVersion)
		assertFalse(detectedAfter.isLegacy)

		// 3. Lazy-open migrated v3 archive in a fresh WorkspaceHost with default ProjectRepositoryHistoryStorageHook.
		var dynamicSettings = HistoryCompactionSettings(
			historyCompactionEnabled = true,
			historyStepThreshold = 500,
			historySizeThresholdMb = 200,
			historyHotKeepSteps = 2,
			historyReflogRetentionDays = 0,
		)
		var expectedBranchHead = ""
		var expectedTagNode = ""

		WorkspaceHost(
			presentation = HeadlessPresentation(),
			storeRoot = tempDir.resolve("store-v3-a"),
			defaultCompactionSettings = { dynamicSettings },
		).use { host ->
			val opened = host.openProject(archivePath, discardUnsaved = true)
			val projectId = opened.projectId
			var state = opened.state

			// Verify real ProjectRepositoryHistoryStorageHook reports formatVersion == 3.
			val initialStatus = host.historyStatus()
			assertEquals(ProjectFormatV3.VERSION, initialStatus.packStats.formatVersion)
			assertTrue(initialStatus.packStats.packCount >= 1)
			assertFalse(initialStatus.compactionStatus.shouldPrompt)

			WorkspaceOperations(host).use { ops ->
				val registry = ops.registry
				val ctx = WorkspaceOperationContext(MutationAuthor.AGENT)
				var reqSeq = 0
				suspend fun callMutating(op: String, body: JsonObject = JsonObject(emptyMap())): JsonObject =
					registry.invoke(
						op,
						JsonObject(
							body + mapOf(
								"request_id" to JsonPrimitive("e2e-${++reqSeq}"),
								"project_id" to JsonPrimitive(projectId),
								"state" to JsonPrimitive(state),
							),
						),
						ctx,
					).data

				// 4a. MCP history_branch: create + switch to feature/e2e and commit an edit.
				val branchRes = callMutating(
					"history_branch",
					buildJsonObject {
						put("action", "create")
						put("name", "feature/e2e")
					},
				)
				state = branchRes.getValue("state").jsonPrimitive.content

				val checkoutRes = callMutating(
					"history_checkout",
					buildJsonObject { put("node_id", "feature/e2e") },
				)
				state = checkoutRes.getValue("state").jsonPrimitive.content

				val editOnBranch = host.updateProjectSettings(state, buildJsonObject { put("meshSpacing", 96) })
				state = requireNotNull(editOnBranch.state)
				expectedBranchHead = editOnBranch.historyNodeId

				// 4b. MCP history_tag: tag the branch head.
				val tagRes = callMutating(
					"history_tag",
					buildJsonObject {
						put("action", "create")
						put("name", "v1.0-e2e")
						put("message", "E2E release tag")
					},
				)
				state = tagRes.getValue("state").jsonPrimitive.content
				expectedTagNode = expectedBranchHead

				// 4c. MCP history_diff: diff main vs feature/e2e.
				val diffRes = registry.invoke(
					"history_diff",
					buildJsonObject {
						put("from_ref", "main")
						put("to_ref", "feature/e2e")
					},
					ctx,
				).data
				assertFalse(diffRes.getValue("identical").jsonPrimitive.boolean)
				val changedSettings = diffRes.getValue("changed_settings").jsonArray
					.map { it.jsonPrimitive.content }
				assertTrue("meshSpacing" in changedSettings, "Expected meshSpacing in diff: $changedSettings")

				// 4d. Save v3 archive (syncing HistoryRefsState -> ProjectRefsState) and run MCP history_gc.
				host.saveCapture(archivePath)

				val gcDry = host.runHistoryGc(dryRun = true, repack = true, hotKeepSteps = 2, reflogRetentionDays = 0)
				assertTrue(gcDry.dryRun)
				val gcReal = host.runHistoryGc(dryRun = false, repack = true, hotKeepSteps = 2, reflogRetentionDays = 0)
				assertFalse(gcReal.dryRun)
				assertTrue(gcReal.repacked, "Real v3 storage hook should repack the open archive cleanly")
				assertTrue(gcReal.protectedTagCount >= 1)

				// 4e. Threshold status evaluation reacts immediately to defaultCompactionSettings updates.
				assertFalse(host.historyCompactionStatus().shouldPrompt)
				dynamicSettings = dynamicSettings.copy(historyStepThreshold = 2)
				val alerted = host.historyCompactionStatus()
				assertTrue(alerted.exceedsStepThreshold)
				assertTrue(alerted.shouldPrompt)

				dynamicSettings = dynamicSettings.copy(historyCompactionEnabled = false)
				val suppressed = host.historyCompactionStatus()
				assertFalse(suppressed.shouldPrompt)
			}
		}

		// 5. Reopen the saved v3 archive in a third WorkspaceHost and verify ProjectRefsState -> HistoryRefsState round-trip.
		WorkspaceHost(HeadlessPresentation(), tempDir.resolve("store-v3-b")).use { host ->
			host.openProject(archivePath, discardUnsaved = true)
			val status = host.historyStatus()
			assertEquals("feature/e2e", status.activeBranch)
			assertEquals(expectedBranchHead, status.headNodeId)
			assertTrue(status.branchCount >= 2)
			assertTrue(status.tagCount >= 1)

			WorkspaceOperations(host).use { ops ->
				val ctx = WorkspaceOperationContext(MutationAuthor.AGENT)
				val tags = ops.registry.invoke(
					"history_tag",
					buildJsonObject {
						put("request_id", "e2e-list-tags")
						put("project_id", status.projectId)
						put("state", status.state)
						put("action", "list")
					},
					ctx,
				).data.getValue("tags").jsonArray
				val e2eTag = tags.firstOrNull { it.jsonObject["name"]?.jsonPrimitive?.content == "v1.0-e2e" }
				assertNotNull(e2eTag, "Expected v1.0-e2e tag to survive v3 save/open round-trip")
				assertEquals(expectedTagNode, e2eTag.jsonObject["node_id"]?.jsonPrimitive?.content)
			}

			// Verify shallow copy save produces a valid standalone v3 archive.
			val shallowPath = tempDir.resolve("e2e-shallow.psd2live")
			host.saveShallowCopy(shallowPath)
			val shallowDetected = assertNotNull(ProjectFormatDetector.detect(shallowPath))
			assertEquals(ProjectFormatV3.VERSION, shallowDetected.containerVersion)
			val shallowStats = assertNotNull(ProjectRepository().inspectStats(shallowPath))
			assertEquals(1, shallowStats.historyNodeCount)
			assertNull(ProjectFormatDetector.detect(tempDir.resolve("does-not-exist.psd2live")))
		}
	}
}
